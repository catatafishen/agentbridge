package com.github.catatafishen.agentbridge.ui.markdown

import com.github.catatafishen.agentbridge.ui.NativeMarkdownPaneTestBase
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorColorsScheme
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.ui.ColorUtil
import java.awt.Color

class CodeHighlighterTest : NativeMarkdownPaneTestBase() {

    private val owner = Disposer.newDisposable("CodeHighlighterTest")
    private var timesReady = 0
    private lateinit var highlighter: CodeHighlighter

    override fun setUp() {
        super.setUp()
        highlighter = CodeHighlighter(project, owner) { timesReady++ }
    }

    override fun tearDown() {
        try {
            Disposer.dispose(owner)
        } finally {
            super.tearDown()
        }
    }

    fun testCodeIsPlainUntilItsColoursAreReady() {
        assertNull(highlighter.toHtml(CODE, "json"))
        assertNull("it is prepared once", highlighter.toHtml(CODE, "json"))

        val html = colouredHtml()

        val number = ColorUtil.toHtmlColor(numberAttributes().foregroundColor)
        assertTrue(html, html.contains(Regex("<span style='[^']*$number[^']*'>12</span>")))
        assertEquals(CODE, html.replace(Regex("<[^>]+>"), "").replace("&quot;", "\""))
        waitOnEdt(SETTLE_MS)
        assertEquals(1, timesReady)
    }

    fun testAChangedColourSchemeCountsForCodeThatIsReady() {
        colouredHtml()
        val manager = EditorColorsManager.getInstance()
        val original = manager.globalScheme
        val changed = original.clone() as EditorColorsScheme
        val attributes = numberAttributes().clone().apply { foregroundColor = Color(0x123456) }
        changed.setAttributes(DefaultLanguageHighlighterColors.NUMBER, attributes)
        changed.setAttributes(TextAttributesKey.find("JSON.NUMBER"), attributes)
        try {
            manager.setGlobalScheme(changed)

            val html = highlighter.toHtml(CODE, "json").orEmpty()

            assertTrue(html, html.contains("#123456"))
        } finally {
            manager.setGlobalScheme(original)
        }
    }

    fun testPlainTextAndVeryLongCodeStayPlain() {
        val tooLong = "1".repeat(CodeHighlighter.MAX_LENGTH + 1)
        highlighter.toHtml("a b", "no-such-language")
        highlighter.toHtml("a b", "txt")
        highlighter.toHtml(tooLong, "json")
        colouredHtml()

        assertNull(highlighter.toHtml("a b", "no-such-language"))
        assertNull(highlighter.toHtml("a b", "txt"))
        assertNull(highlighter.toHtml(tooLong, "json"))
        assertEquals("only the code with colours is worth another render", 1, timesReady)
    }

    fun testNothingIsReportedAfterTheOwnerIsDisposed() {
        highlighter.toHtml(CODE, "json")

        Disposer.dispose(owner)
        waitOnEdt(SETTLE_MS)

        assertEquals(0, timesReady)
    }

    fun testALanguageIsFoundByNameOrExtension() {
        assertEquals("code.py", CodeHighlighter.fileNameFor("python"))
        assertEquals("code.py", CodeHighlighter.fileNameFor("py"))
        assertEquals("Dockerfile", CodeHighlighter.fileNameFor("dockerfile"))
    }

    private fun colouredHtml(): String {
        highlighter.toHtml(CODE, "json")
        PlatformTestUtil.waitWithEventsDispatching("no colours", { timesReady > 0 }, 10)
        return highlighter.toHtml(CODE, "json").orEmpty()
    }

    private fun numberAttributes() =
        EditorColorsManager.getInstance().globalScheme.getAttributes(DefaultLanguageHighlighterColors.NUMBER)

    private companion object {
        private const val CODE = "{\"a\": 12}"
        private const val SETTLE_MS = 300
    }
}
