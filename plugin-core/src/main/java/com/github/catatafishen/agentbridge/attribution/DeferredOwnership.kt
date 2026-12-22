package com.github.catatafishen.agentbridge.attribution

/**
 * One document change, reduced to what [LineOwnership] needs: the full lines of the changed region
 * before and after, and who made the change.
 *
 * @param firstLine    line the changed region starts on
 * @param owner        the turn the change belongs to, or null for a change not made by an agent edit
 * @param oldLineCount line count of the whole document before the change, to detect a model that no
 *                     longer matches the document
 */
internal data class LineEdit(
    val firstLine: Int,
    val oldLines: List<String>,
    val newLines: List<String>,
    val owner: LineOwner?,
    val oldLineCount: Int,
) {
    /**
     * Applies this change to [model] and returns the ownership to keep, or null when the file is not
     * (or no longer) tracked.
     *
     * A model whose line count differs from the document's has drifted (reload from disk, external
     * change); starting over is safer than attributing lines to the wrong prompt. Without a model,
     * only an agent edit starts tracking a file.
     */
    fun applyTo(model: LineOwnership?): LineOwnership? {
        val current = model?.takeIf { it.lineCount == oldLineCount }
            ?: if (owner != null) LineOwnership.empty(oldLineCount) else return null
        current.applyEdit(firstLine, oldLines, newLines, owner)
        return current
    }
}

/**
 * Ownership of a file that is still being restored from the database on a background thread.
 *
 * Stored attribution has to be matched against the text from *before* a change, but loading it means
 * a database query and hashing the file, which must not run in the document listener (it runs on the
 * EDT inside the write action). So the listener only takes a snapshot of the text and starts the
 * restore; changes that arrive in the meantime are [enqueue]d here and replayed, in order, on top of
 * the restored ownership by [finish].
 */
internal class DeferredOwnership {
    private val queued = ArrayList<LineEdit>()
    private var finished = false

    /**
     * Queues [edit] for replay. Returns false when the restore has already finished: its result is
     * published by then, so the caller applies the edit to the live model itself.
     */
    @Synchronized
    fun enqueue(edit: LineEdit): Boolean {
        if (finished) return false
        queued.add(edit)
        return true
    }

    /**
     * Replays the queued changes on top of [restored] (null when nothing was stored) and hands the
     * result to [publish]. [publish] runs under the same lock as [enqueue], so no change can fall
     * between the replay and the moment the model becomes the live one.
     *
     * @return true when at least one change was replayed, i.e. the published ownership differs from
     * what is stored
     */
    @Synchronized
    fun finish(restored: LineOwnership?, publish: (LineOwnership?) -> Unit): Boolean {
        var model = restored
        for (edit in queued) model = edit.applyTo(model)
        publish(model)
        finished = true
        return queued.isNotEmpty()
    }
}
