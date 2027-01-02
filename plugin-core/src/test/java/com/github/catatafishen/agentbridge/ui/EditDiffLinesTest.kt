package com.github.catatafishen.agentbridge.ui

import com.github.catatafishen.agentbridge.psi.tools.file.EditPreviewBuilder
import com.github.catatafishen.agentbridge.ui.EditDiffLines.Kind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class EditDiffLinesTest {

    private val original = (1..60).map { "line ${it % 7}" }

    @Test
    fun `every line is found in the file it belongs to`() {
        val edited = original.toMutableList()
        edited[50] = "changed"
        edited.add(20, "added")
        edited.removeAt(5)

        val diff = diffOf(original, edited)

        assertEquals(setOf(5, 50), linesOf(diff, Kind.REMOVED, diff.oldCode))
        assertEquals(setOf(19, 50), linesOf(diff, Kind.ADDED, diff.newCode))
        assertOffsetsPointAtTheCode(diff)
    }

    @Test
    fun `repeated edits are found one after the other`() {
        val before = List(10) { listOf("a", "b", "c", "d", "x", "e", "f", "g", "h") }.flatten()

        val diff = diffOf(before, before.map { if (it == "x") "y" else it })

        assertEquals((0 until 10).map { it * 9 + 4 }.toSet(), linesOf(diff, Kind.ADDED, diff.newCode))
        assertOffsetsPointAtTheCode(diff)
    }

    @Test
    fun `windows line breaks do not shift the offsets`() {
        val diff = EditDiffLines.of(" a\n-b\n+c\n", "a\r\nb\r\n", "a\r\nc\r\n")

        assertEquals(listOf(0, 2, 2), diff.lines.map { it.offset })
        assertOffsetsPointAtTheCode(diff)
    }

    @Test
    fun `only the code up to the last shown line is kept`() {
        val edited = original.toMutableList().also { it.add(20, "added") }

        val diff = diffOf(original, edited)

        assertEquals("", diff.oldCode)
        assertEquals(edited.take(24).joinToString("\n"), diff.newCode)
    }

    @Test
    fun `a new file has only added lines`() {
        val diff = EditDiffLines.of("+a\n+\n+b\n", null, "a\n\nb")

        assertEquals(listOf(0, 2, 3), diff.lines.map { it.offset })
        assertTrue(diff.lines.all { it.kind == Kind.ADDED })
    }

    @Test
    fun `an empty file may be shown as one blank line or as none`() {
        assertEquals(listOf(0, 0), EditDiffLines.of("-\n+a\n", "", "a").lines.map { it.offset })
        assertEquals(listOf(0), EditDiffLines.of("+a\n", "", "a").lines.map { it.offset })
        assertEquals(listOf(0), EditDiffLines.of("-a\n", "a", "").lines.map { it.offset })
    }

    @Test
    fun `lines have no place when the texts are missing or do not fit the diff`() {
        val diffText = "\u2026\n a\n+b\n\u2026 3 more lines\n"

        for (diff in listOf(EditDiffLines.of(diffText, null, null), EditDiffLines.of(diffText, "q", "r"))) {
            assertEquals(listOf(Kind.SKIPPED, Kind.UNCHANGED, Kind.ADDED, Kind.SKIPPED), diff.lines.map { it.kind })
            diff.lines.forEach { assertNull(it.offset) }
        }
    }

    private fun diffOf(before: List<String>, after: List<String>): EditDiffLines {
        val old = before.joinToString("\n")
        val new = after.joinToString("\n")
        return EditDiffLines.of(EditPreviewBuilder.boundedDiff(old, new).orEmpty(), old, new)
    }

    private fun linesOf(diff: EditDiffLines, kind: Kind, code: String): Set<Int> =
        diff.lines.filter { it.kind == kind }.mapNotNull { it.offset }
            .map { offset -> code.take(offset).count { it == '\n' } }.toSet()

    private fun assertOffsetsPointAtTheCode(diff: EditDiffLines) {
        for (line in diff.lines.filter { it.kind != Kind.SKIPPED }) {
            val code = if (line.kind == Kind.REMOVED) diff.oldCode else diff.newCode
            val offset = checkNotNull(line.offset) { "no place for '${line.text}'" }
            assertEquals(line.text.drop(1), code.substring(offset).substringBefore('\n'))
        }
    }
}
