package com.github.catatafishen.agentbridge.ui

import com.github.catatafishen.agentbridge.bridge.*
import com.github.catatafishen.agentbridge.services.ToolCallRecord
import com.github.catatafishen.agentbridge.services.ToolCallTracker
import com.github.catatafishen.agentbridge.session.BackgroundSubAgentNotes
import com.github.catatafishen.agentbridge.session.ConversationEntryStore
import com.github.catatafishen.agentbridge.session.SubAgentTranscripts
import com.github.catatafishen.agentbridge.session.db.ConversationService
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.Project
import java.util.concurrent.ConcurrentHashMap
import java.util.function.Consumer

/**
 * The single chat panel for a project, delegating all [ChatPanelApi] calls to [nativePanel].
 *
 * Acts as a **resilience boundary** between the backend (agent/streaming threads) and the
 * UI (Swing/NativeChatPanel). All write operations:
 * 1. Update [entryStore] synchronously (thread-safe, never lost)
 * 2. Dispatch to [nativePanel] via fire-and-forget [invokeLater] (never blocks the caller)
 *
 * This ensures that in Gateway/thin-client scenarios with poor connectivity, the agent
 * can continue working uninterrupted — UI rendering is best-effort while data is always
 * persisted. When the thin client reconnects, the UI can be rebuilt from the entry store.
 *
 * Use [getInstance] to obtain the panel for a given project.
 */
