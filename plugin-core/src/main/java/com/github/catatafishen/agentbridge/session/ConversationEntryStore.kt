package com.github.catatafishen.agentbridge.session

import com.github.catatafishen.agentbridge.bridge.ContextFileRef
import com.github.catatafishen.agentbridge.bridge.EntryData
import com.github.catatafishen.agentbridge.bridge.MessageFormatter
import com.github.catatafishen.agentbridge.bridge.NudgeSource
import com.github.catatafishen.agentbridge.ui.ChatPanelApi
import com.github.catatafishen.agentbridge.ui.TurnStatsData
import java.util.*
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Owns the conversation entries list and streaming state.
 *
 * This is the canonical data layer for conversation state — all mutations
 * (prompt addition, text streaming, tool call tracking, turn stats) go through
 * here. UI panels observe via [addChangeListener] and render accordingly.
 *
 * Thread safety: all access is synchronized via [lock]. Callers may invoke from
 * any thread (EDT, streaming threads, background pool). The change listeners
 * list uses CopyOnWriteArrayList for safe iteration during notification.
 */
class ConversationEntryStore {

    private val lock = Any()
    private val _entries = mutableListOf<EntryData>()
    private var _currentText: EntryData.Text? = null
    private var _currentThinking: EntryData.Thinking? = null
    private val _closedSinceSnapshot = mutableListOf<EntryData>()
    private val _toolCallEntries = mutableMapOf<String, EntryData.ToolCall>()
    private val _subAgentEntries = mutableMapOf<String, EntryData.SubAgent>()
    private val subAgentTranscripts = SubAgentTranscripts()
    private val _changeListeners = CopyOnWriteArrayList<Runnable>()

    private var _currentAgent = ""

    // ── Public read access ────────────────────────────────────────────────────

    /** Returns a defensive copy of the entries list. */
    fun getEntries(): List<EntryData> = synchronized(lock) { _entries.toList() }

    /**
     * What a save writes: all entries, and copies of the text and thinking entries that may have grown since
     * the previous snapshot (the ones still being streamed, and those closed since). Saves happen mid-stream,
     * so these grow after they are saved; the copies carry their content as of this call, to be written again.
     */
    fun snapshotForSaving(): SaveSnapshot = synchronized(lock) {
        val streamed = (_closedSinceSnapshot + listOfNotNull(_currentText, _currentThinking)).map(::copyOfStreamed)
        _closedSinceSnapshot.clear()
        SaveSnapshot(_entries.toList(), streamed)
    }

    /** See [snapshotForSaving]. */
    data class SaveSnapshot(val entries: List<EntryData>, val streamed: List<EntryData>)

    private fun copyOfStreamed(entry: EntryData): EntryData = when (entry) {
        is EntryData.Text -> EntryData.Text(entry.raw, entry.timestamp, entry.agent, entry.model, entry.entryId)
        is EntryData.Thinking -> EntryData.Thinking(entry.raw, entry.timestamp, entry.agent, entry.model, entry.entryId)
        else -> entry
    }

    /** Ends the current text entry; callers hold [lock]. */
    private fun closeText() {
        _currentText?.let(_closedSinceSnapshot::add)
        _currentText = null
    }

    /** Ends the current thinking entry; callers hold [lock]. */
    private fun closeThinking() {
        _currentThinking?.let(_closedSinceSnapshot::add)
        _currentThinking = null
    }

    /** Returns a snapshot (ArrayList copy) for iteration outside EDT. */
    fun entriesSnapshot(): List<EntryData> = synchronized(lock) { ArrayList(_entries) }

    /** Checks if an entry with the given ID is already tracked. */
    fun isEntryTracked(entryId: String): Boolean = synchronized(lock) { _entries.any { it.entryId == entryId } }

    val currentAgent: String get() = synchronized(lock) { _currentAgent }

    // ── Change listeners ──────────────────────────────────────────────────────

