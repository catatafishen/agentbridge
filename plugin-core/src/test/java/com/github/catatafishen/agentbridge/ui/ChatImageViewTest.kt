package com.github.catatafishen.agentbridge.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.awt.Color
import java.awt.Dimension
import java.awt.Insets
import java.awt.event.InputEvent
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import javax.swing.JEditorPane
import javax.swing.event.HyperlinkEvent
import javax.swing.text.View
import javax.swing.text.html.ImageView

/** Lays out and paints images with Swing's own HTML engine, like [NativeMarkdownWrappingTest] does for text. */
class ChatImageViewTest {

    private val red = ChatImage(
        BufferedImage(200, 100, BufferedImage.TYPE_INT_RGB).apply {
            createGraphics().apply { color = Color.RED; fillRect(0, 0, 200, 100) }.dispose()
        },
        Dimension(1000, 500),
    )

    private fun pane(body: String, width: Int): JEditorPane {
        val pane = JEditorPane()
        pane.contentType = "text/html"
        pane.isEditable = false
        pane.editorKit = ScrollableHTMLEditorKit { src -> red.takeIf { src == "/a/red.png" } }
        pane.text = "<html><body style='margin:0'>$body</body></html>"
        pane.setSize(width, 2000)
        root(pane).setSize(width.toFloat(), 2000f)
        return pane
    }

    private fun root(pane: JEditorPane): View = pane.ui.getRootView(pane)

    private fun views(view: View): List<View> = listOf(view) + (0 until view.viewCount).flatMap { views(view.getView(it)) }

    private fun shownSize(pane: JEditorPane): Dimension {
        val view = views(root(pane)).filterIsInstance<ChatImageView>().first()
        return Dimension(view.getPreferredSpan(View.X_AXIS).toInt(), view.getPreferredSpan(View.Y_AXIS).toInt())
    }

    @Test
    fun `an image as wide as the message is reduced to it in proportion`() {
        assertEquals(Dimension(300, 150), shownSize(pane("<p>$IMAGE</p>", 300)))
    }

    @Test
    fun `an image follows the width of the message`() {
        val pane = pane("<p>$IMAGE</p>", 600)
        assertEquals(Dimension(600, 300), shownSize(pane))

        root(pane).setSize(200f, 2000f)
        assertEquals(Dimension(200, 100), shownSize(pane))

        root(pane).setSize(600f, 2000f)
        assertEquals(Dimension(600, 300), shownSize(pane))
    }

    @Test
    fun `an image does not get higher than the limit, however wide the message`() {
        assertEquals(Dimension(800, 400), shownSize(pane("<p>$IMAGE</p>", 3000)))
    }

    @Test
    fun `a message is as high as the image in it`() {
        val height = root(pane("<p>$IMAGE</p>", 300)).getPreferredSpan(View.Y_AXIS)

        assertTrue(height in 150f..190f, "height was $height")
    }

    @Test
    fun `an image in a list, a table and a heading stays inside the message`() {
        listOf(
            "<ul><li>$IMAGE</li></ul>",
            "<table><tr><th>Before</th><th>After</th></tr><tr><td>$IMAGE</td><td>$IMAGE</td></tr></table>",
            "<h2>$IMAGE</h2>",
        ).forEach { body ->
            val width = root(pane(body, 300)).getView(0).getMinimumSpan(View.X_AXIS)
            assertTrue(width <= 300, "$body needs $width")
            assertTrue(shownSize(pane(body, 300)).width <= 300, body)
        }
    }

    @Test
    fun `the whole image is painted`() {
        val pane = pane("<p>$IMAGE</p>", 300)
        pane.margin = Insets(0, 0, 0, 0)
        val canvas = BufferedImage(300, 400, BufferedImage.TYPE_INT_RGB)
        canvas.createGraphics().apply { pane.paint(this) }.dispose()

        fun isRed(x: Int, y: Int) = canvas.getRGB(x, y) == Color.RED.rgb
        val redColumns = (0 until 300).count { x -> (0 until 400).any { y -> isRed(x, y) } }
        val redRows = (0 until 400).count { y -> (0 until 300).any { x -> isRed(x, y) } }

        // Smooth scaling may blend the outermost pixels with what is behind the image.
        assertTrue(redColumns in 298..300, "$redColumns columns")
        assertTrue(redRows in 148..150, "$redRows rows")
    }

    @Test
    fun `a click on an image follows the link around it`() {
        val pane = pane("<p><a href='openfile:///a/red.png'>$IMAGE</a></p>", 300)
        val followed = mutableListOf<String>()
        pane.addHyperlinkListener { if (it.eventType == HyperlinkEvent.EventType.ACTIVATED) followed += it.description }

        listOf(20, 280).forEach { x ->
            pane.dispatchEvent(
                MouseEvent(pane, MouseEvent.MOUSE_CLICKED, 0, InputEvent.BUTTON1_DOWN_MASK, x, 70, 1, false, MouseEvent.BUTTON1)
            )
        }

        assertEquals(listOf("openfile:///a/red.png", "openfile:///a/red.png"), followed)
    }

    @Test
    fun `an image that was not loaded for the message is never fetched`() {
        val views = views(root(pane("<p><img src='https://example.com/track.png'> text</p>", 300)))

        assertTrue(views.none { it is ImageView || it is ChatImageView })
    }

    private companion object {
        const val IMAGE = "<img src='/a/red.png' alt='red'>"
    }
}
