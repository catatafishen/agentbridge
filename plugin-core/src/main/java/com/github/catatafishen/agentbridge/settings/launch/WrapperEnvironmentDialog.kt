package com.github.catatafishen.agentbridge.settings.launch

import com.github.catatafishen.agentbridge.bridge.AgentConfig
import com.github.catatafishen.agentbridge.launch.LaunchRequest
import com.github.catatafishen.agentbridge.launch.WrapperCommandBuilder
import com.github.catatafishen.agentbridge.launch.WrapperDefinition
import com.github.catatafishen.agentbridge.launch.WrapperEnvironment
import com.github.catatafishen.agentbridge.services.AgentProfile
import com.github.catatafishen.agentbridge.services.AgentProfileManager
import com.github.catatafishen.agentbridge.services.McpServerControl
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.AlignY
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.util.SystemProperties
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.Font
import java.nio.file.Path
import javax.swing.JComponent
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.text.JTextComponent

/**
 * Adds or edits one user-defined launch environment. Shows a live preview of the command for a
 * chosen agent, so the effect of each placeholder is visible before saving.
 */
internal class WrapperEnvironmentDialog(
    private val project: Project,
    /** The definition to edit, or `null` to create a new one from a preset. */
    private val existing: WrapperDefinition?,
) : DialogWrapper(project, true) {

    private val presetCombo = ComboBox(WrapperPresets.ALL.toTypedArray()).apply {
        renderer = textListCellRenderer { it?.label }
    }
    private val presetHint = helpLabel()
    private val nameField = JBTextField()
    private val executableField = JBTextField()
    private val argsArea = JBTextArea(9, 50).apply { font = monospace() }
    private val mcpHostField = JBTextField()
    private val previewAgentCombo = ComboBox(previewAgents().toTypedArray()).apply {
        renderer = textListCellRenderer { it?.displayName }
    }
    private val previewArea = JBTextArea(7, 50).apply {
        isEditable = false
        lineWrap = true
        font = monospace()
        background = UIUtil.getPanelBackground()
    }

    init {
        title = if (existing == null) "Add Launch Environment" else "Edit Launch Environment"
        if (existing == null) {
            presetCombo.addItemListener { applyPreset(presetCombo.selectedItem as WrapperPresets.Preset) }
            applyPreset(WrapperPresets.ALL.first())
        } else {
            nameField.text = existing.name
            executableField.text = existing.executable
            argsArea.text = existing.args.joinToString("\n")
            mcpHostField.text = existing.effectiveMcpHost()
        }
        listOf(nameField, executableField, argsArea, mcpHostField).forEach { onTextChange(it) }
        previewAgentCombo.addItemListener { updatePreview() }
        init()
        updatePreview()
    }

    /** The definition as currently entered; keeps the id when editing. */
    fun definition(): WrapperDefinition {
        val definition = existing?.copy() ?: WrapperDefinition.create("", "", emptyList(), "")
        definition.name = nameField.text.trim()
        definition.executable = executableField.text.trim()
        definition.args = argsArea.text.lines().map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
        definition.mcpHost = mcpHostField.text.trim()
        return definition
    }

    override fun createCenterPanel(): JComponent = panel {
        if (existing == null) {
            row("Start from:") { cell(presetCombo) }
            row("") { cell(presetHint).align(AlignX.FILL) }
        }
        row("Name:") { cell(nameField).align(AlignX.FILL).comment("Shown in the \"Run in\" list on agent pages.") }
        row("Executable:") {
            cell(executableField).align(AlignX.FILL)
                .comment("A name on PATH (docker, ssh) or an absolute path to a script.")
        }
        row("Arguments:") {
            cell(JBScrollPane(argsArea)).align(AlignX.FILL).align(AlignY.FILL).resizableColumn()
                .comment(placeholderHelp())
        }.resizableRow()
        row("") { cell(ActionLink("Insert placeholder…") { showPlaceholderPopup(it.source as JComponent) }) }
        row("MCP host:") {
            cell(mcpHostField).align(AlignX.FILL).comment(
                "How the agent reaches this machine from inside the environment. Keep 127.0.0.1 when the " +
                    "environment shares the network or forwards the port (ssh -R, a VM port forward). " +
                    "AgentBridge's MCP server only listens on this machine's loopback interface."
            )
        }
        group("Preview") {
            row("For agent:") { cell(previewAgentCombo) }
            row { cell(JBScrollPane(previewArea)).align(AlignX.FILL).resizableColumn() }
        }
    }.apply { preferredSize = JBUI.size(640, 640) }

    override fun doValidate(): ValidationInfo? =
        WrapperCommandBuilder.validate(definition()).firstOrNull()?.let { ValidationInfo(it, argsArea) }

    private fun applyPreset(preset: WrapperPresets.Preset) {
        presetHint.text = "<html>${preset.hint}</html>"
        nameField.text = preset.name
        executableField.text = preset.executable
        argsArea.text = preset.args.joinToString("\n")
        mcpHostField.text = preset.mcpHost
    }

    private fun updatePreview() {
        val agent = previewAgentCombo.selectedItem as? AgentProfile ?: return
        val definition = definition()
        val problems = WrapperCommandBuilder.validate(definition)
        previewArea.text = if (problems.isNotEmpty()) {
            problems.joinToString("\n") { "✗ $it" }
        } else {
            LaunchEnvironmentText.preview(WrapperEnvironment(definition), previewRequest(agent))
        }
        previewArea.caretPosition = 0
    }

    private fun previewRequest(agent: AgentProfile): LaunchRequest {
        val binary = agent.customBinaryPath.ifEmpty { agent.binaryName }
        val command = listOf(binary, LaunchPreviewFormatter.MANAGED_ARGUMENTS) + agent.parsedExtraCliArgs()
        val configDirs = AgentConfig.sandboxConfigBindsForAgentId(agent.id, Path.of(SystemProperties.getUserHome()))
        val port = McpServerControl.getInstance(project)?.port ?: 0
        return LaunchRequest(command, agent.id, project.basePath, configDirs, emptyMap(), port)
    }

    private fun showPlaceholderPopup(anchor: JComponent) {
        JBPopupFactory.getInstance()
            .createPopupChooserBuilder(WrapperCommandBuilder.PLACEHOLDERS)
            .setRenderer(textListCellRenderer { "$it — ${PLACEHOLDER_HELP[it].orEmpty()}" })
            .setItemChosenCallback { argsArea.replaceSelection(it) }
            .createPopup()
            .showUnderneathOf(anchor)
    }

    private fun onTextChange(field: JTextComponent) {
        field.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = updatePreview()
            override fun removeUpdate(e: DocumentEvent) = updatePreview()
            override fun changedUpdate(e: DocumentEvent) = updatePreview()
        })
    }

    private companion object {
        val PLACEHOLDER_HELP = mapOf(
            WrapperCommandBuilder.AGENT_COMMAND to "the agent and its arguments, as separate arguments (own line)",
            WrapperCommandBuilder.AGENT_SHELL_COMMAND to "the agent as one shell command, for ssh and sh -c",
            WrapperCommandBuilder.PROJECT_DIR to "the project directory",
            WrapperCommandBuilder.MCP_PORT to "this project's AgentBridge MCP port",
            WrapperCommandBuilder.MCP_URL to "the MCP URL the agent uses",
            WrapperCommandBuilder.AGENT_ID to "the agent id, e.g. claude-cli",
        )

        fun placeholderHelp(): String =
            "One argument per line. Exactly one line must be <code>${WrapperCommandBuilder.AGENT_COMMAND}</code> " +
                "or contain <code>${WrapperCommandBuilder.AGENT_SHELL_COMMAND}</code>."

        /** Agents that start a CLI process; Koog runs inside the IDE and has no launch environment. */
        fun previewAgents(): List<AgentProfile> = AgentProfileManager.getInstance().allProfiles
            .filter { it.id != AgentProfileManager.KOOG_PROFILE_ID }

        fun monospace() = Font(Font.MONOSPACED, Font.PLAIN, JBUI.Fonts.label().size)

        fun helpLabel() = JBLabel().apply {
            foreground = UIUtil.getContextHelpForeground()
            setAllowAutoWrapping(true)
        }
    }
}
