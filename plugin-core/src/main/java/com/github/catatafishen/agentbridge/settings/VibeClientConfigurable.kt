package com.github.catatafishen.agentbridge.settings

import com.github.catatafishen.agentbridge.client.acp.VibeClient
import com.github.catatafishen.agentbridge.settings.launch.AgentLaunchSection
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.project.Project
import com.intellij.ui.dsl.builder.panel

@Suppress("unused")
class VibeClientConfigurable(project: Project) :
    BoundConfigurable("Mistral Vibe"),
    SearchableConfigurable {

    private val status = AgentStatusRow(
        "Vibe", "vibe-acp not found on PATH — install with: pip install mistral-vibe"
    ) { AcpClientBinaryResolver(AGENT_ID, "vibe-acp", "vibe") }
    private val launchSection = AgentLaunchSection(project, AGENT_ID, "Vibe", "vibe-acp")

    override fun getId(): String = ID

    override fun createPanel() = panel {
        status.render(this)
        AgentPageRows.installHintRows(
            this,
            "Ensure <code>vibe-acp</code> is installed and available on your PATH. " +
                "Install with <code>pip install mistral-vibe</code> or " +
                "<code>uv tool install mistral-vibe</code> (Python 3.12+). " +
                "Run <code>vibe</code> once to authenticate with your Mistral API key.",
            "Mistral Vibe documentation",
            "https://docs.mistral.ai/vibe/code/use-vibe-in-other-ides"
        )
        launchSection.binaryPathRow(
            this, "Vibe binary:", "Leave empty to auto-detect on PATH. Override if vibe-acp is not on PATH."
        )
        AgentPageRows.bubbleColorRow(this, AGENT_ID, "Choose a theme-aware accent color for Vibe message bubbles.")
        launchSection.render(this@panel)
    }

    override fun reset() {
        super<BoundConfigurable>.reset()
        status.refreshAsync()
        launchSection.reset()
    }

    companion object {
        const val ID = "com.github.catatafishen.agentbridge.client.vibe"
        private const val AGENT_ID = VibeClient.AGENT_ID
    }
}
