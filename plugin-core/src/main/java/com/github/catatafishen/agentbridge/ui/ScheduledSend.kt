package com.github.catatafishen.agentbridge.ui

import java.time.Instant

/**
 * One prompt waiting to be sent when the agent's usage limit resets. At most one is pending: scheduling another
 * replaces it. The chat drives it with a once-a-second timer that calls [tick] while [Host.startTicking] is in effect.
 */
class ScheduledSend(private val host: Host, private val clock: () -> Instant = Instant::now) {

    /** What the scheduled send needs from the chat. All calls happen on the UI thread. */
    interface Host {
        fun showBubble(text: String, caption: String)
        fun updateCaption(caption: String)
        fun removeBubble()
        fun startTicking()
        fun stopTicking()
        fun isAgentBusy(): Boolean

        /** Sends [text] through the normal send path. */
        fun send(text: String)

        /** The reset time came while the agent was busy, so [text] was dropped. */
        fun reportNotSent(text: String)
    }

    private data class Pending(val at: Instant, val text: String)

    private var pending: Pending? = null

    val isPending: Boolean get() = pending != null

    /** Shows [text] as a queued bubble with a countdown, to be sent at [at]. Replaces any pending send. */
    fun schedule(at: Instant, text: String) {
        cancel()
        pending = Pending(at, text)
        host.showBubble(text, ScheduledSendFormatter.caption(at, clock()))
        host.startTicking()
    }

    /**
     * Schedules the automatic recovery prompt for [at], unless it is blank (the feature is off) or a send is already
     * pending (the user's own scheduled prompt wins). Returns whether it was scheduled.
     */
    fun scheduleRecovery(at: Instant, recoveryPrompt: String): Boolean {
        if (recoveryPrompt.isBlank() || isPending) return false
        schedule(at, recoveryPrompt)
        return true
    }

    /** Updates the countdown, or sends the prompt once its time has come. */
    fun tick() {
        val (at, text) = pending ?: return host.stopTicking()
        if (clock().isBefore(at)) {
            host.updateCaption(ScheduledSendFormatter.caption(at, clock()))
            return
        }
        cancel()
        if (host.isAgentBusy()) host.reportNotSent(text) else host.send(text)
    }

    /** Drops the pending send without sending it and returns its text, or null when nothing was pending. */
    fun cancel(): String? {
        val current = pending ?: return null
        pending = null
        host.stopTicking()
        host.removeBubble()
        return current.text
    }
}
