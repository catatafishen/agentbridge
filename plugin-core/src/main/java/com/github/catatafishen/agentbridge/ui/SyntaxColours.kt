package com.github.catatafishen.agentbridge.ui

import com.intellij.openapi.application.NonBlockingReadAction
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
import java.util.concurrent.Executor

/** The colours the editor gives code before it has analysed it: keywords, strings, comments and numbers. */
internal object SyntaxColours {

    /** A piece of code up to [end] that starts where the previous one ends. */
    class Token(var end: Int, val keys: List<TextAttributesKey>)

    /** One at a time, so that opening a long conversation does not keep every core busy. */
    val BACKGROUND: Executor = AppExecutorUtil.createBoundedApplicationPoolExecutor("AgentBridge code colours", 1)

    /** Runs [task], which may call [tokenize], once it is submitted to [BACKGROUND]. */
    fun <T> inBackground(project: Project, task: () -> T): NonBlockingReadAction<T> =
        ReadAction.nonBlocking<T> { task() }.expireWhen(project::isDisposed)

    /**
     * The tokens of [code], or none when the IDE does not know the language of a file called [fileName].
     * TextMate grammars need about half a millisecond a line, so this belongs in the background.
     */
    fun tokenize(project: Project, fileName: String, code: String): List<Token> {
        val file = LightVirtualFile(fileName, code)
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

    /** The editor's colour scheme, or null while it is dark and the chat light, or the other way round. */
    fun schemeForChat(): EditorColorsScheme? = EditorColorsManager.getInstance().globalScheme
        .takeIf { ColorUtil.isDark(it.defaultBackground) == ColorUtil.isDark(NativeChatColors.CODE_BG) }

    fun attributesOf(keys: List<TextAttributesKey>, scheme: EditorColorsScheme): TextAttributes? =
        keys.mapNotNull(scheme::getAttributes).reduceOrNull(TextAttributes::merge)
}
