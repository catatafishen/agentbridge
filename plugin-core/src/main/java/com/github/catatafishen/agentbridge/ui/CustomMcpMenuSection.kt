package com.github.catatafishen.agentbridge.ui

import com.github.catatafishen.agentbridge.custommcp.CustomMcpConfigurable
import com.github.catatafishen.agentbridge.custommcp.CustomMcpRegistrar
import com.github.catatafishen.agentbridge.custommcp.CustomMcpServerConfig
import com.github.catatafishen.agentbridge.custommcp.CustomMcpSettings
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project

/**
 * The "MCP Servers" section of the chat's session menu: one entry per custom MCP server to switch
 * it on or off for the current session, and a shortcut to the server settings.
 */
internal object CustomMcpMenuSection {

    /**
     * @param restartSession restarts the agent session keeping the conversation; offered when the
     *                       agent may not see the change without a restart
     */
    fun addTo(group: DefaultActionGroup, project: Project, restartSession: Runnable) {
        group.add(Separator.create("MCP Servers"))
        val states = CustomMcpRegistrar.getInstance(project).stateSnapshot.toMap()
        for (server in CustomMcpSettings.getInstance(project).servers) {
            group.add(ServerToggle(project, server, states[server.id], restartSession))
        }
        group.add(object : AnAction(
            "Configure MCP Servers…",
            "Add, remove or edit custom MCP servers and choose which start enabled",
            AllIcons.General.Settings
        ) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun actionPerformed(e: AnActionEvent) {
                ShowSettingsUtil.getInstance().showSettingsDialog(project, CustomMcpConfigurable::class.java)
            }
        })
    }

    private class ServerToggle(
        private val project: Project,
        private val server: CustomMcpServerConfig,
        state: CustomMcpRegistrar.ServerState?,
        private val restartSession: Runnable,
    ) : ToggleAction(server.name, state?.detail ?: "Switch ${server.name} on or off for this session", null) {

        override fun getActionUpdateThread() = ActionUpdateThread.EDT

        override fun isSelected(e: AnActionEvent): Boolean =
            CustomMcpSettings.getInstance(project).servers.firstOrNull { it.id == server.id }?.isEnabled ?: false

        override fun setSelected(e: AnActionEvent, state: Boolean) {
            CustomMcpSessionToggle.apply(project, server.id, state, restartSession)
        }
    }
}
