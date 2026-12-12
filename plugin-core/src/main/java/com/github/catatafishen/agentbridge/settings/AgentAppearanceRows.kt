package com.github.catatafishen.agentbridge.settings

import com.github.catatafishen.agentbridge.client.acp.AcpClient
import com.github.catatafishen.agentbridge.ui.ThemeColor
import com.intellij.ui.dsl.builder.Panel
import com.intellij.ui.dsl.builder.bindItem

/** Appearance rows shared by every agent page, so they look and behave the same everywhere. */
internal object AgentAppearanceRows {

    /**
     * The "Bubble color" row for the agent whose chat bubbles use CSS client type [clientType]
     * (usually the agent id; Claude CLI shares `claude` with Claude Code).
     */
    fun bubbleColorRow(panel: Panel, clientType: String, comment: String) = with(panel) {
        row("Bubble color:") {
            cell(ThemeColorComboBox())
                .comment(comment)
                .bindItem(
                    { ThemeColor.fromKey(AcpClient.loadAgentBubbleColorKey(clientType)) },
                    // SonarQube S6619 falsely reports `?.` as useless: bindItem setter receives ThemeColor?
                    @Suppress("kotlin:S6619")
                    { AcpClient.saveAgentBubbleColorKey(clientType, it?.name) }
                )
        }
    }
}
