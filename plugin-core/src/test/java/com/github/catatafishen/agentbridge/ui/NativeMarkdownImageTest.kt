package com.github.catatafishen.agentbridge.ui

import com.intellij.openapi.util.io.FileUtil
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import javax.swing.JPanel

/** A screenshot an agent writes to a temporary directory and shows with `![alt](path)` appears in its chat bubble. */
class NativeMarkdownImageTest : NativeMarkdownPaneTestBase() {

    private lateinit var dir: File
    private lateinit var bubble: JPanel
    private lateinit var pane: NativeMarkdownPane

    override fun setUp() {
        super.setUp()
        dir = FileUtil.createTempDirectory("chat-images", null)
        bubble = JPanel(null).apply { setSize(WIDTH, 2000) }
        pane = NativeMarkdownPane(FileNavigator(project))
        bubble.add(pane)
    }

    override fun tearDown() {
        try {
            pane.dispose()
        } finally {
            super.tearDown()
        }
    }

    fun testAScreenshotIsShownInsteadOfItsPath() {
        pane.setCompleteMarkdown("Here it is:\n\n![page](${screenshot(Color.RED)})\n\nDone.")
        val heightAsLink = pane.preferredSize.height
        assertTrue("until it is loaded, the message links to the file", text().contains("page"))

        waitForRedImage()

        assertTrue("the bubble grew by the image", pane.preferredSize.height > heightAsLink + 100)
        assertFalse("the link made room for the image", text().contains("page"))
        assertTrue(text().contains("Here it is:") && text().contains("Done."))
    }

    fun testAnImageStaysInPlaceWhileTheMessageStreamsOn() {
        pane.appendMarkdown("![page](${screenshot(Color.RED)})\n\n")
        waitForRedImage()

        pane.appendMarkdown("And some more text.")
        pane.renderNow()

        assertTrue("it is not loaded again", pixels(Color.RED) > 0)
    }

    fun testAMessageKeepsItsImageWhenTheFileIsOverwritten() {
        val path = screenshot(Color.RED)
        pane.setCompleteMarkdown("![page]($path)")
        waitForRedImage()

        screenshot(Color.BLUE)
        pane.renderNow()
        waitOnEdt(200)

        assertTrue(pixels(Color.RED) > 0)
        assertEquals(0, pixels(Color.BLUE))
    }

    fun testAFileThatIsNoImageStaysALink() {
        val notes = File(dir, "notes.png").apply { writeText("no image") }

        pane.setCompleteMarkdown("![notes](${notes.path})")
        waitOnEdt(300)

        assertEquals("notes", text().trim())
    }

    private fun screenshot(color: Color): String {
        val image = BufferedImage(600, 300, BufferedImage.TYPE_INT_RGB)
        image.createGraphics().apply { this.color = color; fillRect(0, 0, 600, 300) }.dispose()
        return File(dir, "page.png").also { ImageIO.write(image, "png", it) }.path
    }

    private fun text(): String = pane.document.getText(0, pane.document.length)

    private fun waitForRedImage() {
        repeat(50) {
            if (pixels(Color.RED) > 0) return
            waitOnEdt(100)
        }
        fail("the image was not shown within 5 s")
    }

    private fun pixels(color: Color): Int {
        pane.setSize(WIDTH, pane.preferredSize.height)
        val canvas = BufferedImage(pane.width, pane.height, BufferedImage.TYPE_INT_RGB)
        canvas.createGraphics().apply { pane.paint(this) }.dispose()
        return (0 until canvas.height).sumOf { y -> (0 until canvas.width).count { canvas.getRGB(it, y) == color.rgb } }
    }

    private companion object {
        const val WIDTH = 400
    }
}
