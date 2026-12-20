/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle.cache

/**
 * Per-scope byte usage used by the cache trim policy (and as the Room projection row for the
 * scope usage query).
 */
data class CacheScopeUsage(
    val scopeKey: String,
    val lastAccessedAt: Long,
    val textBytes: Long
)

/**
 * Repository-independent limits and pure decision helpers for the subtitle translation cache.
 *
 * Keeping the eviction decision free of Android and Room types makes it directly testable on the
 * JVM. The repository feeds it the ordered scope usage and deletes exactly the returned scopes.
 */
object SubtitleCachePolicy {
    /** Cached translations and parsed timelines expire after 30 days without access. */
    const val TTL_MILLIS: Long = 30L * 24L * 60L * 60L * 1000L

    /** Total charged size of cached text (original + translation bytes) before LRU eviction. */
    const val MAX_TEXT_BYTES: Long = 48L * 1024L * 1024L

    /** Maximum number of rows per Room `IN (...)` / batch statement. */
    const val MAX_ENTRY_BATCH: Int = 400

    /** Access time (epoch ms) at or below which a row is considered expired. */
    fun expirationCutoff(nowMs: Long): Long = nowMs - TTL_MILLIS

    /** True when a row last accessed at [lastAccessedAt] is older than the TTL. */
    fun isExpired(lastAccessedAt: Long, nowMs: Long): Boolean = lastAccessedAt < expirationCutoff(nowMs)

    /** All scopes whose last access is strictly before the TTL cutoff. */
    fun expiredScopes(
        usageByLastAccessAsc: List<CacheScopeUsage>,
        nowMs: Long
    ): List<CacheScopeUsage> {
        val cutoff = expirationCutoff(nowMs)
        return usageByLastAccessAsc.filter { it.lastAccessedAt < cutoff }
    }

    /**
     * Chooses which whole scopes to evict so that the remaining charged text size fits into
     * [maxTextBytes]. Scopes are considered oldest-accessed first (ties broken by scope key so
     * the result is deterministic), and the returned list is exactly the set of scopes to delete.
     *
     * [protectScopeKey] is never evicted (typically the scope currently being played); if it is
     * the only scope left the cache may temporarily stay above the budget. Scopes with no
     * charged bytes are not returned because deleting them cannot reduce the total.
     */
    @Suppress("LongParameterList")
    fun scopesToEvict(
        usageByLastAccessAsc: List<CacheScopeUsage>,
        totalTextBytes: Long,
        maxTextBytes: Long = MAX_TEXT_BYTES,
        protectScopeKey: String? = null
    ): List<CacheScopeUsage> {
        if (totalTextBytes <= maxTextBytes) {
            return emptyList()
        }
        val ordered = usageByLastAccessAsc.sortedWith(
            compareBy<CacheScopeUsage> { it.lastAccessedAt }.thenBy { it.scopeKey }
        )
        var remaining = totalTextBytes
        val victims = mutableListOf<CacheScopeUsage>()
        for (scope in ordered) {
            if (remaining <= maxTextBytes) {
                break
            }
            if (scope.scopeKey == protectScopeKey || scope.textBytes <= 0L) {
                continue
            }
            victims += scope
            remaining -= scope.textBytes
        }
        return victims
    }
}
