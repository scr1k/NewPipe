/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle.cache

import android.content.Context
import androidx.room3.withWriteTransaction

/**
 * Persistent subtitle translation cache repository backed by the independent
 * [SubtitleCacheDatabase] (`subtitle_cache.db`).
 *
 * All methods are suspending and use Room's own dispatchers; nothing here blocks the main
 * thread. The repository owns three kinds of data:
 *
 *  - scopes ([SubtitleCacheScope]) describing video, track, target language, model and prompt
 *    version configuration;
 *  - entries ([CachedTranslation]) holding one translated cue, keyed by
 *    [SubtitleCacheKeys.cacheKey];
 *  - parsed timelines ([CachedTimeline]) so a fetched subtitle track survives URL expiry and
 *    process restarts without storing any signed content URL.
 *
 * Every write that touches several rows runs in one Room write transaction. A scope row must
 * exist before its entries are written; use [putEntries] with a scope overload or call
 * [upsertScope] first. API keys, request headers and raw provider responses are never part of
 * this cache.
 */
class SubtitleTranslationRepository private constructor(
    private val database: SubtitleCacheDatabase
) {
    /** Creates a repository backed by the process-wide database for [context]. */
    constructor(context: Context) : this(SubtitleCacheDatabase.getInstance(context))

    private val dao: SubtitleTranslationDao = database.subtitleTranslationDao()

    /**
     * Loads every cached translation of [scopeKey], keyed by cache key and ordered by cue index
     * and start time. A non-empty load refreshes the scope's last-access time (LRU/TTL).
     */
    suspend fun loadEntries(
        scopeKey: String,
        nowMs: Long = System.currentTimeMillis()
    ): Map<String, CachedTranslation> {
        val entries = dao.entriesForScope(scopeKey)
        if (entries.isEmpty()) {
            return emptyMap()
        }
        dao.touchScope(scopeKey, nowMs)
        val result = LinkedHashMap<String, CachedTranslation>(entries.size)
        for (entry in entries) {
            result[entry.cacheKey] = entry.toModel()
        }
        return result
    }

    /** Returns one cached translation by its [SubtitleCacheKeys.cacheKey], or `null`. */
    suspend fun getEntry(cacheKey: String): CachedTranslation? = dao.getEntry(cacheKey)?.toModel()

    /**
     * Inserts a scope if it is not present yet and refreshes its descriptive fields and
     * last-access time. Existing entries of the scope are preserved.
     */
    suspend fun upsertScope(
        scope: SubtitleCacheScope,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val entity = scope.toEntity(nowMs)
        database.withWriteTransaction {
            dao.insertScopeIfAbsent(entity)
            dao.updateScopeDetails(
                scopeKey = scope.scopeKey,
                videoTitle = entity.videoTitle,
                videoUrl = entity.videoUrl,
                lastAccessedAt = nowMs
            )
        }
    }

    /** Updates the last-access time of [scopeKey]; a missing scope is ignored. */
    suspend fun touchScope(scopeKey: String, nowMs: Long = System.currentTimeMillis()) {
        dao.touchScope(scopeKey, nowMs)
    }

    /**
     * Upserts [entries] (replace on cache key conflict) and refreshes the last-access time of
     * every scope they belong to. The scopes must already exist (see [upsertScope] or the
     * convenience overload below).
     */
    suspend fun putEntries(
        entries: List<CachedTranslation>,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (entries.isEmpty()) {
            return
        }
        val entities = entries.map { it.toEntity(nowMs) }
        val scopeKeys = entries.map { it.scopeKey }.distinct()
        database.withWriteTransaction {
            for (batch in entities.chunked(SubtitleCachePolicy.MAX_ENTRY_BATCH)) {
                dao.upsertEntries(batch)
            }
            for (batch in scopeKeys.chunked(SubtitleCachePolicy.MAX_ENTRY_BATCH)) {
                dao.touchScopes(batch, nowMs)
            }
        }
    }

    /**
     * Convenience overload for producers that own the scope description: upserts [scope] and
     * then the [entries] belonging to it (two short transactions). Entries of other scopes are
     * not expected here.
     */
    suspend fun putEntries(
        scope: SubtitleCacheScope,
        entries: List<CachedTranslation>,
        nowMs: Long = System.currentTimeMillis()
    ) {
        upsertScope(scope, nowMs)
        putEntries(entries, nowMs)
    }

    /** Deletes all cached translations of one scope. Returns the number of removed entries. */
    suspend fun deleteEntriesForScope(scopeKey: String): Int = dao.deleteEntriesForScope(scopeKey)

    /**
     * Deletes everything cached for one video: all scopes and their entries plus all parsed
     * timelines whose `videoKey` is [videoKey]. Returns the number of removed entry rows.
     */
    suspend fun deleteVideo(videoKey: String): Int {
        return database.withWriteTransaction {
            val removedEntries = dao.deleteEntriesForVideo(videoKey)
            dao.deleteScopesForVideo(videoKey)
            dao.deleteTimelinesForVideo(videoKey)
            removedEntries
        }
    }

    /** Deletes every scope, cached translation and parsed timeline. */
    suspend fun clearAll() {
        database.withWriteTransaction {
            dao.deleteAllEntries()
            dao.deleteAllScopes()
            dao.deleteAllTimelines()
        }
    }

    /**
     * Enforces the cache limits: first deletes scopes (and their timelines) not accessed for
     * [SubtitleCachePolicy.TTL_MILLIS], then evicts whole scopes by least-recently-accessed
     * order until the charged text size fits [SubtitleCachePolicy.MAX_TEXT_BYTES].
     *
     * [protectScopeKey] is never evicted (normally the scope currently being played). A scope
     * holds many cues, so eviction happens per scope and never leaves a partially cached video.
     */
    suspend fun trim(
        nowMs: Long = System.currentTimeMillis(),
        protectScopeKey: String? = null
    ): TrimResult {
        return database.withWriteTransaction {
            val cutoff = SubtitleCachePolicy.expirationCutoff(nowMs)
            val usage = dao.scopeUsageByLastAccessAsc()
            val expired = SubtitleCachePolicy.expiredScopes(usage, nowMs)
                .filter { it.scopeKey != protectScopeKey }
            var freedBytes = 0L
            var removedEntries = 0
            for (scope in expired) {
                removedEntries += dao.deleteEntriesForScope(scope.scopeKey)
                dao.deleteScope(scope.scopeKey)
                freedBytes += scope.textBytes
            }
            val remaining = usage.filter { it.lastAccessedAt >= cutoff || it.scopeKey == protectScopeKey }
            val totalAfterExpiry = dao.totalTextBytes()
            val victims = SubtitleCachePolicy.scopesToEvict(
                usageByLastAccessAsc = remaining,
                totalTextBytes = totalAfterExpiry,
                protectScopeKey = protectScopeKey
            )
            for (scope in victims) {
                removedEntries += dao.deleteEntriesForScope(scope.scopeKey)
                dao.deleteScope(scope.scopeKey)
                freedBytes += scope.textBytes
            }
            val expiredTimelines = dao.deleteTimelinesAccessedBefore(cutoff)
            TrimResult(
                expiredScopes = expired.size,
                evictedScopes = victims.size,
                evictedEntries = removedEntries,
                expiredTimelines = expiredTimelines,
                freedBytes = freedBytes,
                remainingTextBytes = dao.totalTextBytes()
            )
        }
    }

    /** Aggregate counters for the settings screen and cache maintenance. */
    suspend fun stats(): CacheStats {
        return CacheStats(
            entryCount = dao.entryCount(),
            scopeCount = dao.scopeCount(),
            textBytes = dao.totalTextBytes(),
            timelineCount = dao.timelineCount()
        )
    }

    /**
     * Persists a parsed subtitle timeline, replacing an older row with the same derived
     * `timelineKey`. [CachedTimeline.cuesJson] is stored verbatim; [CachedTimeline.fetchedAt]
     * is preserved when set and the last-access time is refreshed.
     */
    suspend fun saveTimeline(
        timeline: CachedTimeline,
        nowMs: Long = System.currentTimeMillis()
    ) {
        dao.upsertTimeline(timeline.toEntity(nowMs))
    }

    /**
     * Loads the parsed timeline for [videoKey] / [trackKey] if present. A hit refreshes the
     * last-access time (used by the TTL) and returns the updated timestamp.
     */
    suspend fun loadTimeline(
        videoKey: String,
        trackKey: String,
        nowMs: Long = System.currentTimeMillis()
    ): CachedTimeline? {
        val timelineKey = SubtitleCacheKeys.timelineKey(videoKey, trackKey)
        val entity = dao.getTimeline(timelineKey) ?: return null
        val accessedAt = maxOf(entity.lastAccessedAt, nowMs)
        dao.touchTimeline(timelineKey, accessedAt)
        return entity.toModel().copy(lastAccessedAt = accessedAt)
    }

    /** Deletes the parsed timeline for [videoKey] / [trackKey]. Returns the number of rows. */
    suspend fun deleteTimeline(videoKey: String, trackKey: String): Int {
        return dao.deleteTimeline(SubtitleCacheKeys.timelineKey(videoKey, trackKey))
    }

    /** Deletes all parsed timelines without touching translation entries or scopes. */
    suspend fun clearTimelines(): Int = dao.deleteAllTimelines()

    companion object {
        @Volatile
        private var instance: SubtitleTranslationRepository? = null

        /**
         * Returns the process-wide repository singleton. The application context is used so a
         * leaked activity context can never be retained by the database.
         */
        fun get(context: Context): SubtitleTranslationRepository {
            return instance ?: synchronized(this) {
                instance ?: SubtitleTranslationRepository(context.applicationContext)
                    .also { instance = it }
            }
        }
    }
}
