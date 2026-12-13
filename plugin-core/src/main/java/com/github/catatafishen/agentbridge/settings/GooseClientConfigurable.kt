package com.github.catatafishen.agentbridge.settings

import com.github.catatafishen.agentbridge.client.acp.GooseClient
import com.github.catatafishen.agentbridge.settings.launch.AgentLaunchSection
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.project.Project
import com.intellij.ui.dsl.builder.panel

@Suppress("unused")
class GooseClientConfigurable(project: Project) :
    BoundConfigurable("Goose"),
    SearchableConfigurable {

    private val status = AgentStatusRow(
        "Goose", "goose not found on PATH — install from goose-docs.ai/docs/getting-started/installation"
    ) { AcpClientBinaryResolver(AGENT_ID, "goose") }
    private val launchSection = AgentLaunchSection(project, AGENT_ID, "Goose", "goose")

    override fun getId(): String = ID

    override fun createPanel() = panel {
        status.render(this)
        AgentPageRows.installHintRows(
            this,
            "Ensure <code>goose</code> is installed and available on your PATH. " +
                "Install with <code>curl -fsSL " +
                "https://github.com/aaif-goose/goose/releases/download/stable/download_cli.sh | bash</code> " +
                "(installs to <code>~/.local/bin</code>) or <code>brew install block-goose-cli</code>. " +
                "Run <code>goose configure</code> to set up your model provider.",
            "Goose documentation",
            "https://goose-docs.ai/docs/guides/acp-clients/"
        )
        launchSection.binaryPathRow(
            this, "Goose binary:", "Leave empty to auto-detect on PATH. Override if goose is not on PATH."
        )
        AgentPageRows.bubbleColorRow(this, AGENT_ID, "Choose a theme-aware accent color for Goose message bubbles.")
        launchSection.render(this@panel)
    }

    override fun reset() {
        super<BoundConfigurable>.reset()
        status.refreshAsync()
        launchSection.reset()
    }

    companion object {
        const val ID = "com.github.catatafishen.agentbridge.client.goose"
        private const val AGENT_ID = GooseClient.AGENT_ID
    }
}
