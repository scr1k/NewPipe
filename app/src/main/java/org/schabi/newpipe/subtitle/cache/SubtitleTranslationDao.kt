/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle.cache

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query

/**
 * Room DAO for the independent `subtitle_cache.db` database.
 *
 * All methods are suspending; the repository calls them on Room's own IO dispatcher and never
 * enables main-thread queries. Scope rows are inserted with IGNORE + a separate metadata update
 * instead of REPLACE, because REPLACE on a parent row would delete its entries through the
 * foreign key cascade.
 */
@Dao
interface SubtitleTranslationDao {
    // ---------------------------------------------------------------------------------------
    // Scopes
    // ---------------------------------------------------------------------------------------

    @Query("SELECT * FROM subtitle_cache_scope WHERE scopeKey = :scopeKey LIMIT 1")
    suspend fun getScope(scopeKey: String): SubtitleCacheScopeEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertScopeIfAbsent(scope: SubtitleCacheScopeEntity): Long

    @Query(
        """
        UPDATE subtitle_cache_scope
        SET videoTitle = COALESCE(:videoTitle, videoTitle),
            videoUrl = COALESCE(:videoUrl, videoUrl),
            lastAccessedAt = :lastAccessedAt
        WHERE scopeKey = :scopeKey
        """
    )
    suspend fun updateScopeDetails(
        scopeKey: String,
        videoTitle: String?,
        videoUrl: String?,
        lastAccessedAt: Long
    ): Int

    @Query("UPDATE subtitle_cache_scope SET lastAccessedAt = :lastAccessedAt WHERE scopeKey = :scopeKey")
    suspend fun touchScope(scopeKey: String, lastAccessedAt: Long): Int

    @Query("UPDATE subtitle_cache_scope SET lastAccessedAt = :lastAccessedAt WHERE scopeKey IN (:scopeKeys)")
    suspend fun touchScopes(scopeKeys: List<String>, lastAccessedAt: Long): Int

    @Query(
        """
        SELECT s.scopeKey AS scopeKey,
               s.lastAccessedAt AS lastAccessedAt,
               COALESCE(SUM(e.textBytes), 0) AS textBytes
        FROM subtitle_cache_scope s
        LEFT JOIN subtitle_cache_entry e ON e.scopeKey = s.scopeKey
        GROUP BY s.scopeKey, s.lastAccessedAt
        ORDER BY s.lastAccessedAt ASC
        """
    )
    suspend fun scopeUsageByLastAccessAsc(): List<CacheScopeUsage>

    @Query("DELETE FROM subtitle_cache_scope WHERE scopeKey = :scopeKey")
    suspend fun deleteScope(scopeKey: String): Int

    @Query("DELETE FROM subtitle_cache_scope WHERE videoKey = :videoKey")
    suspend fun deleteScopesForVideo(videoKey: String): Int

    @Query("DELETE FROM subtitle_cache_scope")
    suspend fun deleteAllScopes(): Int

    @Query("SELECT COUNT(*) FROM subtitle_cache_scope")
    suspend fun scopeCount(): Int

    // ---------------------------------------------------------------------------------------
    // Translation entries
    // ---------------------------------------------------------------------------------------

    @Query("SELECT * FROM subtitle_cache_entry WHERE scopeKey = :scopeKey ORDER BY cueIndex ASC, startMs ASC")
    suspend fun entriesForScope(scopeKey: String): List<SubtitleCacheEntryEntity>

    @Query("SELECT * FROM subtitle_cache_entry WHERE cacheKey = :cacheKey LIMIT 1")
    suspend fun getEntry(cacheKey: String): SubtitleCacheEntryEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertEntries(entries: List<SubtitleCacheEntryEntity>)

    @Query("DELETE FROM subtitle_cache_entry WHERE scopeKey = :scopeKey")
    suspend fun deleteEntriesForScope(scopeKey: String): Int

    @Query(
        """
        DELETE FROM subtitle_cache_entry
        WHERE scopeKey IN (SELECT scopeKey FROM subtitle_cache_scope WHERE videoKey = :videoKey)
        """
    )
    suspend fun deleteEntriesForVideo(videoKey: String): Int

    @Query("SELECT COUNT(*) FROM subtitle_cache_entry")
    suspend fun entryCount(): Int

    @Query("SELECT COALESCE(SUM(textBytes), 0) FROM subtitle_cache_entry")
    suspend fun totalTextBytes(): Long

    @Query("DELETE FROM subtitle_cache_entry")
    suspend fun deleteAllEntries(): Int

    // ---------------------------------------------------------------------------------------
    // Parsed subtitle timelines
    // ---------------------------------------------------------------------------------------

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTimeline(timeline: SubtitleCacheTimelineEntity)

    @Query("SELECT * FROM subtitle_timeline_cache WHERE timelineKey = :timelineKey LIMIT 1")
    suspend fun getTimeline(timelineKey: String): SubtitleCacheTimelineEntity?

    @Query("UPDATE subtitle_timeline_cache SET lastAccessedAt = :lastAccessedAt WHERE timelineKey = :timelineKey")
    suspend fun touchTimeline(timelineKey: String, lastAccessedAt: Long): Int

    @Query("DELETE FROM subtitle_timeline_cache WHERE timelineKey = :timelineKey")
    suspend fun deleteTimeline(timelineKey: String): Int

    @Query("DELETE FROM subtitle_timeline_cache WHERE videoKey = :videoKey")
    suspend fun deleteTimelinesForVideo(videoKey: String): Int

    @Query("DELETE FROM subtitle_timeline_cache WHERE lastAccessedAt < :cutoff")
    suspend fun deleteTimelinesAccessedBefore(cutoff: Long): Int

    @Query("SELECT COUNT(*) FROM subtitle_timeline_cache")
    suspend fun timelineCount(): Int

    @Query("DELETE FROM subtitle_timeline_cache")
    suspend fun deleteAllTimelines(): Int
}
