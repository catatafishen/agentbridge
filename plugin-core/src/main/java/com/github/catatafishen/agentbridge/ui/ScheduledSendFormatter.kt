package com.github.catatafishen.agentbridge.ui

import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Texts for a prompt scheduled to be sent when the agent's usage limit resets. */
object ScheduledSendFormatter {
    private val CLOCK: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

    /** The local wall-clock time of [at], e.g. `18:21`. */
    fun clockTime(at: Instant, zone: ZoneId = ZoneId.systemDefault()): String = CLOCK.format(at.atZone(zone))

    /** Time left until [at] as `h:mm:ss`; zero once [at] has passed. */
    fun countdown(at: Instant, now: Instant): String {
        val remaining = Duration.between(now, at).coerceAtLeast(Duration.ZERO)
        return "%d:%02d:%02d".format(remaining.toHours(), remaining.toMinutesPart(), remaining.toSecondsPart())
    }

    /** Caption shown above the scheduled bubble, e.g. `Usage limit reached. Sending at 18:21 (in 0:42:10)`. */
    fun caption(at: Instant, now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): String =
        "Usage limit reached. Sending at ${clockTime(at, zone)} (in ${countdown(at, now)})"
}
