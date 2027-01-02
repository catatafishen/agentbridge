package com.github.catatafishen.agentbridge.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** The HTML [MarkdownRenderer] writes for each Markdown element that agents use. */
class MarkdownFormattingTest {

    private fun render(markdown: String): String =
        MarkdownRenderer.markdownToHtml(
            markdown,
            resolveFilePath = { if (it.startsWith("src/")) "/project/$it" else null },
            resolveFileReference = {
                when (it) {
                    "My File.md", "Foo.kt" -> "/project/$it" to null
                    "C:\\p\\Foo.kt:42" -> "C:/p/Foo.kt" to 42
                    else -> null
                }
            },
        )

    private fun renderLine(markdown: String): String = render(markdown).removeSurrounding("<p>", "</p>")

    @Test
    fun `every heading level is one level lower, down to the last`() {
        assertEquals(
            "<h2>a</h2><h3>b</h3><h4>c</h4><h5>d</h5><h6>e</h6><h6>f</h6>",
            render("# a\n## b\n### c\n#### d\n##### e\n###### f"),
        )
    }

    @Test
    fun `hashes without a title are text`() {
        assertEquals("<p>##</p>", render("##"))
    }

    @Test
    fun `bold, italic and struck out text can be combined with each other and with code`() {
        assertEquals("<em><b>both</b></em> and <b>after</b>", renderLine("***both*** and **after**"))
        assertEquals("<b>b <code>&#8239;c&#8239;</code> d</b>", renderLine("**b `c` d**"))
        assertEquals("<s>gone</s>", renderLine("~~gone~~"))
    }

    @Test
    fun `a single tilde is text`() {
        assertEquals("~5 and ~6~", renderLine("~5 and ~6~"))
    }

    @Test
    fun `underscores in names are not emphasis`() {
        assertEquals("__init__() and my_file_name", renderLine("__init__() and my_file_name"))
        assertEquals(
            "<a href='openfile:///project/src/__init__.py'>src/__init__.py</a> <em>it</em> <b>bold</b>",
            renderLine("src/__init__.py _it_ __bold__"),
        )
    }

