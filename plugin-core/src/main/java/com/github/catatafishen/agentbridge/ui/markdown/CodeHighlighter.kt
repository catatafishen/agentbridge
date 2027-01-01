package com.github.catatafishen.agentbridge.ui.markdown

import com.github.catatafishen.agentbridge.ui.NativeChatColors
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorColorsScheme
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.fileTypes.SyntaxHighlighterFactory
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.ColorUtil
import com.intellij.util.concurrency.AppExecutorUtil
import java.awt.Font

/**
 * Colours the code blocks of one chat message as the editor does before it has analysed them: keywords, strings,
 * comments and numbers.
 *
 * Each block is split into tokens once, in the background, as TextMate grammars need about half a millisecond a line.
 * Only the tokens are kept, so a render after a change of the colour scheme uses the new colours.
 *
 * Confined to the EDT, apart from [tokenize].
 *
 * @param owner   work still in the background is dropped when it is disposed
 * @param onReady called on the EDT when another block can be shown in colour
 */
internal class CodeHighlighter(
    private val project: Project,
    private val owner: Disposable,
    private val onReady: () -> Unit
) {
    private class Token(var end: Int, val keys: List<TextAttributesKey>)

    /** Empty for a block that is not ready, or that the IDE has no colours for. */
    private val tokensOfBlocks = HashMap<Pair<String, String>, List<Token>>()

    /**
     * [code] as HTML, or null when it has to be shown plain: it is not ready, too long, or in a [language] the IDE
     * does not know. The first time a block is asked for, this starts preparing it.
     */
    fun toHtml(code: String, language: String): String? {
        val scheme = EditorColorsManager.getInstance().globalScheme
        if (code.length > MAX_LENGTH || !isReadableInChat(scheme)) return null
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
        ReadAction.nonBlocking<List<Token>> { tokenize(code, language) }
            .expireWith(owner)
            .expireWhen(project::isDisposed)
            .finishOnUiThread(ModalityState.any()) { tokens ->
                if (tokens.any { it.keys.isNotEmpty() }) {
                    tokensOfBlocks[language to code] = tokens
                    onReady()
                }
            }
            .submit(BACKGROUND)
    }

    private fun tokenize(code: String, language: String): List<Token> {
        val file = LightVirtualFile(fileNameFor(language), code)
        // Only a lookup by file, not by name, finds the languages that have just a TextMate grammar.
        val fileType = FileTypeManager.getInstance().getFileTypeByFile(file)
        val highlighter = SyntaxHighlighterFactory.getSyntaxHighlighter(fileType, project, file) ?: return emptyList()
        val lexer = highlighter.highlightingLexer
        val tokens = mutableListOf<Token>()
        lexer.start(code)
        while (true) {
            ProgressManager.checkCanceled()
            val type = lexer.tokenType ?: break
            val keys = highlighter.getTokenHighlights(type).asList()
            val last = tokens.lastOrNull()
            if (last?.keys == keys) last.end = lexer.tokenEnd else tokens += Token(lexer.tokenEnd, keys)
            lexer.advance()
        }
        return tokens
    }

    /** The chat's background follows the IDE theme, which can be light while the editor's is dark. */
    private fun isReadableInChat(scheme: EditorColorsScheme): Boolean =
        ColorUtil.isDark(scheme.defaultBackground) == ColorUtil.isDark(NativeChatColors.CODE_BG)

    private fun cssOf(keys: List<TextAttributesKey>, scheme: EditorColorsScheme): String {
        val attributes = keys.mapNotNull(scheme::getAttributes).reduceOrNull(TextAttributes::merge) ?: return ""
        return buildString {
            attributes.foregroundColor?.takeIf { it != scheme.defaultForeground }
                ?.let { append("color: ").append(ColorUtil.toHtmlColor(it)).append(';') }
            if (attributes.fontType and Font.BOLD != 0) append("font-weight: bold;")
            if (attributes.fontType and Font.ITALIC != 0) append("font-style: italic;")
        }
    }

    companion object {
        /** One at a time, so that opening a long conversation does not keep every core busy. */
        private val BACKGROUND = AppExecutorUtil.createBoundedApplicationPoolExecutor("AgentBridge code colours", 1)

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
