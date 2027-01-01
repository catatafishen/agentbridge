package com.github.catatafishen.agentbridge.ui.markdown

import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.findChildOfType
import org.intellij.markdown.ast.getTextInNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMTokenTypes

/** Writes a table, with each column aligned as its separator row says. */
internal class MarkdownTableWriter(
    private val source: String,
    private val inline: MarkdownInlineWriter,
    private val html: StringBuilder
) {
    fun write(table: ASTNode) {
        val separator = table.findChildOfType(GFMTokenTypes.TABLE_SEPARATOR)?.getTextInNode(source) ?: return
        // In a quote, the separator row still has its `>`.
        val alignments = separator.trim(' ', '\t', '>', '|').split('|').map(::alignment)
        html.append("<table>")
        for (row in table.children) {
            when (row.type) {
                GFMElementTypes.HEADER -> writeRow(row, "th", alignments)
                GFMElementTypes.ROW -> writeRow(row, "td", alignments)
            }
        }
        html.append("</table>")
    }

    /** A row with fewer cells than there are columns is filled up, one with more is cut, as on GitHub. */
    private fun writeRow(row: ASTNode, tag: String, alignments: List<String?>) {
        val cells = row.children.filter { it.type == GFMTokenTypes.CELL }
        html.append("<tr>")
        alignments.forEachIndexed { column, alignment ->
            html.append(if (alignment == null) "<$tag>" else "<$tag style='text-align: $alignment'>")
            cells.getOrNull(column)?.let { inline.write(contentOf(it), inTable = true) }
            html.append("</$tag>")
        }
        html.append("</tr>")
    }

    private fun contentOf(cell: ASTNode): List<ASTNode> = cell.children
        .dropWhile { it.type == MarkdownTokenTypes.WHITE_SPACE }
        .dropLastWhile { it.type == MarkdownTokenTypes.WHITE_SPACE }

    private fun alignment(separatorCell: String): String? {
        val dashes = separatorCell.trim()
        return when {
            !dashes.endsWith(':') -> null
            dashes.startsWith(':') -> "center"
            else -> "right"
        }
    }
}
