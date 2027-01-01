package com.github.catatafishen.agentbridge.ui

import java.awt.Font
import java.awt.image.BufferedImage
import javax.swing.text.GlyphView
import javax.swing.text.View

/** The chat's own stylesheet replaces Swing's default one, so each of these looks needs a rule in it. */
class NativeMarkdownStyleTest : NativeMarkdownPaneTestBase() {

    private lateinit var pane: NativeMarkdownPane

    override fun setUp() {
        super.setUp()
        pane = NativeMarkdownPane(FileNavigator(project))
    }

    override fun tearDown() {
        try {
            pane.dispose()
        } finally {
            super.tearDown()
        }
    }

    fun testItalicAndBoldTextUseTheirFonts() {
        render("plain *slanted* **heavy**")

        assertEquals(Font.PLAIN, fontOf("plain").style)
        assertTrue(fontOf("slanted").isItalic)
        assertTrue(fontOf("heavy").isBold)
    }

    fun testAListItemHasAMarkerLeftOfItsText() {
        render("- item")

        val textStart = pane.modelToView2D(pane.document.getText(0, pane.document.length).indexOf("item")).x.toInt()

        assertTrue("the text leaves room for the marker, but starts at $textStart", textStart >= 15)
        assertTrue("nothing is drawn left of the text", inkLeftOf(textStart) > 0)
    }

    private fun render(markdown: String) {
        pane.setCompleteMarkdown(markdown)
        pane.setSize(WIDTH, pane.preferredSize.height)
    }

    private fun fontOf(word: String): Font {
        val offset = pane.document.getText(0, pane.document.length).indexOf(word)
        return leaves(pane.ui.getRootView(pane)).first { offset in it.startOffset until it.endOffset }.font
    }

    private fun leaves(view: View): Sequence<GlyphView> = sequence {
        if (view is GlyphView) yield(view)
        for (i in 0 until view.viewCount) yieldAll(leaves(view.getView(i)))
    }

    private fun inkLeftOf(x: Int): Int {
        val canvas = BufferedImage(pane.width, pane.height, BufferedImage.TYPE_INT_ARGB)
        canvas.createGraphics().apply { pane.paint(this) }.dispose()
        val background = canvas.getRGB(0, 0)
        return (0 until canvas.height).sumOf { y -> (0 until x - 1).count { canvas.getRGB(it, y) != background } }
    }

    private companion object {
        const val WIDTH = 400
    }
}
