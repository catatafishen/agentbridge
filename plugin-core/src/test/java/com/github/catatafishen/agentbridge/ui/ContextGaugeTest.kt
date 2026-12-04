package com.github.catatafishen.agentbridge.ui

import com.intellij.ui.JBColor
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ContextGaugeTest {

    @Test
    fun `fraction is used divided by size`() {
        assertEquals(0.25, ContextGauge.fraction(25, 100)!!, 1e-9)
    }

    @Test
    fun `fraction is capped at one for an overfull window`() {
        assertEquals(1.0, ContextGauge.fraction(130_000, 128_000)!!, 1e-9)
    }

    @Test
    fun `fraction is null when a figure is unknown or invalid`() {
        assertNull(ContextGauge.fraction(null, 100))
        assertNull(ContextGauge.fraction(10, null))
        assertNull(ContextGauge.fraction(10, 0))
        assertNull(ContextGauge.fraction(-1, 100))
    }

    @Test
    fun `colour escalates at the warning and critical thresholds`() {
        assertEquals(JBColor.GREEN, ContextGauge.color(0.69))
        assertEquals(JBColor.ORANGE, ContextGauge.color(0.7))
        assertEquals(JBColor.ORANGE, ContextGauge.color(0.89))
        assertEquals(JBColor.RED, ContextGauge.color(0.9))
        assertEquals(JBColor.GRAY, ContextGauge.color(null))
    }

    @Test
    fun `tooltip shows usage or a placeholder when nothing was reported`() {
        assertEquals("Context window: 42k / 128k (33%)", ContextGauge.tooltip(42_000, 128_000))
        assertEquals("Context window: no usage reported yet", ContextGauge.tooltip(null, null))
    }

    @Test
    fun `details list used, window and remaining tokens`() {
        val text = ContextGauge.details(42_000, 128_000)
        assertTrue(text.contains("Used: 42,000 tokens (33%)"), text)
        assertTrue(text.contains("Window: 128,000 tokens"), text)
        assertTrue(text.contains("Remaining: 86,000 tokens"), text)
    }

    @Test
    fun `details flag an overfull window`() {
        assertTrue(ContextGauge.details(130_000, 128_000).contains("over the window"))
    }

    @Test
    fun `details explain when nothing was reported`() {
        assertTrue(ContextGauge.details(null, null).contains("No usage reported yet"))
        assertTrue(ContextGauge.details(10, 0).contains("No usage reported yet"))
    }

    @Test
    fun `balloon opens when it was never closed`() {
        assertTrue(BalloonToggleGuard { 0L }.shouldOpen())
    }

    @Test
    fun `balloon is not reopened by the click that just closed it`() {
        var now = 0L
        val guard = BalloonToggleGuard { now }
        guard.onClosed()
        now += 50_000_000L
        assertFalse(guard.shouldOpen())
    }

    @Test
    fun `balloon can be opened again after the suppress window`() {
        var now = 0L
        val guard = BalloonToggleGuard { now }
        guard.onClosed()
        now += 400_000_000L
        assertTrue(guard.shouldOpen())
    }

    @Test
    fun `state starts empty`() {
        val state = ContextGaugeState()
        assertNull(state.used)
        assertNull(state.size)
        assertNull(state.fraction())
    }

    @Test
    fun `state reports the latest update`() {
        val state = ContextGaugeState()
        state.update(10, 100)
        state.update(50, 100)
        assertEquals(50L, state.used)
        assertEquals(100L, state.size)
        assertEquals(0.5, state.fraction()!!, 1e-9)
        assertTrue(state.tooltip().contains("50 / 100 (50%)"))
    }

    @Test
    fun `reset clears figures so a new session starts with an empty gauge`() {
        val state = ContextGaugeState()
        state.update(90, 100)
        assertNotNull(state.fraction())

        state.reset()

        assertNull(state.used)
        assertNull(state.size)
        assertNull(state.fraction())
        assertEquals("Context window: no usage reported yet", state.tooltip())
    }
}
