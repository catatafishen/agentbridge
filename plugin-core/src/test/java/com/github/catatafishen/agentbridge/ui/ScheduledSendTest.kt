package com.github.catatafishen.agentbridge.ui

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.time.Instant

class ScheduledSendTest {

    private val start: Instant = Instant.parse("2026-12-17T14:00:00Z")
    private val resetAt: Instant = start.plusSeconds(90)

    private class FakeHost : ScheduledSend.Host {
        val events = mutableListOf<String>()
        var busy = false
        var ticking = false
        var bubbleText: String? = null
        var caption: String? = null

        override fun showBubble(text: String, caption: String) {
            bubbleText = text
            this.caption = caption
            events += "show:$text"
        }

        override fun updateCaption(caption: String) {
            this.caption = caption
        }

        override fun removeBubble() {
            bubbleText = null
            caption = null
            events += "remove"
        }

        override fun startTicking() {
            ticking = true
        }

        override fun stopTicking() {
            ticking = false
        }

        override fun isAgentBusy() = busy

        override fun send(text: String) {
            events += "send:$text"
        }

        override fun reportNotSent(text: String) {
            events += "notSent:$text"
        }
    }

    private val host = FakeHost()
    private var now = start
    private val send = ScheduledSend(host) { now }

    @Test
    fun `scheduling shows the bubble with a countdown and starts ticking`() {
        send.schedule(resetAt, "continue")

        assertEquals("continue", host.bubbleText)
        assertTrue(host.caption!!.endsWith("(in 0:01:30)"), host.caption)
        assertTrue(host.ticking)
        assertTrue(send.isPending)
    }

    @Test
    fun `a tick before the reset time only updates the countdown`() {
        send.schedule(resetAt, "continue")
        now = start.plusSeconds(60)

        send.tick()

        assertTrue(host.caption!!.endsWith("(in 0:00:30)"), host.caption)
        assertFalse("send:continue" in host.events)
        assertTrue(send.isPending)
    }

    @Test
    fun `at the reset time the prompt is sent and the bubble removed`() {
        send.schedule(resetAt, "continue")
        now = resetAt

        send.tick()

        assertEquals(listOf("show:continue", "remove", "send:continue"), host.events)
        assertFalse(send.isPending)
        assertFalse(host.ticking)
    }

    @Test
    fun `a busy agent at the reset time is reported and nothing is sent`() {
        send.schedule(resetAt, "continue")
        host.busy = true
        now = resetAt

        send.tick()

        assertEquals(listOf("show:continue", "remove", "notSent:continue"), host.events)
        assertFalse(send.isPending)
    }

    @Test
    fun `cancelling returns the text, removes the bubble and stops ticking`() {
        send.schedule(resetAt, "continue")

        assertEquals("continue", send.cancel())

        assertNull(host.bubbleText)
        assertFalse(host.ticking)
        assertFalse(send.isPending)
    }

    @Test
    fun `cancelling with nothing pending does nothing`() {
        assertNull(send.cancel())
        assertTrue(host.events.isEmpty())
    }

    @Test
    fun `a tick after cancelling sends nothing and stops the timer`() {
        send.schedule(resetAt, "continue")
        send.cancel()
        host.ticking = true
        now = resetAt

        send.tick()

        assertFalse(host.events.any { it.startsWith("send:") })
        assertFalse(host.ticking)
    }

    @Test
    fun `scheduling again replaces the pending prompt`() {
        send.schedule(resetAt, "first")
        send.schedule(resetAt, "second")
        now = resetAt

        send.tick()

        assertEquals(listOf("show:first", "remove", "show:second", "remove", "send:second"), host.events)
    }

    @Test
    fun `the recovery prompt is scheduled when nothing is pending`() {
        assertTrue(send.scheduleRecovery(resetAt, "keep going"))
        assertEquals("keep going", host.bubbleText)
    }

    @Test
    fun `a blank recovery prompt turns the automatic send off`() {
        assertFalse(send.scheduleRecovery(resetAt, "  "))
        assertFalse(send.isPending)
        assertTrue(host.events.isEmpty())
    }

    @Test
    fun `the user's own scheduled prompt takes precedence over the recovery prompt`() {
        send.schedule(resetAt, "my own prompt")

        assertFalse(send.scheduleRecovery(resetAt.plusSeconds(60), "keep going"))

        assertEquals("my own prompt", host.bubbleText)
    }
}
