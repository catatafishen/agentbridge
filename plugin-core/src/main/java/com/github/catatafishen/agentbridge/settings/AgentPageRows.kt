package com.github.catatafishen.agentbridge.settings

import com.github.catatafishen.agentbridge.client.acp.AcpClient
import com.github.catatafishen.agentbridge.services.GenericSettings
import com.github.catatafishen.agentbridge.ui.ThemeColor
import com.intellij.ui.HyperlinkLabel
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.Panel
import com.intellij.util.ui.UIUtil
import com.intellij.ui.dsl.builder.bindIntValue
import com.intellij.ui.dsl.builder.bindItem

/** Rows shared by the agent pages, so they look and behave the same everywhere. */
internal object AgentPageRows {

    /** How to install the agent ([hintHtml]), a link to its documentation, and a separator. */
    fun installHintRows(panel: Panel, hintHtml: String, linkText: String, linkUrl: String) = with(panel) {
        row {
            text(hintHtml, MAX_LINE_LENGTH_WORD_WRAP)
                .applyToComponent { foreground = UIUtil.getContextHelpForeground() }
        }
        row {
            val link = HyperlinkLabel(linkText)
            link.setHyperlinkTarget(linkUrl)
            cell(link)
        }
        separator()
    }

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

    /**
     * The "Session history limit" row for agents whose conversation history AgentBridge exports into
     * the agent's own session store.
     */
    fun sessionHistoryLimitRow(panel: Panel, settings: GenericSettings, defaultChars: Int, comment: String) =
        with(panel) {
            row("Session history limit:") {
                spinner(0..2_000_000, 50_000)
                    .comment(comment)
                    .bindIntValue(
                        { settings.getContextHistoryLimit(defaultChars) },
                        { settings.setContextHistoryLimit(it) }
                    )
            }
        }
}
