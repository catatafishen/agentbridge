package com.github.catatafishen.agentbridge.ui

/**
 * The lines of an approval card's diff, each with its place in the file before or after the edit. The place is what
 * lets a line in the middle of a long comment or string get the right colours.
 */
internal class EditDiffLines private constructor(val lines: List<Line>, old: FileText, new: FileText) {

    /** The file before the edit, up to the last line that the diff shows as removed. */
    val oldCode = old.code.take(endOfLast { it == Kind.REMOVED })

    /** The file after the edit, up to the last other line that the diff shows. */
    val newCode = new.code.take(endOfLast { it != Kind.REMOVED })

    private fun endOfLast(isInFile: (Kind) -> Boolean): Int =
        lines.lastOrNull { isInFile(it.kind) && it.offset != null }
            ?.let { checkNotNull(it.offset) + it.text.length - 1 } ?: 0

    /** @param offset where the code of the line starts in [oldCode] or [newCode], or null when that is not known */
    class Line(val text: String, val kind: Kind, val offset: Int?)

    enum class Kind { ADDED, REMOVED, UNCHANGED, SKIPPED }

    private class FileText(text: String?) {
        /** One blank line for an empty file, which some diffs show and others leave out. */
        val lines = text?.split(LINE_BREAK).orEmpty()
        val code = lines.joinToString("\n")
        val offsets = lines.runningFold(0) { offset, line -> offset + line.length + 1 }

        /** The first line of the file that has not been matched to the diff yet. */
        var next = 0

        fun hasAt(start: Int, expected: List<String>): Boolean =
            start + expected.size <= lines.size && expected.indices.all { lines[start + it] == expected[it] }
    }

    companion object {
        private const val SKIPPED_MARK = '\u2026'
        private val LINE_BREAK = Regex("\\R")

        /** @param newText null when the file is not known, which leaves every line without an offset */
        fun of(diff: String, oldText: String?, newText: String?): EditDiffLines {
            val old = FileText(oldText)
            val new = FileText(newText)
            val result = mutableListOf<Line>()
            var hunk = mutableListOf<String>()
            // The diff ends with a line break.
            for (line in diff.lines().dropLastWhile { it.isEmpty() }) {
                if (line.startsWith(SKIPPED_MARK)) {
                    result += place(hunk, old, new)
                    result += Line(line, Kind.SKIPPED, null)
                    hunk = mutableListOf()
                } else {
                    hunk += line
                }
            }
            result += place(hunk, old, new)
            return EditDiffLines(result, old, new)
        }

        /** Both files have the same number of unchanged lines before the [hunk], counted from the previous one. */
        private fun place(hunk: List<String>, old: FileText, new: FileText): List<Line> {
            val before = hunk.filter { kindOf(it) != Kind.ADDED }.map { it.drop(1) }
            val after = hunk.filter { kindOf(it) != Kind.REMOVED }.map { it.drop(1) }
            val skipped = (0..new.lines.size - new.next).firstOrNull {
                new.hasAt(new.next + it, after) && old.hasAt(old.next + it, before)
            } ?: return hunk.map { Line(it, kindOf(it), null) }
            old.next += skipped
            new.next += skipped
            return hunk.map { line ->
                val kind = kindOf(line)
                val offset = if (kind == Kind.REMOVED) old.offsets[old.next] else new.offsets[new.next]
                if (kind != Kind.ADDED) old.next++
                if (kind != Kind.REMOVED) new.next++
                Line(line, kind, offset)
            }
        }

        private fun kindOf(line: String): Kind = when (line.firstOrNull()) {
            '+' -> Kind.ADDED
            '-' -> Kind.REMOVED
            else -> Kind.UNCHANGED
        }
    }
}
