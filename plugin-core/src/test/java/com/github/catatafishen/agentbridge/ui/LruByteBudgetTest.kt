package com.github.catatafishen.agentbridge.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LruByteBudgetTest {

    private val evicted = mutableListOf<String>()
    private val budget = LruByteBudget<String>(100) { evicted += it }

    @Test
    fun `entries within the limit are all kept`() {
        budget.record("a", 40)
        budget.record("b", 60)

        assertEquals(100, budget.totalBytes)
        assertEquals(2, budget.size)
        assertTrue(evicted.isEmpty())
    }

    @Test
    fun `going over the limit evicts the least recently recorded entry`() {
        budget.record("a", 40)
        budget.record("b", 40)
        budget.record("c", 40)

        assertEquals(listOf("a"), evicted)
        assertFalse("a" in budget)
        assertEquals(80, budget.totalBytes)
    }

    @Test
    fun `recording again marks an entry as recently used`() {
        budget.record("a", 40)
        budget.record("b", 40)
        budget.record("a", 40)
        budget.record("c", 40)

        assertEquals(listOf("b"), evicted)
        assertTrue("a" in budget)
    }

    @Test
    fun `evicts as many entries as needed to fit`() {
        budget.record("a", 30)
        budget.record("b", 30)
        budget.record("c", 30)
        budget.record("d", 70)

        assertEquals(listOf("a", "b"), evicted)
        assertEquals(100, budget.totalBytes)
    }

    @Test
    fun `an entry larger than the limit is kept and evicts the rest`() {
        budget.record("a", 50)
        budget.record("huge", 500)

        assertEquals(listOf("a"), evicted)
        assertTrue("huge" in budget)
        assertEquals(500, budget.totalBytes)
    }

    @Test
    fun `re-recording an entry replaces its size instead of adding to it`() {
        budget.record("a", 60)
        budget.record("a", 90)

        assertEquals(90, budget.totalBytes)
        assertTrue(evicted.isEmpty())
    }

    @Test
    fun `release forgets an entry without evicting it`() {
        budget.record("a", 60)
        budget.release("a")

        assertEquals(0, budget.totalBytes)
        assertFalse("a" in budget)
        assertTrue(evicted.isEmpty())
    }

    @Test
    fun `recording zero bytes releases the entry`() {
        budget.record("a", 60)
        budget.record("a", 0)

        assertEquals(0, budget.totalBytes)
        assertFalse("a" in budget)
    }

    @Test
    fun `releasing an unknown entry is a no-op`() {
        budget.release("missing")

        assertEquals(0, budget.totalBytes)
    }

    @Test
    fun `an eviction callback may release entries without corrupting the total`() {
        lateinit var reentrant: LruByteBudget<String>
        reentrant = LruByteBudget(100) { key ->
            evicted += key
            reentrant.release(key)
        }
        reentrant.record("a", 60)
        reentrant.record("b", 60)

        assertEquals(listOf("a"), evicted)
        assertEquals(60, reentrant.totalBytes)
        assertTrue("b" in reentrant)
    }
}
