package com.github.catatafishen.agentbridge.ui

import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeParseException

/**
 * Extracts the reset time from a rate-limit message such as
 * `You've hit your 5-hour limit · resets 6:20pm (Europe/Helsinki)`.
 */
object RateLimitResetParser {
    private val RESET_PATTERN = Regex(
        """resets\s+(\d{1,2})(?::(\d{2}))?\s*([ap]m)(?:\s*\(([^)]+)\))?""",
        RegexOption.IGNORE_CASE
    )

    /** Safety margin added to the reset time so the limit has certainly lifted. */
    val SAFETY_MARGIN: Duration = Duration.ofMinutes(1)

    /**
     * Returns the next occurrence of the reset time after [now] plus [SAFETY_MARGIN],
     * or null when the message contains no recognisable reset time.
     */
    fun parse(message: String, now: Instant = Instant.now(), defaultZone: ZoneId = ZoneId.systemDefault()): Instant? {
        val match = RESET_PATTERN.find(message) ?: return null
        val hour12 = match.groupValues[1].toInt()
        val minute = match.groupValues[2].ifEmpty { "0" }.toInt()
        if (hour12 !in 1..12 || minute !in 0..59) return null
        val pm = match.groupValues[3].equals("pm", ignoreCase = true)
        val hour = (hour12 % 12) + if (pm) 12 else 0
        val zone = parseZone(match.groupValues[4]) ?: defaultZone

        var reset = ZonedDateTime.ofInstant(now, zone).withHour(hour).withMinute(minute).withSecond(0).withNano(0)
        if (!reset.toInstant().isAfter(now)) reset = reset.plusDays(1)
        return reset.toInstant().plus(SAFETY_MARGIN)
    }

    private fun parseZone(id: String): ZoneId? {
        if (id.isBlank()) return null
        return try {
            ZoneId.of(id.trim())
        } catch (_: DateTimeParseException) {
            null
        } catch (_: java.time.DateTimeException) {
            null
        }
    }
}
