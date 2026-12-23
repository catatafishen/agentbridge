package com.github.catatafishen.agentbridge.ui

import java.util.concurrent.ConcurrentHashMap

/**
 * Remembers the result of a lookup, including "not found", for a short time.
 *
 * Meant for lookups that are repeated many times a second with the same key while their answer
 * rarely changes, such as checking whether a path mentioned in a streaming chat message exists:
 * the message is re-rendered up to 30 times a second and each render asks about every path in it.
 * The answer may be up to [ttlMs] old, which is the price for not asking each time.
 *
 * Thread-safe. A lookup that throws is not remembered.
 *
 * @param ttlMs      how long a result is reused
 * @param maxEntries entries kept before expired ones (or, failing that, all) are dropped
 * @param clock      current time in milliseconds
 */
internal class ExpiringLookupCache<K : Any, V : Any>(
    private val ttlMs: Long,
    private val maxEntries: Int,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private class Entry<V>(val value: V?, val expiresAtMs: Long)

    private val entries = ConcurrentHashMap<K, Entry<V>>()

    /** The remembered result for [key], or the result of [lookup] when none is fresh. */
    fun get(key: K, lookup: (K) -> V?): V? {
        val now = clock()
        entries[key]?.let { if (now < it.expiresAtMs) return it.value }
        val value = lookup(key)
        if (entries.size >= maxEntries) makeRoom(now)
        entries[key] = Entry(value, now + ttlMs)
        return value
    }

    private fun makeRoom(now: Long) {
        entries.values.removeIf { it.expiresAtMs <= now }
        if (entries.size >= maxEntries) entries.clear()
    }
}