class BroadcastChatPanel(
    val project: Project,
    val nativePanel: NativeChatPanel,
) : ChatPanelApi by nativePanel, PermissionPromptProvider {

    companion object {
        private val instances = ConcurrentHashMap<Project, BroadcastChatPanel>()
        private val LOG = com.intellij.openapi.diagnostic.Logger.getInstance(BroadcastChatPanel::class.java)

        @JvmStatic
        fun getInstance(project: Project): BroadcastChatPanel? = instances[project]
    }

    @Volatile
    private var disposed = false

    /**
     * Updates the entry store when MCP correlation arrives after chip creation.
     * This ensures [EntryData.ToolCall.pluginTool] is set for persistence,
     * so restored sessions show filled circles (not rings) for MCP-handled tools.
     * A call or sub-agent ended by a stop is saved as ended, so a restored session shows how it ended.
     */
    private val trackerListener = object : ToolCallTracker.Listener {
        override fun onCorrelated(record: ToolCallRecord) {
            entryStore.markToolCallMcp(record.recordId, record.effectiveToolName)
        }

        override fun onAgentStopped(record: ToolCallRecord, reason: String) {
            val id = record.recordId
            val status = StoppedToolCall.status(record)
            val update = StoppedToolCall.update(record, reason)
            val owner = entryStore.subAgentOfToolCall(id)
            when {
                // Sub-agents and their tool calls are saved apart from the main agent's tool calls.
                entryStore.isSubAgent(id) -> {
                    // One that ended before the stop keeps how it ended.
                    if (entryStore.isRunningSubAgent(id)) {
                        updateSubAgentResult(id, status, BackgroundSubAgentNotes.forStop(reason), null, false, null)
                    }
                }

                owner != null -> stopSubAgentToolCall(owner, id, status, update.details)
                else -> storeToolCallUpdate(id, status, update)
            }
        }
    }

    init {
        instances[project] = this
        PermissionPromptProviderHolder.register(project, this)
        ToolCallTracker.getInstance(project).addListener(trackerListener)
    }

    /**
     * Dispatches a UI update to the EDT. Never blocks the calling thread.
     * Silently drops the update if the panel is disposed or if an exception occurs
     * during rendering (e.g., thin client disconnected).
     */
    private fun dispatchUi(action: () -> Unit) {
        if (disposed) return
        ApplicationManager.getApplication().invokeLater({
            if (disposed) return@invokeLater
            try {
                action()
            } catch (e: Exception) {
                if (!disposed) {
                    LOG.debug("UI dispatch failed (thin client may be disconnected)", e)
                }
            }
        }, ModalityState.defaultModalityState(), project.disposed)
    }

    // ── Entry tracking (delegated to ConversationEntryStore) ───────────────────

    val entryStore = ConversationEntryStore()

    fun getEntries(): List<EntryData> = entryStore.getEntries()

    fun entriesSnapshot(): List<EntryData> = entryStore.entriesSnapshot()

    fun scrollToTop() = dispatchUi { nativePanel.scrollToTop() }

    fun addEntriesChangeListener(listener: Runnable) = entryStore.addChangeListener(listener)

    fun removeEntriesChangeListener(listener: Runnable) = entryStore.removeChangeListener(listener)

    // ── Write methods — store data (any thread), then dispatch UI (fire-and-forget) ──

    override fun addPromptEntry(
        text: String,
        contextFiles: List<Triple<String, String, Int>>?,
        bubbleHtml: String?
    ): String {
        val entryId = nativePanel.addPromptEntry(text, contextFiles, bubbleHtml)
        val ctxRefs = contextFiles?.map { (name, path, line) -> ContextFileRef(name, path, line) }
        entryStore.addPromptEntry(text, ctxRefs, entryId)
        return entryId
    }

    override fun removePromptEntry(entryId: String) {
        entryStore.removePromptEntry(entryId)
        dispatchUi { nativePanel.removePromptEntry(entryId) }
    }

    override fun startStreaming() {
        entryStore.startStreaming()
        dispatchUi { nativePanel.startStreaming() }
    }

    override fun appendText(text: String) {
        entryStore.appendText(text)
        dispatchUi { nativePanel.appendText(text) }
    }

    override fun appendThinkingText(text: String) {
        entryStore.appendThinkingText(text)
        dispatchUi { nativePanel.appendThinkingText(text) }
    }

    override fun collapseThinking() {
        entryStore.closeCurrentThinkingEntry()
        dispatchUi { nativePanel.collapseThinking() }
    }

    /**
     * Resets the current text entry in [entryStore] so the next [appendText] creates a new entry.
     * No UI dispatch is needed — [NativeChatPanel] manages streaming segments independently.
     */
    override fun closeCurrentTextEntry() = entryStore.closeCurrentTextEntry()

    override fun setCodeChangeStats(linesAdded: Int, linesRemoved: Int) =
        dispatchUi { nativePanel.setCodeChangeStats(linesAdded, linesRemoved) }

    override fun setCurrentModel(modelId: String) = dispatchUi { nativePanel.setCurrentModel(modelId) }

    override fun setCurrentProfile(profileId: String) = dispatchUi { nativePanel.setCurrentProfile(profileId) }

    override fun setCurrentAgent(agentName: String, profileId: String, clientType: String) {
        entryStore.setCurrentAgent(agentName)
        dispatchUi { nativePanel.setCurrentAgent(agentName, profileId, clientType) }
    }

    override fun addContextFilesEntry(files: List<Pair<String, String>>) =
        dispatchUi { nativePanel.addContextFilesEntry(files) }

    override fun addImageThumbnails(images: List<ChatPanelApi.ImageAttachment>) =
        dispatchUi { nativePanel.addImageThumbnails(images) }

    override fun addToolCallEntry(
        id: String,
        title: String,
        arguments: String?,
        kind: String?,
        isMcpHandled: Boolean
    ) {
        val pluginTool = if (isMcpHandled) {
            ToolCallTracker.getInstance(project).findByRecordId(id)?.effectiveToolName ?: title
        } else null
        entryStore.addToolCallEntry(id, title, arguments, kind, pluginTool = pluginTool)
        dispatchUi { nativePanel.addToolCallEntry(id, title, arguments, kind, isMcpHandled) }
    }

    override fun updateToolCall(id: String, status: String, update: ChatPanelApi.ToolCallUpdate) {
        storeToolCallUpdate(id, status, update)
        dispatchUi { nativePanel.updateToolCall(id, status, update) }
    }

    private fun storeToolCallUpdate(id: String, status: String, update: ChatPanelApi.ToolCallUpdate) {
        entryStore.updateToolCall(id, status, update)
        // The call may already be saved as running, and saving the entry again does not update its row.
        if (status != MessageFormatter.ChipStatus.RUNNING) {
            ConversationService.getInstance(project).updateToolCallCompletionAsync(
                id, update.details, status, update.autoDenied, update.denialReason
            )
        }
    }

    /** Stop ends a sub-agent before its tool calls, so its saved transcript is replaced with the ended call. */
    private fun stopSubAgentToolCall(subAgentId: String, toolId: String, status: String, details: String?) {
        entryStore.updateSubAgentToolCall(
            toolId, SubAgentTranscripts.ToolCallChange(status, details, null, false, null, null)
        )
        entryStore.attachSubAgentTranscript(subAgentId)?.let {
            ConversationService.getInstance(project).recordSubAgentChildrenAsync(subAgentId, it)
        }
    }

    override fun addSubAgentEntry(
        id: String,
        agentType: String,
        description: String,
        prompt: String?,
        initialState: ChatPanelApi.SubAgentInitialState
    ) {
        entryStore.addSubAgentEntry(id, agentType, description, prompt, initialState)
        dispatchUi { nativePanel.addSubAgentEntry(id, agentType, description, prompt, initialState) }
    }

    override fun updateSubAgentResult(
        id: String,
        status: String,
        result: String?,
        description: String?,
        autoDenied: Boolean,
        denialReason: String?
    ) {
        entryStore.updateSubAgentResult(id, status, result, description, autoDenied, denialReason)
        if (status != MessageFormatter.ChipStatus.RUNNING) {
            val service = ConversationService.getInstance(project)
            service.updateSubAgentCompletionAsync(id, result, status, autoDenied, denialReason)
            // The sub-agent's streamed conversation goes with it. If its row is not in the DB yet, the
            // transcript is written together with it (it hangs off the in-memory entry).
            entryStore.attachSubAgentTranscript(id)?.let { service.recordSubAgentChildrenAsync(id, it) }
        }
        dispatchUi { nativePanel.updateSubAgentResult(id, status, result, description, autoDenied, denialReason) }
    }

    override fun updateSubAgentContext(id: String, used: Long?, size: Long?) {
        dispatchUi { nativePanel.updateSubAgentContext(id, used, size) }
    }

    override fun updateSubAgentDetails(id: String, agentType: String?, description: String?, prompt: String?) {
        if (entryStore.updateSubAgentDetails(id, agentType, description, prompt)) {
            // The row may already be persisted without them; this queued UPDATE follows its INSERT.
            ConversationService.getInstance(project).updateSubAgentDetailsAsync(
                id,
                agentType?.takeIf { it.isNotBlank() },
                description?.takeIf { it.isNotBlank() },
                prompt?.takeIf { it.isNotBlank() }
            )
        }
        dispatchUi { nativePanel.updateSubAgentDetails(id, agentType, description, prompt) }
    }

    override fun setSubAgentTranscript(id: String, children: List<EntryData>) {
        // If the sub-agent row is not in the DB yet, the children are written together with it
        // (they hang off the in-memory entry); otherwise this queued write adds them.
        if (entryStore.setSubAgentChildren(id, children)) {
            ConversationService.getInstance(project).recordSubAgentChildrenAsync(id, children)
        }
        dispatchUi { nativePanel.setSubAgentTranscript(id, children) }
    }

    override fun addSubAgentToolCall(
        subAgentId: String, toolId: String, title: String,
        arguments: String?, kind: String?
    ) {
        entryStore.addSubAgentToolCall(subAgentId, toolId, title, arguments, kind)
        dispatchUi { nativePanel.addSubAgentToolCall(subAgentId, toolId, title, arguments, kind) }
    }

    override fun appendSubAgentText(subAgentId: String, text: String, messageId: String?) {
        entryStore.appendSubAgentText(subAgentId, text, messageId)
        dispatchUi { nativePanel.appendSubAgentText(subAgentId, text, messageId) }
    }

    override fun appendSubAgentThought(subAgentId: String, text: String) {
        entryStore.appendSubAgentThinking(subAgentId, text)
        dispatchUi { nativePanel.appendSubAgentThought(subAgentId, text) }
    }

    override fun updateSubAgentToolCall(
        toolId: String, status: String, details: String?, description: String?,
        autoDenied: Boolean, denialReason: String?, arguments: String?
    ) {
        entryStore.updateSubAgentToolCall(
            toolId,
            SubAgentTranscripts.ToolCallChange(status, details, description, autoDenied, denialReason, arguments)
        )
        dispatchUi {
            nativePanel.updateSubAgentToolCall(
                toolId, status, details, description, autoDenied, denialReason, arguments
            )
        }
    }

    override fun addErrorEntry(message: String) = dispatchUi { nativePanel.addErrorEntry(message) }

    override fun addInfoEntry(message: String) = dispatchUi { nativePanel.addInfoEntry(message) }

    override fun addSessionSeparator(timestamp: String, agent: String) {
        entryStore.addSessionSeparator(timestamp, agent)
        dispatchUi { nativePanel.addSessionSeparator(timestamp, agent) }
    }

    override fun showPlaceholder(text: String) = dispatchUi { nativePanel.showPlaceholder(text) }

    override fun clear() {
        entryStore.clear()
        dispatchUi { nativePanel.clear() }
    }

    override fun finishResponse(toolCallCount: Int, modelId: String, multiplier: String) {
        entryStore.finishResponse()
        dispatchUi { nativePanel.finishResponse(toolCallCount, modelId, multiplier) }
    }

    override fun emitTurnStats(stats: TurnStatsData) {
        entryStore.emitTurnStats(stats)
        dispatchUi { nativePanel.emitTurnStats(stats) }
    }

    override fun showButtonStrip(strip: ButtonStrip) = dispatchUi { nativePanel.showButtonStrip(strip) }

    override fun disableQuickReplies() = dispatchUi { nativePanel.disableQuickReplies() }

    override fun cancelAllRunning() = dispatchUi { nativePanel.cancelAllRunning() }

    // ── Conversation export ──────────────────────────────────────────
    //
    // NativeChatPanel doesn't track entries itself (it just renders Swing components),
    // so its export methods return empty strings. The canonical entry list lives in
    // [entryStore], so we run [ConversationExporter] over a snapshot of that instead.
    //
    // This is what makes the conversation-history *injection fallback* actually work:
    // when ACP session/resume isn't supported, AcpClient flips the InjectConversationHistory
    // flag, and on the next prompt PromptOrchestrator calls getCompressedSummary() to
    // prepend a compressed history to the user's message. Without these overrides the
    // summary was always empty and the fallback silently did nothing.

    override fun getConversationText(): String =
        ConversationExporter(entryStore.entriesSnapshot()).getConversationText()

    override fun getCompressedSummary(maxChars: Int): String =
        ConversationExporter(entryStore.entriesSnapshot()).getCompressedSummary(maxChars)

    override fun getConversationHtml(): String =
        ConversationExporter(entryStore.entriesSnapshot()).getConversationHtml()

    override fun getLastResponseText(): String =
        entryStore.entriesSnapshot()
            .asReversed()
            .firstOrNull { it is EntryData.Text }
            ?.let { (it as EntryData.Text).raw }
            ?: ""

    override fun showNudgeBubble(id: String, text: String, source: NudgeSource) =
        dispatchUi { nativePanel.showNudgeBubble(id, text, source) }

    override fun resolveNudgeBubble(id: String) = dispatchUi { nativePanel.resolveNudgeBubble(id) }

    override fun removeNudgeBubble(id: String) = dispatchUi { nativePanel.removeNudgeBubble(id) }

    override fun addNudgeEntry(id: String, text: String, source: NudgeSource) {
        entryStore.addNudgeEntry(id, text, source)
        dispatchUi { nativePanel.addNudgeEntry(id, text, source) }
    }

    override fun showQueuedMessage(id: String, text: String, caption: String?) =
        dispatchUi { nativePanel.showQueuedMessage(id, text, caption) }

    override fun updateQueuedMessageCaption(id: String, caption: String) =
        dispatchUi { nativePanel.updateQueuedMessageCaption(id, caption) }

    override fun removeQueuedMessage(id: String) = dispatchUi { nativePanel.removeQueuedMessage(id) }

    override fun removeQueuedMessageByText(text: String) =
        dispatchUi { nativePanel.removeQueuedMessageByText(text) }

    override fun showPermissionRequest(
        reqId: String,
        toolDisplayName: String,
        description: String,
        onRespond: (PermissionResponse) -> Unit
    ) {
        _pendingPermissionCallbacks[reqId] = onRespond
        dispatchUi {
            nativePanel.showPermissionRequest(reqId, toolDisplayName, description) { response ->
                _pendingPermissionCallbacks.remove(reqId)
                PermissionRequestNotifier.expire(reqId)
                onRespond(response)
            }
            // Alert when the IDE window is not active: OS notification + taskbar
            // attention. Button-less by design — the chat card is the single
            // answering surface; clicking the OS notification raises the IDE and
            // the activation hook in PermissionRequestNotifier opens the chat.
            val agentName = com.github.catatafishen.agentbridge.services.ActiveAgentManager.getInstance(project)
                .activeProfile.displayName
            PermissionRequestNotifier.notify(project, reqId, agentName, toolDisplayName)
        }
    }

    /**
     * Resolves a pending permission request from outside the chat card (notification
     * action, web panel): first tries the card itself so the buttons disappear and a
     * decision bubble is added like a card click; falls back to the raw callback when
     * no card is pending (e.g. the chat was cleared). Safe for unknown ids.
     */
    fun respondToPermission(reqId: String, response: PermissionResponse) {
        dispatchUi {
            PermissionRequestNotifier.expire(reqId)
            if (!nativePanel.resolvePermissionRequest(reqId, response)) {
                _pendingPermissionCallbacks.remove(reqId)?.invoke(response)
            }
        }
    }

    /**
     * Backend resolved a permission request without a user decision (fail-closed
     * timeout, turn cancelled, client stopped): retire the notification and disable the
     * card so stale buttons can't act on an already-denied request. Safe for unknown ids.
     */
    override fun expirePermissionPrompt(reqId: String) {
        dispatchUi {
            PermissionRequestNotifier.expire(reqId)
            _pendingPermissionCallbacks.remove(reqId)
            nativePanel.expirePermissionRequest(reqId)
        }
    }

    /** Handles a permission response that arrived from the web client (phone/browser PWA). */
    fun handleWebPermissionResponse(data: String) {
        val colonIdx = data.indexOf(':')
        if (colonIdx <= 0) return
        val reqId = data.substring(0, colonIdx)
        val response = when (data.substring(colonIdx + 1)) {
            "once" -> PermissionResponse.ALLOW_ONCE
            "session" -> PermissionResponse.ALLOW_SESSION
            "always" -> PermissionResponse.ALLOW_ALWAYS
            else -> PermissionResponse.DENY
        }
        respondToPermission(reqId, response)
    }

    private val _pendingPermissionCallbacks = ConcurrentHashMap<String, (PermissionResponse) -> Unit>()

    override fun showAskUserRequest(
        reqId: String,
        question: String,
        options: List<String>,
        deadlineEpochMs: Long,
        onRespond: (String) -> Unit,
        onExtend: () -> Long,
        onSuperseded: () -> Unit,
    ) = dispatchUi {
        nativePanel.showAskUserRequest(reqId, question, options, deadlineEpochMs, onRespond, onExtend, onSuperseded)
    }

    override fun showAskUserButtons(
        reqId: String,
        question: String,
        strip: ButtonStrip,
        deadlineEpochMs: Long,
        onRespond: (String) -> Unit,
        onExtend: () -> Long,
        onSuperseded: () -> Unit,
    ) = dispatchUi {
        nativePanel.showAskUserButtons(reqId, question, strip, deadlineEpochMs, onRespond, onExtend, onSuperseded)
    }

    override fun resolvePendingAskUser(answer: String): Boolean = nativePanel.resolvePendingAskUser(answer)

    override fun showSleepRequest(reqId: String, deadlineEpochMs: Long, controls: SleepControls) = dispatchUi {
        nativePanel.showSleepRequest(reqId, deadlineEpochMs, controls)
    }

    override fun endSleepRequest(reqId: String) = dispatchUi { nativePanel.endSleepRequest(reqId) }

    override fun showReviewPending(
        reqId: String, operation: String, fileCount: Int, controls: ReviewPendingControls
    ) = dispatchUi { nativePanel.showReviewPending(reqId, operation, fileCount, controls) }

    override fun endReviewPending(reqId: String, released: Boolean) =
        dispatchUi { nativePanel.endReviewPending(reqId, released) }

    // ── PermissionPromptProvider (Java interface bridge) ────────────────────────

    override fun showPermissionPrompt(
        reqId: String,
        toolDisplayName: String,
        description: String,
        onRespond: Consumer<PermissionResponse>
    ) = showPermissionRequest(reqId, toolDisplayName, description) { onRespond.accept(it) }

    // ── History management ─────────────────────────────────────────────────────

    var onLoadMoreRequested: (() -> Unit)?
        get() = nativePanel.onLoadMoreRequested
        set(value) {
            nativePanel.onLoadMoreRequested = value
        }

    fun appendEntries(entries: List<EntryData>, totalPromptCount: Int = -1) {
        entryStore.insertEntries(entries)
        dispatchUi { nativePanel.appendEntries(entries, totalPromptCount) }
    }

    fun prependEntries(entries: List<EntryData>) {
        entryStore.insertEntries(entries, index = 0)
        dispatchUi { nativePanel.prependEntries(entries) }
    }

    fun showLoadMore(deferredCount: Int) = dispatchUi { nativePanel.showLoadMore(deferredCount) }

    fun hideLoadMore() = dispatchUi { nativePanel.hideLoadMore() }

    // ── Read-only (delegated via "by nativePanel" in class header) ─────────────

    /** Returns null — JCEF DOM export is no longer available. Use [getConversationText] instead. */
    override fun getPageHtml(): String? = null

    // ── Dispose ────────────────────────────────────────────────────────────────

    override fun dispose() {
        disposed = true
        ToolCallTracker.getInstance(project).removeListener(trackerListener)
        instances.remove(project, this)
        PermissionPromptProviderHolder.unregister(project)
        nativePanel.dispose()
    }
}
