package com.github.catatafishen.agentbridge.ui.markdown

import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.findChildOfType
import org.intellij.markdown.ast.getTextInNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.parser.LinkMap
import org.intellij.markdown.parser.MarkdownParser

/** `[^1]` marks a footnote, and its definition looks like that of a link. */
internal const val FOOTNOTE_START = "[^"

/**
 * Writes Markdown as HTML that Swing's HTML 3.2 views can show. Only the tags written here reach the output: HTML in
 * the message itself is escaped.
 */
internal class MarkdownHtmlWriter private constructor(
    private val source: String,
    private val root: ASTNode,
    private val references: MarkdownReferences,
    private val highlightCode: (code: String, language: String) -> String?
) {
    private val html = StringBuilder()
    private val linkDefinitions = LinkMap.buildLinkMap(root, source)
    private val usedDefinitions = mutableSetOf<ASTNode>().also { addUsedDefinitions(root, it) }
    private val inline = MarkdownInlineWriter(source, linkDefinitions, references, html)

    private fun write(): String {
        writeBlocks(root)
        return html.toString()
    }

    private fun writeBlocks(parent: ASTNode) = parent.children.forEach(::writeBlock)

    private fun writeBlock(node: ASTNode) {
        when (node.type) {
            MarkdownElementTypes.PARAGRAPH -> writeParagraph(node)
            MarkdownElementTypes.UNORDERED_LIST -> writeElement("ul", node)
            MarkdownElementTypes.ORDERED_LIST -> writeOrderedList(node)
            MarkdownElementTypes.LIST_ITEM -> writeListItem(node)
            MarkdownElementTypes.BLOCK_QUOTE -> writeElement("blockquote", node)
            MarkdownElementTypes.CODE_FENCE, MarkdownElementTypes.CODE_BLOCK -> writeCodeBlock(node)
            MarkdownElementTypes.LINK_DEFINITION -> writeLinkDefinition(node)
            GFMElementTypes.TABLE -> MarkdownTableWriter(source, inline, html).write(node)
            MarkdownTokenTypes.HORIZONTAL_RULE -> html.append("<hr>")
            else -> HEADINGS[node.type]?.let { writeHeading(node, it) }
        }
    }

    private fun writeElement(tag: String, node: ASTNode) {
        html.append("<$tag>")
        writeBlocks(node)
        html.append("</$tag>")
    }

    private fun writeParagraph(node: ASTNode) {
        html.append("<p>")
        inline.write(node.children)
        html.append("</p>")
    }

    private fun writeHeading(node: ASTNode, tag: String) {
        val content = node.findChildOfType(MarkdownTokenTypes.ATX_CONTENT)
        if (content == null || textOf(content).isBlank()) {
            html.append("<p>").append(escapeHtml(textOf(node))).append("</p>")
            return
        }
        html.append("<$tag>")
        inline.write(content.children.dropWhile { it.type == MarkdownTokenTypes.WHITE_SPACE })
        html.append("</$tag>")
    }

    private fun writeOrderedList(node: ASTNode) {
        val first = node.children.firstOrNull()?.findChildOfType(MarkdownTokenTypes.LIST_NUMBER)
        val start = first?.let { textOf(it).trim().dropLast(1).toIntOrNull() } ?: 1
        html.append(if (start == 1) "<ol>" else "<ol start='$start'>")
        writeBlocks(node)
        html.append("</ol>")
    }

    /** The first paragraph is written without `<p>`, which would put a gap between the marker's line and the rest. */
    private fun writeListItem(node: ASTNode) {
        html.append("<li>")
        val first = node.children.firstOrNull { it.type !in LIST_MARKERS }
        if (first?.type == MarkdownElementTypes.PARAGRAPH) {
            inline.write(first.children, startsListItem = true)
            node.children.dropWhile { it !== first }.drop(1).forEach(::writeBlock)
        } else {
            writeBlocks(node)
        }
        html.append("</li>")
    }

    private fun addUsedDefinitions(node: ASTNode, used: MutableSet<ASTNode>) {
        if (node.type in REFERENCE_LINKS) {
            node.findChildOfType(MarkdownElementTypes.LINK_LABEL)
                ?.let { linkDefinitions.getLinkInfo(textOf(it)) }
                ?.let { used += it.node }
        }
        node.children.forEach { addUsedDefinitions(it, used) }
    }

    /**
     * Hides the definition of a link in the message. Any other is a list of sources, a footnote or a log line such as
     * `[main]: done`.
     */
    private fun writeLinkDefinition(node: ASTNode) {
        val target = node.findChildOfType(MarkdownElementTypes.LINK_DESTINATION)?.let(::textOf).orEmpty()
        val isFootnote = textOf(node).trimStart().startsWith(FOOTNOTE_START)
        if (isFootnote || node !in usedDefinitions || references.href(target) == null) {
            html.append("<p>").append(references.text(textOf(node).trim())).append("</p>")
        }
    }

    private fun writeCodeBlock(node: ASTNode) {
        val language = node.findChildOfType(MarkdownTokenTypes.FENCE_LANG)
            ?.let { textOf(it).trim().substringBefore(' ').lowercase() }.orEmpty()
        html.append("<pre><code")
        if (language.isNotEmpty()) html.append(" data-lang=\"${escapeHtml(language)}\"")
        html.append('>')
        val lines = codeLines(node)
        if (lines.isNotEmpty()) {
            html.append(highlighted(node, lines, language) ?: plain(lines, language))
            // Swing shows a line break after a last element as an empty line.
            if (!html.endsWith("</span>")) html.append('\n')
        }
        html.append("</code></pre>")
    }

    /** A block is coloured once it is complete, so that a long one is not read again with every chunk of a message. */
    private fun highlighted(node: ASTNode, lines: List<String>, language: String): String? {
        val isComplete = node.findChildOfType(MarkdownTokenTypes.CODE_FENCE_END) != null
        if (!isComplete || language.isEmpty() || language == DIFF) return null
        return highlightCode(lines.joinToString("\n"), language)
    }

    private fun plain(lines: List<String>, language: String): String =
        lines.joinToString("\n") { codeLine(it, language) }

    private fun codeLines(node: ASTNode): List<String> {
        val isFence = node.type == MarkdownElementTypes.CODE_FENCE
        val indent = if (isFence) textOf(node).takeWhile { it == ' ' }.length else INDENTED_CODE_INDENT
        val afterInfo =
            if (isFence) node.children.dropWhile { it.type != MarkdownTokenTypes.EOL }.drop(1) else node.children
        val code = afterInfo
            .filter { it.type in CODE_TOKENS }
            .joinToString("") { textOf(it).removeIndent(indent) }
        return if (code.isEmpty()) emptyList() else code.removeSuffix("\n").split('\n')
    }

    /** Only class names, so that the chat's stylesheet can colour a diff to match the IDE theme. */
    private fun codeLine(line: String, language: String): String = when {
        language == DIFF && line.startsWith("+") -> "<span class=\"diff-add\">${escapeHtml(line)}</span>"
        language == DIFF && line.startsWith("-") -> "<span class=\"diff-del\">${escapeHtml(line)}</span>"
        else -> escapeHtml(line)
    }

    private fun textOf(node: ASTNode): String = node.getTextInNode(source).toString()

    companion object {
        private const val INDENTED_CODE_INDENT = 4
        private const val DIFF = "diff"

        private val REFERENCE_LINKS =
            setOf(MarkdownElementTypes.FULL_REFERENCE_LINK, MarkdownElementTypes.SHORT_REFERENCE_LINK)
        private val LIST_MARKERS = setOf(
            MarkdownTokenTypes.LIST_BULLET, MarkdownTokenTypes.LIST_NUMBER,
            MarkdownTokenTypes.WHITE_SPACE, MarkdownTokenTypes.EOL
        )
        private val CODE_TOKENS =
            setOf(MarkdownTokenTypes.CODE_FENCE_CONTENT, MarkdownTokenTypes.CODE_LINE, MarkdownTokenTypes.EOL)

        /** One level down, because a chat message has no use for a page title. */
        private val HEADINGS = mapOf(
            MarkdownElementTypes.ATX_1 to "h2",
            MarkdownElementTypes.ATX_2 to "h3",
            MarkdownElementTypes.ATX_3 to "h4",
            MarkdownElementTypes.ATX_4 to "h5",
            MarkdownElementTypes.ATX_5 to "h6",
            MarkdownElementTypes.ATX_6 to "h6"
        )

        /** @param highlightCode see [com.github.catatafishen.agentbridge.ui.MarkdownRenderer.markdownToHtml] */
        fun toHtml(
            markdown: String,
            references: MarkdownReferences,
            highlightCode: (code: String, language: String) -> String?
        ): String = try {
            val root = MarkdownParser(ChatMarkdownFlavour, false).buildMarkdownTreeFromString(markdown)
            MarkdownHtmlWriter(markdown, root, references, highlightCode).write()
        } catch (_: StackOverflowError) {
            // The parser recurses into nested blocks, and nothing limits how deep a message nests them.
            "<pre><code>${escapeHtml(markdown)}</code></pre>"
        }

        private fun String.removeIndent(width: Int): String =
            if (startsWith('\t') && width == INDENTED_CODE_INDENT) drop(1)
            else drop(takeWhile { it == ' ' }.length.coerceAtMost(width))
    }
}
