/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.subtitle.cache

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleCachePolicyTest {
    private fun usage(scopeKey: String, lastAccessedAt: Long, textBytes: Long): CacheScopeUsage {
        return CacheScopeUsage(scopeKey, lastAccessedAt, textBytes)
    }

    @Test
    fun `policy constants match the documented limits`() {
        assertEquals(30L * 24L * 60L * 60L * 1000L, SubtitleCachePolicy.TTL_MILLIS)
        assertEquals(48L * 1024L * 1024L, SubtitleCachePolicy.MAX_TEXT_BYTES)
        assertEquals(400, SubtitleCachePolicy.MAX_ENTRY_BATCH)
    }

    @Test
    fun `expiry uses a strict cutoff`() {
        val now = 1_000_000_000_000L
        val cutoff = now - SubtitleCachePolicy.TTL_MILLIS
        assertEquals(cutoff, SubtitleCachePolicy.expirationCutoff(now))
        assertFalse(SubtitleCachePolicy.isExpired(cutoff, now))
        assertFalse(SubtitleCachePolicy.isExpired(cutoff + 1L, now))
        assertTrue(SubtitleCachePolicy.isExpired(cutoff - 1L, now))
        assertFalse(SubtitleCachePolicy.isExpired(now, now))
    }

    @Test
    fun `expired scopes lists only scopes before the cutoff`() {
        val now = 10_000_000_000L
        val cutoff = SubtitleCachePolicy.expirationCutoff(now)
        val usages = listOf(
            usage("expired-a", cutoff - 1L, 3L),
            usage("at-cutoff", cutoff, 3L),
            usage("fresh", now, 3L)
        )
        val expired = SubtitleCachePolicy.expiredScopes(usages, now)
        assertEquals(listOf("expired-a"), expired.map { it.scopeKey })
    }

    @Test
    fun `no eviction when the total fits the budget`() {
        val usages = listOf(usage("a", 1, 4), usage("b", 2, 5))
        assertTrue(SubtitleCachePolicy.scopesToEvict(usages, 9, 10).isEmpty())
        assertTrue(SubtitleCachePolicy.scopesToEvict(usages, 10, 10).isEmpty())
        assertTrue(SubtitleCachePolicy.scopesToEvict(emptyList(), 0, 10).isEmpty())
    }

    @Test
    fun `evicts least recently accessed scopes until the total is under budget`() {
        val usages = listOf(
            usage("newest", 300, 7),
            usage("oldest", 100, 4),
            usage("middle", 200, 6)
        )
        val victims = SubtitleCachePolicy.scopesToEvict(usages, totalTextBytes = 17, maxTextBytes = 10)
        assertEquals(listOf("oldest", "middle"), victims.map { it.scopeKey })
    }

    @Test
    fun `never evicts the protected scope`() {
        val usages = listOf(usage("old", 100, 6), usage("current", 200, 6))
        val victims = SubtitleCachePolicy.scopesToEvict(
            usageByLastAccessAsc = usages,
            totalTextBytes = 12,
            maxTextBytes = 10,
            protectScopeKey = "current"
        )
        assertEquals(listOf("old"), victims.map { it.scopeKey })
    }

    @Test
    fun `returns no victims when the only scope over budget is protected`() {
        val usages = listOf(usage("current", 100, 20))
        val victims = SubtitleCachePolicy.scopesToEvict(
            usageByLastAccessAsc = usages,
            totalTextBytes = 20,
            maxTextBytes = 10,
            protectScopeKey = "current"
        )
        assertTrue(victims.isEmpty())
    }

    @Test
    fun `ties are broken by scope key deterministically`() {
        val usages = listOf(usage("b", 100, 6), usage("a", 100, 6))
        val victims = SubtitleCachePolicy.scopesToEvict(usages, totalTextBytes = 12, maxTextBytes = 10)
        assertEquals(listOf("a"), victims.map { it.scopeKey })
    }

    @Test
    fun `zero byte scopes are skipped because they do not reduce the total`() {
        val usages = listOf(usage("empty", 100, 0), usage("payload", 200, 12))
        val victims = SubtitleCachePolicy.scopesToEvict(usages, totalTextBytes = 12, maxTextBytes = 10)
        assertEquals(listOf("payload"), victims.map { it.scopeKey })
    }

    @Test
    fun `eviction stops as soon as the total fits`() {
        val usages = listOf(
            usage("a", 1, 5),
            usage("b", 2, 5),
            usage("c", 3, 5),
            usage("d", 4, 5)
        )
        val victims = SubtitleCachePolicy.scopesToEvict(usages, totalTextBytes = 20, maxTextBytes = 10)
        assertEquals(listOf("a", "b"), victims.map { it.scopeKey })
    }

    @Test
    fun `a zero budget evicts every unprotected scope`() {
        val usages = listOf(usage("a", 1, 5), usage("b", 2, 5), usage("protected", 3, 5))
        val victims = SubtitleCachePolicy.scopesToEvict(
            usageByLastAccessAsc = usages,
            totalTextBytes = 15,
            maxTextBytes = 0,
            protectScopeKey = "protected"
        )
        assertEquals(listOf("a", "b"), victims.map { it.scopeKey })
    }

    @Test
    fun `eviction does not mutate the input list order`() {
        val usages = listOf(usage("newest", 300, 7), usage("oldest", 100, 4))
        val before = usages.map { it.scopeKey }
        SubtitleCachePolicy.scopesToEvict(usages, totalTextBytes = 11, maxTextBytes = 10)
        assertEquals(before, usages.map { it.scopeKey })
    }
}
