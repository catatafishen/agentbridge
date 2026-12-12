package com.github.catatafishen.agentbridge.settings

import com.github.catatafishen.agentbridge.client.acp.HermesClient
import com.github.catatafishen.agentbridge.settings.launch.AgentLaunchSection
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.project.Project
import com.intellij.ui.dsl.builder.panel

@Suppress("unused")
class HermesClientConfigurable(project: Project) :
    BoundConfigurable("Hermes Agent"),
    SearchableConfigurable {

    private val status = AgentStatusRow(
        "Hermes", "hermes not found on PATH — install from github.com/NousResearch/hermes-agent"
    ) { AcpClientBinaryResolver(AGENT_ID, "hermes") }
    private val launchSection = AgentLaunchSection(project, AGENT_ID, "Hermes", "hermes")

    override fun getId(): String = ID

    override fun createPanel() = panel {
        status.render(this)
        AgentPageRows.installHintRows(
            this,
            "Ensure <code>hermes</code> is installed and available on your PATH. " +
                "Run <code>hermes setup</code> to configure a model and provider.",
            "Hermes Agent on GitHub (NousResearch/hermes-agent)",
            "https://github.com/NousResearch/hermes-agent"
        )
        launchSection.binaryPathRow(
            this, "Hermes binary:", "Leave empty to auto-detect on PATH. Override if hermes is not on PATH."
        )
        AgentPageRows.bubbleColorRow(this, AGENT_ID, "Choose a theme-aware accent color for Hermes message bubbles.")
        launchSection.render(this@panel)
    }

    override fun reset() {
        super<BoundConfigurable>.reset()
        status.refreshAsync()
        launchSection.reset()
    }

    companion object {
        const val ID = "com.github.catatafishen.agentbridge.client.hermes"
        private const val AGENT_ID = HermesClient.AGENT_ID
    }
}
