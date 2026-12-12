package com.github.catatafishen.agentbridge.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.dsl.builder.Panel
import com.intellij.util.ui.UIUtil

/**
 * The "Status:" row on an agent page: whether the agent CLI is installed, and its version.
 * The check runs the binary, so it happens off the UI thread.
 */
internal class AgentStatusRow(
    /** Name in the found message, e.g. "Kiro CLI". */
    private val agentName: String,
    /** What to show when the binary is missing, including where to get it. */
    private val notFoundText: String,
    private val resolver: () -> AgentBinaryResolver,
) {

    private val label = JBLabel()

    fun render(panel: Panel) {
        panel.row("Status:") { cell(label) }
    }

    fun refreshAsync() {
        label.text = "Checking..."
        label.foreground = UIUtil.getLabelForeground()
        ApplicationManager.getApplication().executeOnPooledThread {
            val version = resolver().detectVersion()
            ApplicationManager.getApplication().invokeLater {
                if (version != null) {
                    label.text = "✓ $agentName found — $version"
                    label.foreground = JBColor(0x008000, 0x4EC94E)
                } else {
                    label.text = notFoundText
                    label.foreground = JBColor.RED
                }
            }
        }
    }
}