    fun addChangeListener(listener: Runnable) {
        _changeListeners.add(listener)
    }

    fun removeChangeListener(listener: Runnable) {
        _changeListeners.remove(listener)
    }

    private fun fireChanged() = _changeListeners.forEach { it.run() }

    // ── Mutations ─────────────────────────────────────────────────────────────

    fun setCurrentAgent(agentName: String) = synchronized(lock) {
        _currentAgent = agentName
    }

    fun addPromptEntry(text: String, contextFiles: List<ContextFileRef>?, entryId: String) {
        synchronized(lock) {
            val entry = EntryData.Prompt(text, timestamp(), contextFiles, id = entryId)
            _entries.add(entry)
        }
        fireChanged()
    }

    fun removePromptEntry(entryId: String) = synchronized(lock) {
        _entries.removeIf { it.entryId == entryId }
    }

    fun startStreaming() = synchronized(lock) {
        closeText()
        closeThinking()
    }

    /**
     * Appends text to the current streaming response. If no Text entry exists yet,
     * creates one and adds it to the entries list.
     *
     * **Does not fire change listeners** — streaming calls arrive at high frequency
     * (hundreds per second). Observers are notified when [finishResponse] is called
     * at the end of the turn, or when a discrete entry is added.
     *
     * @return the entry the text was appended to
     */
    fun appendText(text: String): EntryData.Text = synchronized(lock) {
        val current = _currentText
        if (current == null) {
            EntryData.Text(text, timestamp(), _currentAgent).also {
                _currentText = it
                _entries.add(it)
            }
        } else {
            current.raw += text
            current
        }
    }

    /**
     * The entry with this id, or null. Tool calls and sub-agents are found through their indexes;
     * anything else is searched from the newest entry, since lookups are for recent entries.
     */
    fun findEntry(entryId: String): EntryData? = synchronized(lock) {
        _toolCallEntries[entryId] ?: _subAgentEntries[entryId] ?: _entries.lastOrNull { it.entryId == entryId }
    }

    /**
     * Appends thinking text to the current thinking block. If no Thinking entry
     * exists yet, creates one and adds it to the entries list.
     *
     * **Does not fire change listeners** — same rationale as [appendText].
     */
    fun appendThinkingText(text: String): EntryData.Thinking = synchronized(lock) {
        val current = _currentThinking
        if (current == null) {
            EntryData.Thinking(text, timestamp(), _currentAgent).also {
                _currentThinking = it
                _entries.add(it)
            }
        } else {
            current.raw += text
            current
        }
    }

    @JvmOverloads
    fun addToolCallEntry(
        id: String,
        title: String,
        arguments: String?,
        kind: String?,
        pluginTool: String? = null
    ) {
        synchronized(lock) {
            val entry = EntryData.ToolCall(
                title, arguments, kind ?: "other",
                pluginTool = pluginTool,
                timestamp = timestamp(), agent = _currentAgent, entryId = id
            )
            _entries.add(entry)
            _toolCallEntries[id] = entry
        }
    }

    fun updateToolCall(id: String, status: String, update: ChatPanelApi.ToolCallUpdate) = synchronized(lock) {
        _toolCallEntries[id]?.let { entry ->
            entry.status = status
            update.details?.let { entry.result = it }
            update.description?.let { entry.description = it }
            update.kind?.let { entry.kind = it }
            // Blank late arguments must not wipe an input captured earlier; the
            // live panel skips them the same way, keeping history and UI in sync.
            update.arguments?.takeIf { it.isNotBlank() }?.let { entry.arguments = it }
            entry.autoDenied = update.autoDenied
            update.denialReason?.let { entry.denialReason = it }
        }
    }

    /**
     * Marks a tool call as MCP-handled by setting its [EntryData.ToolCall.pluginTool] field.
     * Called when [ToolCallTracker][com.github.catatafishen.agentbridge.services.ToolCallTracker]
     * fires [onCorrelated] after the entry was already created with `pluginTool = null`.
     */
    fun markToolCallMcp(id: String, toolName: String) = synchronized(lock) {
        _toolCallEntries[id]?.pluginTool = toolName
    }

