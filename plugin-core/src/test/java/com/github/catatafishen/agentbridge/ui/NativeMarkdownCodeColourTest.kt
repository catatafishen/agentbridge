package com.github.catatafishen.agentbridge.ui

import com.intellij.testFramework.PlatformTestUtil
import javax.swing.text.Element
import javax.swing.text.html.CSS
import javax.swing.text.html.HTML
import javax.swing.text.SimpleAttributeSet

/** The code in a chat message gets its colours without anything else happening to the message. */
class NativeMarkdownCodeColourTest : NativeMarkdownPaneTestBase() {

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

    fun testACompleteMessageGetsItsColours() {
        pane.setCompleteMarkdown("```json\n{\"a\": 12}\n```")
        assertFalse("the message is not held up", hasColours())

        PlatformTestUtil.waitWithEventsDispatching("no colours", ::hasColours, 10)

        assertEquals("{\"a\": 12}", pane.document.getText(0, pane.document.length).trim())
    }

    fun testABlockIsPlainWhileItIsWritten() {
        pane.appendMarkdown("```json\n{\"a\": 12}\n")
        waitOnEdt(300)
        assertFalse(hasColours())

        pane.appendMarkdown("```")
        PlatformTestUtil.waitWithEventsDispatching("no colours", ::hasColours, 10)
    }

    private fun hasColours(): Boolean = hasColours(pane.document.defaultRootElement)

    private fun hasColours(element: Element): Boolean {
        val span = element.attributes.getAttribute(HTML.Tag.SPAN) as? SimpleAttributeSet
        return span != null && element.attributes.getAttribute(CSS.Attribute.COLOR) != null ||
            (0 until element.elementCount).any { hasColours(element.getElement(it)) }
    }
}
