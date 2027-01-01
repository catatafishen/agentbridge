package com.github.catatafishen.agentbridge.ui

import com.intellij.util.ui.JBUI
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.Shape
import javax.swing.text.Element
import javax.swing.text.FlowView
import javax.swing.text.IconView
import javax.swing.text.Position

/**
 * Shows a [ChatImage] in a message, reduced to the width of its paragraph and to a height that leaves room for the
 * text around it. A click on it follows the link it is in, which opens the full image.
 */
internal class ChatImageView(element: Element, private val image: ChatImage) : IconView(element) {

    /**
     * Maps every point on the image to the image. [IconView] maps its right half to the position after it, where
     * Swing finds no link to follow.
     */
    override fun viewToModel(x: Float, y: Float, allocation: Shape, bias: Array<Position.Bias>): Int {
        if (!allocation.contains(x.toDouble(), y.toDouble())) return super.viewToModel(x, y, allocation, bias)
        bias[0] = Position.Bias.Forward
        return startOffset
    }

    override fun getPreferredSpan(axis: Int): Float {
        val size = shownSize()
        return (if (axis == X_AXIS) size.width else size.height).toFloat()
    }

    /** Lets a paragraph become narrower than the image, which then shrinks with it. */
    override fun getMinimumSpan(axis: Int): Float =
        if (axis == X_AXIS) minOf(getPreferredSpan(axis), JBUI.scale(MIN_WIDTH).toFloat()) else getPreferredSpan(axis)

    override fun paint(g: Graphics, allocation: Shape) {
        val bounds = allocation.bounds
        val size = shownSize()
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            g2.drawImage(image.pixels, bounds.x, bounds.y, size.width, size.height, null)
        } finally {
            g2.dispose()
        }
    }

    private fun shownSize(): Dimension {
        val lineWidth = generateSequence(parent) { it.parent }.filterIsInstance<FlowView>().firstOrNull()
            ?.getFlowSpan(0) ?: Int.MAX_VALUE
        return ChatImage.fitInside(image.fileSize, lineWidth.coerceAtLeast(1), JBUI.scale(MAX_HEIGHT))
    }

    companion object {
        /** Highest an image is shown, before UI scaling. */
        const val MAX_HEIGHT = 400
        private const val MIN_WIDTH = 48
    }
}
