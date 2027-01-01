package com.github.catatafishen.agentbridge.ui.markdown

/** A path from a drive or a network share, such as `C:\work\_build` or `\\server\share`. */
private const val WINDOWS_PATH = """(?<![\w\\])(?:[a-zA-Z]:|\\\\\w[\w.$-]*)\\\S*"""
private val ENDS_WITH_WINDOWS_PATH_REGEX = Regex("$WINDOWS_PATH$")

/**
 * A backslash escape (its character in group 1), or what is not one: a Windows path, or an HTML entity such as
 * `&nbsp;`, `&#160;` or `&#x00A0;` (group 2). The backslash in `me\.config` is no escape either.
 */
private val ESCAPE_OR_ENTITY_REGEX: Regex = run {
    val escape = """\\(?!(?<=\w\\)\.\w)([!-/:-@\[-`{-~])"""
    val entity = """(&(?:[a-zA-Z]{2,8}|#\d{1,6}|#x[0-9a-fA-F]{1,6});)"""
    Regex("$WINDOWS_PATH|$escape|$entity")
}

private val BACKSLASH_ESCAPE_REGEX = Regex("""\\([!-/:-@\[-`{-~])""")

internal fun escapeHtml(text: String): String = text
    .replace("&", "&amp;").replace("<", "&lt;")
    .replace(">", "&gt;").replace("\"", "&quot;")

/** For a single-quoted attribute value, which [escapeHtml] alone lets an apostrophe end early. */
internal fun escapeAttribute(text: String): String = escapeHtml(text).replace("'", "&#39;")

/** Escapes Markdown text, where `\*` stands for `*` and an HTML entity for its character. Code has neither. */
internal fun escapeText(markdown: String): String {
    val html = StringBuilder()
    var end = 0
    for (match in ESCAPE_OR_ENTITY_REGEX.findAll(markdown)) {
        html.append(escapeHtml(markdown.substring(end, match.range.first)))
        val (escaped, entity) = match.destructured
        html.append(entity.ifEmpty { escapeHtml(escaped.ifEmpty { match.value }) })
        end = match.range.last + 1
    }
    return html.append(escapeHtml(markdown.substring(end))).toString()
}

internal fun endsWithWindowsPath(text: CharSequence): Boolean = ENDS_WITH_WINDOWS_PATH_REGEX.containsMatchIn(text)

internal fun removeBackslashEscapes(markdown: String): String = BACKSLASH_ESCAPE_REGEX.replace(markdown, "$1")
