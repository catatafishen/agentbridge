package com.github.catatafishen.agentbridge.settings

import com.github.catatafishen.agentbridge.client.acp.AcpClient
import com.github.catatafishen.agentbridge.client.acp.OpenCodeClient
import com.github.catatafishen.agentbridge.services.AgentProfileManager
import com.github.catatafishen.agentbridge.services.GenericSettings
import com.github.catatafishen.agentbridge.ui.ThemeColor
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.project.Project
import com.intellij.ui.HyperlinkLabel
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.dsl.builder.*
import com.intellij.util.ui.UIUtil

@Suppress("unused")
class OpenCodeClientConfigurable(@Suppress("UNUSED_PARAMETER") project: Project) :
    BoundConfigurable("OpenCode"),
    SearchableConfigurable {

    private val statusLabel = JBLabel()
    private val genericSettings = GenericSettings(AGENT_ID)
    private var binaryPathField: javax.swing.JTextField? = null
    private var extraArgsField: javax.swing.JTextField? = null
    private val sandboxSection = SandboxSettingsSection(
        agentId = AGENT_ID,
        displayName = "OpenCode",
        binaryPathProvider = {
            binaryPathField?.text?.takeIf { it.isNotBlank() }
                ?: AgentProfileManager.getInstance().loadBinaryPath(AGENT_ID)
        },
        binaryNameProvider = { "opencode" },
        extraArgsProvider = {
            com.intellij.util.execution.ParametersListUtil.parse(
                extraArgsField?.text?.trim().orEmpty()
            )
        },
    )

    override fun getId(): String = ID

    override fun createPanel() = panel {
        row("Status:") {
            cell(statusLabel)
        }
        row {
            text(
                "Install with <code>npm i -g @opencode/cli</code>. " +
                    "Ensure it's available on PATH.",
                MAX_LINE_LENGTH_WORD_WRAP
            ).applyToComponent { foreground = UIUtil.getContextHelpForeground() }
        }
        row {
            val link = HyperlinkLabel("Install OpenCode from npmjs.com/package/@opencode/cli")
            link.setHyperlinkTarget("https://www.npmjs.com/package/@opencode/cli")
            cell(link)
        }
        separator()
        row("OpenCode binary:") {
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
                    { AgentProfileManager.getInstance().loadBinaryPath(AGENT_ID).orEmpty() },
                    { AgentProfileManager.getInstance().saveBinaryPath(AGENT_ID, it.trim()) }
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
                    "Extra CLI flags appended after all plugin-managed arguments when launching OpenCode. " +
                        "Quoted values are supported (e.g. <code>--flag \"value with spaces\"</code>). " +
                        "Args are appended last, so they win for flags that take the last-wins value."
                )
                .bindText(
                    { AgentProfileManager.getInstance().loadExtraCliArgs(AGENT_ID) },
                    { AgentProfileManager.getInstance().saveExtraCliArgs(AGENT_ID, it.trim()) }
                )
        }
        row {
            checkBox("Call AgentBridge tools through Code Mode")
                .comment(
                    "OpenCode offers AgentBridge tools as one <code>execute</code> tool that runs generated " +
                        "code: far fewer input tokens per request, but the chat shows one gray chip instead of " +
                        "a chip per tool. Applies from the next OpenCode start."
                )
                .bindSelected(OpenCodeClient::isMcpCodeModeEnabled, OpenCodeClient::setMcpCodeModeEnabled)
        }
        row("Bubble color:") {
            cell(ThemeColorComboBox())
                .comment(
                    "Choose a theme-aware accent color for message bubbles when using OpenCode."
                )
                .bindItem(
                    { ThemeColor.fromKey(AcpClient.loadAgentBubbleColorKey(AGENT_ID)) },
                    // SonarQube S6619 falsely reports `?.` as useless: bindItem setter receives ThemeColor?
                    @Suppress("kotlin:S6619")
                    { AcpClient.saveAgentBubbleColorKey(AGENT_ID, it?.name) }
                )
        }
        row("Session history limit:") {
            spinner(0..2_000_000, 50_000)
                .comment(
                    "Maximum characters of conversation history exported to OpenCode's database. " +
                        "0 = unlimited. OpenCode handles context compaction internally; set only if " +
                        "you hit overflow errors. Default: unlimited (0)."
                )
                .bindIntValue(
                    { genericSettings.getContextHistoryLimit(DEFAULT_CONTEXT_LIMIT_CHARS) },
                    { genericSettings.setContextHistoryLimit(it) }
                )
        }
        sandboxSection.render(this@panel)
    }

    override fun reset() {
        super<BoundConfigurable>.reset()
        refreshStatusAsync()
        sandboxSection.reset()
    }

    private fun refreshStatusAsync() {
        statusLabel.text = "Checking..."
        statusLabel.foreground = UIUtil.getLabelForeground()
        ApplicationManager.getApplication().executeOnPooledThread {
            val version = AcpClientBinaryResolver(AGENT_ID, AGENT_ID).detectVersion()
            ApplicationManager.getApplication().invokeLater {
                if (version != null) {
                    statusLabel.text = "✓ OpenCode found — $version"
                    statusLabel.foreground = JBColor(0x008000, 0x4EC94E)
                } else {
                    statusLabel.text = "OpenCode not found on PATH — install with npm i -g @opencode/cli"
                    statusLabel.foreground = JBColor.RED
                }
            }
        }
    }

    companion object {
        const val DEFAULT_CONTEXT_LIMIT_CHARS = 0
        const val ID = "com.github.catatafishen.agentbridge.client.opencode"
        private const val AGENT_ID = "opencode"
    }
}
