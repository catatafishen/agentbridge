package com.github.catatafishen.agentbridge.settings

import com.github.catatafishen.agentbridge.client.acp.HermesClient
import com.github.catatafishen.agentbridge.settings.launch.AgentLaunchSection
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.project.Project
import com.intellij.ui.HyperlinkLabel
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.UIUtil

@Suppress("unused")
class HermesClientConfigurable(project: Project) :
    BoundConfigurable("Hermes Agent"),
    SearchableConfigurable {

    private val statusLabel = JBLabel()
    private val launchSection = AgentLaunchSection(project, AGENT_ID, "Hermes", "hermes")

    override fun getId(): String = ID

    override fun createPanel() = panel {
        row("Status:") { cell(statusLabel) }
        row {
            text(
                "Ensure <code>hermes</code> is installed and available on your PATH. " +
                    "Run <code>hermes setup</code> to configure a model and provider.",
                MAX_LINE_LENGTH_WORD_WRAP
            ).applyToComponent { foreground = UIUtil.getContextHelpForeground() }
        }
        row {
            val link = HyperlinkLabel("Hermes Agent on GitHub (NousResearch/hermes-agent)")
            link.setHyperlinkTarget("https://github.com/NousResearch/hermes-agent")
            cell(link)
        }
        separator()
        launchSection.binaryPathRow(
            this,
            "Hermes binary:",
            "Leave empty to auto-detect on PATH. Override if hermes is not on PATH."
        )
        AgentAppearanceRows.bubbleColorRow(
            this,
            AGENT_ID,
            "Choose a theme-aware accent color for Hermes message bubbles."
        )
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
            val version = AcpClientBinaryResolver(AGENT_ID, "hermes").detectVersion()
            ApplicationManager.getApplication().invokeLater {
                if (version != null) {
                    statusLabel.text = "✓ Hermes found — $version"
                    statusLabel.foreground = JBColor(0x008000, 0x4EC94E)
                } else {
                    statusLabel.text = "hermes not found on PATH — install from github.com/NousResearch/hermes-agent"
                    statusLabel.foreground = JBColor.RED
                }
            }
        }
    }

    companion object {
        const val ID = "com.github.catatafishen.agentbridge.client.hermes"
        private const val AGENT_ID = HermesClient.AGENT_ID
    }
}
