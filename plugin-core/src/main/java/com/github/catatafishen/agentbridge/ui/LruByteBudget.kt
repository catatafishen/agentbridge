package com.github.catatafishen.agentbridge.ui

/**
 * Least-recently-used accounting of a shared byte budget.
 *
 * Each key reports the bytes it currently holds with [record]; recording also marks the key as the
 * most recently used. When the total exceeds [limitBytes], the least recently used keys are removed
 * and handed to [onEvict] until the total fits again. The key being recorded is never evicted by its
 * own call, so a single entry larger than the budget is kept (and evicts everything else).
 *
 * Not thread-safe: callers confine it to one thread (the EDT for paint caches).
 */
internal class LruByteBudget<K : Any>(
    private val limitBytes: Long,
    private val onEvict: (K) -> Unit,
) {
    private val sizes = LinkedHashMap<K, Long>(16, 0.75f, true)

    var totalBytes: Long = 0
        private set

    val size: Int get() = sizes.size

    operator fun contains(key: K): Boolean = sizes.containsKey(key)

    /** Records that [key] now holds [bytes] and marks it most recently used; `bytes <= 0` releases it. */
    fun record(key: K, bytes: Long) {
        if (bytes <= 0) {
            release(key)
            return
        }
        val previous = sizes.put(key, bytes) ?: 0
        totalBytes += bytes - previous
        trim(key)
    }

    /** Forgets [key] without calling [onEvict]; the owner has already dropped its bytes. */
    fun release(key: K) {
        sizes.remove(key)?.let { totalBytes -= it }
    }

    private fun trim(protectedKey: K) {
        if (totalBytes <= limitBytes) return
        val victims = mutableListOf<K>()
        val entries = sizes.entries.iterator()
        while (totalBytes > limitBytes && entries.hasNext()) {
            val entry = entries.next()
            if (entry.key === protectedKey) continue
            entries.remove()
            totalBytes -= entry.value
            victims += entry.key
        }
        // Evict after iterating: an onEvict callback may call release() on this budget.
        victims.forEach(onEvict)
    }
}