    fun addSubAgentEntry(
        id: String,
        agentType: String,
        description: String,
        prompt: String?,
        initialState: ChatPanelApi.SubAgentInitialState
    ) {
        synchronized(lock) {
            val entry = EntryData.SubAgent(
                agentType, description, prompt,
                result = initialState.result,
                status = initialState.status,
                autoDenied = initialState.autoDenied,
                denialReason = initialState.denialReason,
                timestamp = timestamp(), agent = _currentAgent, entryId = id
            )
            _entries.add(entry)
            _subAgentEntries[id] = entry
        }
    }

    /**
     * Fills in the type, description and prompt of a sub-agent whose tool_call arrived without them.
     *
     * @return false when no sub-agent entry with [id] is tracked
     */
    fun updateSubAgentDetails(id: String, agentType: String?, description: String?, prompt: String?): Boolean =
        synchronized(lock) {
            val entry = _subAgentEntries[id] ?: return false
            agentType?.takeIf { it.isNotBlank() }?.let { entry.agentType = it }
            description?.takeIf { it.isNotBlank() }?.let { entry.description = it }
            prompt?.takeIf { it.isNotBlank() }?.let { entry.prompt = it }
            true
        }

    fun isSubAgent(id: String): Boolean = synchronized(lock) { id in _subAgentEntries }

    /** Whether [id] is a sub-agent that has not ended yet. */
    fun isRunningSubAgent(id: String): Boolean = synchronized(lock) {
        val entry = _subAgentEntries[id] ?: return@synchronized false
        entry.status == null || entry.status == MessageFormatter.ChipStatus.RUNNING
    }

    fun updateSubAgentResult(
        id: String,
        status: String,
        result: String?,
        description: String?,
        autoDenied: Boolean,
        denialReason: String?
    ) = synchronized(lock) {
        _subAgentEntries[id]?.let { entry ->
            entry.status = status
            result?.let { entry.result = it }
            entry.autoDenied = autoDenied
            denialReason?.let { entry.denialReason = it }
        }
    }

    fun appendSubAgentText(subAgentId: String, text: String, messageId: String?) = synchronized(lock) {
        subAgentTranscripts.appendText(subAgentId, text, messageId, timestamp(), _currentAgent)
    }

    fun appendSubAgentThinking(subAgentId: String, text: String) = synchronized(lock) {
        subAgentTranscripts.appendThinking(subAgentId, text, timestamp(), _currentAgent)
    }

    fun addSubAgentToolCall(subAgentId: String, toolId: String, title: String, arguments: String?, kind: String?) =
        synchronized(lock) {
            subAgentTranscripts.addToolCall(subAgentId, toolId, title, arguments, kind, timestamp(), _currentAgent)
        }

    fun updateSubAgentToolCall(toolId: String, change: SubAgentTranscripts.ToolCallChange): Boolean =
        synchronized(lock) { subAgentTranscripts.updateToolCall(toolId, change) }

    fun subAgentOfToolCall(toolId: String): String? = synchronized(lock) { subAgentTranscripts.ownerOf(toolId) }

    /**
     * Attaches what was recorded of the sub-agent's stream to its entry, so it is persisted with it.
     *
     * @return the attached transcript, or null when no sub-agent entry with [id] is tracked or nothing was
     * recorded
     */
    fun attachSubAgentTranscript(id: String): List<EntryData>? = synchronized(lock) {
        val entry = _subAgentEntries[id] ?: return null
        val children = subAgentTranscripts.snapshot(id).ifEmpty { return null }
        entry.children = children
        children
    }

    fun addNudgeEntry(id: String, text: String, source: NudgeSource): EntryData.Nudge = synchronized(lock) {
        EntryData.Nudge(text, id = id, sent = true, timestamp = timestamp(), source = source).also { _entries.add(it) }
    }

