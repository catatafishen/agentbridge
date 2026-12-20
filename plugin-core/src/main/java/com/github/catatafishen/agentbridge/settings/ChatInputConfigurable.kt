package com.github.catatafishen.agentbridge.settings

import com.github.catatafishen.agentbridge.psi.FollowAgentScope
import com.github.catatafishen.agentbridge.psi.PlatformApiCompat
import com.github.catatafishen.agentbridge.services.ActiveAgentManager
import com.github.catatafishen.agentbridge.services.CleanupSettings
import com.github.catatafishen.agentbridge.ui.ChatToolWindowContent
import com.github.catatafishen.agentbridge.ui.NativeChatPanel
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.dsl.builder.*

class ChatInputConfigurable(private val project: Project) :
    BoundConfigurable("UI/UX"),
    SearchableConfigurable {

    override fun getId(): String = "com.github.catatafishen.agentbridge.ui-ux"

    private val s get() = ChatInputSettings.getInstance()
    private val mcp get() = McpServerSettings.getInstance(project)
    private val cleanup get() = CleanupSettings.getInstance(project)

    // Captured on panel creation; used to get DataContext for settings navigation.
    private var keymapLink: ActionLink? = null

    @Suppress("LongMethod", "kotlin:S3776")
    override fun createPanel() = panel {
        row {
            comment(
                "Appearance and interaction settings for the chat panel, input area, and editor integration."
            )
        }
        separator()
        row {
            checkBox("Show keyboard shortcut hints in chat input")
                .comment("Display shortcut hints centered inside the input area when it is empty.")
                .bindSelected({ s.isShowShortcutHints }, { s.isShowShortcutHints = it })
        }
        row {
            keymapLink = link("Customize keyboard shortcuts…") {
                val comp = keymapLink
                val navigated =
                    comp != null && PlatformApiCompat.navigateInOpenSettingsDialog(comp, "preferences.keymap")
                if (!navigated) {
                    ShowSettingsUtil.getInstance().showSettingsDialog(project, "Keymap")
                }
            }.component
        }
        separator()
        row {
            checkBox("Enable soft wraps in chat input")
                .comment("Wrap long lines in the chat input instead of scrolling horizontally.")
                .bindSelected({ s.isSoftWrapsEnabled }, { s.isSoftWrapsEnabled = it })
        }
        separator()
        lateinit var smartPaste: Cell<JBCheckBox>
        row {
            smartPaste = checkBox("Enable smart paste")
                .comment("Intercept large clipboard pastes to create scratch files or inline file references.")
                .bindSelected({ s.isSmartPasteEnabled }, { s.isSmartPasteEnabled = it })
        }
        row("Min lines to trigger:") {
            spinner(1..100, 1)
                .comment("Clipboard content with more lines than this triggers Smart Paste.")
                .bindIntValue({ s.smartPasteMinLines }, { s.smartPasteMinLines = it })
                .enabledIf(smartPaste.selected)
        }
        row("Min characters to trigger:") {
            spinner(50..10_000, 50)
                .comment("Clipboard content with more characters than this triggers Smart Paste.")
                .bindIntValue({ s.smartPasteMinChars }, { s.smartPasteMinChars = it })
                .enabledIf(smartPaste.selected)
        }
        separator()
        row("File search trigger:") {
            comboBox(listOf("#", "@", ""))
                .comment("Character that opens the file search popup in the chat input.")
                .applyToComponent {
                    // UNCHECKED_CAST: ComboBoxWithWidePopup's E! platform type requires an explicit
                    // cast; the renderer is correct at runtime.
                    @Suppress("UNCHECKED_CAST")
                    renderer = object : com.intellij.ui.SimpleListCellRenderer<String>() {
                        override fun customize(
                            list: javax.swing.JList<out String>,
                            value: String?,
                            index: Int,
                            selected: Boolean,
                            hasFocus: Boolean
                        ) {
                            text = when (value) {
                                "#" -> "# (VS Code style)"
                                "@" -> "@ (AI Assistant style)"
                                else -> "Disabled"
                            }
                        }
                    } as javax.swing.ListCellRenderer<in String>
                }
                .bindItem({ s.fileSearchTrigger }, { s.fileSearchTrigger = it ?: "#" })
        }
        separator()
        lateinit var followAgent: Cell<JBCheckBox>
        row {
            followAgent = checkBox(
                "Follow Agent — open files and highlight regions as the agent reads or edits them"
            )
                .comment(
                    "Works independently of the connected agent — any external agent accessing " +
                        "the MCP server will trigger follow-mode when this is enabled."
                )
                .bindSelected(
                    { ActiveAgentManager.getFollowAgentFiles(project) },
                    { ActiveAgentManager.setFollowAgentFiles(project, it) }
                )
        }
        indent {
            row("Open files for:") {
                comboBox(FollowAgentScope.entries.toList(), SimpleListCellRenderer.create("") {
                    when (it) {
                        FollowAgentScope.READS_AND_EDITS -> "Reads and edits"
                        FollowAgentScope.EDITS -> "Edits only"
                        FollowAgentScope.READS -> "Reads only"
                    }
                })
                    .comment(
                        "Which of the agent's file operations open the file in the editor and leave it open. " +
                            "A file the agent only needs for the other kind is opened briefly (if allowed below) " +
                            "and closed again, as when Follow Agent is off. A tool call that may do either, " +
                            "such as a shell command, is followed only with Reads and edits."
                    )
                    .bindItem(
                        { ActiveAgentManager.getFollowAgentScope(project) },
                        { ActiveAgentManager.setFollowAgentScope(project, it ?: FollowAgentScope.READS_AND_EDITS) }
                    )
                    .enabledIf(followAgent.selected)
            }
            row {
                checkBox("Show result tool windows")
                    .comment(
                        "Bring up the build output, the git log at a new commit, the commit view, the database " +
                            "view and the chat history search when a tool's result is shown there."
                    )
                    .bindSelected(
                        { ActiveAgentManager.getFollowAgentToolWindows(project) },
                        { ActiveAgentManager.setFollowAgentToolWindows(project, it) }
                    )
                    .enabledIf(followAgent.selected)
            }
            row {
                checkBox("Open files temporarily for code quality data")
                    .comment(
                        "When Follow Agent is disabled, tools like <code>get_highlights</code> and " +
                            "action tools still briefly open files to collect live code analysis data. " +
                            "Disable this to prevent <em>all</em> background file opens — those tools " +
                            "will return an error unless the file is already open when Follow Agent is off."
                    )
                    .bindSelected(
                        { ActiveAgentManager.getAllowTransientFileOpens(project) },
                        { ActiveAgentManager.setAllowTransientFileOpens(project, it) }
                    )
            }
        }
        row {
            checkBox("Bring the Run window forward when the agent runs a command")
                .comment(
                    "Commands the agent runs with <code>run_command</code>, and hooks shown in the Run panel, " +
                        "always get a Run tab. When this is on, the Run window opens and takes focus unless " +
                        "the chat has focus. When off, the tab is added in the background and the window " +
                        "is never opened or focused."
                )
                .bindSelected(
                    { ActiveAgentManager.getRaiseRunWindow(project) },
                    { ActiveAgentManager.setRaiseRunWindow(project, it) }
                )
        }
        row {
            checkBox("Automatically open edit approvals in the editor diff")
                .comment(
                    "When an agent asks to edit a file, automatically show the proposed change " +
                        "as a diff tab in the editor area when the approval card " +
                        "appears in chat. The decision buttons stay in the chat card."
                )
                .bindSelected(
                    { ActiveAgentManager.getEditApprovalAutoDiff(project) },
                    { ActiveAgentManager.setEditApprovalAutoDiff(project, it) }
                )
        }
        row {
            checkBox("Enable smooth scrolling in chat panel")
                .comment("⚠ May cause screen tearing on some systems")
                .bindSelected({ mcp.isSmoothScrollEnabled }, { mcp.isSmoothScrollEnabled = it })
        }
        row {
            checkBox("Show turn stats below messages (duration, tokens, lines changed)")
                .comment(
                    "Displays a summary footer below the last message of each agent turn. " +
                        "Disabling saves vertical space."
                )
                .bindSelected({ mcp.isShowTurnStats }, { mcp.isShowTurnStats = it })
        }
        row {
            checkBox("Show prompt navigator (a dot for each prompt beside the chat)")
                .comment("Hover a dot to preview its prompt; click it to scroll the chat there.")
                .bindSelected(::isPromptRailEnabled, ::setPromptRailEnabled)
        }
        separator()
        row("Scratch file retention (hours, 0 = forever):") {
            spinner(0..8760, 1)
                .bindIntValue(
                    { cleanup.scratchRetentionHours },
                    { cleanup.scratchRetentionHours = it }
                )
        }
        lateinit var autoCloseTabs: Cell<JBCheckBox>
        row {
            autoCloseTabs = checkBox("Auto-close agent tabs between turns")
                .bindSelected({ cleanup.isAutoCloseAgentTabs }, { cleanup.isAutoCloseAgentTabs = it })
        }
        row {
            checkBox("Also close running terminal tabs")
                .bindSelected(
                    { cleanup.isAutoCloseRunningTerminals },
                    { cleanup.isAutoCloseRunningTerminals = it }
                )
                .enabledIf(autoCloseTabs.selected)
        }
        separator()
        row("When the agent finishes before you act on a nudge:") {
            comboBox(ChatInputSettings.UnhandledNudgeMode.entries.toList())
                .comment(
                    "\"Restore into chat input\" prepends the unsent nudge to the input area instead of firing it."
                )
                .applyToComponent {
                    // UNCHECKED_CAST: ComboBoxWithWidePopup's E! platform type requires an explicit
                    // cast; the renderer is correct at runtime.
                    @Suppress("UNCHECKED_CAST")
                    renderer =
                        object : com.intellij.ui.SimpleListCellRenderer<ChatInputSettings.UnhandledNudgeMode>() {
                            override fun customize(
                                list: javax.swing.JList<out ChatInputSettings.UnhandledNudgeMode>,
                                value: ChatInputSettings.UnhandledNudgeMode?,
                                index: Int,
                                selected: Boolean,
                                hasFocus: Boolean
                            ) {
                                text = when (value) {
                                    ChatInputSettings.UnhandledNudgeMode.AUTO_SEND -> "Auto-send as a new prompt"
                                    ChatInputSettings.UnhandledNudgeMode.RESTORE_INTO_INPUT -> "Restore into chat input"
                                    null -> ""
                                }
                            }
                        } as javax.swing.ListCellRenderer<in ChatInputSettings.UnhandledNudgeMode>
                }
                .bindItem(
                    { s.unhandledNudgeMode },
                    { s.unhandledNudgeMode = it ?: ChatInputSettings.UnhandledNudgeMode.AUTO_SEND }
                )
        }
        separator()
        row("Usage-limit recovery prompt:") {
            textField()
                .align(AlignX.FILL)
                .resizableColumn()
                .comment(
                    "When an agent refuses a prompt for a usage limit and says when it resets, this prompt is " +
                        "queued and sent then. Leave empty to turn this off."
                )
                .bindText(
                    { RateLimitRecoverySettings.prompt },
                    { RateLimitRecoverySettings.prompt = it }
                )
        }
        separator()
        row {
            checkBox("Auto-pause when typing")
                .comment(
                    "Automatically pauses the agent when you start typing in the chat input."
                )
                .bindSelected({ s.isPauseOnInputFocus }, { s.isPauseOnInputFocus = it })
        }
        separator()
        row {
            comment("Tool call timeout: how long to wait before asking what to do.")
        }
        lateinit var timeoutDialogEnabled: Cell<JBCheckBox>
        row {
            timeoutDialogEnabled = checkBox("Show timeout dialog for slow tool calls")
                .comment("When disabled, slow tool calls wait silently until they complete or are cancelled.")
                .bindSelected({ s.isToolTimeoutDialogEnabled }, { s.isToolTimeoutDialogEnabled = it })
        }
        row("Initial timeout (seconds):") {
            spinner(10..3600, 5)
                .comment(
                    "Seconds to wait for a tool call before showing the \"still running\" dialog. " +
                        "Default: 60. The dialog is not shown when you are reviewing diffs."
                )
                .bindIntValue({ s.toolTimeoutSeconds }, { s.toolTimeoutSeconds = it })
                .enabledIf(timeoutDialogEnabled.selected)
        }
        row("First wait extension (minutes):") {
            spinner(1..60, 1)
                .comment("First option in the \"still running\" dialog — wait this many extra minutes.")
                .bindIntValue({ s.toolTimeoutExtension1Minutes }, { s.toolTimeoutExtension1Minutes = it })
                .enabledIf(timeoutDialogEnabled.selected)
        }
        row("Second wait extension (minutes):") {
            spinner(1..60, 1)
                .comment("Second option in the \"still running\" dialog — wait this many extra minutes.")
                .bindIntValue({ s.toolTimeoutExtension2Minutes }, { s.toolTimeoutExtension2Minutes = it })
                .enabledIf(timeoutDialogEnabled.selected)
        }
        onApply {
            val chatContent = ChatToolWindowContent.getInstance(project)
            chatContent?.setSoftWrapsEnabled(s.isSoftWrapsEnabled)
            chatContent?.setShortcutHintsVisible()
        }
    }

    private fun isPromptRailEnabled(): Boolean =
        PropertiesComponent.getInstance(project).getBoolean(NativeChatPanel.PREF_SHOW_PROMPT_RAIL, true)

    private fun setPromptRailEnabled(enabled: Boolean) {
        val chat = NativeChatPanel.getInstance(project)
        if (chat != null) {
            chat.setPromptRailEnabled(enabled)
        } else {
            PropertiesComponent.getInstance(project).setValue(NativeChatPanel.PREF_SHOW_PROMPT_RAIL, enabled, true)
        }
    }
}
