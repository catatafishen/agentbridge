package com.github.catatafishen.agentbridge.settings

import com.github.catatafishen.agentbridge.services.AgentProfileManager
import com.github.catatafishen.agentbridge.settings.launch.AgentLaunchSection
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.dsl.builder.*
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.Font

@Suppress("unused")
class ClaudeCliClientConfigurable(project: Project) :
    BoundConfigurable("Claude CLI"),
    SearchableConfigurable {

    private val customModelsArea = JBTextArea(8, 40).apply {
        lineWrap = false
        font = Font(Font.MONOSPACED, Font.PLAIN, JBUI.Fonts.label().size)
    }

    private val launchSection =
        AgentLaunchSection(project, AgentProfileManager.CLAUDE_CLI_PROFILE_ID, "Claude CLI", "claude")

    override fun getId(): String = ID

    override fun createPanel() = panel {
        row {
            text(
                "Run <code>claude /login</code> in a terminal to authenticate. " +
                    "Authentication problems are reported by Claude itself when you send a prompt.",
                MAX_LINE_LENGTH_WORD_WRAP
            ).applyToComponent { foreground = UIUtil.getContextHelpForeground() }
        }
        separator()
        launchSection.binaryPathRow(this, "Claude binary:")
        row("Instructions file:") {
            textField()
                .align(AlignX.FILL)
                .resizableColumn()
                .applyToComponent { emptyText.text = "E.g. CLAUDE.md" }
                .comment(
                    "Plugin instructions are prepended here on session start (relative to project root)."
                )
                .bindText(
                    { profile()?.prependInstructionsTo.orEmpty() },
                    { profile()?.prependInstructionsTo = it.trim() }
                )
        }
        AgentAppearanceRows.bubbleColorRow(
            this,
            BUBBLE_CLIENT_TYPE,
            "Choose a theme-aware accent color for Claude message bubbles. Shared with Claude Code."
        )
        separator()
        row {
            label(
                "Custom models (one per line). " +
                    "Format: <code>&lt;model-id&gt;=&lt;Display Name&gt;</code>. " +
                    "Leave empty to use the built-in model list."
            ).applyToComponent { foreground = UIUtil.getContextHelpForeground() }
        }
        row {
            cell(JBScrollPane(customModelsArea))
                .align(AlignX.FILL)
                .align(AlignY.FILL)
                .resizableColumn()
                .onIsModified { parseModels() != (profile()?.customCliModels ?: emptyList<String>()) }
                .onApply { profile()?.customCliModels = parseModels() }
                .onReset {
                    customModelsArea.text =
                        (profile()?.customCliModels ?: emptyList()).joinToString("\n")
                    customModelsArea.caretPosition = 0
                }
        }.resizableRow()
        launchSection.render(this@panel)
    }

    override fun reset() {
        super<BoundConfigurable>.reset()
        launchSection.reset()
    }

    private fun profile() = AgentProfileManager.getInstance()
        .getProfile(AgentProfileManager.CLAUDE_CLI_PROFILE_ID)

    private fun parseModels(): List<String> =
        customModelsArea.text.split("\n")
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    companion object {
        const val ID = "com.github.catatafishen.agentbridge.client.claudecli"

        /** CSS client type shared with Claude Code (AnthropicDirect) for bubble color. */
        private const val BUBBLE_CLIENT_TYPE = "claude"
    }
}
