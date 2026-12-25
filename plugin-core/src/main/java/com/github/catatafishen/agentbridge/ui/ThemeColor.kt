package com.github.catatafishen.agentbridge.ui

import com.intellij.ui.JBColor

/**
 * Named theme-aware colors for user selection in settings.
 * Each entry maps a human-readable [displayName] to a [ColorPair] that adapts to
 * light/dark IDE themes. Colors reference [ChatTheme] constants so they remain
 * consistent with the chat panel palette.
 *
 * The enum name (e.g. "TEAL") is used as the persistence key.
 */
enum class ThemeColor(val displayName: String, val pair: ColorPair) {
    TEAL("Teal", ChatTheme.SA_PAIRS[0]),
    AMBER("Amber", ChatTheme.SA_PAIRS[1]),
    PURPLE("Purple", ChatTheme.SA_PAIRS[2]),
    PINK("Pink", ChatTheme.SA_PAIRS[3]),
    CYAN("Cyan", ChatTheme.SA_PAIRS[4]),
    LIME("Lime", ChatTheme.SA_PAIRS[5]),
    CORAL("Coral", ChatTheme.SA_PAIRS[6]),
    BLUE("Blue", ChatTheme.SA_PAIRS[7]),
    GREEN("Green", ChatTheme.AGENT_PAIR),
    GRAY("Gray", ChatTheme.THINK_PAIR),
    RED("Red", ChatTheme.ERROR_PAIR);

    val color: JBColor get() = pair.jb

    companion object {
        /** Returns the [ThemeColor] whose name matches [key], or null if not found or key is blank. */
        @JvmStatic
        fun fromKey(key: String?): ThemeColor? = key?.let { k -> entries.firstOrNull { it.name == k } }
    }
}
