package com.github.catatafishen.agentbridge.ui.markdown

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class StyledCodeHtmlTest {

    private fun html(vararg parts: Pair<String, String>): String =
        StyledCodeHtml().apply { parts.forEach { (code, css) -> append(code, css) } }.toString()

    @Test
    fun `code is escaped, and only styled code gets an element`() {
        assertEquals("<span style='a;'>&lt;b&gt;</span> &amp;", html("<b>" to "a;", " &" to ""))
    }

    @Test
    fun `neighbours of the same style share an element`() {
        assertEquals("<span style='a;'>xy</span><span style='b;'>z</span>", html("x" to "a;", "y" to "a;", "z" to "b;"))
    }

    @Test
    fun `styled code over several lines gets an element per line that has text`() {
        assertEquals(
            "<span style='a;'>/*</span>\n\n<span style='a;'> */</span>\nx",
            html("/*\n\n */" to "a;", "\nx" to ""),
        )
    }
}
