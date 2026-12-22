package com.github.catatafishen.agentbridge.ui

/**
 * Decides how long a streaming pane waits between two full re-renders.
 *
 * A render of a streaming message redoes the whole message (markdown conversion plus a fresh
 * HTML document), so its cost grows with the message. A fixed interval measured from the *start*
 * of the previous render stops throttling as soon as one render takes longer than the interval:
 * every later chunk finds the interval already elapsed and renders again at once, and the EDT
 * does nothing else until the stream ends.
 *
 * The interval here is measured from the *end* of the previous render and scales with how long
 * that render took, so rendering keeps a bounded share of the EDT however long the message gets.
 */
internal object StreamRenderThrottle {

    /** Shortest interval between renders: about 30 fps, which mirrors the JCEF rAF throttle. */
    const val MIN_INTERVAL_MS = 30L

    /** Longest interval, so that even a very slow message still visibly progresses. */
    const val MAX_INTERVAL_MS = 500L

    /**
     * Idle time granted after a render, as a multiple of that render's duration. Layout and paint
     * run after the render returns and are not part of the measured duration, hence more than 1.
     */
    private const val IDLE_FACTOR = 3L

    /** Interval to leave between the end of a render that took [lastRenderDurationMs] and the next one. */
    fun intervalMs(lastRenderDurationMs: Long): Long =
        (lastRenderDurationMs.coerceAtLeast(0) * IDLE_FACTOR).coerceIn(MIN_INTERVAL_MS, MAX_INTERVAL_MS)

    /**
     * Milliseconds still to wait at [nowMs] before the next render; 0 means render now.
     *
     * @param lastRenderEndMs      when the previous render finished
     * @param lastRenderDurationMs how long the previous render took
     */
    fun delayMs(nowMs: Long, lastRenderEndMs: Long, lastRenderDurationMs: Long): Long {
        val elapsed = nowMs - lastRenderEndMs
        // A clock that went backwards must not postpone the render beyond one interval.
        if (elapsed < 0) return intervalMs(lastRenderDurationMs)
        return (intervalMs(lastRenderDurationMs) - elapsed).coerceAtLeast(0)
    }
}
