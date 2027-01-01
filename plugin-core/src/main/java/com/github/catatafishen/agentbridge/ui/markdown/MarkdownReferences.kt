package com.github.catatafishen.agentbridge.ui.markdown

/**
 * Turns the files, commits, web pages and images a message names into links and images.
 *
 * @param canShowImage see [com.github.catatafishen.agentbridge.ui.MarkdownRenderer.markdownToHtml]
 */
internal class MarkdownReferences(
    private val resolveFileReference: (String) -> Pair<String, Int?>?,
    private val resolveFilePath: (String) -> String?,
    private val isGitCommit: (String) -> Boolean,
    private val canShowImage: (String) -> Boolean
) {

    /** Where a link to [target] goes: a file, a commit or a web page; null when it is none of these. */
    fun href(target: String): String? {
        if (target.startsWith(OPEN_FILE) || target.startsWith(SHOW_COMMIT)) return target
        val resolved = resolve(target)
        return when {
            resolved != null -> {
                val line = if (resolved.second != null) LINE_SUFFIX_REGEX.find(target)?.value.orEmpty() else ""
                "$OPEN_FILE${resolved.first}$line"
            }

            GIT_SHA_REGEX.matches(target) && isGitCommit(target) -> "$SHOW_COMMIT$target"
            isWebUrl(target) -> target
            else -> null
        }
    }

    /** The image itself when the caller can show it, else a link to it; null when [target] leads nowhere. */
    fun image(alt: String, target: String): String? {
        val path = resolve(target)?.first
        if (path != null && canShowImage(path)) {
            return anchor("$OPEN_FILE$path", "<img src='${escapeAttribute(path)}' alt='${escapeAttribute(alt)}'>")
        }
        return href(target)?.let { anchor(it, escapeHtml(alt.ifBlank { target.substringAfterLast('/') })) }
    }

    fun inlineCode(code: String): String {
        val file = resolveFileReference(code)
        val html = unlinkedCode(code)
        return when {
            file != null -> anchor("$OPEN_FILE${file.first}${file.second?.let { ":$it" }.orEmpty()}", escapeHtml(code))
            GIT_SHA_REGEX.matches(code) && isGitCommit(code) -> anchor("$SHOW_COMMIT$code", html)
            else -> html
        }
    }

    /** Markdown text without formatting: escapes it, and links the URLs, files and commits it mentions. */
    fun text(markdown: String): String {
        val html = StringBuilder()
        var end = 0
        for (match in LOOSE_LINK_OR_URL_REGEX.findAll(markdown)) {
            html.append(linkFilesAndCommits(escapeText(markdown.substring(end, match.range.first))))
            html.append(looseLink(match) ?: linkFilesAndCommits(escapeText(match.value)))
            end = match.range.last + 1
        }
        return html.append(linkFilesAndCommits(escapeText(markdown.substring(end)))).toString()
    }

    private fun looseLink(match: MatchResult): String? {
        val (image, label, target, url) = match.destructured
        return when {
            url.isNotEmpty() -> anchor(url, escapeHtml(url))
            image.isNotEmpty() -> image(label, target.trim())
            else -> href(target.trim())?.let { anchor(it, escapeText(label)) }
        }
    }

    private fun linkFilesAndCommits(html: String): String {
        val withFiles = FILE_PATH_REGEX.replace(html) { match ->
            val parts = match.value.split(":")
            val line = parts.getOrNull(1)?.let { ":$it" }.orEmpty()
            resolveFilePath(parts[0])?.let { anchor("$OPEN_FILE$it$line", match.value) } ?: match.value
        }
        return BARE_GIT_SHA_REGEX.replace(withFiles) { match ->
            val sha = match.value
            if (isGitCommit(sha)) {
                "<a href='$SHOW_COMMIT$sha' class='git-commit-link' title='Show commit $sha'>$sha</a>"
            } else sha
        }
    }

    private fun resolve(target: String): Pair<String, Int?>? =
        resolveFileReference(target) ?: resolveFilePath(target.removePrefix("file://"))?.let { it to null }

    companion object {
        private const val OPEN_FILE = "openfile://"
        private const val SHOW_COMMIT = "gitshow://"

        private val FILE_PATH_REGEX: Regex = run {
            // Split into named parts so S5843 (regex complexity) analysis doesn't flag the combined form.
            val absolutePath = """/[\w.\-]+(?:/[\w.\-]+)*\.\w+"""
            val relativePath = """(?:\.\.?/)?[\w.\-]+(?:/[\w.\-]+)+\.\w+"""
            val lineCol = """(?::\d+(?:[:\-]\d+)?)?"""
            Regex("""(?<![:\w])(?:$absolutePath|$relativePath)$lineCol""")
        }
        private val LINE_SUFFIX_REGEX = Regex(""":\d.*$""")
        private val GIT_SHA_REGEX = Regex("""[0-9a-f]{7,40}""")
        private val BARE_GIT_SHA_REGEX = Regex("""\b[0-9a-f]{7,12}\b""")

        private val LOOSE_LINK_OR_URL_REGEX: Regex = run {
            // Markdown allows no space in a target, but agents link to files whose names have one.
            val linkWithSpaces = """(?<!\\)(!?)\[([^\[\]\\]*)]\(([^()\s]+ [^()\n]+)\)"""
            // The last character may not be sentence punctuation, so "see https://x.com." links only
            // "https://x.com". Punctuation inside the URL (paths, query strings) is still matched.
            val url = """(https?://[^\s<>\[\]()]*[^\s<>\[\]().,;:!?'"])"""
            Regex("$linkWithSpaces|$url")
        }

        fun isWebUrl(target: String): Boolean = target.startsWith("http://") || target.startsWith("https://")

        /** A narrow no-break space on each side keeps the span from leaving an empty box at the end of a line. */
        fun unlinkedCode(code: String): String = "<code>&#8239;${escapeHtml(code)}&#8239;</code>"

        fun anchor(href: String, contentHtml: String): String =
            "<a href='${escapeAttribute(href)}'>$contentHtml</a>"
    }
}
