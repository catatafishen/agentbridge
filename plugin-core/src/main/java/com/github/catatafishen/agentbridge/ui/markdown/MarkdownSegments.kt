package com.github.catatafishen.agentbridge.ui.markdown

/** A part of a message: Markdown, or one of the blocks agents write that Markdown has no syntax for. */
internal sealed interface MarkdownSegment {
    val text: String

    data class Markdown(override val text: String) : MarkdownSegment

    /** Code written without a fence, recognised by the comment it starts with. */
    data class UnfencedCode(override val text: String) : MarkdownSegment

    /** The content of a `<think>` or `<thinking>` element. */
    data class Thinking(override val text: String) : MarkdownSegment
}

/** Splits a message into [MarkdownSegment]s. Fenced code is left as it is, whatever it contains. */
internal class MarkdownSegmenter private constructor() {

    private val segments = mutableListOf<MarkdownSegment>()
    private val markdown = StringBuilder()
    private val prose = mutableListOf<String>()
    private val unfencedCode = mutableListOf<String>()
    private var fence: CodeFence? = null

    private fun addLine(line: String) {
        val openFence = fence?.takeUnless { it.isLeftBy(line) }
        val newFence = if (openFence == null) CodeFence.openedBy(line) else null
        when {
            openFence != null -> {
                markdown.appendLine(line)
                fence = openFence.takeUnless { it.isClosedBy(line) }
            }

            newFence != null -> {
                endUnfencedCode()
                endProse()
                markdown.appendLine(line)
                fence = newFence
            }

            unfencedCode.isNotEmpty() && !endsUnfencedCode(line) -> unfencedCode += line
            else -> addProseOrCode(line)
        }
    }

    private fun addProseOrCode(line: String) {
        fence = null
        endUnfencedCode()
        if (COMMENT_STARTS.any(line::startsWith)) {
            endProse()
            endMarkdown()
            unfencedCode += line
        } else {
            prose += line
        }
    }

    private fun finish(): List<MarkdownSegment> {
        endUnfencedCode()
        endProse()
        endMarkdown()
        return segments
    }

    private fun endUnfencedCode() {
        if (unfencedCode.isEmpty()) return
        segments += MarkdownSegment.UnfencedCode(unfencedCode.joinToString("\n"))
        unfencedCode.clear()
    }

    private fun endProse() {
        if (prose.isEmpty()) return
        val text = separateTables(prose).joinToString("\n", postfix = "\n")
        prose.clear()
        var end = 0
        for (match in THINK_ELEMENT_REGEX.findAll(text)) {
            addMarkdown(text.substring(end, match.range.first))
            endMarkdown()
            segments += MarkdownSegment.Thinking(match.groupValues[2].trim())
            end = match.range.last + 1
        }
        addMarkdown(text.substring(end))
    }

    private fun addMarkdown(text: String) {
        markdown.append(WRAPPER_TAG_LINE_REGEX.replace(text, ""))
    }

    private fun endMarkdown() {
        if (markdown.isNotBlank()) segments += MarkdownSegment.Markdown(markdown.toString())
        markdown.clear()
    }

    companion object {
        private val COMMENT_STARTS = listOf("//", "/*", "*/")
        private val THINK_ELEMENT_REGEX =
            Regex("""<(think|thinking)>(.*?)</\1>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val WRAPPER_TAG_LINE_REGEX =
            Regex("""(?im)^[ \t]*</?(?:task_result|commentary|example|code)>[ \t]*$\n?""")
        private val TABLE_SEPARATOR_REGEX = Regex("""\|?\s*:?-+:?\s*(?:\|\s*:?-+:?\s*)*\|?\s*""")
        private const val QUOTE_PREFIX = " \t>"
        private val HEADING_OR_RULE_REGEX = Regex("""#{1,6}\s+\S.*|-{3,}|\*{3,}|_{3,}""")

        fun split(text: String): List<MarkdownSegment> =
            MarkdownSegmenter().apply { text.lines().forEach(::addLine) }.finish()

        /** Adds the blank line that the parser needs between a line of text and a table, but agents leave out. */
        private fun separateTables(lines: List<String>): List<String> {
            val separated = mutableListOf<String>()
            var followsText = false
            var inTable = false
            for ((line, next) in lines.zip(lines.drop(1) + "")) {
                val isBlank = line.all { it in QUOTE_PREFIX }
                val isHeader = !inTable && '|' in line && isTableSeparator(next)
                if (isHeader && followsText) separated += line.takeWhile { it in QUOTE_PREFIX }
                separated += line
                inTable = !isBlank && (inTable || isHeader)
                followsText = !isBlank
            }
            return separated
        }

        private fun isTableSeparator(line: String): Boolean =
            '|' in line && TABLE_SEPARATOR_REGEX.matches(line.dropWhile { it in QUOTE_PREFIX })

        private fun endsUnfencedCode(line: String): Boolean {
            val content = line.trim()
            return content.isEmpty() || content.startsWith("> ") || HEADING_OR_RULE_REGEX.matches(content)
        }
    }
}

/** An open code fence: [marker] is the run of backticks or tildes that opened it. */
private class CodeFence(private val marker: String, private val inQuote: Boolean) {

    fun isClosedBy(line: String): Boolean {
        val content = if (inQuote) line.trim(' ', '\t', '>') else line.trim()
        return content.length >= marker.length && content.all { it == marker[0] }
    }

    /** A quote ends with the first line that has no `>`, and the code in it ends too. */
    fun isLeftBy(line: String): Boolean = inQuote && !line.trimStart().startsWith(">")

    companion object {
        private val OPENING_REGEX = Regex("""([\s>]*)(?:(?:[-*+]|\d{1,9}[.)])\s+)*(`{3,}|~{3,})(.*)""")

        /** Backticks with another backtick after them are inline code, not a fence. */
        fun openedBy(line: String): CodeFence? {
            val (prefix, marker, info) = OPENING_REGEX.matchEntire(line)?.destructured ?: return null
            return if (marker[0] == '`' && '`' in info) null else CodeFence(marker, '>' in prefix)
        }
    }
}
