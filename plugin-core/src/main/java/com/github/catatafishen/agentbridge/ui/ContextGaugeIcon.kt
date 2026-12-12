package com.github.catatafishen.agentbridge.ui

import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import java.awt.*
import java.awt.geom.Arc2D
import java.awt.geom.Ellipse2D
import javax.swing.Icon

/** Pure logic of the title-bar context gauge: fill fraction, colour level and tooltip text. */
object ContextGauge {
    private const val WARN_FRACTION = 0.7
    private const val CRITICAL_FRACTION = 0.9

    /** Fill fraction in 0..1 (capped for drawing), or null when either figure is unknown. */
    fun fraction(used: Long?, size: Long?): Double? {
        if (used == null || size == null || used < 0 || size <= 0) return null
        return (used.toDouble() / size).coerceIn(0.0, 1.0)
    }

    fun color(fraction: Double?): Color = when {
        fraction == null -> JBColor.GRAY
        fraction >= CRITICAL_FRACTION -> JBColor.RED
        fraction >= WARN_FRACTION -> JBColor.ORANGE
        else -> JBColor.GREEN
    }

    /** HTML body for the click popup: exact figures, or an explanation when the agent reports none. */
    fun details(used: Long?, size: Long?): String {
        if (used == null || size == null || used < 0 || size <= 0) {
            return "<b>Context window</b><br>No usage reported yet. " +
                "The gauge fills once the agent reports how much context it uses " +
                "and how large the model's window is."
        }
        val percent = Math.round(used * 100.0 / size)
        val remaining = size - used
        val remainingText =
            if (remaining >= 0) "%,d tokens".format(java.util.Locale.ROOT, remaining) else "none (over the window)"
        return "<b>Context window</b><br>" +
            "Used: %,d tokens ($percent%%)<br>".format(java.util.Locale.ROOT, used) +
            "Window: %,d tokens<br>".format(java.util.Locale.ROOT, size) +
            "Remaining: $remainingText"
    }

    fun tooltip(used: Long?, size: Long?): String =
        formatContextUsage(used, size)?.let { "Context window: $it" }
            ?: "Context window: no usage reported yet"
}

/**
 * Decides whether a click on the gauge should open the info balloon. A balloon that is still open is closed by the
 * click; one that the same click just closed (an outside click closes it on mouse press, before the action runs)
 * must not be reopened right away.
 */
class BalloonToggleGuard(private val nanoClock: () -> Long = System::nanoTime) {
    @Volatile
    private var closedAtNanos: Long? = null

    fun onClosed() {
        closedAtNanos = nanoClock()
    }

    fun shouldOpen(): Boolean {
        val closedAt = closedAtNanos ?: return true
        return nanoClock() - closedAt > REOPEN_SUPPRESS_NANOS
    }

    private companion object {
        const val REOPEN_SUPPRESS_NANOS = 300_000_000L
    }
}

/** Thread-safe holder of the latest context figures; [reset] clears them when the session ends. */
class ContextGaugeState {
    private data class Snapshot(val used: Long?, val size: Long?)

    @Volatile
    private var snapshot = Snapshot(null, null)

    val used: Long? get() = snapshot.used
    val size: Long? get() = snapshot.size

    fun update(used: Long?, size: Long?) {
        snapshot = Snapshot(used, size)
    }

    fun reset() {
        snapshot = Snapshot(null, null)
    }

    fun fraction(): Double? = snapshot.let { ContextGauge.fraction(it.used, it.size) }

    fun tooltip(): String = snapshot.let { ContextGauge.tooltip(it.used, it.size) }

    fun details(): String = snapshot.let { ContextGauge.details(it.used, it.size) }
}

/**
 * Circular gauge: a ring with a pie slice that grows clockwise with the context fill.
 *
 * Use [disabled] for `Presentation.disabledIcon` rather than letting the platform derive one: the platform caches
 * derived disabled icons keyed by the original icon for minutes and does not clear that cache on a plugin unload,
 * so every gauge instance handed to it keeps the old plugin class loader alive and the update fails.
 */
class ContextGaugeIcon(private val fraction: Double?, private val dimmed: Boolean = false) : Icon {
    override fun getIconWidth(): Int = JBUI.scale(SIZE)
    override fun getIconHeight(): Int = JBUI.scale(SIZE)

    /** The same gauge drawn faded, as the platform draws disabled icons. */
    fun disabled(): ContextGaugeIcon = ContextGaugeIcon(fraction, dimmed = true)

    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as Graphics2D
        try {
            if (dimmed) g2.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, DIMMED_ALPHA)
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val stroke = JBUI.scale(2).toFloat()
            val d = iconWidth - stroke
            val ox = x + stroke / 2
            val oy = y + stroke / 2
            val color = ContextGauge.color(fraction)
            g2.color = color
            g2.stroke = BasicStroke(stroke)
            g2.draw(Ellipse2D.Float(ox, oy, d, d))
            if (fraction != null && fraction > 0.0) {
                val inset = stroke * 1.5f
                g2.fill(
                    Arc2D.Float(
                        ox + inset, oy + inset, d - 2 * inset, d - 2 * inset,
                        90f, (-360.0 * fraction).toFloat(), Arc2D.PIE
                    )
                )
            }
        } finally {
            g2.dispose()
        }
    }

    private companion object {
        const val SIZE = 16
        const val DIMMED_ALPHA = 0.4f
    }
}
