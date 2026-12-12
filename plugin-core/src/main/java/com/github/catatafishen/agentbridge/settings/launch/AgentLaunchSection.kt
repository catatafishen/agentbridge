package com.github.catatafishen.agentbridge.settings.launch

import com.github.catatafishen.agentbridge.bridge.AgentConfig
import com.github.catatafishen.agentbridge.launch.LaunchCompatibility
import com.github.catatafishen.agentbridge.launch.LaunchEnvironment
import com.github.catatafishen.agentbridge.launch.LaunchEnvironmentSettings
import com.github.catatafishen.agentbridge.launch.LaunchEnvironments
import com.github.catatafishen.agentbridge.launch.LaunchRequest
import com.github.catatafishen.agentbridge.psi.PlatformApiCompat
import com.github.catatafishen.agentbridge.services.ActiveAgentManager
import com.github.catatafishen.agentbridge.services.AgentProfileManager
import com.github.catatafishen.agentbridge.services.McpServerControl
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.Panel
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.util.SystemProperties
import com.intellij.util.execution.ParametersListUtil
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.Font
import java.nio.file.Path
import javax.swing.DefaultComboBoxModel
import javax.swing.JTextArea
import javax.swing.event.AncestorEvent
import javax.swing.event.AncestorListener
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.text.JTextComponent

/**
 * The "Launch" group shared by every CLI agent page: where the agent runs, its extra arguments, and
 * a preview of the exact command. Replaces the former bwrap-only sandbox group, so every agent page
 * has the same launch controls in the same place.
 *
 * Environments are defined once on [LaunchEnvironmentsConfigurable]; this section only chooses one.
 */
