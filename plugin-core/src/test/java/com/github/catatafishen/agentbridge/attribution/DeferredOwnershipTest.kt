package com.github.catatafishen.agentbridge.attribution

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DeferredOwnershipTest {

    private val turn1 = LineOwner("turn-1", 1L)
    private val turn2 = LineOwner("turn-2", 2L)

    /** Ownership of a three-line file whose middle line belongs to [turn1]. */
    private fun middleLineOwned(): LineOwnership =
        LineOwnership.empty(3).also { it.claimRange(1, 1, turn1) }

    private fun owners(model: LineOwnership?): List<String?> =
        (0 until model!!.lineCount).map { model.ownerAt(it)?.turnId }

    /** Replaces line [line] of a document with [lineCount] lines by [newLines]. */
    private fun replaceLine(line: Int, newLines: List<String>, owner: LineOwner?, lineCount: Int) =
        LineEdit(line, listOf("old"), newLines, owner, lineCount)

    // ── LineEdit.applyTo ─────────────────────────────────────────────────────

    @Test
    fun `a user edit on an untracked file stays untracked`() {
        assertNull(replaceLine(0, listOf("new"), owner = null, lineCount = 3).applyTo(null))
    }

    @Test
    fun `an agent edit starts tracking an untracked file`() {
        val model = replaceLine(1, listOf("new"), turn1, lineCount = 3).applyTo(null)

        assertEquals(listOf(null, "turn-1", null), owners(model))
    }

    @Test
    fun `an edit is applied to the tracked model in place`() {
        val model = middleLineOwned()

        val result = replaceLine(0, listOf("new", "extra"), owner = null, lineCount = 3).applyTo(model)

        assertSame(model, result)
        assertEquals(listOf(null, null, "turn-1", null), owners(result))
    }

    @Test
    fun `a model that drifted from the document is dropped by a user edit`() {
        assertNull(replaceLine(0, listOf("new"), owner = null, lineCount = 7).applyTo(middleLineOwned()))
    }

    @Test
    fun `a model that drifted from the document is restarted by an agent edit`() {
        val result = replaceLine(0, listOf("new"), turn2, lineCount = 2).applyTo(middleLineOwned())

        assertEquals(listOf("turn-2", null), owners(result))
    }

    // ── DeferredOwnership ────────────────────────────────────────────────────

    @Test
    fun `changes that arrive during the restore are replayed in order on the restored ownership`() {
        val deferred = DeferredOwnership()
        // A user inserts a line above the owned one, then the agent rewrites the (now) last line.
        assertTrue(deferred.enqueue(replaceLine(0, listOf("old", "inserted"), owner = null, lineCount = 3)))
        assertTrue(deferred.enqueue(replaceLine(3, listOf("rewritten"), turn2, lineCount = 4)))

        var published: LineOwnership? = null
        val changed = deferred.finish(middleLineOwned()) { published = it }

        assertTrue(changed)
        assertEquals(listOf(null, null, "turn-1", "turn-2"), owners(published))
    }

    @Test
    fun `a restore with no changes in between publishes the stored ownership unchanged`() {
        val restored = middleLineOwned()
        var published: LineOwnership? = null

        val changed = DeferredOwnership().finish(restored) { published = it }

        assertFalse(changed)
        assertSame(restored, published)
    }

    @Test
    fun `nothing stored and only user changes publishes no ownership`() {
        val deferred = DeferredOwnership()
        deferred.enqueue(replaceLine(0, listOf("new"), owner = null, lineCount = 3))
        var published: LineOwnership? = middleLineOwned()

        deferred.finish(null) { published = it }

        assertNull(published)
    }

    @Test
    fun `nothing stored but an agent change during the restore starts tracking`() {
        val deferred = DeferredOwnership()
        deferred.enqueue(replaceLine(2, listOf("new"), turn1, lineCount = 3))
        var published: LineOwnership? = null

        deferred.finish(null) { published = it }

        assertEquals(listOf(null, null, "turn-1"), owners(published))
    }

    @Test
    fun `a change after the restore finished is left to the caller`() {
        val deferred = DeferredOwnership()
        deferred.finish(middleLineOwned()) { }

        assertFalse(deferred.enqueue(replaceLine(0, listOf("new"), owner = null, lineCount = 3)))
    }
}
