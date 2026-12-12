package com.github.catatafishen.agentbridge.settings.launch

import com.github.catatafishen.agentbridge.launch.HostEnvironment
import com.github.catatafishen.agentbridge.launch.LaunchEnvironment
import com.github.catatafishen.agentbridge.launch.LaunchEnvironmentSettings
import com.github.catatafishen.agentbridge.launch.LaunchEnvironments
import com.github.catatafishen.agentbridge.launch.WrapperDefinition
import com.github.catatafishen.agentbridge.launch.WrapperEnvironment
import com.github.catatafishen.agentbridge.services.AgentProfileManager
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.ui.ToolbarDecorator
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.AlignY
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.table.TableView
import com.intellij.util.ui.ColumnInfo
import com.intellij.util.ui.ListTableModel
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.ListSelectionModel

/**
 * Settings | Tools | AgentBridge | Agents | Launch Environments: the places agents can run. The two
 * built-in environments are listed for reference; user-defined wrappers can be added, edited and
 * removed. Each agent page then picks one of these in its "Run in" list.
 */
class LaunchEnvironmentsConfigurable(private val project: Project) : Configurable, SearchableConfigurable {

    /** Working copy of the user's wrappers, saved on Apply. */
    private val wrappers = mutableListOf<WrapperDefinition>()
    private val statusById = mutableMapOf<String, String>()
    private val model = ListTableModel<LaunchEnvironment>(NameColumn(), UsedByColumn(), StatusColumn())
    private val table = TableView(model).apply {
        setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        setShowGrid(false)
    }

    override fun getId(): String = ID
    override fun getDisplayName(): String = "Launch Environments"

    override fun createComponent(): JComponent {
        table.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2) editSelected()
            }
        })
        val decorated = ToolbarDecorator.createDecorator(table)
            .setAddAction { add() }
            .setEditAction { editSelected() }
            .setRemoveAction { removeSelected() }
            .setEditActionUpdater { selectedWrapper() != null }
            .setRemoveActionUpdater { selectedWrapper() != null }
            .disableUpDownActions()
            .createPanel()
        reset()
        return panel {
            row {
                text(
                    "A launch environment decides where an agent CLI runs: on this machine, in the bubblewrap " +
                        "sandbox, or through your own wrapper command for a VM, a container or an ssh host. " +
                        "AgentBridge's tools, approvals and diff review always stay on this machine; the agent " +
                        "reaches them over MCP. Choose an environment for each agent on its page, under " +
                        "<b>Launch</b>.",
                    MAX_LINE_LENGTH_WORD_WRAP
                )
            }
            row { cell(decorated).align(AlignX.FILL).align(AlignY.FILL).resizableColumn() }.resizableRow()
            row {
                comment(
                    "Wrappers need the project at the same absolute path inside the environment, and the agent " +
                        "must be able to reach this machine's MCP port: share the network or forward the port. " +
                        "Agent definitions AgentBridge writes to your home directory (Copilot, Kiro) must be " +
                        "shared too.",
                    MAX_LINE_LENGTH_WORD_WRAP
                )
            }
        }
    }

    override fun isModified(): Boolean = wrappers != LaunchEnvironmentSettings.getInstance().wrappers

    override fun apply() {
        LaunchEnvironmentSettings.getInstance().setWrappers(wrappers)
        refreshRows()
    }

    override fun reset() {
        wrappers.clear()
        wrappers.addAll(LaunchEnvironmentSettings.getInstance().wrappers)
        refreshRows()
    }

    private fun add() {
        val dialog = WrapperEnvironmentDialog(project, null)
        if (!dialog.showAndGet()) return
        wrappers.add(dialog.definition())
        refreshRows()
    }

    private fun editSelected() {
        val selected = selectedWrapper() ?: return
        val dialog = WrapperEnvironmentDialog(project, selected)
        if (!dialog.showAndGet()) return
        val index = wrappers.indexOfFirst { it.id == selected.id }
        if (index >= 0) wrappers[index] = dialog.definition()
        refreshRows()
    }

    private fun removeSelected() {
        val selected = selectedWrapper() ?: return
        val users = agentNames(LaunchEnvironmentSettings.getInstance().agentsUsing(selected.id))
        if (users.isNotEmpty()) {
            val answer = Messages.showYesNoDialog(
                project,
                "'${selected.name}' is used by ${users.joinToString(", ")}. " +
                    "After removing it, they run on this machine.",
                "Remove Launch Environment",
                "Remove",
                "Cancel",
                Messages.getWarningIcon()
            )
            if (answer != Messages.YES) return
        }
        wrappers.removeIf { it.id == selected.id }
        refreshRows()
    }

    private fun selectedWrapper(): WrapperDefinition? =
        (table.selectedObject as? WrapperEnvironment)?.definition()

    private fun refreshRows() = showRows(LaunchEnvironments.all(wrappers))

    private fun showRows(environments: List<LaunchEnvironment>) {
        model.items = environments
        // Availability checks may look executables up on PATH; run them off the UI thread.
        ApplicationManager.getApplication().executeOnPooledThread {
            val statuses = environments.associate { it.id() to (it.unavailableReason()?.let { r -> "✗ $r" } ?: "✓ Available") }
            ApplicationManager.getApplication().invokeLater({
                statusById.putAll(statuses)
                model.fireTableDataChanged()
            }, ModalityState.any())
        }
    }

    private class NameColumn : ColumnInfo<LaunchEnvironment, String>("Name") {
        override fun valueOf(item: LaunchEnvironment): String =
            if (item is WrapperEnvironment) item.displayName() else "${item.displayName()} (built-in)"
    }

    private class UsedByColumn : ColumnInfo<LaunchEnvironment, String>("Used by") {
        override fun valueOf(item: LaunchEnvironment): String =
            agentNames(LaunchEnvironmentSettings.getInstance().agentsUsing(item.id())).joinToString(", ")
                .ifEmpty { if (item.id() == HostEnvironment.HOST_ID) "All other agents" else "" }
    }

    private inner class StatusColumn : ColumnInfo<LaunchEnvironment, String>("Status") {
        override fun valueOf(item: LaunchEnvironment): String = statusById[item.id()] ?: "Checking…"
    }

    companion object {
        const val ID = "com.github.catatafishen.agentbridge.agents.launchEnvironments"

        private fun agentNames(agentIds: List<String>): List<String> = agentIds.map { id ->
            AgentProfileManager.getInstance().getProfile(id)?.displayName ?: id
        }
    }
}
