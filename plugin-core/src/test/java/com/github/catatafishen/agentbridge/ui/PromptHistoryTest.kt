package com.github.catatafishen.agentbridge.ui

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class PromptHistoryTest {

    @Test
    fun `older on empty history returns null`() {
        assertNull(PromptHistory().older())
    }

    @Test
    fun `older walks back from newest and stops at oldest`() {
        val h = PromptHistory()
        h.record("a")
        h.record("b")
        assertEquals("b", h.older())
        assertEquals("a", h.older())
        assertEquals("a", h.older())
    }

    @Test
    fun `newer walks forward and ends with empty text`() {
        val h = PromptHistory()
        h.record("a")
        h.record("b")
        h.older()
        h.older()
        assertEquals("b", h.newer())
        assertEquals("", h.newer())
        assertFalse(h.isBrowsing)
        assertNull(h.newer())
    }

    @Test
    fun `blank and consecutive duplicate entries are ignored`() {
        val h = PromptHistory()
        h.record("  ")
        h.record("a")
        h.record("a")
        assertEquals("a", h.older())
        assertEquals("a", h.older())
        assertTrue(h.isBrowsing)
    }

    @Test
    fun `clear removes all entries and stops browsing`() {
        val h = PromptHistory()
        h.record("a")
        h.older()
        h.clear()
        assertFalse(h.isBrowsing)
        assertFalse(h.hasEntries)
        assertNull(h.older())
    }

    @Test
    fun `position and size track browsing`() {
        val h = PromptHistory()
        h.record("a")
        h.record("b")
        assertEquals(0, h.position)
        h.older()
        assertEquals(2, h.position)
        h.older()
        assertEquals(1, h.position)
        assertEquals(2, h.size)
        h.newer()
        h.newer()
        assertEquals(0, h.position)
    }

    @Test
    fun `record resets browsing`() {
        val h = PromptHistory()
        h.record("a")
        h.older()
        h.record("b")
        assertFalse(h.isBrowsing)
    }

    @Test
    fun `oldest entry is dropped beyond max size`() {
        val h = PromptHistory(2)
        h.record("a")
        h.record("b")
        h.record("c")
        assertEquals("c", h.older())
        assertEquals("b", h.older())
        assertEquals("b", h.older())
    }
}
