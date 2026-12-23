package com.github.catatafishen.agentbridge.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class ExpiringLookupCacheTest {

    private var nowMs = 1_000L
    private var lookups = 0
    private val cache = ExpiringLookupCache<String, String>(ttlMs = 100, maxEntries = 3, clock = { nowMs })

    private val found: (String) -> String? = { key ->
        lookups++
        "/abs/$key"
    }

    private val notFound: (String) -> String? = {
        lookups++
        null
    }

    @Test
    fun `a result is reused while it is fresh`() {
        assertEquals("/abs/a", cache.get("a", found))
        nowMs += 99

        assertEquals("/abs/a", cache.get("a", notFound))
        assertEquals(1, lookups)
    }

    @Test
    fun `a miss is remembered too`() {
        assertNull(cache.get("a", notFound))

        assertNull(cache.get("a", found))
        assertEquals(1, lookups)
    }

    @Test
    fun `an expired result is looked up again`() {
        assertNull(cache.get("a", notFound))
        nowMs += 100

        assertEquals("/abs/a", cache.get("a", found))
        assertEquals(2, lookups)
    }

    @Test
    fun `keys are remembered independently`() {
        cache.get("a", found)

        assertNull(cache.get("b", notFound))
        assertEquals(2, lookups)
    }

    @Test
    fun `a lookup that throws is not remembered`() {
        assertThrows(IllegalStateException::class.java) {
            cache.get("a") { error("index not ready") }
        }

        assertEquals("/abs/a", cache.get("a", found))
    }

    @Test
    fun `expired entries are dropped first when the cache is full`() {
        cache.get("old", found)
        nowMs += 100
        cache.get("b", found)
        cache.get("c", found)

        cache.get("d", found) // full: "old" has expired and makes room

        lookups = 0
        cache.get("b", found)
        cache.get("c", found)
        cache.get("d", found)
        assertEquals(0, lookups)
    }

    @Test
    fun `a full cache of fresh entries is cleared rather than growing`() {
        cache.get("a", found)
        cache.get("b", found)
        cache.get("c", found)

        cache.get("d", found) // nothing has expired: everything before it goes

        lookups = 0
        cache.get("d", found)
        assertEquals(0, lookups)
        cache.get("a", found)
        assertEquals(1, lookups)
    }
}
