package com.github.catatafishen.agentbridge.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

class RateLimitResetParserTest {

    private val helsinki = ZoneId.of("Europe/Helsinki")
    private val limitMessage = "You've hit your 5-hour limit · resets 6:20pm (Europe/Helsinki)"

    private fun at(hour: Int, minute: Int): Instant =
        ZonedDateTime.of(2026, 12, 17, hour, minute, 0, 0, helsinki).toInstant()

    @Test
    fun `reset later today is the reset time plus the safety margin`() {
        val reset = RateLimitResetParser.parse(limitMessage, now = at(16, 0))
        assertEquals(at(18, 21), reset)
    }

    @Test
    fun `reset time is found inside the failed-prompt error message`() {
        val error = "Prompt failed for Claude Code CLI: $limitMessage"
        assertEquals(at(18, 21), RateLimitResetParser.parse(error, now = at(16, 0)))
    }

    @Test
    fun `reset time already passed today rolls over to tomorrow`() {
        val reset = RateLimitResetParser.parse(limitMessage, now = at(19, 0))
        assertEquals(at(18, 21).plusSeconds(24 * 3600), reset)
    }

    @Test
    fun `hour without minutes is read as on the hour`() {
        val reset = RateLimitResetParser.parse("resets 4pm (Europe/Helsinki)", now = at(10, 0))
        assertEquals(at(16, 1), reset)
    }

    @Test
    fun `12am is midnight and 12pm is noon`() {
        assertEquals(
            at(0, 1).plusSeconds(24 * 3600),
            RateLimitResetParser.parse("resets 12am (Europe/Helsinki)", now = at(10, 0))
        )
        assertEquals(at(12, 1), RateLimitResetParser.parse("resets 12pm (Europe/Helsinki)", now = at(10, 0)))
    }

    @Test
    fun `unknown zone falls back to the default zone`() {
        val reset = RateLimitResetParser.parse("resets 6:20pm (Not/AZone)", now = at(16, 0), defaultZone = helsinki)
        assertEquals(at(18, 21), reset)
    }

    @Test
    fun `message without a reset time returns null`() {
        assertNull(RateLimitResetParser.parse("You've hit your limit"))
    }

    @Test
    fun `out of range time returns null`() {
        assertNull(RateLimitResetParser.parse("resets 13:00pm (Europe/Helsinki)"))
        assertNull(RateLimitResetParser.parse("resets 6:75pm (Europe/Helsinki)"))
    }
}
