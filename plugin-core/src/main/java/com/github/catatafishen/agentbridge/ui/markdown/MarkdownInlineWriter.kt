package com.github.catatafishen.agentbridge.ui.markdown

import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.findChildOfType
import org.intellij.markdown.ast.getTextInNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMTokenTypes
import org.intellij.markdown.parser.LinkMap

/** Writes the text inside a block: emphasis, code, links, images and line breaks. */
internal class MarkdownInlineWriter(
    private val source: String,
    private val linkDefinitions: LinkMap,
    private val references: MarkdownReferences,
    private val html: StringBuilder
) {
    /**
     * Text not written yet. The parser splits it at every character that could be Markdown, and a file name such as
     * `my_file.kt` is only recognised as a whole.
     */
    private val pendingText = StringBuilder()
    private var insideLink = false
    private var insideTable = false
    private var checkboxExpected = false
    private var depth = 0

    fun write(nodes: List<ASTNode>, startsListItem: Boolean = false, inTable: Boolean = false) {
        insideTable = inTable
        checkboxExpected = startsListItem
        nodes.forEach(::writeNode)
        flushText()
    }

    private fun writeNode(node: ASTNode) {
        when (node.type) {
            MarkdownElementTypes.EMPH -> writeEmphasis(node, "em", 1)
            MarkdownElementTypes.STRONG -> writeEmphasis(node, "b", 2)
            GFMElementTypes.STRIKETHROUGH -> writeStrikethrough(node)
            MarkdownElementTypes.CODE_SPAN -> writeCode(codeOf(node))
            MarkdownElementTypes.IMAGE -> writeImage(node)
            MarkdownElementTypes.AUTOLINK -> writeAutolink(node)
            MarkdownElementTypes.INLINE_LINK,
            MarkdownElementTypes.FULL_REFERENCE_LINK,
            MarkdownElementTypes.SHORT_REFERENCE_LINK -> writeLink(node)

            MarkdownTokenTypes.EOL -> append(LINE_BREAK)
            // The line break itself follows as an EOL.
            MarkdownTokenTypes.HARD_LINE_BREAK -> if (endsWithWindowsPath(pendingText)) pendingText.append(textOf(node))
            // The `>` at the start of each line of a quote.
            MarkdownTokenTypes.BLOCK_QUOTE -> Unit
            else -> writeAsText(node)
        }
    }

    /** Writes [node] as if it were no Markdown element, though elements inside it still count. */
    private fun writeAsText(node: ASTNode) {
        if (node.children.isEmpty() || depth >= MAX_DEPTH) pendingText.append(textOf(node))
        else writeNested(node.children)
    }

    private fun writeNested(nodes: List<ASTNode>) {
        depth++
        nodes.forEach(::writeNode)
        depth--
    }

    private fun writeCode(code: String) =
        append(if (insideLink) MarkdownReferences.unlinkedCode(code) else references.inlineCode(code))

    private fun writeEmphasis(node: ASTNode, tag: String, delimiterLength: Int) {
        if (depth >= MAX_DEPTH || isPartOfName(node)) writeAsText(node)
        else writeElement(tag, node.children.drop(delimiterLength).dropLast(delimiterLength))
    }

    /** A single tilde means "about" more often than it strikes text out. */
    private fun writeStrikethrough(node: ASTNode) {
        if (node.children.take(2).all { it.type == GFMTokenTypes.TILDE }) {
            writeElement("s", node.children.drop(2).dropLast(2))
        } else {
            writeAsText(node)
        }
    }

    private fun writeElement(tag: String, content: List<ASTNode>) {
        append("<$tag>")
        writeNested(content)
        append("</$tag>")
    }

    /** Whether the underscores of [node] belong to a name, as in `src/__init__.py` or `__init__()`. */
    private fun isPartOfName(node: ASTNode): Boolean {
        if (source[node.startOffset] != '_') return false
        val before = source.getOrElse(node.startOffset - 1) { ' ' }
        val after = source.getOrElse(node.endOffset) { ' ' }
        val next = source.getOrElse(node.endOffset + 1) { ' ' }
        return before in NAME_PUNCTUATION || after == '(' || after in NAME_PUNCTUATION && next.isLetterOrDigit()
    }

    private fun writeLink(node: ASTNode) {
        val href = targetOf(node)?.let(references::href)
        val label = node.findChildOfType(MarkdownElementTypes.LINK_TEXT)
            ?: node.findChildOfType(MarkdownElementTypes.LINK_LABEL)
        if (href == null || label == null || insideLink) {
            writeAsText(node)
            return
        }
        flushText()
        val start = html.length
        insideLink = true
        writeNested(label.children.drop(1).dropLast(1))
        flushText()
        insideLink = false
        val content = html.substring(start)
        html.setLength(start)
        html.append(MarkdownReferences.anchor(href, content))
    }

    private fun writeImage(node: ASTNode) {
        val link = node.children.lastOrNull { it.children.isNotEmpty() }
        val target = link?.let(::targetOf)
        val label = link?.findChildOfType(MarkdownElementTypes.LINK_TEXT)
            ?: link?.findChildOfType(MarkdownElementTypes.LINK_LABEL)
        val alt = label?.let { removeBackslashEscapes(textOf(it).removeSurrounding("[", "]")) }.orEmpty()
        val image = target?.let { references.image(alt, it) }
        when {
            image == null -> writeAsText(node)
            insideLink -> append(escapeHtml(alt))
            else -> append(image)
        }
    }

    private fun writeAutolink(node: ASTNode) {
        val url = textOf(node).removeSurrounding("<", ">")
        if (MarkdownReferences.isWebUrl(url) && !insideLink) append(MarkdownReferences.anchor(url, escapeHtml(url)))
        else writeAsText(node)
    }

    private fun targetOf(link: ASTNode): String? {
        val target = if (link.type == MarkdownElementTypes.INLINE_LINK) {
            link.findChildOfType(MarkdownElementTypes.LINK_DESTINATION)?.let(::textOf)
        } else {
            link.findChildOfType(MarkdownElementTypes.LINK_LABEL)
                ?.takeUnless { textOf(it).startsWith(FOOTNOTE_START) }
                ?.let { linkDefinitions.getLinkInfo(textOf(it)) }
                ?.node?.findChildOfType(MarkdownElementTypes.LINK_DESTINATION)?.let(::textOf)
        }
        val path = target?.removeSurrounding("<", ">") ?: return null
        // A backslash in a file path separates directories.
        return if (MarkdownReferences.isWebUrl(path)) removeBackslashEscapes(path) else path
    }

    private fun codeOf(span: ASTNode): String {
        val raw = textOf(span)
        val fence = raw.takeWhile { it == '`' }.length
        val code = raw.substring(fence, raw.length - fence).replace(CODE_LINE_BREAK_REGEX, " ")
        val unpadded = if (code.isNotBlank()) code.removeSurrounding(" ") else code
        return if (insideTable) unpadded.replace("\\|", "|") else unpadded
    }

    /** The task list marker `[x]` at the start of an item. */
    private fun replaceCheckbox() {
        val match = CHECKBOX_REGEX.find(pendingText) ?: return
        pendingText.replace(0, match.value.length, if (match.groupValues[1] == " ") "☐ " else "☑ ")
    }

    private fun append(markup: String) {
        flushText()
        html.append(markup)
    }

    private fun flushText() {
        if (checkboxExpected) replaceCheckbox()
        checkboxExpected = false
        if (pendingText.isEmpty()) return
        val text = if (html.endsWith(LINE_BREAK)) pendingText.trimStart().toString() else pendingText.toString()
        pendingText.clear()
        html.append(if (insideLink) escapeText(text) else references.text(text))
    }

    private fun textOf(node: ASTNode): String = node.getTextInNode(source).toString()

    private companion object {
        const val MAX_DEPTH = 40
        const val LINE_BREAK = "<br>"
        const val NAME_PUNCTUATION = "./\\-:"
        val CHECKBOX_REGEX = Regex("""^\[([ xX])]\s+""")
        val CODE_LINE_BREAK_REGEX = Regex("""\n[ \t]*(?:>[ \t]*)*""")
    }
}
