package com.github.catatafishen.agentbridge.ui.markdown

/** Builds the HTML of code whose parts have their own styles. Neighbours of the same style share one element. */
internal class StyledCodeHtml {

    private val html = StringBuilder()
    private val pending = StringBuilder()
    private var pendingCss = ""

    fun append(code: String, css: String) {
        if (css != pendingCss) flush()
        pendingCss = css
        pending.append(code)
    }

    /** Each line gets an element of its own, as Swing does not continue one on the next line of a `<pre>`. */
    private fun flush() {
        pending.lineSequence().forEachIndexed { i, line ->
            if (i > 0) html.append('\n')
            when {
                line.isBlank() || pendingCss.isEmpty() -> html.append(escapeHtml(line))
                else -> html.append("<span style='$pendingCss'>${escapeHtml(line)}</span>")
            }
        }
        pending.clear()
    }

    override fun toString(): String {
        flush()
        return html.toString()
    }
}
