package com.github.catatafishen.agentbridge.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

class ScheduledSendFormatterTest {

    private val helsinki = ZoneId.of("Europe/Helsinki")
    private val reset: Instant = ZonedDateTime.of(2026, 12, 17, 18, 21, 0, 0, helsinki).toInstant()

    @Test
    fun `clock time is the reset time in the given zone`() {
        assertEquals("18:21", ScheduledSendFormatter.clockTime(reset, helsinki))
        assertEquals("16:21", ScheduledSendFormatter.clockTime(reset, ZoneId.of("UTC")))
    }

    @Test
    fun `countdown pads minutes and seconds`() {
        assertEquals("0:42:05", ScheduledSendFormatter.countdown(reset, reset.minusSeconds(42 * 60 + 5)))
    }

    @Test
    fun `countdown over an hour keeps the hours`() {
        assertEquals("4:59:59", ScheduledSendFormatter.countdown(reset, reset.minusSeconds(5 * 3600 - 1)))
    }

    @Test
    fun `countdown is zero once the reset time has passed`() {
        assertEquals("0:00:00", ScheduledSendFormatter.countdown(reset, reset.plusSeconds(30)))
    }

    @Test
    fun `caption combines the clock time and the countdown`() {
        assertEquals(
            "Usage limit reached. Sending at 18:21 (in 0:00:10)",
            ScheduledSendFormatter.caption(reset, now = reset.minusSeconds(10), zone = helsinki),
        )
    }
}
