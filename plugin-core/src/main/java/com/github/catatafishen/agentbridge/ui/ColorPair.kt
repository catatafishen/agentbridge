package com.github.catatafishen.agentbridge.ui

import com.intellij.ui.JBColor
import java.awt.Color

/**
 * A colour as the light and as the dark IDE theme draw it.
 *
 * [JBColor] holds both but exposes only the one of the current theme publicly (its variant getters are
 * internal API). The web UI picks its own theme independently of the IDE, so it needs both, and
 * keeping them here is the only way to hand them over.
 */
class ColorPair(val light: Color, val dark: Color) {
    /** The theme-aware colour for Swing. One instance per pair, so identity comparisons keep working. */
    val jb: JBColor = JBColor(light, dark)
}
