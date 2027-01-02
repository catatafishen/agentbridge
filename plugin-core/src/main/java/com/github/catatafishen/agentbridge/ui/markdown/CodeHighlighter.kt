package com.github.catatafishen.agentbridge.ui.markdown

import com.github.catatafishen.agentbridge.ui.SyntaxColours
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.editor.colors.EditorColorsScheme
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.project.Project
import com.intellij.ui.ColorUtil
import java.awt.Font

/**
 * Colours the code blocks of one chat message with [SyntaxColours].
 *
 * Each block is split into tokens once, in the background. Only the tokens are kept, so a render after a change of
 * the colour scheme uses the new colours.
 *
 * Confined to the EDT.
 *
 * @param owner   work still in the background is dropped when it is disposed
 * @param onReady called on the EDT when another block can be shown in colour
 */
internal class CodeHighlighter(
    private val project: Project,
    private val owner: Disposable,
    private val onReady: () -> Unit
) {
    /** Empty for a block that is not ready, or that the IDE has no colours for. */
    private val tokensOfBlocks = HashMap<Pair<String, String>, List<SyntaxColours.Token>>()

    /**
     * [code] as HTML, or null when it has to be shown plain: it is not ready, too long, or in a [language] the IDE
     * does not know. The first time a block is asked for, this starts preparing it.
     */
    fun toHtml(code: String, language: String): String? {
        if (code.length > MAX_LENGTH) return null
        val scheme = SyntaxColours.schemeForChat() ?: return null
        val tokens = tokensOfBlocks.getOrPut(language to code) {
            prepare(code, language)
            emptyList()
        }
        if (tokens.isEmpty()) return null
        val html = StyledCodeHtml()
        var start = 0
        for (token in tokens) {
            html.append(code.substring(start, token.end), cssOf(token.keys, scheme))
            start = token.end
        }
        return html.toString()
    }

    private fun prepare(code: String, language: String) {
        SyntaxColours.inBackground(project) { SyntaxColours.tokenize(project, fileNameFor(language), code) }
            .expireWith(owner)
            .finishOnUiThread(ModalityState.any()) { tokens ->
                if (tokens.any { it.keys.isNotEmpty() }) {
                    tokensOfBlocks[language to code] = tokens
                    onReady()
                }
            }
            .submit(SyntaxColours.BACKGROUND)
    }

    private fun cssOf(keys: List<TextAttributesKey>, scheme: EditorColorsScheme): String {
        val attributes = SyntaxColours.attributesOf(keys, scheme) ?: return ""
        return buildString {
            attributes.foregroundColor?.takeIf { it != scheme.defaultForeground }
                ?.let { append("color: ").append(ColorUtil.toHtmlColor(it)).append(';') }
            if (attributes.fontType and Font.BOLD != 0) append("font-weight: bold;")
            if (attributes.fontType and Font.ITALIC != 0) append("font-style: italic;")
        }
    }

    companion object {
        /** About 500 lines. Swing lays out every coloured word by itself, so longer code slows the chat down. */
        const val MAX_LENGTH = 20_000

        /** Names agents use for a language that are not the extension of its files. */
        private val EXTENSIONS = mapOf(
            "bash" to "sh", "shell" to "sh", "zsh" to "sh",
            "c#" to "cs", "csharp" to "cs",
            "c++" to "cpp",
            "golang" to "go",
            "javascript" to "js",
            "jsonc" to "json",
            "kotlin" to "kt",
            "markdown" to "md",
            "powershell" to "ps1", "pwsh" to "ps1",
            "python" to "py",
            "ruby" to "rb",
            "rust" to "rs",
            "typescript" to "ts"
        )
        private val FILE_NAMES = mapOf("dockerfile" to "Dockerfile", "makefile" to "Makefile")

        /** The name of a file with code in [language], by which the IDE recognises it. */
        fun fileNameFor(language: String): String =
            FILE_NAMES[language] ?: "code.${EXTENSIONS[language] ?: language}"
    }
}
