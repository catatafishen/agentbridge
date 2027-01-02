package com.github.catatafishen.agentbridge.ui

import com.github.catatafishen.agentbridge.ui.EditDiffLines.Kind
import com.github.catatafishen.agentbridge.ui.renderers.ToolRenderers
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.project.Project
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.Color
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Shape
import javax.swing.JTextPane
import javax.swing.text.AttributeSet
import javax.swing.text.DefaultStyledDocument
import javax.swing.text.Highlighter
import javax.swing.text.JTextComponent
import javax.swing.text.SimpleAttributeSet
import javax.swing.text.StyleConstants

/**
 * The diff of a proposed edit in an approval card, coloured like the diff tab in the editor: code in its syntax
 * colours, changed lines on a green or red background. Long lines do not wrap.
 *
 * The code appears plain first and gets its colours when they have been found in the background.
 *
 * @param owner work still in the background is dropped when it is disposed
 */
internal class EditDiffPane(
    private val project: Project, private val owner: Disposable,
    path: String?, diff: String, oldText: String?, newText: String?
) : JTextPane() {

    private class Style(val start: Int, val end: Int, val keys: List<TextAttributesKey>)

    private val diffLines = EditDiffLines.of(diff, oldText, newText)

    init {
        isEditable = false
        background = NativeChatColors.CODE_BG
        border = JBUI.Borders.empty(6, 8)
        show(diffLines.lines.map { emptyList() })
        val codeLength = diffLines.oldCode.length + diffLines.newCode.length
        if (path != null && codeLength in 1..MAX_CODE_LENGTH) findColours(path)
    }

    /** As wide as the card when the code is narrower, so that the line backgrounds reach its edge. */
    override fun getScrollableTracksViewportWidth(): Boolean = (parent?.width ?: 0) > ui.getPreferredSize(this).width

    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize

    private fun findColours(path: String) {
        val fileName = path.substringAfterLast('/').substringAfterLast('\\')
        SyntaxColours.inBackground(project) {
            val old = SyntaxColours.tokenize(project, fileName, diffLines.oldCode)
            val new = SyntaxColours.tokenize(project, fileName, diffLines.newCode)
            diffLines.lines.map { stylesOf(it, if (it.kind == Kind.REMOVED) old else new) }
        }
            .expireWith(owner)
            .finishOnUiThread(ModalityState.any()) { styles -> if (styles.any { it.isNotEmpty() }) show(styles) }
            .submit(SyntaxColours.BACKGROUND)
    }

    /** The parts of [line] that have a style, by their position in the line's code. */
    private fun stylesOf(line: EditDiffLines.Line, tokens: List<SyntaxColours.Token>): List<Style> {
        val lineStart = line.offset ?: return emptyList()
        val length = line.text.length - 1
        val styles = mutableListOf<Style>()
        var index = tokens.binarySearch { if (it.end <= lineStart) -1 else 1 }.inv()
        var start = 0
        while (start < length && index < tokens.size) {
            val token = tokens[index++]
            val end = minOf(token.end - lineStart, length)
            if (token.keys.isNotEmpty()) styles += Style(start, end, token.keys)
            start = end
        }
        return styles
    }

    private fun show(stylesOfLines: List<List<Style>>) {
        // Filled before it is shown, as the pane would lay itself out again after every insert.
        val filled = DefaultStyledDocument()
        val lineStarts = diffLines.lines.zip(stylesOfLines) { line, styles ->
            filled.length.also { filled.appendLine(line, styles) }
        }
        document = filled
        highlighter.removeAllHighlights()
        for ((line, start) in diffLines.lines.zip(lineStarts)) {
            val colour = BACKGROUNDS[line.kind] ?: continue
            highlighter.addHighlight(start, start + line.text.length, LineBackground(colour))
        }
        caretPosition = 0
    }

    private fun DefaultStyledDocument.appendLine(line: EditDiffLines.Line, styles: List<Style>) {
        if (line.kind == Kind.SKIPPED) {
            insertString(length, line.text + "\n", textStyle(UIUtil.getContextHelpForeground()))
            return
        }
        val code = line.text.drop(1)
        insertString(length, line.text.take(1), textStyle(SIGNS[line.kind] ?: PLAIN))
        var end = 0
        for (style in styles) {
            insertString(length, code.substring(end, style.start), textStyle(PLAIN))
            insertString(length, code.substring(style.start, style.end), syntaxStyle(style.keys))
            end = style.end
        }
        insertString(length, code.substring(end) + "\n", textStyle(PLAIN))
    }

    private fun syntaxStyle(keys: List<TextAttributesKey>): AttributeSet {
        val fontType = SyntaxColours.schemeForChat()?.let { SyntaxColours.attributesOf(keys, it) }?.fontType ?: 0
        // Looked up whenever it is painted, so it follows a change of the colour scheme.
        val colour = JBColor.lazy {
            SyntaxColours.schemeForChat()?.let { SyntaxColours.attributesOf(keys, it) }?.foregroundColor ?: PLAIN
        }
        return textStyle(colour).apply {
            StyleConstants.setBold(this, fontType and Font.BOLD != 0)
            StyleConstants.setItalic(this, fontType and Font.ITALIC != 0)
        }
    }

    private fun textStyle(colour: Color) = SimpleAttributeSet().apply {
        StyleConstants.setForeground(this, colour)
        StyleConstants.setFontFamily(this, "JetBrains Mono")
        StyleConstants.setFontSize(this, UIUtil.getLabelFont().size)
    }

    /** Fills the whole line, not just its text. */
    private class LineBackground(private val colour: Color) : Highlighter.HighlightPainter {
        override fun paint(g: Graphics, start: Int, end: Int, bounds: Shape, component: JTextComponent) {
            val line = component.modelToView2D(start)?.bounds ?: return
            g.color = colour
            g.fillRect(0, line.y, component.width, line.height)
        }
    }

    companion object {
        private const val BACKGROUND_STRENGTH = 0.2

        /** About 5,000 lines, which keep the background thread busy for a few seconds in the slowest languages. */
        private const val MAX_CODE_LENGTH = 200_000
        private val PLAIN: Color = JBColor.lazy { UIUtil.getLabelForeground() }
        private val SIGNS = mapOf(
            Kind.ADDED to ToolRenderers.SUCCESS_COLOR,
            Kind.REMOVED to ToolRenderers.FAIL_COLOR
        )
        private val BACKGROUNDS = SIGNS.mapValues { (_, sign) ->
            JBColor.lazy { ColorUtil.mix(NativeChatColors.CODE_BG, sign, BACKGROUND_STRENGTH) }
        }
    }
}
