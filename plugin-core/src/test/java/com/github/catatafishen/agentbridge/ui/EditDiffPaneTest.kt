package com.github.catatafishen.agentbridge.ui

import com.github.catatafishen.agentbridge.ui.renderers.ToolRenderers
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.util.ui.UIUtil
import java.awt.Color
import java.awt.image.BufferedImage
import javax.swing.text.StyleConstants

class EditDiffPaneTest : NativeMarkdownPaneTestBase() {

    private val owner = Disposer.newDisposable("EditDiffPaneTest")

    override fun tearDown() {
        try {
            Disposer.dispose(owner)
        } finally {
            super.tearDown()
        }
    }

    fun testTheCodeGetsItsSyntaxColours() {
        val pane = pane("data.json")
        assertEquals(UIUtil.getLabelForeground().rgb, colourOf(pane, "12").rgb)

        waitForColours(pane)

        val number = EditorColorsManager.getInstance().globalScheme
            .getAttributes(DefaultLanguageHighlighterColors.NUMBER).foregroundColor
        assertEquals(number.rgb, colourOf(pane, "12").rgb)
        assertEquals(number.rgb, colourOf(pane, "34").rgb)
        assertEquals("the text is the diff itself", DIFF, pane.text.replace("\r\n", "\n"))
    }

    fun testOnlyTheSignOfAChangedLineIsGreenOrRed() {
        val pane = pane("data.json")
        waitForColours(pane)

        assertEquals(ToolRenderers.SUCCESS_COLOR.rgb, colourOf(pane, "+").rgb)
        assertEquals(ToolRenderers.FAIL_COLOR.rgb, colourOf(pane, "-").rgb)
    }

    fun testAChangedLineHasABackgroundAcrossTheWholeCard() {
        val pane = pane("notes.unknown-type")
        pane.setSize(WIDTH, pane.preferredSize.height)
        val image = BufferedImage(WIDTH, pane.height, BufferedImage.TYPE_INT_RGB)
        pane.paint(image.graphics)

        fun colourAtEdge(text: String): Int =
            image.getRGB(WIDTH - 2, pane.modelToView2D(pane.text.replace("\r\n", "\n").indexOf(text)).bounds.centerY.toInt())

        val plain = colourAtEdge("{")
        assertEquals(NativeChatColors.CODE_BG.rgb, plain)
        assertFalse(plain == colourAtEdge("+"))
        assertFalse(plain == colourAtEdge("-"))
        assertFalse(colourAtEdge("+") == colourAtEdge("-"))
    }

    fun testAFileOfUnknownTypeStaysPlain() {
        val pane = pane("notes.unknown-type")
        val shown = pane.document

        waitOnEdt(SETTLE_MS)

        assertSame(shown, pane.document)
        assertEquals(UIUtil.getLabelForeground().rgb, colourOf(pane, "12").rgb)
    }

    fun testNothingIsColouredAfterTheOwnerIsDisposed() {
        val pane = pane("data.json")
        val shown = pane.document

        Disposer.dispose(owner)
        waitOnEdt(SETTLE_MS)

        assertSame(shown, pane.document)
    }

    private fun pane(path: String) = EditDiffPane(project, owner, "/some/dir/$path", DIFF, OLD, NEW)

    private fun waitForColours(pane: EditDiffPane) {
        val plain = pane.document
        PlatformTestUtil.waitWithEventsDispatching("no colours", { pane.document !== plain }, 10)
    }

    private fun colourOf(pane: EditDiffPane, text: String): Color {
        val offset = pane.document.getText(0, pane.document.length).indexOf(text)
        return StyleConstants.getForeground(pane.styledDocument.getCharacterElement(offset).attributes)
    }

    private companion object {
        private const val OLD = "{\n  \"a\": 12\n}"
        private const val NEW = "{\n  \"a\": 34\n}"
        private const val DIFF = " {\n-  \"a\": 12\n+  \"a\": 34\n }\n"
        private const val WIDTH = 600
        private const val SETTLE_MS = 300
    }
}
