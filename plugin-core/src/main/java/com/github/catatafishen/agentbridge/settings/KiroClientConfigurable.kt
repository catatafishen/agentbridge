package com.github.catatafishen.agentbridge.settings

import com.github.catatafishen.agentbridge.services.AgentProfileManager
import com.github.catatafishen.agentbridge.services.GenericSettings
import com.github.catatafishen.agentbridge.settings.launch.AgentLaunchSection
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.project.Project
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.panel

@Suppress("unused")
class KiroClientConfigurable(project: Project) :
    BoundConfigurable("Kiro"),
    SearchableConfigurable {

    private val status = AgentStatusRow("Kiro CLI", "Kiro CLI not found on PATH — install from kiro.dev") {
        AcpClientBinaryResolver(AGENT_ID, "kiro-cli", "kiro")
    }
    private val genericSettings = GenericSettings(AGENT_ID)
    private val launchSection = AgentLaunchSection(project, AGENT_ID, "Kiro", "kiro-cli")

    override fun getId(): String = ID

    override fun createPanel() = panel {
        status.render(this)
        AgentPageRows.installHintRows(
            this,
            "Ensure <code>kiro-cli</code> is installed and available on your PATH.",
            "Kiro CLI documentation at kiro.dev/docs/cli/acp",
            "https://kiro.dev/docs/cli/acp/"
        )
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
        launchSection.binaryPathRow(this, "Kiro binary:")
        AgentPageRows.bubbleColorRow(
            this, AGENT_ID, "Choose a theme-aware accent color for message bubbles when using Kiro."
        )
        AgentPageRows.sessionHistoryLimitRow(
            this, genericSettings, DEFAULT_CONTEXT_LIMIT_CHARS,
            "Maximum characters of conversation history exported to Kiro's session file. " +
                "0 = unlimited. Reduce if Kiro reports context overflow. Default: 300 000."
        )
        launchSection.render(this@panel)
    }

    override fun reset() {
        super<BoundConfigurable>.reset()
        status.refreshAsync()
        launchSection.reset()
    }

    companion object {
        const val DEFAULT_CONTEXT_LIMIT_CHARS = 300_000
        const val ID = "com.github.catatafishen.agentbridge.client.kiro"
        private const val AGENT_ID = "kiro"
    }
}
