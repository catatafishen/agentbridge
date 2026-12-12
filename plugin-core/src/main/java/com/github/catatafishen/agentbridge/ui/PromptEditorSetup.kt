package com.github.catatafishen.agentbridge.ui

import com.github.catatafishen.agentbridge.client.SlashCommandInfo
import com.github.catatafishen.agentbridge.services.ActiveAgentManager
import com.github.catatafishen.agentbridge.services.AgentNudgeService
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.EditorTextField
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import java.awt.*
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import javax.swing.*

/**
 * Encapsulates all prompt editor wiring: key bindings, paste interception,
 * drag-and-drop handling, trigger-character detection, context menu, and
 * slash-command autocomplete. Constructed once per chat session when the
 * editor is created, and delegates user actions back to the host via [Callbacks].
 *
 * Listeners are registered against [parentDisposable] (the tool window), never the project:
 * the project outlives a dynamic plugin unload, so project-scoped listeners would keep the
 * prompt editor, the whole chat UI and the old plugin class loader alive.
 */
internal class PromptEditorSetup(
    private val project: Project,
    private val parentDisposable: Disposable,
    private val promptTextArea: EditorTextField,
    private val contextManager: PromptContextManager,
    private val pasteToScratchHandler: PasteToScratchHandler,
    private val pasteAttachmentHandler: PasteAttachmentHandler,
    private val agentManager: ActiveAgentManager,
    private val callbacks: Callbacks
) {

    interface Callbacks {
        fun onSendOrStop()
        fun onNudge()
        fun onQueue()
        fun onForceStopAndSend()
        fun onStopAgent()
        fun onNewConversation()
        fun clearAndRemoveNudge(id: String)
        fun refreshShortcutHints()
        val isSending: Boolean
        val activeBubbleId: String?
        val queuedTexts: ArrayDeque<String>
        val consolePanel: ChatPanelApi
        val authPendingError: Any?
    }

    private val history = PromptHistory()

    private var autocompletePopup: com.intellij.openapi.ui.popup.JBPopup? = null

    fun setupKeyBindings(editor: EditorEx) {
        val contentComponent = editor.contentComponent
        registerEnterSend(contentComponent)
        registerShiftEnterNewLine(editor, contentComponent)
        registerCtrlEnterNudge(contentComponent)
        registerCtrlShiftEnterQueue(contentComponent)
        registerShowShortcutsPopup(contentComponent)
        registerUpArrowRecall(contentComponent)
        registerDownArrowHistory(contentComponent)
        registerPasteIntercept(editor, contentComponent)
        registerTriggerCharDetection(editor)
        registerHistoryIndicatorListeners(editor)
        registerEscStop(contentComponent)
    }

    fun setupContextMenu(editor: EditorEx) {
        val group = DefaultActionGroup().apply {
            val editorPopup = ActionManager.getInstance().getAction("EditorPopupMenu")
            if (editorPopup != null) {
                add(editorPopup)
            }

            addSeparator()

            add(object : AnAction("Attach Current File", null, AllIcons.Actions.AddFile) {
                override fun actionPerformed(e: AnActionEvent) = contextManager.handleAddCurrentFile()
            })
            add(object : AnAction("Attach Editor Selection", null, AllIcons.Actions.AddMulticaret) {
                override fun actionPerformed(e: AnActionEvent) = contextManager.handleAddSelection()
            })
            add(object : AnAction("Clear Attachments", null, AllIcons.Actions.GC) {
                override fun actionPerformed(e: AnActionEvent) {
                    contextManager.clearInlineChips(editor)
                }

                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = contextManager.collectInlineContextItems().isNotEmpty()
                }
            })

            addSeparator()

            add(object : AnAction("New Conversation", null, AllIcons.General.Add) {
                override fun actionPerformed(e: AnActionEvent) {
                    callbacks.onNewConversation()
                }
            })
        }

        editor.installPopupHandler(
            com.intellij.openapi.editor.impl.ContextMenuPopupHandler.Simple(group)
        )
    }

    fun setupDragDrop(editor: EditorEx) {
        editor.contentComponent.dropTarget = java.awt.dnd.DropTarget(
            editor.contentComponent, java.awt.dnd.DnDConstants.ACTION_COPY,
            object : java.awt.dnd.DropTargetAdapter() {
                override fun dragEnter(dtde: java.awt.dnd.DropTargetDragEvent) {
                    dtde.acceptDrag(java.awt.dnd.DnDConstants.ACTION_COPY)
                }

                override fun dragOver(dtde: java.awt.dnd.DropTargetDragEvent) {
                    dtde.acceptDrag(java.awt.dnd.DnDConstants.ACTION_COPY)
                }

                override fun drop(dtde: java.awt.dnd.DropTargetDropEvent) {
                    handleDrop(dtde, editor)
                }
            })
    }

    fun checkSlashCommandAutocomplete() {
        // Use non-blocking accessor — must never trigger lazy client startup on EDT
        val client = agentManager.getClientIfRunning() ?: return
        val commands = mutableListOf(
            SlashCommandInfo("/session-restart", "Restart the current session (keep history)"),
            SlashCommandInfo("/session-clear", "Clear the current session and start fresh")
        )
        commands.addAll(client.availableCommandDetails)
        if (commands.isEmpty()) return

        val matches = PromptEditorLogic.filterSlashCommands(promptTextArea.text, commands)

        if (matches.isEmpty()) {
            autocompletePopup?.cancel()
            return
        }

        showAutocompletePopup(matches)
    }

    private fun showAutocompletePopup(commands: List<SlashCommandInfo>) {
        autocompletePopup?.cancel()

        val list = object : JBList<SlashCommandInfo>(commands) {
            override fun getPreferredSize(): Dimension {
                val size = super.getPreferredSize()
                val maxWidth = (promptTextArea.width * 0.9).toInt().coerceAtLeast(300)
                return Dimension(size.width.coerceAtMost(maxWidth), size.height)
            }
        }.apply {
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            cellRenderer = object : DefaultListCellRenderer() {
                override fun getListCellRendererComponent(
                    list: JList<*>?,
                    value: Any?,
                    index: Int,
                    isSelected: Boolean,
                    cellHasFocus: Boolean
                ): Component {
                    val cmd = value as? SlashCommandInfo ?: return this
                    val display = if (cmd.description.isNotEmpty()) {
                        "${cmd.name}  —  ${cmd.description}"
                    } else cmd.name
                    super.getListCellRendererComponent(list, display, index, isSelected, cellHasFocus)
                    return this
                }
            }
            addKeyListener(object : KeyAdapter() {
                override fun keyPressed(e: KeyEvent) {
                    if (e.keyCode != KeyEvent.VK_BACK_SPACE) return
                    autocompletePopup?.cancel()
                    autocompletePopup = null
                    val editor = promptTextArea.editor ?: return
                    val caret = editor.caretModel.offset
                    // Find the last non-slash character and delete the slash prefix
                    val text = editor.document.text
                    val slashIdx = text.lastIndexOf('/', (caret - 1).coerceAtMost(text.length - 1))
                    if (slashIdx >= 0) {
                        com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) {
                            editor.document.deleteString(slashIdx, slashIdx + 1)
                            editor.caretModel.moveToOffset(slashIdx.coerceAtMost(editor.document.textLength))
                        }
                    }
                }
            })
        }

        val popup = JBPopupFactory.getInstance()
            .createComponentPopupBuilder(list, list)
            .setTitle("Commands")
            .setResizable(false)
            .setMovable(false)
            .setCancelOnClickOutside(true)
            .setCancelKeyEnabled(true)
            .createPopup()

        list.addListSelectionListener { e ->
            if (!e.valueIsAdjusting) {
                val selected = list.selectedValue ?: return@addListSelectionListener
                popup.cancel()
                promptTextArea.text = selected.name
            }
        }

        autocompletePopup = popup
        popup.showInBestPositionFor(promptTextArea.editor ?: return)
    }

    private fun registerEnterSend(contentComponent: JComponent) {
        object : AnAction() {
            override fun actionPerformed(e: AnActionEvent) {
                when (PromptEditorLogic.resolveEnterAction(
                    promptTextArea.text,
                    callbacks.authPendingError != null,
                    callbacks.isSending
                )) {
                    "send" -> callbacks.onSendOrStop()
                    "nudge" -> callbacks.onNudge()
                }
            }
        }.registerCustomShortcutSet(
            PromptShortcutAction.resolveShortcutSet(
                PromptShortcutAction.SEND_ID,
                KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0)
            ),
            contentComponent
        )
    }

    private fun registerShiftEnterNewLine(editor: EditorEx, contentComponent: JComponent) {
        object : AnAction() {
            override fun actionPerformed(e: AnActionEvent) {
                val offset = editor.caretModel.offset
                com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) {
                    editor.document.insertString(offset, "\n")
                }
                editor.caretModel.moveToOffset(offset + 1)
            }
        }.registerCustomShortcutSet(
            PromptShortcutAction.resolveShortcutSet(
                PromptShortcutAction.NEW_LINE_ID,
                KeyStroke.getKeyStroke(
                    KeyEvent.VK_ENTER,
                    java.awt.event.InputEvent.SHIFT_DOWN_MASK
                )
            ),
            contentComponent
        )
    }

    private fun registerCtrlEnterNudge(contentComponent: JComponent) {
        object : AnAction() {
            override fun actionPerformed(e: AnActionEvent) = callbacks.onForceStopAndSend()
        }.registerCustomShortcutSet(
            PromptShortcutAction.resolveShortcutSet(
                PromptShortcutAction.STOP_AND_SEND_ID,
                KeyStroke.getKeyStroke(
                    KeyEvent.VK_ENTER,
                    java.awt.event.InputEvent.CTRL_DOWN_MASK
                )
            ),
            contentComponent
        )
    }

    private fun registerCtrlShiftEnterQueue(contentComponent: JComponent) {
        object : AnAction() {
            override fun actionPerformed(e: AnActionEvent) = callbacks.onQueue()
        }.registerCustomShortcutSet(
            PromptShortcutAction.resolveShortcutSet(
                PromptShortcutAction.QUEUE_ID,
                KeyStroke.getKeyStroke(
                    KeyEvent.VK_ENTER,
                    java.awt.event.InputEvent.CTRL_DOWN_MASK or java.awt.event.InputEvent.SHIFT_DOWN_MASK
                )
            ),
            contentComponent
        )
    }

    private fun registerEscStop(contentComponent: JComponent) {
        object : AnAction() {
            override fun actionPerformed(e: AnActionEvent) {
                if (callbacks.isSending) callbacks.onStopAgent()
            }
        }.registerCustomShortcutSet(
            PromptShortcutAction.resolveShortcutSet(
                PromptShortcutAction.STOP_AGENT_ID,
                KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0)
            ),
            contentComponent
        )
    }

    private fun registerShowShortcutsPopup(contentComponent: JComponent) {
        object : AnAction() {
            override fun actionPerformed(e: AnActionEvent) = ShortcutCheatSheetPopup.show(promptTextArea)
        }.registerCustomShortcutSet(
            PromptShortcutAction.resolveShortcutSet(
                PromptShortcutAction.SHOW_SHORTCUTS_ID,
                KeyStroke.getKeyStroke(
                    KeyEvent.VK_SLASH,
                    java.awt.event.InputEvent.CTRL_DOWN_MASK
                )
            ),
            contentComponent
        )
    }

    /**
     * Up-arrow recall: when the prompt is empty and a nudge or queued message
     * is pending, pop the most recent one back into the input box for editing.
     */
    private fun registerUpArrowRecall(contentComponent: JComponent) {
        object : AnAction() {
            override fun getActionUpdateThread(): ActionUpdateThread =
                ActionUpdateThread.EDT

            override fun update(e: AnActionEvent) {
                val empty = promptTextArea.text.isEmpty()
                e.presentation.isEnabledAndVisible =
                    (empty && (hasPendingRecall() || history.hasEntries)) || showingHistoryEntry()
            }

            override fun actionPerformed(e: AnActionEvent) {
                if (showingHistoryEntry() || (promptTextArea.text.isEmpty() && !hasPendingRecall())) {
                    browseOlderHistory()
                    return
                }
                if (promptTextArea.text.isNotEmpty()) return
                val nudgeId = callbacks.activeBubbleId
                if (nudgeId != null) recallNudge(nudgeId) else recallLastQueued()
            }
        }.registerCustomShortcutSet(
            CustomShortcutSet(
                KeyStroke.getKeyStroke(KeyEvent.VK_UP, 0)
            ),
            contentComponent
        )
    }

    private fun hasPendingRecall(): Boolean =
        callbacks.activeBubbleId != null || callbacks.queuedTexts.isNotEmpty()

    private fun browseOlderHistory() {
        if (!showingHistoryEntry()) history.reset()
        history.older()?.let { showHistoryText(it) }
    }

    private fun recallNudge(nudgeId: String) {
        val nudgeText = AgentNudgeService.getInstance(project).getPendingNudgesText()
        if (!nudgeText.isNullOrEmpty()) promptTextArea.text = nudgeText
        callbacks.clearAndRemoveNudge(nudgeId)
        callbacks.refreshShortcutHints()
    }

    private fun recallLastQueued() {
        val lastQueued = callbacks.queuedTexts.removeLastOrNull() ?: return
        promptTextArea.text = lastQueued
        AgentNudgeService.getInstance(project).removeQueuedMessage(lastQueued)
        ApplicationManager.getApplication().invokeLater {
            callbacks.consolePanel.removeQueuedMessageByText(lastQueued)
            callbacks.refreshShortcutHints()
        }
    }

    /** True while the input still shows an unmodified history entry. */
    private fun showingHistoryEntry(): Boolean =
        history.isBrowsing && promptTextArea.text == history.current &&
            promptTextArea.editor?.caretModel?.offset == recalledCaretOffset

    /** Caret position right after a history entry was inserted; moving the caret ends history browsing. */
    private var recalledCaretOffset = -1

    private fun showHistoryText(text: String) {
        promptTextArea.text = text
        recalledCaretOffset = promptTextArea.editor?.caretModel?.offset ?: -1
        updateHistoryIndicator()
    }

    /**
     * Shows a banner above the prompt while a recalled history entry is displayed and
     * hides it as soon as the user edits the text or moves the caret.
     */
    private fun updateHistoryIndicator() {
        val editor = promptTextArea.editor as? EditorEx ?: return
        if (showingHistoryEntry()) {
            historyIndicator.text = PromptHistoryIndicatorText.format(history.position, history.size)
            if (editor.headerComponent !== historyIndicator) editor.headerComponent = historyIndicator
        } else if (editor.headerComponent === historyIndicator) {
            editor.headerComponent = null
        }
    }

    private val historyIndicator: JBLabel by lazy {
        JBLabel().apply {
            icon = AllIcons.Vcs.History
            foreground = com.intellij.util.ui.UIUtil.getContextHelpForeground()
            border = com.intellij.util.ui.JBUI.Borders.empty(2, 8)
        }
    }

    private fun registerHistoryIndicatorListeners(editor: EditorEx) {
        editor.caretModel.addCaretListener(object : com.intellij.openapi.editor.event.CaretListener {
            override fun caretPositionChanged(event: com.intellij.openapi.editor.event.CaretEvent) =
                updateHistoryIndicator()
        }, parentDisposable)
        editor.document.addDocumentListener(object : com.intellij.openapi.editor.event.DocumentListener {
            override fun documentChanged(event: com.intellij.openapi.editor.event.DocumentEvent) =
                updateHistoryIndicator()
        }, parentDisposable)
    }

    /** Down-arrow: moves forward through recalled history, ending with an empty input. */
    private fun registerDownArrowHistory(contentComponent: JComponent) {
        object : AnAction() {
            override fun getActionUpdateThread(): ActionUpdateThread =
                ActionUpdateThread.EDT

            override fun update(e: AnActionEvent) {
                e.presentation.isEnabledAndVisible = showingHistoryEntry()
            }

            override fun actionPerformed(e: AnActionEvent) {
                history.newer()?.let { showHistoryText(it) }
            }
        }.registerCustomShortcutSet(
            CustomShortcutSet(
                KeyStroke.getKeyStroke(KeyEvent.VK_DOWN, 0)
            ),
            contentComponent
        )
    }

    /** Remembers a submitted prompt so it can be recalled with the up arrow. */
    fun recordSubmittedPrompt(text: String) = history.record(text)

    /** Forgets all recalled prompts, e.g. when the session is cleared. */
    fun clearPromptHistory() = history.clear()

    private fun registerPasteIntercept(editor: EditorEx, contentComponent: JComponent) {
        val pasteStrokes = setOf(
            KeyStroke.getKeyStroke(KeyEvent.VK_V, java.awt.event.InputEvent.CTRL_DOWN_MASK),
            KeyStroke.getKeyStroke(KeyEvent.VK_V, java.awt.event.InputEvent.META_DOWN_MASK),
            KeyStroke.getKeyStroke(KeyEvent.VK_INSERT, java.awt.event.InputEvent.SHIFT_DOWN_MASK)
        )
        // Use IdeEventQueue preprocessor to intercept paste keystrokes before the editor
        // processes them — this avoids double-paste and focus side effects that occur when
        // handling paste at the action level (the editor's default paste would fire first)
        com.intellij.ide.IdeEventQueue.getInstance().addPreprocessor(
            { event ->
                handlePastePreprocess(event, editor, contentComponent, pasteStrokes)
            },
            parentDisposable
        )
    }

    private fun registerTriggerCharDetection(editor: EditorEx) {
        editor.document.addDocumentListener(object : com.intellij.openapi.editor.event.DocumentListener {
            override fun documentChanged(event: com.intellij.openapi.editor.event.DocumentEvent) {
                val trigger = ActiveAgentManager.getAttachTriggerChar()
                if (trigger.isEmpty()) return
                val inserted = event.newFragment.toString()
                if (inserted != trigger) return

                val offset = event.offset
                val text = editor.document.text
                val isAtStart = offset == 0
                val isAfterSpace = offset > 0 && text[offset - 1] == ' '
                if (!isAtStart && !isAfterSpace) return

                ApplicationManager.getApplication().invokeLater {
                    com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) {
                        val doc = editor.document
                        val end = offset + trigger.length
                        // Guard: document may have changed between documentChanged() and this
                        // invokeLater callback — verify the trigger text is still at the expected offset
                        if (end <= doc.textLength && doc.getText(
                                com.intellij.openapi.util.TextRange(offset, end)
                            ) == trigger
                        ) {
                            doc.deleteString(offset, end)
                        }
                    }
                    contextManager.openFileSearchPopup()
                }
            }
        }, parentDisposable)
    }

    private fun handlePastePreprocess(
        event: java.util.EventObject,
        editor: EditorEx,
        contentComponent: JComponent,
        pasteStrokes: Set<KeyStroke>
    ): Boolean {
        if (event !is KeyEvent) return false
        if (editor.isDisposed) return false
        if (event.id != KeyEvent.KEY_PRESSED) return false
        if (KeyStroke.getKeyStrokeForEvent(event) !in pasteStrokes) return false
        val focused = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
        if (!SwingUtilities.isDescendingFrom(focused, contentComponent)) return false

        if (handleImageOrFilePaste(event)) return true

        val chatInputSettings = com.github.catatafishen.agentbridge.settings.ChatInputSettings.getInstance()
        if (!chatInputSettings.isSmartPasteEnabled) return false

        val clipText = contextManager.getClipboardText()
        val minLines = chatInputSettings.smartPasteMinLines
        val minChars = chatInputSettings.smartPasteMinChars
        if (clipText == null || !PromptEditorLogic.shouldSmartPaste(clipText, minLines, minChars)) return false

        val projectSource = contextManager.findClipboardSourceInProject(clipText)
        event.consume()
        ApplicationManager.getApplication().invokeLater {
            if (editor.isDisposed) return@invokeLater
            if (projectSource != null) {
                contextManager.insertInlineChip(editor, projectSource)
            } else {
                pasteToScratchHandler.handlePasteToScratch(clipText)
            }
        }
        return true
    }

    private fun handleImageOrFilePaste(event: KeyEvent): Boolean {
        val clipboard = try {
            Toolkit.getDefaultToolkit().systemClipboard
        } catch (_: Exception) {
            return false
        }
        val contents = try {
            clipboard.getContents(null) ?: return false
        } catch (_: IllegalStateException) {
            return false
        }

        // Check image flavor first — many apps put both image and string on the clipboard
        // simultaneously. Images should take priority since they indicate intentional image paste.
        if (contents.isDataFlavorSupported(java.awt.datatransfer.DataFlavor.imageFlavor)) {
            val image = try {
                contents.getTransferData(java.awt.datatransfer.DataFlavor.imageFlavor) as? Image
            } catch (_: Exception) {
                null
            }
            if (image != null) {
                event.consume()
                ApplicationManager.getApplication().executeOnPooledThread {
                    pasteAttachmentHandler.handleImagePaste(image)
                }
                return true
            }
        }

        if (contents.isDataFlavorSupported(java.awt.datatransfer.DataFlavor.javaFileListFlavor)) {
            // DataFlavor.javaFileListFlavor returns Object at runtime; cast is safe per the flavor contract
            @Suppress("UNCHECKED_CAST")
            val files = try {
                contents.getTransferData(java.awt.datatransfer.DataFlavor.javaFileListFlavor)
                    as? List<java.io.File>
            } catch (_: Exception) {
                null
            }
            if (!files.isNullOrEmpty()) {
                event.consume()
                ApplicationManager.getApplication().executeOnPooledThread {
                    pasteAttachmentHandler.handleFilePaste(files)
                }
                return true
            }
        }

        return false
    }

    private fun handleDrop(dtde: java.awt.dnd.DropTargetDropEvent, editor: EditorEx) {
        try {
            dtde.acceptDrop(java.awt.dnd.DnDConstants.ACTION_COPY)
            val transferable = dtde.transferable

            if (transferable.isDataFlavorSupported(java.awt.datatransfer.DataFlavor.javaFileListFlavor)) {
                // DataFlavor.javaFileListFlavor returns Object at runtime; cast is safe per the flavor contract
                @Suppress("UNCHECKED_CAST")
                val files = transferable.getTransferData(
                    java.awt.datatransfer.DataFlavor.javaFileListFlavor
                ) as List<java.io.File>
                for (file in files) {
                    val vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance()
                        .findFileByIoFile(file) ?: continue
                    // No Document exists for binary files (e.g. images) — don't skip the
                    // chip on that account, just fall back to a zero line count.
                    val doc = ApplicationManager.getApplication()
                        .runReadAction<com.intellij.openapi.editor.Document?> {
                            com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getDocument(vf)
                        }
                    val existing = contextManager.collectInlineContextItems().any { it.path == vf.path }
                    if (!existing) {
                        val data = ContextItemData(
                            path = vf.path, name = vf.name,
                            startLine = 1, endLine = doc?.lineCount ?: 0,
                            fileTypeName = vf.fileType.name, isSelection = false,
                            attachmentKind = AttachmentKind.forFile(vf)
                        )
                        contextManager.insertInlineChip(editor, data)
                    }
                }
                dtde.dropComplete(true)
                return
            }

            if (transferable.isDataFlavorSupported(java.awt.datatransfer.DataFlavor.stringFlavor)) {
                val text = transferable.getTransferData(java.awt.datatransfer.DataFlavor.stringFlavor) as? String
                if (!text.isNullOrBlank()) {
                    handleTextDrop(text, editor)
                    dtde.dropComplete(true)
                    return
                }
            }

            dtde.dropComplete(false)
        } catch (_: Exception) {
            dtde.dropComplete(false)
        }
    }

    private fun handleTextDrop(text: String, editor: EditorEx) {
        val chatInputSettings = com.github.catatafishen.agentbridge.settings.ChatInputSettings.getInstance()
        val minLines = chatInputSettings.smartPasteMinLines
        val minChars = chatInputSettings.smartPasteMinChars

        if (!PromptEditorLogic.shouldSmartPaste(text, minLines, minChars)) {
            com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) {
                val offset = editor.caretModel.offset
                editor.document.insertString(offset, text)
                editor.caretModel.moveToOffset(offset + text.length)
            }
            return
        }

        val projectSource = contextManager.findTextSourceInOpenEditors(text)
        ApplicationManager.getApplication().invokeLater {
            if (editor.isDisposed) return@invokeLater
            if (projectSource != null) {
                contextManager.insertInlineChip(editor, projectSource)
            } else {
                pasteToScratchHandler.handlePasteToScratch(text)
            }
        }
    }
}
