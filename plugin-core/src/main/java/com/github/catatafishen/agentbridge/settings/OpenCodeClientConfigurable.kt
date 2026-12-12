package com.github.catatafishen.agentbridge.settings

import com.github.catatafishen.agentbridge.client.acp.OpenCodeClient
import com.github.catatafishen.agentbridge.services.GenericSettings
import com.github.catatafishen.agentbridge.settings.launch.AgentLaunchSection
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.project.Project
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.panel

@Suppress("unused")
class OpenCodeClientConfigurable(project: Project) :
    BoundConfigurable("OpenCode"),
    SearchableConfigurable {

    private val status =
        AgentStatusRow("OpenCode", "OpenCode not found on PATH — install with npm i -g @opencode/cli") {
            AcpClientBinaryResolver(AGENT_ID, AGENT_ID)
        }
    private val genericSettings = GenericSettings(AGENT_ID)
    private val launchSection = AgentLaunchSection(project, AGENT_ID, "OpenCode", "opencode")

    override fun getId(): String = ID

    override fun createPanel() = panel {
        status.render(this)
        AgentPageRows.installHintRows(
            this,
            "Install with <code>npm i -g @opencode/cli</code>. Ensure it's available on PATH.",
            "Install OpenCode from npmjs.com/package/@opencode/cli",
            "https://www.npmjs.com/package/@opencode/cli"
        )
        launchSection.binaryPathRow(this, "OpenCode binary:")
        row {
            checkBox("Call AgentBridge tools through Code Mode")
                .comment(
                    "OpenCode offers AgentBridge tools as one <code>execute</code> tool that runs generated " +
                        "code: far fewer input tokens per request, but the chat shows one gray chip instead of " +
                        "a chip per tool. Applies from the next OpenCode start."
                )
                .bindSelected(OpenCodeClient::isMcpCodeModeEnabled, OpenCodeClient::setMcpCodeModeEnabled)
        }
        AgentPageRows.bubbleColorRow(
            this, AGENT_ID, "Choose a theme-aware accent color for message bubbles when using OpenCode."
        )
        AgentPageRows.sessionHistoryLimitRow(
            this, genericSettings, DEFAULT_CONTEXT_LIMIT_CHARS,
            "Maximum characters of conversation history exported to OpenCode's database. " +
                "0 = unlimited. OpenCode handles context compaction internally; set only if " +
                "you hit overflow errors. Default: unlimited (0)."
        )
        launchSection.render(this@panel)
    }

    override fun reset() {
        super<BoundConfigurable>.reset()
        status.refreshAsync()
        launchSection.reset()
    }

    companion object {
        const val DEFAULT_CONTEXT_LIMIT_CHARS = 0
        const val ID = "com.github.catatafishen.agentbridge.client.opencode"
        private const val AGENT_ID = "opencode"
    }
}
