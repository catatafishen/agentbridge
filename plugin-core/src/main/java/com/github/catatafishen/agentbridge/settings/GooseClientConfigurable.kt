package com.github.catatafishen.agentbridge.settings

import com.github.catatafishen.agentbridge.client.acp.AcpClient
import com.github.catatafishen.agentbridge.client.acp.GooseClient
import com.github.catatafishen.agentbridge.services.AgentProfileManager
import com.github.catatafishen.agentbridge.settings.launch.AgentLaunchSection
import com.github.catatafishen.agentbridge.ui.ThemeColor
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.project.Project
import com.intellij.ui.HyperlinkLabel
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.UIUtil

@Suppress("unused")
class GooseClientConfigurable(project: Project) :
    BoundConfigurable("Goose"),
    SearchableConfigurable {

    private val statusLabel = JBLabel()
    private var binaryPathField: javax.swing.JTextField? = null
    private val launchSection = AgentLaunchSection(
        project = project,
        agentId = AGENT_ID,
        displayName = "Goose",
        binaryName = "goose",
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
                "Ensure <code>goose</code> is installed and available on your PATH. " +
                    "Install with <code>curl -fsSL " +
                    "https://github.com/aaif-goose/goose/releases/download/stable/download_cli.sh | bash</code> " +
                    "(installs to <code>~/.local/bin</code>) or <code>brew install block-goose-cli</code>. " +
                    "Run <code>goose configure</code> to set up your model provider.",
                MAX_LINE_LENGTH_WORD_WRAP
            ).applyToComponent { foreground = UIUtil.getContextHelpForeground() }
        }
        row {
            val link = HyperlinkLabel("Goose documentation")
            link.setHyperlinkTarget("https://goose-docs.ai/docs/guides/acp-clients/")
            cell(link)
        }
        separator()
        row("Goose binary:") {
            textField()
                .align(AlignX.FILL)
                .resizableColumn()
                .applyToComponent {
                    emptyText.text = "Auto-detect (leave empty)"
                    binaryPathField = this
                    launchSection.wireBinaryPathField(this)
                }
                .comment("Leave empty to auto-detect on PATH. Override if goose is not on PATH.")
                .bindText(
                    { AgentProfileManager.getInstance().loadBinaryPath(AGENT_ID).orEmpty() },
                    { AgentProfileManager.getInstance().saveBinaryPath(AGENT_ID, it.trim()) }
                )
        }
        row("Bubble color:") {
            cell(ThemeColorComboBox())
                .comment("Choose a theme-aware accent color for Goose message bubbles.")
                .bindItem(
                    { ThemeColor.fromKey(AcpClient.loadAgentBubbleColorKey(AGENT_ID)) },
                    // SonarQube S6619 falsely reports `?.` as useless: bindItem setter receives ThemeColor?
                    @Suppress("kotlin:S6619")
                    { AcpClient.saveAgentBubbleColorKey(AGENT_ID, it?.name) }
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
            val version = AcpClientBinaryResolver(AGENT_ID, "goose").detectVersion()
            ApplicationManager.getApplication().invokeLater {
                if (version != null) {
                    statusLabel.text = "✓ Goose found — $version"
                    statusLabel.foreground = JBColor(0x008000, 0x4EC94E)
                } else {
                    statusLabel.text = "goose not found on PATH — install from goose-docs.ai/docs/getting-started/installation"
                    statusLabel.foreground = JBColor.RED
                }
            }
        }
    }

    companion object {
        const val ID = "com.github.catatafishen.agentbridge.client.goose"
        private const val AGENT_ID = GooseClient.AGENT_ID
    }
}