    /**
     * Closes the current streaming text entry so the next [appendText] call starts a fresh
     * [EntryData.Text] with a new entry ID.
     *
     * Use before appending content that must be persisted as a separate entry (e.g. a
     * task_complete summary) rather than silently merged into the last streamed text block.
     */
    fun closeCurrentTextEntry() = synchronized(lock) {
        closeText()
    }

    /**
     * Closes the current thinking entry so the next [appendThinkingText] call starts a fresh
     * [EntryData.Thinking] with a new entry ID.
     *
     * Called when the model signals the end of a thinking block (collapseThinking), so each
     * thinking block in a turn is persisted as its own chip.
     */
    fun closeCurrentThinkingEntry() = synchronized(lock) {
        closeThinking()
    }

    fun finishResponse() {
        synchronized(lock) {
            closeText()
            closeThinking()
        }
        fireChanged()
    }

    fun emitTurnStats(stats: TurnStatsData): EntryData.TurnStats {
        val entry: EntryData.TurnStats
        synchronized(lock) {
            val resolvedTurnId = stats.promptEntryId.ifEmpty { UUID.randomUUID().toString() }
            entry = EntryData.TurnStats(
                turnId = resolvedTurnId,
                durationMs = stats.durationMs,
                inputTokens = stats.inputTokens.toLong(),
                outputTokens = stats.outputTokens.toLong(),
                costUsd = stats.costUsd,
                toolCallCount = stats.toolCallCount,
                linesAdded = stats.linesAdded,
                linesRemoved = stats.linesRemoved,
                model = stats.model,
                multiplier = stats.multiplier,
                commitHashes = stats.commitHashes,
                gitBranchAtStart = stats.gitBranchAtStart,
                gitBranchAtEnd = stats.gitBranchAtEnd,
                gitCommitAtStart = stats.gitCommitAtStart,
                gitCommitAtEnd = stats.gitCommitAtEnd,
                contextUsed = stats.contextUsed,
                contextSize = stats.contextSize,
                timestamp = timestamp(),
                entryId = resolvedTurnId + "-stats",
            )
            _entries.add(entry)
        }
        fireChanged()
        return entry
    }

    fun addSessionSeparator(timestamp: String, agent: String): EntryData.SessionSeparator = synchronized(lock) {
        EntryData.SessionSeparator(timestamp, agent).also { _entries.add(it) }
    }

    /**
     * Bulk-inserts entries restored from disk (or any other source) at the given position.
     *
     * Use `index = -1` to append to the end (default), or `0` to prepend.
     * Re-indexes the [_toolCallEntries] and [_subAgentEntries] maps so subsequent updates
     * (status changes, results) still find their targets after a restore. Does NOT touch
     * the streaming pointers [_currentText] / [_currentThinking] — restored text/thinking
     * blocks are treated as finalized.
     *
     * Fires a single change-listener notification after the batch is inserted.
     */
    fun insertEntries(entries: List<EntryData>, index: Int = -1) {
        if (entries.isEmpty()) return
        synchronized(lock) {
            if (index < 0 || index >= _entries.size) {
                _entries.addAll(entries)
            } else {
                _entries.addAll(index, entries)
            }
            for (entry in entries) {
                when (entry) {
                    is EntryData.ToolCall -> _toolCallEntries[entry.entryId] = entry
                    is EntryData.SubAgent -> _subAgentEntries[entry.entryId] = entry
                    else -> {}
                }
            }
        }
        fireChanged()
    }

    fun clear() {
        synchronized(lock) {
            _entries.clear()
            _currentText = null
            _currentThinking = null
            _closedSinceSnapshot.clear()
            _toolCallEntries.clear()
            _subAgentEntries.clear()
            subAgentTranscripts.clear()
        }
        fireChanged()
    }

    private fun timestamp() = MessageFormatter.timestamp()
}
