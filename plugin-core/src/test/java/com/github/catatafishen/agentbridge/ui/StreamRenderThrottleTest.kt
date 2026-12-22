package com.github.catatafishen.agentbridge.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class StreamRenderThrottleTest {

    @Test
    fun `a fast render keeps the minimum interval`() {
        assertEquals(StreamRenderThrottle.MIN_INTERVAL_MS, StreamRenderThrottle.intervalMs(0))
        assertEquals(StreamRenderThrottle.MIN_INTERVAL_MS, StreamRenderThrottle.intervalMs(5))
    }

    @Test
    fun `the interval grows with the duration of the previous render`() {
        assertEquals(120L, StreamRenderThrottle.intervalMs(40))
    }

    @Test
    fun `the interval is capped so a slow message still progresses`() {
        assertEquals(StreamRenderThrottle.MAX_INTERVAL_MS, StreamRenderThrottle.intervalMs(10_000))
    }

    @Test
    fun `a negative duration is treated as zero`() {
        assertEquals(StreamRenderThrottle.MIN_INTERVAL_MS, StreamRenderThrottle.intervalMs(-50))
    }

    @Test
    fun `no wait is left once the interval has elapsed since the render ended`() {
        assertEquals(0L, StreamRenderThrottle.delayMs(nowMs = 1_030, lastRenderEndMs = 1_000, lastRenderDurationMs = 1))
        assertEquals(0L, StreamRenderThrottle.delayMs(nowMs = 9_000, lastRenderEndMs = 1_000, lastRenderDurationMs = 1))
    }

    @Test
    fun `the remaining wait is counted from the end of the previous render`() {
        assertEquals(20L, StreamRenderThrottle.delayMs(nowMs = 1_010, lastRenderEndMs = 1_000, lastRenderDurationMs = 1))
    }

    @Test
    fun `a chunk arriving right after a slow render waits instead of rendering again`() {
        // The render took 100 ms; measured from its start the old 30 ms interval had long elapsed.
        assertEquals(300L, StreamRenderThrottle.delayMs(nowMs = 1_000, lastRenderEndMs = 1_000, lastRenderDurationMs = 100))
    }

    @Test
    fun `a clock that went backwards waits one interval at most`() {
        assertEquals(
            StreamRenderThrottle.MIN_INTERVAL_MS,
            StreamRenderThrottle.delayMs(nowMs = 500, lastRenderEndMs = 100_000, lastRenderDurationMs = 1),
        )
    }

    @Test
    fun `the very first render is never delayed`() {
        assertEquals(0L, StreamRenderThrottle.delayMs(nowMs = 1_700_000_000_000, lastRenderEndMs = 0, lastRenderDurationMs = 0))
    }
}