internal class AgentLaunchSection(
    private val project: Project,
    /** Stable agent id, e.g. `copilot` or `claude-cli`. */
    private val agentId: String,
    /** Display name used in labels and messages, e.g. "GitHub Copilot". */
    private val displayName: String,
    /** Binary name looked up on PATH when no path is configured, e.g. `copilot`. */
    private val binaryName: String,
) {

    private val environmentModel = DefaultComboBoxModel<LaunchEnvironment>()
    private val environmentCombo = ComboBox(environmentModel).apply {
        renderer = textListCellRenderer { it?.displayName() }
    }
    private val descriptionLabel = helpLabel()
    private val problemLabel = JBLabel().apply { foreground = JBColor.RED }
    private val warningLabel = JBLabel().apply { foreground = JBColor.ORANGE }
    private val executionNoteLabel = helpLabel()
    private var extraArgsField: JTextComponent? = null
    private val previewArea = JTextArea(6, 60).apply {
        isEditable = false
        lineWrap = true
        font = Font(Font.MONOSPACED, Font.PLAIN, JBUI.Fonts.label().size)
        background = UIUtil.getPanelBackground()
        border = JBUI.Borders.empty(4)
    }
    private val binaryPathField = JBTextField().apply {
        emptyText.text = "Auto-detect (leave empty)"
        onTextChange(this)
    }

    /** Bumped on every refresh so a slow availability check cannot overwrite a newer one. */
    private var refreshGeneration = 0

    init {
        environmentCombo.addItemListener { refresh() }
        // Environments are edited on their own page; pick up applied changes whenever this page is shown.
        environmentCombo.addAncestorListener(object : AncestorListener {
            override fun ancestorAdded(event: AncestorEvent) = reloadEnvironments()
            override fun ancestorRemoved(event: AncestorEvent) = Unit
            override fun ancestorMoved(event: AncestorEvent) = Unit
        })
    }

    fun render(panel: Panel) = with(panel) {
        group("Launch") {
            row("Run in:") {
                cell(environmentCombo)
                    .onIsModified { selectedId() != settings().getSelectedId(agentId) }
                    .onReset { reloadEnvironments(fromSettings = true) }
                    .onApply { applySelection() }
                link("Manage environments…") { openEnvironmentsPage() }
            }
            row { cell(descriptionLabel) }
            row { cell(problemLabel) }
            row { cell(warningLabel) }
            row("Additional arguments:") {
                textField()
                    .align(AlignX.FILL)
                    .resizableColumn()
                    .applyToComponent {
                        emptyText.text = "e.g. --debug (leave empty for none)"
                        extraArgsField = this
                        onTextChange(this)
                    }
                    .comment(
                        "Appended after AgentBridge's own arguments, so they win for last-wins flags. " +
                            "Quoted values are supported (e.g. <code>--flag \"value with spaces\"</code>)."
                    )
                    .bindText(
                        { AgentProfileManager.getInstance().loadExtraCliArgs(agentId) },
                        { AgentProfileManager.getInstance().saveExtraCliArgs(agentId, it.trim()) }
                    )
            }
            collapsibleGroup("Command preview") {
                row {
                    comment(
                        "What AgentBridge runs to start $displayName. " +
                            "<code>${LaunchPreviewFormatter.MANAGED_ARGUMENTS}</code> stands for the " +
                            "arguments AgentBridge adds per session."
                    )
                }
                row {
                    cell(JBScrollPane(previewArea)).align(AlignX.FILL).resizableColumn()
                }
            }
            row { cell(executionNoteLabel) }
        }
        reloadEnvironments(fromSettings = true)
    }

    /**
     * The "<agent> binary" row. The section owns the field, so the command preview always shows
     * the path being typed. Place it where the page lists installation details.
     */
    fun binaryPathRow(panel: Panel, label: String, comment: String = "Leave empty to auto-detect on PATH.") =
        with(panel) {
            row(label) {
                cell(binaryPathField)
                    .align(AlignX.FILL)
                    .resizableColumn()
                    .comment(comment)
                    .bindText(
                        { AgentProfileManager.getInstance().loadBinaryPath(agentId).orEmpty() },
                        { AgentProfileManager.getInstance().saveBinaryPath(agentId, it.trim()) }
                    )
            }
        }

    /** The binary path as currently typed; blank means auto-detect. */
    fun typedBinaryPath(): String = binaryPathField.text.trim()

    /** Called by the configurable's `reset()` to refresh status and preview. */
    fun reset() = refresh()

    /**
     * Reloads the environment list from settings. Keeps the user's unsaved choice unless
     * [fromSettings] asks for the stored one (on reset).
     */
    private fun reloadEnvironments(fromSettings: Boolean = false) {
        val stored = settings().getSelectedId(agentId)
        val wanted = if (fromSettings) stored else selectedId() ?: stored
        val all = LaunchEnvironments.all(settings().wrappers)
        environmentModel.removeAllElements()
        all.forEach(environmentModel::addElement)
        // A selection that no longer exists leaves the combo empty, which refresh() reports as a
        // problem instead of silently showing "This machine".
        environmentCombo.selectedItem = all.firstOrNull { it.id() == wanted }
        refresh()
    }

    private fun selectedId(): String? = (environmentCombo.selectedItem as? LaunchEnvironment)?.id()

    private fun applySelection() {
        val environment = environmentCombo.selectedItem as? LaunchEnvironment
            ?: throw ConfigurationException("Choose where $displayName runs.")
        LaunchCompatibility.blockingReason(agentId, environment)?.let { throw ConfigurationException(it) }
        val changed = environment.id() != settings().getSelectedId(agentId)
        settings().setSelectedId(agentId, environment.id())
        if (changed) offerSessionRestart()
    }

    private fun refresh() {
        val environment = environmentCombo.selectedItem as? LaunchEnvironment
        if (environment == null) {
            refreshGeneration++
            descriptionLabel.text = ""
            problemLabel.text = "The selected launch environment no longer exists. Choose another one."
            warningLabel.text = ""
            executionNoteLabel.text = ""
            previewArea.text = ""
            return
        }
        descriptionLabel.text = html(LaunchEnvironmentText.describe(environment, displayName))
        executionNoteLabel.text = html(LaunchEnvironmentText.executionNote(environment, displayName))
        warningLabel.text = html(*LaunchCompatibility.warnings(agentId, environment).map { "⚠ $it" }.toTypedArray())
        previewArea.text = LaunchEnvironmentText.preview(environment, previewRequest())
        previewArea.caretPosition = 0

        val generation = ++refreshGeneration
        val blocking = LaunchCompatibility.blockingReason(agentId, environment)
        if (blocking != null) {
            problemLabel.text = html("✗ $blocking")
            return
        }
        problemLabel.text = ""
        // unavailableReason() may look executables up on PATH, so keep it off the UI thread.
        ApplicationManager.getApplication().executeOnPooledThread {
            val reason = environment.unavailableReason()
            ApplicationManager.getApplication().invokeLater({
                if (generation == refreshGeneration) {
                    problemLabel.text = reason?.let { html("✗ Cannot be used here: $it") }.orEmpty()
                }
            }, ModalityState.any())
        }
    }

    private fun previewRequest(): LaunchRequest {
        val binary = typedBinaryPath().ifEmpty { binaryName }
        val command = listOf(binary, LaunchPreviewFormatter.MANAGED_ARGUMENTS) +
            ParametersListUtil.parse(extraArgsField?.text?.trim().orEmpty())
        val configDirs = AgentConfig.sandboxConfigBindsForAgentId(agentId, Path.of(SystemProperties.getUserHome()))
        val port = McpServerControl.getInstance(project)?.port ?: 0
        return LaunchRequest(command, agentId, project.basePath, configDirs, emptyMap(), port)
    }

    private fun openEnvironmentsPage() {
        if (!PlatformApiCompat.navigateInOpenSettingsDialog(environmentCombo, LaunchEnvironmentsConfigurable.ID)) {
            ShowSettingsUtil.getInstance().showSettingsDialog(project, LaunchEnvironmentsConfigurable::class.java)
        }
    }

    /**
     * If this agent is running in any open project, asks whether to restart it so the new
     * environment applies. Declining keeps the setting; it applies to the next start.
     */
    private fun offerSessionRestart() {
        val running = ProjectManager.getInstance().openProjects
            .map { ActiveAgentManager.getInstance(it) }
            .filter { it.clientIfRunning != null && it.activeProfileId == agentId }
        if (running.isEmpty()) return
        val sessions = if (running.size == 1) "The running session" else "${running.size} running sessions"
        val choice = Messages.showYesNoDialog(
            "$displayName now runs in a different launch environment. $sessions must restart to use it.\n\n" +
                "Restart now?",
            "Launch Environment Changed",
            "Restart Now",
            "Later",
            Messages.getQuestionIcon()
        )
        if (choice == Messages.YES) {
            ApplicationManager.getApplication().invokeLater { running.forEach { it.restart() } }
        }
    }

    private fun onTextChange(field: JTextComponent) {
        field.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = refresh()
            override fun removeUpdate(e: DocumentEvent) = refresh()
            override fun changedUpdate(e: DocumentEvent) = refresh()
        })
    }

    private fun settings() = LaunchEnvironmentSettings.getInstance()

    private companion object {
        fun helpLabel() = JBLabel().apply {
            foreground = UIUtil.getContextHelpForeground()
            setAllowAutoWrapping(true)
            setCopyable(true)
        }

        /**
         * Escapes [lines] and joins them as HTML, so an auto-wrapping label wraps long text at the
         * page width instead of widening the page. Empty input gives an empty (hidden) label.
         */
        fun html(vararg lines: String): String =
            if (lines.isEmpty()) "" else lines.joinToString("<br>", "<html>", "</html>") { StringUtil.escapeXmlEntities(it) }
    }
}
