package com.github.catatafishen.agentbridge.settings

import com.github.catatafishen.agentbridge.client.acp.AcpClient
import com.github.catatafishen.agentbridge.services.AgentProfileManager
import com.github.catatafishen.agentbridge.ui.ThemeColor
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
class ClaudeCliClientConfigurable(@Suppress("UNUSED_PARAMETER") project: Project) :
    BoundConfigurable("Claude CLI"),
    SearchableConfigurable {

    private val customModelsArea = JBTextArea(8, 40).apply {
        lineWrap = false
        font = Font(Font.MONOSPACED, Font.PLAIN, JBUI.Fonts.label().size)
    }

    private var binaryPathField: javax.swing.JTextField? = null
    private var extraArgsField: javax.swing.JTextField? = null
    private val sandboxSection = SandboxSettingsSection(
        agentId = AgentProfileManager.CLAUDE_CLI_PROFILE_ID,
        displayName = "Claude CLI",
        binaryPathProvider = {
            binaryPathField?.text?.takeIf { it.isNotBlank() }
                ?: profile()?.customBinaryPath
        },
        binaryNameProvider = { "claude" },
        extraArgsProvider = {
            com.intellij.util.execution.ParametersListUtil.parse(
                extraArgsField?.text?.trim().orEmpty()
            )
        },
    )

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
        row("Claude binary:") {
            textField()
                .align(AlignX.FILL)
                .resizableColumn()
                .applyToComponent {
                    emptyText.text = "Auto-detect (leave empty)"
                    binaryPathField = this
                    sandboxSection.wireBinaryPathField(this)
                }
                .comment("Leave empty to auto-detect on PATH.")
                .bindText(
                    { profile()?.customBinaryPath.orEmpty() },
                    { profile()?.customBinaryPath = it.trim() }
                )
        }
        row("Additional arguments:") {
            textField()
                .align(AlignX.FILL)
                .resizableColumn()
                .applyToComponent {
                    emptyText.text = "e.g. --debug (leave empty for none)"
                    extraArgsField = this
                    sandboxSection.wireExtraArgsField(this)
                }
                .comment(
                    "Extra CLI flags appended after all plugin-managed arguments when launching Claude CLI. " +
                        "Quoted values are supported (e.g. <code>--flag \"value with spaces\"</code>). " +
                        "Args are appended last, so they win for flags that take the last-wins value."
                )
                .bindText(
                    { AgentProfileManager.getInstance().loadExtraCliArgs(AgentProfileManager.CLAUDE_CLI_PROFILE_ID) },
                    {
                        AgentProfileManager.getInstance()
                            .saveExtraCliArgs(AgentProfileManager.CLAUDE_CLI_PROFILE_ID, it.trim())
                    }
                )
        }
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
        row("Rate-limit recovery prompt:") {
            textField()
                .align(AlignX.FILL)
                .resizableColumn()
                .comment(
                    "When a usage limit is hit, this prompt is put in the input box (if empty) and sent " +
                        "automatically when the limit resets. Leave empty to disable."
                )
                .bindText(
                    { RateLimitRecoverySettings.prompt },
                    { RateLimitRecoverySettings.prompt = it }
                )
        }
        row("Bubble color:") {
            cell(ThemeColorComboBox())
                .comment(
                    "Choose a theme-aware accent color for Claude message bubbles. " +
                        "Shared with Claude Code."
                )
                .bindItem(
                    { ThemeColor.fromKey(AcpClient.loadAgentBubbleColorKey(BUBBLE_CLIENT_TYPE)) },
                    { AcpClient.saveAgentBubbleColorKey(BUBBLE_CLIENT_TYPE, it?.name) }
                )
        }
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
        sandboxSection.render(this@panel)
    }

    override fun reset() {
        super<BoundConfigurable>.reset()
        sandboxSection.reset()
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
