package com.github.catatafishen.agentbridge.ui

import com.github.catatafishen.agentbridge.ui.markdown.MarkdownHtmlWriter
import com.github.catatafishen.agentbridge.ui.markdown.MarkdownReferences
import com.github.catatafishen.agentbridge.ui.markdown.MarkdownSegment
import com.github.catatafishen.agentbridge.ui.markdown.MarkdownSegmenter
import com.github.catatafishen.agentbridge.ui.markdown.escapeHtml

/**
 * Converts a message's Markdown to HTML for display in the chat panel, a pure function of its arguments.
 * File-resolution behaviour is injected via optional lambda parameters.
 */
object MarkdownRenderer {

    private const val THINKING_FALLBACK = "No reasoning returned"

    /**
     * @param canShowImage whether the image file at this absolute path can be shown. If so, `![alt](path)` becomes an
     *                     `<img>` whose `src` is that path, otherwise a link to the file. An image on the web is only
     *                     ever linked: fetching it would send the URL, and any data the agent put in it, to a server
     *                     without the user having clicked anything.
     * @param highlightCode the HTML of a code block in its language's colours, or null to show it plain
     */
    @JvmOverloads
    fun markdownToHtml(
        text: String,
        resolveFileReference: (String) -> Pair<String, Int?>? = { null },
        resolveFilePath: (String) -> String? = { null },
        isGitCommit: (String) -> Boolean = { false },
        canShowImage: (String) -> Boolean = { false },
        highlightCode: (code: String, language: String) -> String? = { _, _ -> null }
    ): String {
        val references = MarkdownReferences(resolveFileReference, resolveFilePath, isGitCommit, canShowImage)
        return MarkdownSegmenter.split(text).joinToString("") { segment ->
            when (segment) {
                is MarkdownSegment.Markdown -> MarkdownHtmlWriter.toHtml(segment.text, references, highlightCode)
                is MarkdownSegment.UnfencedCode -> "<pre><code>${escapeHtml(segment.text)}\n</code></pre>"
                is MarkdownSegment.Thinking -> thinkingBlock(segment.text)
            }
        }
    }

    private fun thinkingBlock(content: String): String {
        val html = escapeHtml(content.ifEmpty { THINKING_FALLBACK }).replace("\n", "<br>")
        return "<thinking-block><div class=\"thinking-content\">$html</div></thinking-block>"
    }
}
