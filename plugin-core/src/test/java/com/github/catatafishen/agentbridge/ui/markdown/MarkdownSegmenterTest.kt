package com.github.catatafishen.agentbridge.ui.markdown

import com.github.catatafishen.agentbridge.ui.MarkdownRenderer
import com.github.catatafishen.agentbridge.ui.markdown.MarkdownSegment.Markdown
import com.github.catatafishen.agentbridge.ui.markdown.MarkdownSegment.Thinking
import com.github.catatafishen.agentbridge.ui.markdown.MarkdownSegment.UnfencedCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class MarkdownSegmenterTest {

    private fun split(text: String) = MarkdownSegmenter.split(text)

    @Test
    fun `a blank message has no segments`() {
        assertEquals(emptyList<MarkdownSegment>(), split(""))
        assertEquals(emptyList<MarkdownSegment>(), split("\n \n"))
    }

    @Test
    fun `thinking is cut out of the text around it`() {
        assertEquals(
            listOf(Markdown("a "), Thinking("b\nc"), Markdown(" d\n"), Thinking(""), Markdown("\ne\n")),
            split("a <think>\nb\nc</think> d\n<THINKING></THINKING>\ne"),
        )
    }

    @Test
    fun `thinking is escaped, and an empty one says so`() {
        assertEquals(
            "<thinking-block><div class=\"thinking-content\">&lt;b&gt;<br>c</div></thinking-block>",
            MarkdownRenderer.markdownToHtml("<think><b>\nc</think>"),
        )
        assertEquals(
            "<thinking-block><div class=\"thinking-content\">No reasoning returned</div></thinking-block>",
            MarkdownRenderer.markdownToHtml("<think> </think>"),
        )
    }

    @Test
    fun `lines with only a wrapper tag are dropped`() {
        assertEquals(listOf(Markdown("a\nb <example>\n")), split("<task_result>\na\n</task_result>\nb <example>"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["```", "~~~", "````", "> ```", "- ```", "1. ```"])
    fun `a fence keeps tags and comments`(fence: String) {
        val quote = if (fence.startsWith(">")) "> " else ""
        val text = "$fence\n$quote<think>x</think>\n$quote<code>\n$quote// c\n$quote${fence.takeLastWhile { it in "`~" }}\n"

        assertEquals(listOf(Markdown(text), UnfencedCode("// after")), split("$text// after"))
    }

    @Test
    fun `a shorter fence does not close a longer one, and the end of a quote does`() {
        assertEquals(listOf(Markdown("````\n```\n// c\n````\n")), split("````\n```\n// c\n````"))
        assertEquals(listOf(Markdown("> ```\n> a\n"), UnfencedCode("// c")), split("> ```\n> a\n// c"))
        assertEquals(listOf(Markdown("```\n> ```\n// c\n```\n")), split("```\n> ```\n// c\n```"))
    }

    @Test
    fun `code on one line between triple backticks opens no fence`() {
        assertEquals(listOf(Markdown("```a```\n"), UnfencedCode("// c")), split("```a```\n// c"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "# Heading", "---", "> quote", "```"])
    fun `a comment starts code that ends before the next block`(next: String) {
        val segments = split("/* a\n   b */\nint x;\n$next")

        assertEquals(UnfencedCode("/* a\n   b */\nint x;"), segments.first())
        assertEquals(listOf(next).filter(String::isNotEmpty).map { Markdown("$it\n") }, segments.drop(1))
    }
}
