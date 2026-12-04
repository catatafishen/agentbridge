package com.github.catatafishen.agentbridge.ui

/**
 * Shell-style history of submitted prompts. [older] / [newer] walk through the entries;
 * [isBrowsing] is true while a history entry is displayed, so the host can tell a recalled
 * entry (still unmodified) from text the user typed.
 */
internal class PromptHistory(private val maxSize: Int = 100) {
    private val entries = ArrayList<String>()
    private var index = -1

    val isBrowsing: Boolean get() = index >= 0

    /** The entry currently shown, or null when not browsing. */
    val current: String? get() = entries.getOrNull(index)

    val hasEntries: Boolean get() = entries.isNotEmpty()

    /** 1-based position of the shown entry (1 = oldest), or 0 when not browsing. */
    val position: Int get() = index + 1

    val size: Int get() = entries.size

    fun record(text: String) {
        reset()
        if (text.isBlank() || entries.lastOrNull() == text) return
        entries.add(text)
        if (entries.size > maxSize) entries.removeAt(0)
    }

    /** Moves to the next older entry; returns null if there is none. */
    fun older(): String? {
        if (entries.isEmpty()) return null
        index = if (index < 0) entries.size - 1 else maxOf(index - 1, 0)
        return entries[index]
    }

    /** Moves to the next newer entry; returns "" when moving past the newest, null if not browsing. */
    fun newer(): String? {
        if (index < 0) return null
        if (index >= entries.size - 1) {
            index = -1
            return ""
        }
        index++
        return entries[index]
    }

    fun reset() {
        index = -1
    }

    fun clear() {
        entries.clear()
        reset()
    }
}
