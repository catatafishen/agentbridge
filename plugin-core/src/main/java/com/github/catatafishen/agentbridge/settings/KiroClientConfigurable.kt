package com.github.catatafishen.agentbridge.settings

import com.github.catatafishen.agentbridge.client.acp.AcpClient
import com.github.catatafishen.agentbridge.services.AgentProfileManager
import com.github.catatafishen.agentbridge.services.GenericSettings
import com.github.catatafishen.agentbridge.settings.launch.AgentLaunchSection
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
class KiroClientConfigurable(project: Project) :
    BoundConfigurable("Kiro"),
    SearchableConfigurable {

    private val statusLabel = JBLabel()
    private val genericSettings = GenericSettings(AGENT_ID)
    private var binaryPathField: javax.swing.JTextField? = null
    private val launchSection = AgentLaunchSection(
        project = project,
        agentId = AGENT_ID,
        displayName = "Kiro",
        binaryName = "kiro-cli",
        binaryPathProvider = {
            binaryPathField?.text?.takeIf { it.isNotBlank() }
                ?: AgentProfileManager.getInstance().loadBinaryPath(AGENT_ID)
        },
    )

    override fun getId(): String = ID

    override fun createPanel() = panel {
        row("Status:") { cell(statusLabel) }
        row {
            text(
                "Ensure <code>kiro-cli</code> is installed and available on your PATH.",
                MAX_LINE_LENGTH_WORD_WRAP
            ).applyToComponent { foreground = UIUtil.getContextHelpForeground() }
        }
        row {
            val link = HyperlinkLabel("Kiro CLI documentation at kiro.dev/docs/cli/acp")
            link.setHyperlinkTarget("https://kiro.dev/docs/cli/acp/")
            cell(link)
        }
        separator()
        row("Agent engine:") {
            comboBox(listOf("v2", "v3"))
                .comment(
                    "V2 (default): uses <code>--agent intellij-task</code> at launch. " +
                        "V3: uses <code>--agent-engine v3</code> — agent selection and auth " +
                        "happen via ACP after connection."
                )
                .bindItem(
                    { AgentProfileManager.getInstance().loadKiroAgentEngine() },
                    { AgentProfileManager.getInstance().saveKiroAgentEngine(it ?: "v2") }
                )
        }
        row("Kiro binary:") {
            textField()
                .align(AlignX.FILL)
                .resizableColumn()
                .applyToComponent {
                    emptyText.text = "Auto-detect (leave empty)"
                    binaryPathField = this
                    launchSection.wireBinaryPathField(this)
                }
                .comment("Leave empty to auto-detect on PATH.")
                .bindText(
                    { AgentProfileManager.getInstance().loadBinaryPath(AGENT_ID).orEmpty() },
                    { AgentProfileManager.getInstance().saveBinaryPath(AGENT_ID, it.trim()) }
                )
        }
        row("Bubble color:") {
            cell(ThemeColorComboBox())
                .comment("Choose a theme-aware accent color for message bubbles when using Kiro.")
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
                    "Maximum characters of conversation history exported to Kiro's session file. " +
                        "0 = unlimited. Reduce if Kiro reports context overflow. Default: 300 000."
                )
                .bindIntValue(
                    { genericSettings.getContextHistoryLimit(DEFAULT_CONTEXT_LIMIT_CHARS) },
                    { genericSettings.setContextHistoryLimit(it) }
                )
        }
        launchSection.render(this@panel)
    }

    override fun reset() {
        super<BoundConfigurable>.reset()
        refreshStatusAsync()
        launchSection.reset()
    }

    private fun refreshStatusAsync() {
        statusLabel.text = "Checking..."
        statusLabel.foreground = UIUtil.getLabelForeground()
        ApplicationManager.getApplication().executeOnPooledThread {
            val version = AcpClientBinaryResolver(AGENT_ID, "kiro-cli", "kiro").detectVersion()
            ApplicationManager.getApplication().invokeLater {
                if (version != null) {
                    statusLabel.text = "✓ Kiro CLI found — $version"
                    statusLabel.foreground = JBColor(0x008000, 0x4EC94E)
                } else {
                    statusLabel.text = "Kiro CLI not found on PATH — install from kiro.dev"
                    statusLabel.foreground = JBColor.RED
                }
            }
        }
    }

    companion object {
        const val DEFAULT_CONTEXT_LIMIT_CHARS = 300_000
        const val ID = "com.github.catatafishen.agentbridge.client.kiro"
        private const val AGENT_ID = "kiro"
    }
}
