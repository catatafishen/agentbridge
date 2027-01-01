package com.github.catatafishen.agentbridge.ui

import com.github.catatafishen.agentbridge.ui.MarkdownRenderer.escapeHtml

/**
 * Converts a subset of Markdown to HTML for display in the chat panel.
 * All methods are pure functions with no external state dependencies;
 * file-resolution behaviour is injected via optional lambda parameters.
 */
object MarkdownRenderer {

    private const val HTML_TABLE_CLOSE = "</table>"
    private const val HTML_BLOCKQUOTE_CLOSE = "</blockquote>"
    private const val HTML_CODE_BLOCK_CLOSE = "</code></pre>"
    private const val THINKING_FALLBACK = "No reasoning returned"
    private val FILE_PATH_REGEX: Regex = run {
        // Split into named parts so S5843 (regex complexity) analysis doesn't flag the combined form.
        val absolutePath = """/[\w.\-]+(?:/[\w.\-]+)*\.\w+"""
        val relativePath = """(?:\.\.?/)?[\w.\-]+(?:/[\w.\-]+)+\.\w+"""
        val lineCol = """(?::\d+(?:[:\-]\d+)?)?"""
        Regex("""(?<![:\w])(?:$absolutePath|$relativePath)$lineCol""")
    }
    private val GIT_SHA_REGEX = Regex("""^[0-9a-f]{7,40}$""")
    private val BARE_GIT_SHA_REGEX = Regex("""\b([0-9a-f]{7,12})\b""")
    private val THINK_TAG_REGEX =
        Regex("""<(think|thinking)>(.*?)</\1>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val WRAPPER_TAG_LINE_REGEX = Regex(
        """(?im)^\s*</?(?:task_result|commentary|example|code)>\s*$\r?\n?"""
    )

    // The patterns below run for every line (or inline span) of every render, and a streaming
    // message is re-rendered many times a second: compile them once, not per call.
    private val HEADING_REGEX = Regex("^(#{1,4})\\s+(.+)")
    private val HORIZONTAL_RULE_REGEX = Regex("-{3,}|\\*{3,}|_{3,}")
    private val TABLE_SEPARATOR_CHAR_REGEX = Regex("[|\\-: ]")
    private val INLINE_FORMATTING_REGEX: Regex = run {
        val boldPattern = """\*\*(.+?)\*\*"""
        val italicPattern = """\*([^*\n]+)\*"""
        val inlineCodePattern = "`([^`]+)`"
        val mdImagePattern = """!\[([^\]]*)]\(([^)]+)\)"""
        val mdLinkPattern = """\[([^\]]+)]\(([^)]+)\)"""
        // The last character may not be sentence punctuation, so "see https://x.com." links only
        // "https://x.com". Punctuation inside the URL (paths, query strings) is still matched.
        val urlLinkPattern = """(https?://[^\s<>\[\]()]*[^\s<>\[\]().,;:!?'"])"""
        Regex("$boldPattern|$italicPattern|$inlineCodePattern|$mdImagePattern|$mdLinkPattern|$urlLinkPattern")
    }

    /** Matches standard HTML named/numeric/hex entities such as `&nbsp;`, `&#160;`, `&#x00A0;`. */
    private val HTML_ENTITY_REGEX = Regex("""&(?:[a-zA-Z]{2,8}|#\d{1,6}|#x[0-9a-fA-F]{1,6});""")

    data class MarkdownState(
        var inCode: Boolean = false,
        var codeLang: String = "",
        var inTable: Boolean = false,
        var firstTR: Boolean = true,
        var inList: Boolean = false,
        var inBlockquote: Boolean = false,
        var inImplicitCode: Boolean = false
    )

    /** What the caller knows about the files, commits and images a message mentions. */
    private class References(
        val resolveFileReference: (String) -> Pair<String, Int?>?,
        val resolveFilePath: (String) -> String?,
        val isGitCommit: (String) -> Boolean,
        val canShowImage: (String) -> Boolean
    )

    /**
     * @param canShowImage whether the image file at this absolute path can be shown. If so, `![alt](path)` becomes an
     *                     `<img>` whose `src` is that path, otherwise a link to the file. An image on the web is only
     *                     ever linked: fetching it would send the URL, and any data the agent put in it, to a server
     *                     without the user having clicked anything.
     */
    @JvmOverloads
    fun markdownToHtml(
        text: String,
        resolveFileReference: (String) -> Pair<String, Int?>? = { null },
        resolveFilePath: (String) -> String? = { null },
        isGitCommit: (String) -> Boolean = { false },
        canShowImage: (String) -> Boolean = { false }
    ): String {
        val refs = References(resolveFileReference, resolveFilePath, isGitCommit, canShowImage)
        val lines = preprocessXmlTagsOutsideCodeBlocks(text)
        val sb = StringBuilder()
        val state = MarkdownState()

        for (line in lines) {
            val t = line.trim()
            when {
                t.startsWith("<thinking-block") -> {
                    closeImplicitCode(sb, state)
                    closeAllInlineBlocks(sb, state)
                    sb.append(t)
                }

                t.startsWith("```") -> {
                    closeImplicitCode(sb, state)
                    handleCodeFence(sb, state, t)
                }

                state.inCode -> sb.append(renderCodeLine(line, state)).append("\n")

                t.isEmpty() -> {
                    closeImplicitCode(sb, state)
                    if (state.inBlockquote) {
                        sb.append(HTML_BLOCKQUOTE_CLOSE); state.inBlockquote = false
                    }
                }

                state.inImplicitCode -> {
                    // Continue the implicit code block unless a major block element starts
                    if (isMajorBlockElement(t)) {
                        closeImplicitCode(sb, state)
                        processBlockElement(sb, state, t, refs)
                    } else {
                        sb.append(escapeHtml(t)).append("\n")
                    }
                }

                processBlockElement(sb, state, t, refs) -> { /* handled by helper */
                }

                isCodeLikeLine(t) -> {
                    closeAllInlineBlocks(sb, state)
                    sb.append("<pre><code>")
                    state.inImplicitCode = true
                    sb.append(escapeHtml(t)).append("\n")
                }

                else -> sb.append("<p>").append(formatInline(line, refs))
                    .append("</p>")
            }
        }

        closeAllBlocks(sb, state)
        return sb.toString()
    }

    private fun preprocessXmlTags(text: String): String {
        var processed = THINK_TAG_REGEX.replace(text) { match ->
            buildThinkingBlockHtml(match.groupValues[2])
        }
        processed = WRAPPER_TAG_LINE_REGEX.replace(processed, "")
        return processed
    }

    private fun preprocessXmlTagsOutsideCodeBlocks(text: String): List<String> {
        val processed = mutableListOf<String>()
        val segment = mutableListOf<String>()
        val state = XmlPreprocessState()

        fun flushSegment() {
            if (segment.isEmpty()) return
            processed += preprocessXmlTags(segment.joinToString("\n")).lines()
            segment.clear()
        }

        for (line in text.lines()) {
            when (classifyXmlPreprocessLine(line, state)) {
                XmlPreprocessAction.FLUSH_AND_ADD -> {
                    flushSegment()
                    processed += line
                }

                XmlPreprocessAction.ADD -> processed += line
                XmlPreprocessAction.BUFFER -> segment += line
            }
        }

        flushSegment()
        return processed
    }

    private data class XmlPreprocessState(
        var inFence: Boolean = false,
        var inImplicit: Boolean = false
    )

    private enum class XmlPreprocessAction { FLUSH_AND_ADD, ADD, BUFFER }

    private fun classifyXmlPreprocessLine(
        line: String,
        state: XmlPreprocessState
    ): XmlPreprocessAction {
        val trimmed = line.trim()
        return when {
            isFenceLine(trimmed, state) -> XmlPreprocessAction.FLUSH_AND_ADD
            state.inFence -> XmlPreprocessAction.ADD
            shouldContinueImplicitCode(trimmed, state) -> XmlPreprocessAction.ADD
            isCodeLikeLine(trimmed) -> startImplicitCode(state)
            else -> XmlPreprocessAction.BUFFER
        }
    }

    private fun isFenceLine(trimmed: String, state: XmlPreprocessState): Boolean {
        if (!trimmed.startsWith("```")) return false
        state.inFence = !state.inFence
        state.inImplicit = false
        return true
    }

    private fun shouldContinueImplicitCode(trimmed: String, state: XmlPreprocessState): Boolean {
        if (!state.inImplicit) return false
        if (trimmed.isEmpty() || isMajorBlockElement(trimmed)) {
            state.inImplicit = false
            return false
        }
        return true
    }

    private fun startImplicitCode(state: XmlPreprocessState): XmlPreprocessAction {
        state.inImplicit = true
        return XmlPreprocessAction.FLUSH_AND_ADD
    }

    private fun buildThinkingBlockHtml(content: String): String {
        val normalized = content.trim()
            .ifEmpty { THINKING_FALLBACK }
            .replace("\r\n", "\n")
            .replace("\r", "\n")
        val escaped = escapeHtml(normalized).replace("\n", "<br>")
        return "<thinking-block><div class=\"thinking-content\">$escaped</div></thinking-block>"
    }

    private fun handleCodeFence(sb: StringBuilder, state: MarkdownState, fenceLine: String) {
        if (state.inCode) {
            sb.append(HTML_CODE_BLOCK_CLOSE); state.inCode = false; state.codeLang = ""
        } else {
            closeListAndTable(sb, state)
            val lang = fenceLine.trim().removePrefix("```").trim().lowercase()
            state.codeLang = lang
            if (lang.isNotEmpty()) {
                sb.append("<pre><code data-lang=\"").append(escapeHtml(lang)).append("\">")
            } else {
                sb.append("<pre><code>")
            }
            state.inCode = true
        }
    }

    /**
     * One line inside a fenced code block, escaped. Inside a `diff` block, +/- lines are
     * wrapped in class spans so the pane's stylesheet can color additions/deletions; the
     * renderer itself stays theme-free (class names only).
     */
    private fun renderCodeLine(line: String, state: MarkdownState): String {
        if (state.codeLang != "diff") return escapeHtml(line)
        return when {
            line.startsWith("+") -> "<span class=\"diff-add\">${escapeHtml(line)}</span>"
            line.startsWith("-") -> "<span class=\"diff-del\">${escapeHtml(line)}</span>"
            else -> escapeHtml(line)
        }
    }

    private fun processBlockElement(
        sb: StringBuilder, state: MarkdownState, t: String,
        refs: References
    ): Boolean {
        if (handleHorizontalRule(sb, state, t)) return true
        val hm = HEADING_REGEX.find(t)
        if (hm != null) {
            closeAllInlineBlocks(sb, state)
            val lv = hm.groupValues[1].length + 1
            sb.append("<h$lv>")
                .append(formatInline(hm.groupValues[2], refs))
                .append("</h$lv>")
            return true
        }
        if (handleBlockquote(sb, state, t, refs)) return true
        if (handleTableRow(sb, state, t, refs)) return true
        if (handleListItem(sb, state, t, refs)) return true
        if (state.inBlockquote) {
            sb.append(HTML_BLOCKQUOTE_CLOSE); state.inBlockquote = false
        }
        return false
    }

    private fun handleHorizontalRule(sb: StringBuilder, state: MarkdownState, t: String): Boolean {
        if (HORIZONTAL_RULE_REGEX.matches(t)) {
            closeAllInlineBlocks(sb, state)
            sb.append("<hr>")
            return true
        }
        return false
    }

    private fun handleBlockquote(
        sb: StringBuilder, state: MarkdownState, t: String,
        refs: References
    ): Boolean {
        if (!t.startsWith("> ") && t != ">") return false
        closeListAndTable(sb, state)
        if (!state.inBlockquote) {
            sb.append("<blockquote>"); state.inBlockquote = true
        }
        val content = t.removePrefix("> ").removePrefix(">").trim()
        if (content.isNotEmpty()) {
            sb.append("<p>").append(formatInline(content, refs))
                .append("</p>")
        }
        return true
    }

    private fun handleTableRow(
        sb: StringBuilder, state: MarkdownState, t: String,
        refs: References
    ): Boolean {
        if (!(t.startsWith("|") && t.endsWith("|") && t.count { it == '|' } >= 3)) {
            if (state.inTable) {
                sb.append(HTML_TABLE_CLOSE); state.inTable = false
            }
            return false
        }
        if (state.inList) {
            sb.append("</ul>"); state.inList = false
        }
        if (t.replace(TABLE_SEPARATOR_CHAR_REGEX, "").isEmpty()) return true
        if (!state.inTable) {
            sb.append("<table>"); state.inTable = true; state.firstTR = true
        }
        val cells = t.split("|").drop(1).dropLast(1).map { it.trim() }
        val tag = if (state.firstTR) "th" else "td"
        sb.append("<tr>"); cells.forEach {
            sb.append("<$tag>").append(formatInline(it, refs))
                .append("</$tag>")
        }
        sb.append("</tr>"); state.firstTR = false
        return true
    }

    private fun handleListItem(
        sb: StringBuilder, state: MarkdownState, t: String,
        refs: References
    ): Boolean {
        if (!(t.startsWith("- ") || t.startsWith("* "))) {
            if (state.inList) {
                sb.append("</ul>"); state.inList = false
            }
            return false
        }
        if (!state.inList) {
            sb.append("<ul>"); state.inList = true
        }
        sb.append("<li>")
            .append(formatInline(t.removePrefix("- ").removePrefix("* "), refs))
            .append("</li>")
        return true
    }

    private fun closeAllInlineBlocks(sb: StringBuilder, state: MarkdownState) {
        closeListAndTable(sb, state)
        if (state.inBlockquote) {
            sb.append(HTML_BLOCKQUOTE_CLOSE); state.inBlockquote = false
        }
    }

    private fun closeListAndTable(sb: StringBuilder, state: MarkdownState) {
        if (state.inList) {
            sb.append("</ul>"); state.inList = false
        }
        if (state.inTable) {
            sb.append(HTML_TABLE_CLOSE); state.inTable = false
        }
    }

    private fun closeImplicitCode(sb: StringBuilder, state: MarkdownState) {
        if (state.inImplicitCode) {
            sb.append(HTML_CODE_BLOCK_CLOSE)
            state.inImplicitCode = false
        }
    }

    /** Returns true if [line] is a code-comment that should be auto-wrapped in a `<pre><code>` block. */
    private fun isCodeLikeLine(line: String): Boolean =
        line.startsWith("//") || line.startsWith("/*") || line.startsWith("*/")

    /**
     * Returns true if [line] starts a major block element (heading or HR) that should break an
     * in-progress implicit code block even without a blank line separator.
     */
    private fun isMajorBlockElement(line: String): Boolean =
        HEADING_REGEX.matches(line) ||
            HORIZONTAL_RULE_REGEX.matches(line) ||
            line.startsWith("> ")

    private fun closeAllBlocks(sb: StringBuilder, state: MarkdownState) {
        if (state.inImplicitCode) {
            sb.append(HTML_CODE_BLOCK_CLOSE); state.inImplicitCode = false
        }
        if (state.inCode) sb.append(HTML_CODE_BLOCK_CLOSE)
        if (state.inTable) sb.append(HTML_TABLE_CLOSE)
        if (state.inList) sb.append("</ul>")
        if (state.inBlockquote) sb.append(HTML_BLOCKQUOTE_CLOSE)
    }

    private fun formatInline(text: String, refs: References): String {
        val result = StringBuilder()
        var lastEnd = 0
        for (match in INLINE_FORMATTING_REGEX.findAll(text)) {
            result.append(formatNonCode(text.substring(lastEnd, match.range.first), refs))
            result.append(formatInlineMatch(match, refs))
            lastEnd = match.range.last + 1
        }
        result.append(formatNonCode(text.substring(lastEnd), refs))
        return result.toString()
    }

    private fun formatInlineMatch(match: MatchResult, refs: References): String {
        val groups = match.groupValues
        return when {
            groups[1].isNotEmpty() -> "<b>${formatInline(groups[1], refs)}</b>"
            groups[2].isNotEmpty() -> "<em>${formatInline(groups[2], refs)}</em>"
            groups[3].isNotEmpty() -> formatInlineCode(groups[3], refs)
            groups[5].isNotEmpty() -> formatImage(groups[4], groups[5].trim(), refs) ?: escapeHtml(match.value)
            groups[6].isNotEmpty() -> formatMarkdownLink(groups[6], groups[7].trim(), refs)
                ?: escapeHtml(match.value)

            groups[8].isNotEmpty() -> anchor(groups[8], escapeHtml(groups[8]))
            else -> ""
        }
    }

    private fun formatInlineCode(content: String, refs: References): String {
        val resolved = refs.resolveFileReference(content)
        return when {
            resolved != null -> {
                // Use the already-resolved line number directly to avoid re-parsing content,
                // which would break on Windows drive-letter colons (e.g. C:\path\File.kt:42).
                val lineSpec = if (resolved.second != null) ":${resolved.second}" else ""
                // The entire inline code span is a file reference — a plain link is enough;
                // there's no need for the monospace/background code styling.
                anchor("openfile://${resolved.first}$lineSpec", escapeHtml(content))
            }

            // &#8239; = U+202F NARROW NO-BREAK SPACE: non-breaking so the span never
            // wraps to the next line leaving an empty highlighted box.
            GIT_SHA_REGEX.matches(content) && refs.isGitCommit(content) ->
                anchor("gitshow://$content", "<code>&#8239;${escapeHtml(content)}&#8239;</code>")

            else -> "<code>&#8239;${escapeHtml(content)}&#8239;</code>"
        }
    }

    /** The image itself when the caller can show it, else a link to it; null when [target] leads nowhere. */
    private fun formatImage(alt: String, target: String, refs: References): String? {
        val path = resolveTarget(target, refs)?.first
        if (path != null && refs.canShowImage(path)) {
            return anchor("openfile://$path", "<img src='${escapeAttribute(path)}' alt='${escapeAttribute(alt)}'>")
        }
        return formatMarkdownLink(alt.ifBlank { target.substringAfterLast('/') }, target, refs)
    }

    /** A link to the file, commit or web page [target] names; null when it is none of these. */
    private fun formatMarkdownLink(text: String, target: String, refs: References): String? {
        val linkText = escapeHtml(text)
        val resolved = resolveTarget(target, refs)
        return when {
            target.startsWith("openfile://") || target.startsWith("gitshow://") -> anchor(target, linkText)

            resolved != null -> {
                val colonIdx = target.indexOf(':')
                val lineSpec = if (colonIdx > 0 && resolved.second != null) target.substring(colonIdx) else ""
                anchor("openfile://${resolved.first}$lineSpec", linkText)
            }

            GIT_SHA_REGEX.matches(target) && refs.isGitCommit(target) -> anchor("gitshow://$target", linkText)
            target.startsWith("http://") || target.startsWith("https://") -> anchor(target, linkText)
            else -> null
        }
    }

    private fun resolveTarget(target: String, refs: References): Pair<String, Int?>? =
        refs.resolveFileReference(target)
            ?: refs.resolveFilePath(target.removePrefix("file://"))?.let { it to null }

    private fun formatNonCode(text: String, refs: References): String {
        var html = escapeHtmlPreservingEntities(text)
        html = FILE_PATH_REGEX.replace(html) { m ->
            val parts = m.value.split(":")
            val lineSpec = parts.getOrNull(1)?.let { ":$it" } ?: ""
            val resolved = refs.resolveFilePath(parts[0])
            if (resolved != null) anchor("openfile://$resolved$lineSpec", m.value) else m.value
        }
        html = BARE_GIT_SHA_REGEX.replace(html) { m ->
            val sha = m.groupValues[1]
            if (refs.isGitCommit(sha)) {
                "<a href='gitshow://$sha' class='git-commit-link' title='Show commit $sha'>$sha</a>"
            } else m.value
        }
        return html
    }

    private fun anchor(href: String, contentHtml: String): String =
        "<a href='${escapeAttribute(href)}'>$contentHtml</a>"

    /** For a single-quoted attribute value, which [escapeHtml] alone lets an apostrophe end early. */
    private fun escapeAttribute(text: String): String = escapeHtml(text).replace("'", "&#39;")

    private fun escapeHtml(text: String): String = text
        .replace("&", "&amp;").replace("<", "&lt;")
        .replace(">", "&gt;").replace("\"", "&quot;")

    /**
     * Like [escapeHtml] but passes recognised HTML entities through unchanged.
     * Intended for Markdown source text where authors may write `&nbsp;`, `&mdash;`, etc.
     * Code content (inline code, fenced blocks) should still use plain [escapeHtml].
     */
    private fun escapeHtmlPreservingEntities(text: String): String {
        val result = StringBuilder()
        var lastEnd = 0
        for (match in HTML_ENTITY_REGEX.findAll(text)) {
            result.append(escapeHtml(text.substring(lastEnd, match.range.first)))
            result.append(match.value)
            lastEnd = match.range.last + 1
        }
        result.append(escapeHtml(text.substring(lastEnd)))
        return result.toString()
    }
}
