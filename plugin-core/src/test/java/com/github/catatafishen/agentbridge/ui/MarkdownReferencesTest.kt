package com.github.catatafishen.agentbridge.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** How [MarkdownRenderer] turns the files, commits, web pages and images a message names into links and images. */
class MarkdownReferencesTest {

    private val files = mapOf(
        "shot.png" to "/project/shot.png",
        "/tmp/shots/page.png" to "/tmp/shots/page.png",
        "/home/o'brien/a.png" to "/home/o'brien/a.png",
        "src/Main.java" to "/project/src/Main.java",
    )

    private val askedToShow = mutableListOf<String>()

    private fun render(markdown: String, canShow: Boolean = true): String =
        MarkdownRenderer.markdownToHtml(
            markdown,
            resolveFileReference = { ref ->
                val name = ref.substringBefore(':')
                files[name]?.let { it to ref.substringAfter(':', "").toIntOrNull() }
            },
            resolveFilePath = { files[it] },
            isGitCommit = { it == "abc1234" },
            canShowImage = { askedToShow += it; canShow },
        ).removeSurrounding("<p>", "</p>")

    @Test
    fun `an image file that can be shown becomes an image that links to the file`() {
        assertEquals(
            "<a href='openfile:///tmp/shots/page.png'><img src='/tmp/shots/page.png' alt='The page'></a>",
            render("![The page](/tmp/shots/page.png)"),
        )
    }

    @Test
    fun `a relative path and a file url name the same image as its absolute path`() {
        render("![a](shot.png) ![b](file:///tmp/shots/page.png)")

        assertEquals(listOf("/project/shot.png", "/tmp/shots/page.png"), askedToShow)
    }

    @Test
    fun `an image that cannot be shown yet is a link without a stray exclamation mark`() {
        assertEquals(
            "<a href='openfile:///project/shot.png'>The page</a>",
            render("![The page](shot.png)", canShow = false),
        )
    }

    @Test
    fun `an image without a description is linked by its file name`() {
        assertEquals(
            "<a href='openfile:///tmp/shots/page.png'>page.png</a>",
            render("![](/tmp/shots/page.png)", canShow = false),
        )
    }

    @Test
    fun `an image on the web is only linked, never fetched`() {
        assertEquals(
            "<a href='https://example.com/a.png?q=1'>chart</a>",
            render("![chart](https://example.com/a.png?q=1)"),
        )
        assertEquals(emptyList<String>(), askedToShow)
    }

    @Test
    fun `an image that does not exist stays as it was written`() {
        assertEquals("![gone](missing.png)", render("![gone](missing.png)"))
        assertEquals(emptyList<String>(), askedToShow)
    }

    @Test
    fun `text around an image and inside bold text is kept`() {
        assertEquals(
            "Before <b>see <a href='openfile:///project/shot.png'>it</a></b> after!",
            render("Before **see ![it](shot.png)** after!", canShow = false),
        )
    }

    @Test
    fun `image syntax in inline code is shown as code`() {
        assertEquals("<code>&#8239;![a](shot.png)&#8239;</code>", render("`![a](shot.png)`"))
    }

    @Test
    fun `an apostrophe in a path or url does not end the attribute it is in`() {
        assertEquals(
            "<a href='openfile:///home/o&#39;brien/a.png'><img src='/home/o&#39;brien/a.png' alt='it&#39;s'></a>",
            render("![it's](/home/o'brien/a.png)"),
        )
        assertEquals(
            "<a href='https://x.org/&#39; onmouseover=&#39;f'>x</a>",
            render("[x](https://x.org/' onmouseover='f)"),
        )
    }

    @Test
    fun `a link to a file keeps its line, a link to a commit opens the commit`() {
        assertEquals("<a href='openfile:///project/src/Main.java:12'>Main</a>", render("[Main](src/Main.java:12)"))
        assertEquals("<a href='openfile:///project/src/Main.java:12'>src/Main.java:12</a>", render("`src/Main.java:12`"))
        assertEquals("<a href='openfile:///project/src/Main.java:12'>src/Main.java:12</a>", render("src/Main.java:12"))
        assertEquals("<a href='gitshow://abc1234'>fix</a>", render("[fix](abc1234)"))
    }

    @Test
    fun `a link that leads nowhere stays as it was written`() {
        assertEquals("[notes](&lt;missing&gt;)", render("[notes](<missing>)"))
    }
}
