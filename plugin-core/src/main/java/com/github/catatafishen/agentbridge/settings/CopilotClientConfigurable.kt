package com.github.catatafishen.agentbridge.settings

import com.github.catatafishen.agentbridge.client.acp.CopilotClient
import com.github.catatafishen.agentbridge.services.AgentProfileManager
import com.github.catatafishen.agentbridge.settings.launch.AgentLaunchSection
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.project.Project
import com.intellij.ui.HyperlinkLabel
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.dsl.builder.*
import com.intellij.util.ui.UIUtil
import java.io.File
import javax.swing.JComponent

@Suppress("unused")
class CopilotClientConfigurable(project: Project) :
    Configurable, SearchableConfigurable {

    private val statusLabel = JBLabel()
    private val billing = BillingConfigurable()
    private var configPanel: com.intellij.openapi.ui.DialogPanel? = null

    private val launchSection = AgentLaunchSection(project, AGENT_ID, "GitHub Copilot", "copilot")

    override fun getDisplayName(): String = "GitHub Copilot"
    override fun getId(): String = ID

    override fun createComponent(): JComponent {
        val panel = buildConfigPanel()
        configPanel = panel
        val scroll = JBScrollPane(panel).apply { border = null }
        val tabs = JBTabbedPane()
        tabs.addTab("Configuration", scroll)
        tabs.addTab("Billing Data", billing.createComponent())
        return tabs
    }

    private fun buildConfigPanel() = panel {
        row("Status:") {
            cell(statusLabel)
            button("Recheck") { refreshStatusAsync() }
        }
        row {
            text(
                "Install with <code>npm install -g @github/copilot-cli</code>. " +
                    "Ensure it's available on PATH.",
                MAX_LINE_LENGTH_WORD_WRAP
            ).applyToComponent { foreground = UIUtil.getContextHelpForeground() }
        }
        row {
            val link = HyperlinkLabel("Install from github.com/github/copilot-cli")
            link.setHyperlinkTarget("https://github.com/github/copilot-cli#installation")
            cell(link)
        }
        separator()
        row {
            checkBox("Hide system PATH from agent")
                .comment(
                    "Strips non-essential entries from the process PATH so the agent CLI " +
                        "cannot detect tools like git, gh, or curl. This encourages the agent " +
                        "to use AgentBridge MCP tools instead, which preserves IDE buffer sync, " +
                        "enables follow-agent visibility, and routes API calls through the " +
                        "plugin's identity hooks. Has no effect when Copilot runs through a wrapper " +
                        "(see Launch below)."
                )
                .bindSelected(
                    { AgentProfileManager.getInstance().getProfile(AGENT_ID)?.isStripNonEssentialPath ?: true },
                    { value ->
                        AgentProfileManager.getInstance().getProfile(AGENT_ID)?.isStripNonEssentialPath = value
                    }
                )
        }
        separator()
        launchSection.binaryPathRow(this, "Copilot binary:")
        row("Excluded built-in tools:") {
            val excludedTools = textField()
                .align(AlignX.FILL)
                .resizableColumn()
                .applyToComponent { emptyText.text = CopilotClient.DEFAULT_EXCLUDED_BUILT_IN_TOOLS }
                .comment(
                    "Comma-separated list passed to Copilot CLI's <code>--excluded-tools</code> flag. " +
                        "Leave empty to use the default: " +
                        "<code>${CopilotClient.DEFAULT_EXCLUDED_BUILT_IN_TOOLS}</code>. " +
                        "Add extra names here if a model exposes a built-in tool under a different " +
                        "name than the default list expects (e.g. some backends use <code>rg</code> " +
                        "instead of <code>grep</code>). AgentBridge also offers to add tools it does not " +
                        "recognise when Copilot calls them. Changes apply the next time Copilot starts."
                )
                .bindText(
                    { AgentProfileManager.getInstance().getProfile(AGENT_ID)?.excludedBuiltInTools.orEmpty() },
                    { value ->
                        AgentProfileManager.getInstance().getProfile(AGENT_ID)?.excludedBuiltInTools = value.trim()
                    }
                )
            button("Reset to Defaults") {
                excludedTools.component.text = CopilotClient.DEFAULT_EXCLUDED_BUILT_IN_TOOLS
            }
        }
        AgentAppearanceRows.bubbleColorRow(
            this, AGENT_ID, "Choose a theme-aware accent color for message bubbles when using GitHub Copilot."
        )
        launchSection.render(this@panel)
    }

    override fun isModified(): Boolean =
        (configPanel?.isModified() == true) || billing.isModified

    override fun apply() {
        configPanel?.apply()
        billing.apply()
    }

    override fun reset() {
        configPanel?.reset()
        billing.reset()
        refreshStatusAsync()
        launchSection.reset()
    }

    override fun disposeUIResources() {
        configPanel = null
        billing.disposeUIResources()
    }

    private fun refreshStatusAsync() {
        statusLabel.text = "Checking..."
        statusLabel.foreground = UIUtil.getLabelForeground()
        val liveCustomPath = launchSection.typedBinaryPath()
        ApplicationManager.getApplication().executeOnPooledThread {
            var resolver: AgentBinaryResolver = AcpClientBinaryResolver(AGENT_ID, AGENT_ID, "copilot-cli")
            if (liveCustomPath.isNotEmpty()) {
                val file = File(liveCustomPath)
                if (!file.exists()) {
                    setStatus("✗ File not found: $liveCustomPath", JBColor.RED); return@executeOnPooledThread
                }
                if (!file.canExecute()) {
                    setStatus("✗ File not executable: $liveCustomPath", JBColor.RED); return@executeOnPooledThread
                }
                resolver = resolver.withCustomPath(liveCustomPath)
            }
            val version = resolver.detectVersion()
            if (version != null) {
                setStatus("✓ GitHub Copilot found — $version", JBColor(0x008000, 0x4EC94E))
            } else {
                setStatus(
                    "GitHub Copilot not found on PATH — install from github.com/github/copilot-cli",
                    JBColor.RED
                )
            }
        }
    }

    private fun setStatus(text: String, color: JBColor) {
        ApplicationManager.getApplication().invokeLater {
            statusLabel.text = text
            statusLabel.foreground = color
        }
    }

    companion object {
        const val ID = "com.github.catatafishen.agentbridge.client.copilot"
        private const val AGENT_ID = "copilot"
    }
}