    @Test
    fun `an escaped character is shown without its backslash, a Windows path keeps its own`() {
        assertEquals("*a* `b` # &lt; &amp;lt;", renderLine("\\*a\\* \\`b\\` \\# &lt; \\&lt;"))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "C:\\Users\\me\\.config", "D:\\work\\_build\\[id]", "\\\\server\\share", "me\\.config", "D:\\a\\<br>b"
        ]
    )
    fun `a Windows path keeps its backslashes`(path: String) {
        assertEquals(path, renderLine(path.replace("<br>", "\n")))
    }

    @Test
    fun `each line of a paragraph stays a line`() {
        assertEquals("<p>a<br>b<br>c<br>d</p><p>e</p>", render("a\nb  \nc\\\nd\n\ne"))
    }

    @Test
    fun `lists nest and mix`() {
        assertEquals(
            "<ul><li>a<ol><li>b<ul><li>c</li></ul></li><li>d</li></ol></li></ul>",
            render("- a\n  1. b\n     - c\n  2. d"),
        )
    }

    @Test
    fun `an item can have several paragraphs, lines and code`() {
        assertEquals(
            "<ul><li>a<br>b<p>c</p><pre><code data-lang=\"java\">int x;\n  y;\n</code></pre></li></ul>",
            render("- a\n  b\n\n  c\n  ```java\n  int x;\n    y;\n  ```"),
        )
    }

    @Test
    fun `a numbered list goes on counting after something between its items`() {
        assertEquals(
            "<ol><li>a</li></ol><pre><code>x\n</code></pre><ol start='2'><li>b</li></ol>",
            render("1. a\n```\nx\n```\n2. b"),
        )
    }

    @Test
    fun `a task has a checkbox`() {
        assertEquals(
            "<ul><li>☑ <b>done</b></li><li>☐ open</li><li>a [x]</li></ul>",
            render("- [x] **done**\n- [ ] open\n- a [x]"),
        )
    }

    @Test
    fun `quotes nest and hold lists and code`() {
        assertEquals(
            "<blockquote><p>a</p><blockquote><p>b</p></blockquote><ul><li>c</li></ul>" +
                "<pre><code>  d\n\ne\n</code></pre></blockquote>",
            render("> a\n>\n> > b\n>\n> - c\n>\n> ```\n>   d\n>\n> e\n> ```"),
        )
    }

    @Test
    fun `table columns are aligned and a cell can hold a pipe`() {
        assertEquals(
            "<table><tr><th>a</th><th style='text-align: center'>b</th><th style='text-align: right'>c</th></tr>" +
                "<tr><td>x|y</td><td style='text-align: center'><code>&#8239;p|q&#8239;</code></td>" +
                "<td style='text-align: right'></td></tr></table>",
            render("| a | b | c |\n|:--|:-:|--:|\n| x\\|y | `p\\|q` |"),
        )
    }

    @Test
    fun `a table row of dashes does not start another table`() {
        assertEquals(
            "<table><tr><th>a</th><th>b</th></tr><tr><td>x</td><td>y</td></tr><tr><td>-</td><td>-</td></tr></table>",
            render("| a | b |\n|---|---|\n| x | y |\n| - | - |"),
        )
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "> ", "- x\n  "])
    fun `a table right below text is a table`(prefix: String) {
        val continuation = prefix.substringAfterLast('\n')

        val html = render("${prefix}text\n$continuation| a | b |\n$continuation|---|---|\n$continuation| 1 | 2 |")

        assertTrue(
            html.contains("<table><tr><th>a</th><th>b</th></tr><tr><td>1</td><td>2</td></tr></table>"), html
        )
    }

    @Test
    fun `a longer fence shows the fences inside it`() {
        assertEquals(
            "<pre><code data-lang=\"markdown\">```java\nx\n```\n</code></pre>",
            render("````markdown\n```java\nx\n```\n````"),
        )
    }

    @Test
    fun `three backticks around a word are inline code and open no block`() {
        assertEquals(
            "<p><code>&#8239;word&#8239;</code></p><pre><code>// comment\n</code></pre>",
            render("```word```\n// comment"),
        )
    }

    @Test
    fun `a fence that is still open while the message streams is code already`() {
        assertEquals("<pre><code data-lang=\"kotlin\">val a\n</code></pre>", render("```kotlin title=x\nval a"))
        assertEquals("**open and `tick", renderLine("**open and `tick"))
    }

    @Test
    fun `only a complete code block in a language other than diff is highlighted`() {
        fun highlight(markdown: String) =
            MarkdownRenderer.markdownToHtml(markdown, highlightCode = { code, language -> "$language($code)" })

        assertEquals("<pre><code data-lang=\"java\">java(a\n b)\n</code></pre>", highlight("```Java\na\n b\n```"))
        assertEquals("<pre><code data-lang=\"java\">a\n</code></pre>", highlight("```java\na"))
        assertEquals("<pre><code data-lang=\"java\"></code></pre>", highlight("```java\n```"))
        assertEquals("<pre><code>a\n</code></pre>", highlight("```\na\n```"))
        assertEquals("<pre><code data-lang=\"diff\"> a\n</code></pre>", highlight("```diff\n a\n```"))
    }

    @Test
    fun `a code block that ends with a styled line has no empty line after it`() {
        assertEquals(
            "<pre><code data-lang=\"diff\"><span class=\"diff-add\">+b</span></code></pre>",
            render("```diff\n+b\n```"),
        )
    }

    @Test
    fun `changed lines of a diff have classes`() {
        assertEquals(
            "<pre><code data-lang=\"diff\"><span class=\"diff-del\">-a</span>\n" +
                "<span class=\"diff-add\">+b</span>\n c\n</code></pre>",
            render("```diff\n-a\n+b\n c\n```"),
        )
    }

    @Test
    fun `HTML in a message is text, but Markdown in it counts`() {
        assertEquals(
            "&lt;summary&gt;<b>b</b>&lt;/summary&gt;<br>&lt;script&gt;x()&lt;/script&gt;",
            renderLine("<summary>**b**</summary>\n<script>x()</script>"),
        )
        assertFalse(render("<img src='http://x.org/a.png'>\n\n`<b>`").contains(Regex("<(?:img|b)\\b")))
    }

    @Test
    fun `dollar signs are text`() {
        assertEquals("\$HOME and <b>b</b> \$5", renderLine("\$HOME and **b** \$5"))
    }

    @Test
    fun `a link can hold formatting, a title and references`() {
        assertEquals("<a href='https://a.b'>x <em>y</em></a>", renderLine("[x *y*](https://a.b \"title\")"))
        assertEquals("<a href='https://a.b'>https://a.b</a> &lt;T&gt;", renderLine("<https://a.b> <T>"))
        assertEquals("<p><a href='https://r.org'>ref</a></p>", render("[ref][r]\n\n[r]: https://r.org"))
    }

    @Test
    fun `a link to a file whose name has a space works`() {
        assertEquals("<a href='openfile:///project/My File.md'>notes</a>", renderLine("[notes](My File.md)"))
    }

    @Test
    fun `a link whose label names another file goes where the link says`() {
        assertEquals(
            "<a href='openfile:///project/src/Foo.kt'><code>&#8239;Foo.kt&#8239;</code></a>",
            renderLine("[`Foo.kt`](src/Foo.kt)"),
        )
    }

    @Test
    fun `a link to a line of a file on a Windows drive works`() {
        assertEquals("<a href='openfile://C:/p/Foo.kt:42'>x</a>", renderLine("[x](C:\\p\\Foo.kt:42)"))
    }

    @Test
    fun `a link definition that no link uses is not hidden`() {
        assertEquals(
            "<p><a href='https://a.b'>a</a></p><p>[2]: <a href='https://c.d'>https://c.d</a></p>",
            render("[a][1]\n\n[1]: https://a.b\n[2]: https://c.d"),
        )
    }

    @Test
    fun `a footnote or log line that looks like a link definition is not hidden`() {
        assertEquals(
            "<p>a[^1]</p><p>[^1]: <a href='https://f.org'>https://f.org</a></p><p>[main]: done</p>",
            render("a[^1]\n\n[^1]: https://f.org\n\n[main]: done"),
        )
    }

    @Test
    fun `nesting too deep to parse is shown as it was written`() {
        val markdown = ">".repeat(20_000)

        assertEquals("<pre><code>${"&gt;".repeat(20_000)}\n</code></pre>", render(markdown))
    }
}
