package com.github.catatafishen.agentbridge.ui

import com.github.catatafishen.agentbridge.acp.protocol.PromptRequest
import com.github.catatafishen.agentbridge.attribution.PromptAttributionService
import com.github.catatafishen.agentbridge.bridge.EntryData
import com.github.catatafishen.agentbridge.bridge.MessageFormatter
import com.github.catatafishen.agentbridge.bridge.PermissionResponse
import com.github.catatafishen.agentbridge.client.AbstractClient
import com.github.catatafishen.agentbridge.client.acp.CopilotClient
import com.github.catatafishen.agentbridge.model.ContentBlock
import com.github.catatafishen.agentbridge.model.SessionUpdate
import com.github.catatafishen.agentbridge.psi.CodeChangeTracker
import com.github.catatafishen.agentbridge.psi.FollowAgentScope
import com.github.catatafishen.agentbridge.psi.PsiBridgeService
import com.github.catatafishen.agentbridge.psi.ToolLayerSettings
import com.github.catatafishen.agentbridge.services.*
import com.github.catatafishen.agentbridge.session.SessionSettingsRestorer
import com.github.catatafishen.agentbridge.session.db.ConversationService
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.util.Alarm
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Callbacks the orchestrator invokes back into the UI layer for side-effects it cannot own.
 * Implemented by ChatToolWindowContent.
 */
data class PromptOrchestratorCallbacks(
    val onSendingStateChanged: (Boolean) -> Unit,
    val appendNewEntries: () -> Unit,
    val notifyIfUnfocused: (toolCallCount: Int) -> Unit,
    val updateSessionInfo: () -> Unit,
    val requestFocusAfterTurn: () -> Unit,
    val onTimerIncrementToolCalls: () -> Unit,
    val onTimerRecordUsage: (inputTokens: Int, outputTokens: Int, costUsd: Double?, costFromSessionGauge: Boolean) -> Unit,
    /** Forwards the agent-reported CUMULATIVE session cost (usage_update); the receiver must replace, not add. */
    val onTimerRecordCumulativeCost: (costUsd: Double) -> Unit,
    val onTimerSetCodeChangeStats: (added: Int, removed: Int) -> Unit,
    /** Called for plan-tree and file-tracking side-effects (remains in ChatToolWindowContent). */
    val onClientUpdate: (SessionUpdate) -> Unit,
    /** Trigger a new prompt execution (used for queued messages). */
    val sendPromptDirectly: (String) -> Unit,
    /** Restore the user's prompt text to the input box on send failure. */
    val restorePromptText: (rawText: String) -> Unit,
    /** Called after turn completion to mine entries into semantic memory (async, non-blocking). */
    val onTurnMineEntries: (sessionId: String, agentName: String) -> Unit,
    /**
     * Called when a queued message is auto-dequeued by the orchestrator at the end
     * of a turn so the UI layer can drop it from its recall stack.
     */
    val onQueuedMessageConsumed: (text: String) -> Unit,
    /**
     * Called when the first ACP message arrives after the parent turn has ended,
     * indicating a background sub-agent is still running. The UI should re-enable
     * the Stop button and show an info notice.
     */
    val onPostTurnBackgroundDetected: () -> Unit,
    /**
     * Called when the agent has been quiet long enough after its turn that its later messages are no
     * longer shown. The UI should drop the notice and the Stop button [onPostTurnBackgroundDetected] showed.
     */
    val onPostTurnBackgroundEnded: () -> Unit,
)

/** Stored banner message to re-display at the start of the next prompt turn. */
internal data class PendingBanner(val message: String, val level: SessionUpdate.BannerLevel)

/**
 * Owns prompt dispatch, streaming update handling, and error recovery.
 * Extracted from ChatToolWindowContent to separate protocol logic from UI wiring.
 */
class PromptOrchestrator(
    private val project: Project,
    private val agentManager: ActiveAgentManager,
    private val billing: BillingManager,
    private val contextManager: PromptContextManager,
    private val authService: AuthLoginService,
    private val consolePanel: () -> ChatPanelApi,
    private val copilotBanner: () -> AuthSetupBanner?,
    private val statusBanner: () -> StatusBanner?,
    private val callbacks: PromptOrchestratorCallbacks,
    parentDisposable: Disposable,
) {
    companion object {
        private const val STOPPED_BY_USER = "Stopped by user"
        private const val BACKGROUND_RUNNING_NOTE =
            "Working in the background. The main agent reports the result when the sub-agent finishes."
        private const val BACKGROUND_COMPLETED_NOTE = "✓ Finished. The main agent's report follows."
        private const val BACKGROUND_FAILED_NOTE = "✖ The sub-agent failed"
        private const val BACKGROUND_INTERRUPTED_NOTE = "✖ The sub-agent was interrupted."
        private const val BACKGROUND_CONTINUED_NOTE = "✓ A follow-up continues this sub-agent's work below."
        private const val BACKGROUND_QUIET_NOTE = "✓ No more activity from the agent, so this is treated as finished."
        private const val BACKGROUND_STOPPED_NOTE = "✖ $STOPPED_BY_USER"
        private const val BACKGROUND_SESSION_ENDED_NOTE = "✖ The session ended before the sub-agent reported."
        private val BACKGROUND_NOTES = setOf(
            BACKGROUND_RUNNING_NOTE, BACKGROUND_COMPLETED_NOTE, BACKGROUND_INTERRUPTED_NOTE, BACKGROUND_CONTINUED_NOTE,
            BACKGROUND_QUIET_NOTE, BACKGROUND_STOPPED_NOTE, BACKGROUND_SESSION_ENDED_NOTE
        )

        /**
         * True when [text] is a status note shown in a background sub-agent's section in place of its answer.
         * Notes are saved as the sub-agent's result, so this also recognises them after a restore.
         */
        @JvmStatic
        fun isBackgroundNote(text: String): Boolean =
            text in BACKGROUND_NOTES || text.startsWith(BACKGROUND_FAILED_NOTE)

        /** How long the agent must send nothing before the conversation is saved; see [QuietSaveScheduler]. */
        private const val QUIET_SAVE_DELAY_MS = 2_000L
    }

    private val log = Logger.getInstance(PromptOrchestrator::class.java)

    /** Copilot built-in tool whose summary should render as agent text, not a tool chip. */
    private val taskCompleteTool = "task_complete"

    /**
     * The active session ID, delegated to [agentManager.client] which is the single source of truth.
     *
     * Reads return the client's live session ID (or null when no session has been created yet
     * or the client has been reset). Writes accept only `null` and call
     * [AbstractClient.dropCurrentSession] — this is how callers force the next prompt to start a
     * fresh session (e.g. on auth recovery, agent switch, or "New Conversation").
     *
     * Keeping the orchestrator's view in lockstep with the client avoids the stale-cache bug
     * where the client transparently restarts its subprocess (allocating a new session ID) but
     * the orchestrator still sends prompts with the previous, now-unknown ID — which the agent
     * rejects as "session not found", surfacing as a scary "Session resume failed" toast.
     */
    internal var currentSessionId: String?
        get() = agentManager.client.activeSessionId
        set(value) {
            require(value == null) { "currentSessionId can only be cleared (set to null), not assigned." }
            // Use clientIfRunning (not client) to avoid triggering a fresh agent start here.
            // If the agent isn't running (e.g. it failed to start), there is no session to drop —
            // the session state on a not-yet-started client is already empty.
            agentManager.clientIfRunning?.dropCurrentSession()
            finishBackgroundSubAgents(MessageFormatter.ChipStatus.FAILED, BACKGROUND_SESSION_ENDED_NOTE)
            sessionSettings.forget()
        }

    /**
     * Applies the saved model and session options once per session id, whether the chat reaches the
     * session after connecting ([restoreSettingsOnConnectedSession]) or at the first prompt.
     */
    private val sessionSettings = SessionSettingsRestorer()

    internal var conversationSummaryInjected: Boolean = false
    private var currentPromptThread: Thread? = null

    /**
     * True while a stop has been requested for the current turn. Set before cancelling/interrupting,
     * cleared at the start of the next execute() call. Volatile so the background thread sees it
     * immediately even if the future resolved before Thread.interrupt() fired.
     */
    @Volatile
    private var stopped = false

    private var turnStartedAt: Long = 0
    private var turnToolCallCount = 0
    private var turnInputTokens = 0
    private var turnOutputTokens = 0
    private var turnCostUsd: Double? = null
    private var turnContextUsed: Long? = null
    private var turnContextSize: Long? = null

    /**
     * Latest CUMULATIVE session cost reported via ACP usage_update (a running total for the
     * whole session, not a per-turn value). Snapshotted into [turnStartCumulativeCostUsd] at
     * each turn start so the turn's own cost can be derived as a diff.
     */
    private var sessionCumulativeCostUsd: Double? = null
    private var turnStartCumulativeCostUsd: Double? = null

    /** True when this turn's [turnCostUsd] was derived from a cumulative session gauge (usage_update diff). */
    private var turnCostFromSessionGauge = false

    /**
     * Clears cumulative-cost tracking. Call whenever the agent session is dropped (user reset,
     * resume failure fallback, corrupted-session reset) so the replacement session's first
     * usage_update is not diffed against the old session's stale running total.
     */
    fun resetCumulativeCostTracking() {
        sessionCumulativeCostUsd = null
        turnStartCumulativeCostUsd = null
    }

    private var turnModelId = ""
    private var turnStartHeadHash: String? = null
    private var turnStartGitBranch: String? = null

    private enum class StreamBlockType { NONE, TEXT, THOUGHT }

    /** Tracks the type of the last streamed content block to detect block transitions. */
    private var lastStreamBlockType = StreamBlockType.NONE

    /**
     * Stack of currently active sub-agent call IDs, ordered by start time (oldest first).
     *
     * The ACP protocol does not include a parentToolCallId in sub-agent internal tool calls —
     * attribution is based purely on temporal ordering (internal calls arrive between the
     * sub-agent's start and complete events). A stack handles the serial case perfectly
     * (one entry) and gives best-effort attribution for parallel sub-agents (attributes to
     * the most recently started one, since we have no protocol data to do better).
     */
    private val activeSubAgentStack = ArrayDeque<String>()

    /** The most recently started sub-agent call ID still in-flight, or null if none. */
    private val activeSubAgentId: String? get() = activeSubAgentStack.lastOrNull()

    /**
     * Sub-agents with sessions of their own. Kept across turns: a background sub-agent outlives the turn
     * that started it.
     */
    private val subAgentSessions = SubAgentSessions()

    /** Child sessions already logged as having no sub-agent entry, so each is logged once. */
    private val unroutedChildSessions = ConcurrentHashMap.newKeySet<String>()

    private val quietSaveAlarm = Alarm(Alarm.ThreadToUse.POOLED_THREAD, parentDisposable)

    /** Saves what the agent sends after its turn, which no turn-end save covers. */
    private val quietSave = QuietSaveScheduler(
        QUIET_SAVE_DELAY_MS,
        { System.nanoTime() / 1_000_000 },
        { task, delayMs -> quietSaveAlarm.addRequest(task, delayMs) },
        { callbacks.appendNewEntries() },
    )
    private var pendingBanner: PendingBanner? = null
    private var turnHadContent = false
    private var codeChangeListener: Runnable? = null

    private var pendingRawText = ""
    private var pendingPromptEntryId = ""

    /** Executes a prompt on the calling thread (must be called from a background thread). */
    fun execute(
        prompt: String, contextItems: List<ContextItemData>, selectedModelId: String,
        rawText: String, promptEntryId: String
    ) {
        pendingRawText = rawText
        pendingPromptEntryId = promptEntryId
        stopped = false
        // Drop buttons left over from an earlier turn; the agent re-registers if still relevant.
        PendingButtons.getInstance(project).clear()
        // Clear any stale interrupt flag left by a previous stop() call so it doesn't fire
        // immediately on the first blocking operation in the new turn.
        Thread.interrupted()
        // Re-open the in-flight registry in case a previous agent's stop() latched it closed via
        // cancelAll (e.g. when switching clients or sessions). Without this, every tool call in the
        // new turn would have its worker interrupted immediately, failing even read-only tools.
        try {
            InFlightMcpToolRegistry.getInstance(project).reopen()
        } catch (_: Exception) {
            // Best-effort
        }
        currentPromptThread = Thread.currentThread()
        // Register a one-shot callback so the client notifies us if ACP messages arrive
        // after this turn ends (background sub-agent still running). Suppress it if the
        // user cancelled the turn — residual "cancelled" messages from the remote agent
        // must not be misreported as a background sub-agent still running.
        agentManager.client.setFirstPostTurnCallback {
            if (!stopped) callbacks.onPostTurnBackgroundDetected()
        }
        // The client holds a single quiet callback, so everything that ends with the post-turn window goes here.
        agentManager.client.setPostTurnQuietCallback {
            try {
                finishBackgroundSubAgents(MessageFormatter.ChipStatus.COMPLETE, BACKGROUND_QUIET_NOTE)
            } finally {
                callbacks.onPostTurnBackgroundEnded()
            }
        }
        try {
            executePrompt(prompt, contextItems, selectedModelId)
        } finally {
            currentPromptThread = null
            callbacks.onSendingStateChanged(false)
        }
    }

    /** Cancels the running prompt: interrupts the thread and cancels the remote session. */
    fun stop() {
        // Set the flag FIRST so the background thread sees it even if the remote session
        // completes the turn before Thread.interrupt() fires.
        stopped = true
        // Clear the pending post-turn callback so a late "cancelled" session/update from the
        // remote agent can't re-arm the "still sending" banner after the *next* turn starts
        // (stopped is reset to false at execute() start, so the !stopped guard on the callback
        // is not sufficient across turn boundaries — the callback slot itself must be empty).
        try {
            agentManager.client.setFirstPostTurnCallback(null)
        } catch (_: Exception) {
            // Best-effort
        }
        val sessionId = currentSessionId
        if (sessionId != null) {
            try {
                agentManager.client.cancelSession(sessionId)
            } catch (_: Exception) {
                // Best-effort cancellation
            }
        }
        // Interrupt any in-flight MCP tool executions (e.g. a run_command child process or a
        // prompt_user waiter) so they terminate immediately instead of running to completion
        // after the turn is cancelled. Transient cancel: it does not latch the registry closed,
        // so the next prompt's tool calls still work.
        try {
            InFlightMcpToolRegistry.getInstance(project).cancelInFlight("stopped by user")
        } catch (_: Exception) {
            // Best-effort
        }
        currentPromptThread?.interrupt()
        finishBackgroundSubAgents(MessageFormatter.ChipStatus.FAILED, BACKGROUND_STOPPED_NOTE)
        failToolCallsInFlight()
        consolePanel().cancelAllRunning()
        consolePanel().addErrorEntry(STOPPED_BY_USER)
    }

    /**
     * Cancels background work running after a completed turn (post-turn background agent).
     * Sends session/cancel to the remote agent, interrupts any local in-flight MCP tool
     * executions the background sub-agent had spawned (child processes, prompt_user waiters),
     * cancels running console rows, clears the post-turn consumer, and posts a "Stopped by
     * user" entry. Does NOT interrupt a prompt thread (there is none — the turn already ended).
     *
     * <p>Kept symmetric with {@link #stop} so pressing Stop during a background sub-agent
     * gives the same cleanup as pressing Stop during a normal turn — otherwise local tool
     * workers keep running to natural completion and their results are silently discarded.
     */
    fun stopPostTurnBackground() {
        val sessionId = currentSessionId
        if (sessionId != null) {
            try {
                agentManager.client.cancelSession(sessionId)
            } catch (_: Exception) {
                // Best-effort
            }
        }
        // Interrupt any in-flight MCP tool executions spawned by the background sub-agent
        // (e.g. run_command child processes, prompt_user waiters). Without this the remote
        // agent is cancelled but local tool workers keep running until natural completion.
        // Transient cancel: does not latch the registry closed, so the next prompt's tool
        // calls still work.
        try {
            InFlightMcpToolRegistry.getInstance(project).cancelInFlight("stopped by user")
        } catch (_: Exception) {
            // Best-effort
        }
        agentManager.client.clearPostTurnState()
        finishBackgroundSubAgents(MessageFormatter.ChipStatus.FAILED, BACKGROUND_STOPPED_NOTE)
        failToolCallsInFlight()
        consolePanel().cancelAllRunning()
        consolePanel().addErrorEntry(STOPPED_BY_USER)
    }

    /**
     * Ends the chip of every tool call still in flight. A stopped agent need not report how they ended: Claude
     * CLI's process is killed, so no tool result arrives for them.
     */
    private fun failToolCallsInFlight() {
        ToolCallTracker.getInstance(project).stopAllInFlight(STOPPED_BY_USER)
    }

    private fun executePrompt(prompt: String, contextItems: List<ContextItemData>, selectedModelId: String) {
        agentManager.beginPrompt()
        // Edits made by tools during this turn are attributed to this prompt (editor gutter annotation).
        val attribution = PromptAttributionService.getInstance(project)
        attribution.beginTurn(pendingPromptEntryId)
        try {
            // Clean up agent resources from previous turns before starting a new one
            AgentTabTracker.getInstance(project).closeTrackedTabs()
            AgentScratchTracker.getInstance(project).cleanupExpired()

            if (isBlockedByAuth()) return
            if (isBlockedByMcpDown()) return

            val pending = pendingBanner
            if (pending != null) {
                ApplicationManager.getApplication().invokeLater {
                    if (pending.level == SessionUpdate.BannerLevel.ERROR) statusBanner()?.showError(pending.message)
                    else statusBanner()?.showWarning(pending.message)
                }
            }

            val client = agentManager.client
            val sessionId = ensureSessionCreated(client)
            recordTurnInAgentSession(sessionId)
            wirePermissionListener(client)

            val modelId = prepareModelAndTurnState(selectedModelId)
            val attachments = contextManager.buildPromptAttachments(contextItems.ifEmpty { null })
            val effectivePrompt = buildEffectivePrompt(prompt)
            addContextEntries(attachments, contextItems)

            dispatchPromptWithRetry(client, sessionId, effectivePrompt, modelId, attachments)
            // If stop() was called, the remote turn may have ended cleanly (via turn/interrupt
            // response) without throwing. Treat it as a cancellation so handlePromptCompletion
            // is not invoked and the stale thread interrupt doesn't leak into the next turn.
            if (stopped) throw InterruptedException(STOPPED_BY_USER)
            // If the agent returned end_turn but produced no content, the session state is
            // likely corrupted (e.g. OpenCode's compaction state is broken). Handle it
            // explicitly — NOT via handlePromptError, which shows a misleading "Reconnect"
            // banner. We reset the session and tell the user clearly what happened.
            // A compaction reported by the agent (SessionUpdate.Compaction) counts as content.
            if (!turnHadContent) {
                handleSessionCorrupted()
                return
            }
            handlePromptCompletion()
        } catch (e: Exception) {
            handlePromptError(e)
        } finally {
            attribution.endTurn()
            agentManager.endPrompt()
        }
    }

    private fun isBlockedByAuth(): Boolean {
        if (authService.pendingAuthError == null) return false
        ApplicationManager.getApplication().invokeLater {
            consolePanel().addErrorEntry("Not signed in. Use the Sign In button in the banner above.")
            copilotBanner()?.triggerCheck()
        }
        return true
    }

    /**
     * Prevents sending a prompt while the MCP HTTP server (IDE tool bridge) is down.
     * Without this guard, the agent still receives the prompt and tries to use tools like
     * read_file/run_command, which then fail one-by-one with no clear explanation to the user.
     * Attempts a best-effort auto-start first — mirrors
     * [com.github.catatafishen.agentbridge.client.acp.AcpClient.resolveMcpPort], which only
     * runs when a *new* agent process launches, so it can't help an already-running client.
     */
    private fun isBlockedByMcpDown(): Boolean {
        val mcpServer = McpServerControl.getInstance(project) ?: return false
        if (mcpServer.isRunning) return false
        try {
            mcpServer.start()
        } catch (_: Exception) {
            // fall through — the isRunning check below reports the failure to the user
        }
        if (mcpServer.isRunning) return false
        ApplicationManager.getApplication().invokeLater {
            consolePanel().addErrorEntry(
                "MCP server is not running, so IDE tools (read_file, run_command, etc.) are " +
                    "unavailable. Restart it from Settings → MCP Server, then try again."
            )
        }
        return true
    }

    private fun ensureSessionCreated(client: AbstractClient): String {
        // Always delegate to client.createSession() — its own reuse early-return makes this cheap
        // when the session is already alive, and returns a fresh ID transparently after a CLI
        // restart. The orchestrator must NOT maintain its own cached ID alongside the client's,
        // otherwise the two drift apart on restart and the next prompt is sent with a stale ID.
        val sessionId = client.createSession(project.basePath)
        restoreSessionSettings(client, sessionId)
        return sessionId
    }

    /**
     * Applies the saved model and session options to the session the agent already has after
     * connecting, so the toolbar shows them before the first prompt instead of the agent's defaults.
     * Runs on a pooled thread, because the agent answers each change over the wire.
     *
     * A client without a session yet is left alone: creating one here would run its session setup
     * early. Claude CLI, for one, consumes the resume id of a session switch in createSession(). The
     * first prompt applies the settings for such clients, as before.
     */
    fun restoreSettingsOnConnectedSession() {
        ApplicationManager.getApplication().executeOnPooledThread {
            val client = agentManager.clientIfRunning ?: return@executeOnPooledThread
            val sessionId = client.activeSessionId ?: return@executeOnPooledThread
            try {
                restoreSessionSettings(client, sessionId)
            } catch (e: Exception) {
                // The first prompt retries: a failed restore leaves the session id unapplied.
                log.warn("Failed to restore the saved settings on session $sessionId after connecting", e)
            }
        }
    }

    private fun restoreSessionSettings(client: AbstractClient, sessionId: String) {
        val saved = { SessionSettingsRestorer.Saved.from(agentManager.settings) }
        sessionSettings.restoreOnce(client, sessionId, saved) {
            // A background sub-agent of an earlier session can no longer report to this chat.
            finishBackgroundSubAgents(MessageFormatter.ChipStatus.FAILED, BACKGROUND_SESSION_ENDED_NOTE)
            callbacks.updateSessionInfo()
        }
    }

    /** The agent session now holds this turn, whatever its outcome. */
    private fun recordTurnInAgentSession(agentSessionId: String) {
        val conversations = ConversationService.getInstance(project)
        val conversationId = conversations.findCurrentSessionId(project.basePath) ?: return
        if (pendingPromptEntryId.isEmpty()) return
        conversations.agentSessions()
            .recordTurnAsync(conversationId, agentManager.activeProfileId, agentSessionId, pendingPromptEntryId)
    }

    private fun wirePermissionListener(client: AbstractClient) {
        client.setPermissionRequestListener { prompt: AbstractClient.PermissionPrompt ->
            ApplicationManager.getApplication().invokeLater {
                consolePanel().showPermissionRequest(
                    prompt.toolCallId(), prompt.toolName(), prompt.arguments() ?: ""
                ) { response ->
                    when (response) {
                        PermissionResponse.ALLOW_ONCE, PermissionResponse.ALLOW_SESSION, PermissionResponse.ALLOW_ALWAYS ->
                            prompt.allow(response.name.lowercase())

                        PermissionResponse.DENY -> prompt.deny("Denied by user")
                    }
                }
                // Unfocused-window alerting for permission requests now lives in
                // BroadcastChatPanel.showPermissionRequest (OS notification +
                // taskbar attention; the chat card is the single answering surface).
            }
        }
    }

    private fun prepareModelAndTurnState(selectedModelId: String): String {
        turnToolCallCount = 0
        turnStartedAt = System.currentTimeMillis()
        turnInputTokens = 0
        turnOutputTokens = 0
        turnCostUsd = null
        turnContextUsed = null
        turnContextSize = null
        turnCostFromSessionGauge = false
        // Snapshot the cumulative session cost BEFORE the turn runs, so a usage_update arriving
        // during the turn can be diffed into this turn's own cost. Null on the first turn of a
        // session (fresh sessions start from an implicit 0).
        turnStartCumulativeCostUsd = sessionCumulativeCostUsd
        turnHadContent = false
        lastStreamBlockType = StreamBlockType.NONE
        activeSubAgentStack.clear()
        // Reset nudgesHeld so nudges from the previous turn are not permanently suppressed.
        // nudgesHeld is cleared automatically when activeSubAgentStack goes empty (see updateToolCallUi),
        // but if a turn ended with a stuck sub-agent (e.g. agent stopped mid-sub-agent, completion never
        // received), the stack was never drained and nudgesHeld was never reset to false.
        AgentNudgeService.getInstance(project).setNudgesHeld(false)
        turnModelId = selectedModelId
        CodeChangeTracker.clear()
        turnStartHeadHash = captureGitHead()
        turnStartGitBranch = captureGitBranch()

        // Register real-time listener so code-change chips update as each tool runs.
        codeChangeListener?.let { CodeChangeTracker.removeListener(it) }
        val listener = Runnable {
            ApplicationManager.getApplication().invokeLater {
                val changes = CodeChangeTracker.get()
                if (changes[0] > 0 || changes[1] > 0) {
                    consolePanel().setCodeChangeStats(changes[0], changes[1])
                    callbacks.onTimerSetCodeChangeStats(changes[0], changes[1])
                }
            }
        }
        codeChangeListener = listener
        CodeChangeTracker.addListener(listener)
        ApplicationManager.getApplication().invokeLater {
            consolePanel().setCurrentProfile(agentManager.activeProfileId)
            consolePanel().setCurrentModel(selectedModelId)
        }
        return selectedModelId
    }

    private fun addContextEntries(attachments: List<PromptAttachment>, contextItems: List<ContextItemData>) {
        if (contextItems.isNotEmpty()) {
            // Record context files for export and conversation persistence.
            // Visual display is handled inline via chip links in the message bubble.
            val contextFiles = contextItems.map { Pair(it.name, it.path) }
            consolePanel().addContextFilesEntry(contextFiles)

            // For image attachments, show thumbnails below the user message bubble.
            val imageAttachments = attachments
                .filterIsInstance<PromptAttachment.ImageRef>()
                .map { ChatPanelApi.ImageAttachment(it.displayName, it.base64Data, it.mimeType) }
            if (imageAttachments.isNotEmpty()) {
                consolePanel().addImageThumbnails(imageAttachments)
            }
        }
    }

    private fun buildEffectivePrompt(prompt: String): String {
        var effective = prompt
        // Tell the agent about actions the user ran from buttons since its last turn.
        // Slash commands must stay first, so notes are left queued for the next regular prompt.
        if (!prompt.trimStart().startsWith("/")) {
            val notes = PendingButtons.getInstance(project).drainNotes()
            if (notes.isNotEmpty()) {
                effective = notes.joinToString("\n", prefix = "[", postfix = "]\n\n") + effective
            }
        }
        if (!conversationSummaryInjected && ActiveAgentManager.getInjectConversationHistory(project)) {
            conversationSummaryInjected = true
            val summary = consolePanel().getCompressedSummary()
            if (summary.isNotEmpty()) {
                // If prompt starts with /, put summary after to preserve slash command detection
                effective = if (prompt.trimStart().startsWith("/")) {
                    "$effective\n\n$summary"
                } else {
                    "$summary\n\n$effective"
                }
            }
        }
        return effective
    }

    private fun dispatchPromptWithRetry(
        client: AbstractClient,
        initialSessionId: String,
        effectivePrompt: String,
        modelId: String,
        attachments: List<PromptAttachment>,
    ) {
        val promptBlocks = buildPromptBlocks(effectivePrompt, attachments)
        val onUpdate = java.util.function.Consumer<SessionUpdate> { update ->
            quietSave.onActivity()
            handlePromptStreamingUpdate(update)
        }
        val sendCall: (String) -> Unit = { sid ->
            val request =
                PromptRequest(sid, promptBlocks, modelId.takeIf { it.isNotEmpty() }, client.getEffectiveModeSlug())
            client.sendPrompt(request, onUpdate)
        }
        sendWithSessionRetry(client, initialSessionId, sendCall)
    }

    private fun buildPromptBlocks(prompt: String, attachments: List<PromptAttachment>): List<ContentBlock> {
        // Check if the active agent supports resource references
        val profile = agentManager.activeProfile
        if (!profile.isSendResourceReferences && attachments.isNotEmpty()) {
            return buildPromptBlocksAsTextFallback(prompt, attachments)
        }

        // Standard path: send each attachment as the appropriate ACP content block.
        val blocks = mutableListOf<ContentBlock>(ContentBlock.Text(prompt))
        for (attachment in attachments) {
            when (attachment) {
                is PromptAttachment.TextRef -> blocks.add(
                    ContentBlock.Resource(
                        ContentBlock.EmbeddedResourceContents(
                            attachment.uri, null, attachment.mimeType, attachment.text, null
                        )
                    )
                )

                is PromptAttachment.ImageRef -> blocks.add(
                    ContentBlock.Image(attachment.base64Data, attachment.mimeType)
                )

                is PromptAttachment.BinaryRef -> blocks.add(
                    // Flat `resource_link` block (no embedded content) — NOT `Resource`/
                    // `EmbeddedResourceContents`, which requires text or blob to be non-null
                    // per the ACP/MCP spec. Using `Resource` here previously sent an invalid
                    // block (both null) that agents validating against the spec would reject.
                    ContentBlock.ResourceLink(attachment.uri, attachment.displayName, attachment.mimeType),
                )
            }
        }
        return blocks
    }

    /**
     * Fallback for agents that do not accept ACP `Resource` content blocks (see
     * [com.github.catatafishen.agentbridge.services.AgentProfile.isSendResourceReferences]).
     * Inlines text attachments into the prompt; drops image/binary attachments with a
     * console note since base64 image blocks are not supported by these agents either.
     */
    private fun buildPromptBlocksAsTextFallback(
        prompt: String,
        attachments: List<PromptAttachment>,
    ): List<ContentBlock> {
        val textRefs = attachments.filterIsInstance<PromptAttachment.TextRef>()
        val skipped = attachments.size - textRefs.size
        if (skipped > 0) {
            val agentName = agentManager.activeProfile.displayName
            ApplicationManager.getApplication().invokeLater {
                consolePanel().addErrorEntry(
                    "\u26a0 $agentName does not support image or binary attachments — " +
                        "$skipped attachment(s) were not sent."
                )
            }
        }
        val promptWithContext = buildString {
            append(prompt)
            if (textRefs.isNotEmpty()) append("\n\n")
            for ((index, ref) in textRefs.withIndex()) {
                if (index > 0) append("\n\n")
                append("--- Context: ${ref.uri} ---\n")
                append(ref.text)
            }
        }
        return listOf(ContentBlock.Text(promptWithContext))
    }

    /**
     * Attempts to call [sendCall] with [initialSessionId]. If it fails with a "not found" session
     * error, invalidates the current session, creates a fresh one, and retries once.
     *
     * **Important:** when the retry fires, the resumed session context is lost — the agent
     * starts fresh. A warning is shown in the chat so the user knows why the agent lost context.
     */
    private fun sendWithSessionRetry(
        client: AbstractClient,
        initialSessionId: String,
        sendCall: (String) -> Unit,
    ) {
        try {
            sendCall(initialSessionId)
        } catch (e: Exception) {
            val msg = e.message ?: ""
            if (msg.contains("not found", ignoreCase = true)) {
                val agentName = agentManager.activeProfile.displayName
                log.warn(
                    "$agentName: session '$initialSessionId' not found — " +
                        "falling back to fresh session. Previous context will be lost. " +
                        "Original error: $msg",
                    e
                )
                currentSessionId = null
                resetCumulativeCostTracking()
                val newSessionId = ensureSessionCreated(client)

                ApplicationManager.getApplication().invokeLater {
                    consolePanel().addErrorEntry(
                        "⚠ Session resume failed — $agentName could not find the previous session. " +
                            "Started a fresh session; earlier conversation context was not restored."
                    )
                }

                sendCall(newSessionId)
            } else {
                throw e
            }
        }
    }

    private fun handlePromptCompletion() {
        // Unregister the real-time code-change listener before finalising the turn.
        codeChangeListener?.let { CodeChangeTracker.removeListener(it) }
        codeChangeListener = null

        PsiBridgeService.getInstance(project).flushPendingAutoFormat()
        PsiBridgeService.getInstance(project).clearFileAccessTracking()
        pendingBanner = null

        consolePanel().finishResponse(turnToolCallCount, turnModelId, "")
        // Only count prompts against the Copilot quota when the active client is Copilot;
        // non-Copilot providers (Claude/Kiro/OpenCode/...) would inflate the estimate
        // otherwise.
        if (agentManager.client is CopilotClient) {
            billing.recordTurnCompleted()
        }
        callbacks.onTimerRecordUsage(turnInputTokens, turnOutputTokens, turnCostUsd, turnCostFromSessionGauge)

        val codeChanges = CodeChangeTracker.getAndClear()
        if (codeChanges[0] > 0 || codeChanges[1] > 0) {
            ApplicationManager.getApplication().invokeLater {
                consolePanel().setCodeChangeStats(codeChanges[0], codeChanges[1])
            }
        }

        callbacks.notifyIfUnfocused(turnToolCallCount)

        callbacks.appendNewEntries()
        // Buttons registered via prompt_user(wait=false) are shown once the turn has ended, so
        // they land below the final text instead of mid-stream.
        val strip = PendingButtons.getInstance(project).take()
        if (strip != null && !strip.isEmpty) {
            ApplicationManager.getApplication().invokeLater { consolePanel().showButtonStrip(strip) }
        }

        val turnDuration = System.currentTimeMillis() - turnStartedAt
        val commitHashes = collectTurnCommits()
        val turnEndGitBranch = captureGitBranch()
        val turnEndHeadHash = captureGitHead()
        val stats = TurnStatsData(
            turnDuration, turnInputTokens, turnOutputTokens, turnCostUsd ?: 0.0,
            turnToolCallCount, codeChanges[0], codeChanges[1], turnModelId, "",
            commitHashes, turnStartGitBranch, turnEndGitBranch, pendingPromptEntryId,
            turnContextUsed, turnContextSize, turnStartHeadHash, turnEndHeadHash
        )

        val nextMsg = AgentNudgeService.getInstance(project).nextQueuedMessage
        if (nextMsg != null) {
            callbacks.onQueuedMessageConsumed(nextMsg)
            // Emit turn stats and promote the queued message in a single EDT dispatch so turn stats
            // always land before the new prompt entry — avoiding the race where a separate invokeLater
            // for the dequeue fires before the one for emitTurnStats.
            ApplicationManager.getApplication().invokeLater {
                consolePanel().emitTurnStats(stats)
                callbacks.appendNewEntries()
                consolePanel().removeQueuedMessageByText(nextMsg)
                callbacks.sendPromptDirectly(nextMsg)
            }
        } else {
            consolePanel().emitTurnStats(stats)
            callbacks.appendNewEntries()
        }

        ApplicationManager.getApplication().invokeLater {
            consolePanel().component.revalidate()
            consolePanel().component.repaint()
            if (ActiveAgentManager.getFollowAgentFiles(project)) {
                callbacks.requestFocusAfterTurn()
            }
        }

        // Trigger semantic memory mining (async, non-blocking)
        val sessionId = currentSessionId
        if (sessionId != null) {
            callbacks.onTurnMineEntries(sessionId, agentManager.activeProfile.displayName)
        }
    }

    private fun handleSessionCorrupted() {
        val agentName = agentManager.activeProfile.displayName
        log.warn("$agentName: empty turn — session state corrupted, resetting session")

        codeChangeListener?.let { CodeChangeTracker.removeListener(it) }
        codeChangeListener = null
        pendingBanner = null

        // Drop the cached session so the next createSession() goes through the full load/new
        // flow instead of hitting the early-return "reuse" path with the still-corrupted session.
        // The setter delegates to AbstractClient.dropCurrentSession() (single source of truth).
        currentSessionId = null
        resetCumulativeCostTracking()
        callbacks.updateSessionInfo()

        consolePanel().cancelAllRunning()
        consolePanel().finishResponse(turnToolCallCount, turnModelId, "")
        callbacks.appendNewEntries()

        consolePanel().addErrorEntry(
            "Session not resumed — $agentName returned an empty response. " +
                "Your session has been reset. Please resend your message to continue."
        )
        ApplicationManager.getApplication().invokeLater {
            statusBanner()?.showWarning("Session was reset — please resend your last message.")
        }
    }

    private fun handlePromptStreamingUpdate(update: SessionUpdate) {
        when (update) {
            is SessionUpdate.AgentMessageChunk -> {
                turnHadContent = true
                val text = update.text()
                when (lastStreamBlockType) {
                    StreamBlockType.THOUGHT -> {
                        // Thought block ended — save it now (appendThinkingText is synchronous).
                        callbacks.appendNewEntries()
                        // Close the thinking entry so a later THOUGHT block (THOUGHT→TEXT→THOUGHT)
                        // creates a fresh EntryData.Thinking (its own chip) instead of joining this one.
                        consolePanel().collapseThinking()
                        // Close the pre-thought text entry (if any) so the continuation becomes a
                        // fresh entry after the thought, not part of the text before it.
                        consolePanel().closeCurrentTextEntry()
                    }

                    StreamBlockType.NONE -> {
                        // Resuming text after tool calls (or initial text): close the pre-tool
                        // text entry so the continuation becomes a fresh entry after the tool calls.
                        consolePanel().closeCurrentTextEntry()
                    }

                    else -> {}
                }
                lastStreamBlockType = StreamBlockType.TEXT
                // BroadcastChatPanel.appendText() is thread-safe: it updates entryStore
                // synchronously under a lock, then dispatches the UI update via invokeLater
                // internally. Calling directly (not via invokeLater here) ensures the entry is
                // in the store before appendNewEntries() reads it at turn end.
                if (!stopped) consolePanel().appendText(text)
            }

            is SessionUpdate.AgentThoughtChunk -> {
                turnHadContent = true
                if (lastStreamBlockType == StreamBlockType.TEXT) {
                    // Text block ended — appendText is now synchronous, so save directly.
                    callbacks.appendNewEntries()
                }
                lastStreamBlockType = StreamBlockType.THOUGHT
                if (!stopped) consolePanel().appendThinkingText(update.text())
            }

            is SessionUpdate.ToolCall -> {
                turnHadContent = true
                when (lastStreamBlockType) {
                    StreamBlockType.TEXT ->
                        // Text block ended — appendText is now synchronous, so save directly.
                        callbacks.appendNewEntries()

                    StreamBlockType.THOUGHT -> {
                        // Thought block ended. Persist it, then close the thinking entry so
                        // the next thinking block creates a fresh EntryData.Thinking (its own chip).
                        callbacks.appendNewEntries()
                        consolePanel().collapseThinking()
                    }

                    else -> {}
                }
                lastStreamBlockType = StreamBlockType.NONE
                handleStreamingToolCall(update)
                handleClientUpdate(update)
            }

            is SessionUpdate.ToolCallUpdate -> {
                turnHadContent = true
                handleStreamingToolCallUpdate(update)
                handleClientUpdate(update)
            }

            is SessionUpdate.TurnUsage -> {
                turnInputTokens = update.inputTokens()
                turnOutputTokens = update.outputTokens()
                turnCostUsd = update.costUsd()
                turnCostFromSessionGauge = false
                turnContextUsed = update.contextUsed()
                turnContextSize = update.contextSize()
            }

            is SessionUpdate.SessionUsage -> {
                // ACP usage_update: session-level gauges, NOT per-turn deltas. `used`/`size` are
                // context-window occupancy; `cost` is the running total for the whole session.
                // Per-turn cost is the diff against the cumulative value snapshotted at turn
                // start; the raw cumulative is forwarded so the session total can REPLACE (not
                // add to) the previous value. A null cost keeps the last reported total (v2
                // patch semantics).
                turnContextUsed = update.used()
                turnContextSize = update.size()
                update.costUsd()?.let { cumulative ->
                    sessionCumulativeCostUsd = cumulative
                    val start = turnStartCumulativeCostUsd
                    turnCostUsd = when {
                        // No snapshot (first turn of a session): the cumulative total so far IS
                        // this turn's cost.
                        start == null -> cumulative
                        cumulative >= start -> cumulative - start
                        // Counter went backwards (agent restarted its session or compacted):
                        // treat the new total as this turn's cost rather than emitting a negative.
                        else -> cumulative
                    }
                    turnCostFromSessionGauge = true
                    callbacks.onTimerRecordCumulativeCost(cumulative)
                }
            }

            is SessionUpdate.Banner -> handleStreamingBanner(update)
            is SessionUpdate.Plan -> handleClientUpdate(update)
            is SessionUpdate.AvailableCommandsChanged,
            is SessionUpdate.AvailableModesChanged,
            is SessionUpdate.SessionInfoChanged -> { /* handled by AcpClient internally */
            }

            // OpenCode reports /compact (and auto-compaction) only through these markers, never as
            // message text (issue #1240). A finished or failed compaction is the turn's output, so
            // it must count as content; otherwise the turn looks empty and the session is reset.
            is SessionUpdate.Compaction -> handleCompaction(update)

            // Forwarded so the UI can refresh the model dropdown: some agents (e.g. Kiro v3)
            // deliver models as a `model` config option and push updates via config_option_update
            // notifications (notably after /session-clear). AcpClient re-syncs availableModels
            // internally; the UI still needs a nudge to reload its cached model list.
            is SessionUpdate.ConfigOptionsChanged -> handleClientUpdate(update)

            is SessionUpdate.UserMessageChunk -> { /* replayed user messages during session/load — no-op during streaming */
            }

            is SessionUpdate.ChildSessionUpdate -> handleChildSessionUpdate(update)

            is SessionUpdate.ChildSessionStatus -> handleChildSessionStatus(update)
        }
    }

    /**
     * An update from a sub-agent's own session. Its text, reasoning and tool calls go to the sub-agent's section and
     * leave the main agent's open bubble alone. Tool call updates find their chip by id, wherever it is, so
     * they take the usual path.
     */
    private fun handleChildSessionUpdate(update: SessionUpdate.ChildSessionUpdate) {
        val inner = update.update()
        // A nested sub-agent gets an entry of its own, which its own session is then matched to.
        if (inner is SessionUpdate.ToolCallUpdate || (inner is SessionUpdate.ToolCall && inner.isSubAgent)) {
            handlePromptStreamingUpdate(inner)
            return
        }
        val owner = subAgentSessions.ownerOf(update.childSessionId(), update.title())
        if (owner == null) {
            logUnroutedChildSession(update.childSessionId(), update.title())
            return
        }
        when (inner) {
            is SessionUpdate.AgentMessageChunk -> {
                turnHadContent = true
                if (!stopped) consolePanel().appendSubAgentText(owner, inner.text(), inner.messageId())
            }

            is SessionUpdate.AgentThoughtChunk -> {
                turnHadContent = true
                if (!stopped) consolePanel().appendSubAgentThought(owner, inner.text())
            }

            is SessionUpdate.ToolCall -> {
                turnHadContent = true
                if (inner.toolCallId().isEmpty()) return
                addSubAgentSectionToolCall(
                    owner, SubAgentSessions.toolTitle(update.title(), inner.title()),
                    inner.toolCallId(), inner.acpName(), inner.title(), inner.arguments(),
                    inner.kind()?.value() ?: "other"
                )
            }

            // The section has no place for the rest (plans, usage, session settings), and they are not the
            // main agent's.
            else -> log.debug("Not showing ${inner.javaClass.simpleName} of child session ${update.childSessionId()}")
        }
    }

    /** A sub-agent's session started, ran or finished; a background sub-agent that finished ends its chip. */
    private fun handleChildSessionStatus(status: SessionUpdate.ChildSessionStatus) {
        val sessionId = status.childSessionId()
        if (subAgentSessions.ownerOf(sessionId, status.title()) == null) {
            logUnroutedChildSession(sessionId, status.title())
            return
        }
        if (!status.state().isFinished) return
        val end = SubAgentSessions.SessionEnd(status.state(), status.error())
        subAgentSessions.finish(sessionId, end)?.let { endBackgroundSubAgent(it, end) }
    }

    private fun endBackgroundSubAgent(finished: SubAgentSessions.Finished, end: SubAgentSessions.SessionEnd) {
        when (end.state) {
            SessionUpdate.ChildSessionState.COMPLETED ->
                finishBackgroundSubAgent(finished, MessageFormatter.ChipStatus.COMPLETE, BACKGROUND_COMPLETED_NOTE)

            SessionUpdate.ChildSessionState.INTERRUPTED ->
                finishBackgroundSubAgent(finished, MessageFormatter.ChipStatus.FAILED, BACKGROUND_INTERRUPTED_NOTE)

            else -> finishBackgroundSubAgent(
                finished, MessageFormatter.ChipStatus.FAILED,
                end.error?.let { "$BACKGROUND_FAILED_NOTE: $it" } ?: "$BACKGROUND_FAILED_NOTE."
            )
        }
    }

    /** Logs, once per session, a sub-agent session that matches no sub-agent entry; its updates are not shown. */
    private fun logUnroutedChildSession(sessionId: String, title: String?) {
        if (unroutedChildSessions.add(sessionId)) {
            log.warn("No sub-agent entry matches child session $sessionId titled '$title'; its updates are not shown")
        }
    }

    private fun handleClientUpdate(update: SessionUpdate) {
        callbacks.onClientUpdate(update)
    }

    private fun handleCompaction(update: SessionUpdate.Compaction) {
        turnHadContent = true
        val agentName = agentManager.activeProfile.displayName
        when (update.status()) {
            SessionUpdate.CompactionStatus.STARTED ->
                consolePanel().addInfoEntry("$agentName is compacting the conversation context…")

            SessionUpdate.CompactionStatus.COMPLETED ->
                consolePanel().addInfoEntry(
                    "$agentName compacted the conversation context. The session continues with a summary of it."
                )

            SessionUpdate.CompactionStatus.FAILED ->
                consolePanel().addErrorEntry(
                    "$agentName could not compact the conversation context" +
                        (update.error()?.let { ": $it" } ?: ".")
                )
        }
    }

    private fun handleStreamingBanner(banner: SessionUpdate.Banner) {
        val msg = banner.message()
        if (banner.clearOn() == SessionUpdate.ClearOn.NEXT_SUCCESS) {
            pendingBanner = PendingBanner(msg, banner.level())
        }
        ApplicationManager.getApplication().invokeLater {
            if (banner.level() == SessionUpdate.BannerLevel.ERROR) statusBanner()?.showError(msg)
            else statusBanner()?.showWarning(msg)
        }
    }

    private fun handleStreamingToolCall(toolCall: SessionUpdate.ToolCall) {
        val title = toolCall.title()
        val acpName = toolCall.acpName()
        val toolCallId = toolCall.toolCallId()
        val kind = toolCall.kind()?.value() ?: "other"
        val arguments = toolCall.arguments()
        if (toolCallId.isEmpty()) return

        // task_complete is a Copilot built-in tool whose summary should render as agent
        // text, not a tool chip. Record the ID so handleStreamingToolCallUpdate can
        // emit the summary text and suppress the chip update.
        if (title == taskCompleteTool) {
            log.info("task_complete detected (id=$toolCallId) — suppressing chip creation")
            acpRegisterToolCall(toolCallId, acpName, title, arguments, kind, ToolCallRecord.RoutingType.TASK_COMPLETE)
            return
        }

        if (toolCall.isSubAgent) {
            val agentType = toolCall.agentType() ?: return
            turnToolCallCount++
            callbacks.onTimerIncrementToolCalls()
            activeSubAgentStack.addLast(toolCallId)
            agentManager.client.setSubAgentActive(true)
            AgentNudgeService.getInstance(project).setNudgesHeld(true)
            agentManager.settings.setActiveAgentLabel(agentType)
            consolePanel().setCurrentAgent(
                agentType,
                agentManager.activeProfile.id,
                agentManager.activeProfile.clientCssClass
            )
            val reportedDescription = toolCall.subAgentDescription()?.takeIf { it.isNotBlank() }
            val description = reportedDescription ?: title.ifBlank { "Sub-agent task" }
            val record =
                acpRegisterToolCall(toolCallId, acpName, title, arguments, kind, ToolCallRecord.RoutingType.SUB_AGENT)
            subAgentSessions.started(record.recordId, reportedDescription)
            consolePanel().addSubAgentEntry(record.recordId, agentType, description, toolCall.subAgentPrompt())
        } else if (activeSubAgentId != null) {
            turnToolCallCount++
            callbacks.onTimerIncrementToolCalls()
            val parentRecord = ToolCallTracker.getInstance(project).findByAcpId(activeSubAgentId!!)
            val record = acpRegisterToolCall(
                toolCallId,
                acpName,
                title,
                arguments,
                kind,
                ToolCallRecord.RoutingType.SUB_AGENT_INTERNAL
            )
            consolePanel().addSubAgentToolCall(
                parentRecord?.recordId ?: activeSubAgentId!!,
                record.recordId,
                title,
                arguments,
                kind
            )
        } else {
            turnToolCallCount++
            callbacks.onTimerIncrementToolCalls()
            val record =
                acpRegisterToolCall(toolCallId, acpName, title, arguments, kind, ToolCallRecord.RoutingType.REGULAR)
            consolePanel().addToolCallEntry(record.recordId, title, arguments, kind, record.isCorrelated)
        }

        // Automatic file navigation for "follow agent" feature.
        // We trigger it here when the tool call starts so the UI responds immediately.
        val followed = ToolLayerSettings.getInstance(project).followsFiles(FollowAgentScope.Operation.ofAcpKind(kind))
        if (followed && toolCall.filePaths().isNotEmpty()) {
            ApplicationManager.getApplication().invokeLater {
                FileNavigator(project).handleFileLink(toolCall.filePaths()[0])
            }
        }
    }

    /**
     * Shows a tool call of the sub-agent [ownerRecordId] in its section, as [toolTitle]. The sub-agent also
     * remembers it, so that [finishBackgroundSubAgent] can end it if the agent never does.
     */
    private fun addSubAgentSectionToolCall(
        ownerRecordId: String, toolTitle: String, toolCallId: String, acpName: String?, title: String,
        arguments: String?, kind: String
    ) {
        turnToolCallCount++
        callbacks.onTimerIncrementToolCalls()
        val record =
            acpRegisterToolCall(toolCallId, acpName, title, arguments, kind, ToolCallRecord.RoutingType.SUB_AGENT_INTERNAL)
        subAgentSessions.addChildTool(ownerRecordId, SubAgentSessions.ChildTool(toolCallId, record.recordId))
        consolePanel().addSubAgentToolCall(ownerRecordId, record.recordId, toolTitle, arguments, kind)
    }

    private fun acpRegisterToolCall(
        toolCallId: String, acpName: String?, title: String, arguments: String?,
        kind: String, routingType: ToolCallRecord.RoutingType
    ): ToolCallRecord {
        val argsObj = arguments?.let {
            try {
                com.google.gson.JsonParser.parseString(it).takeIf { e -> e.isJsonObject }?.asJsonObject
            } catch (_: Exception) {
                null
            }
        }
        // For Claude CLI, the ACP toolCallId IS the toolUseId that MCP sees in _meta.
        // Passing it enables Priority 0 correlation (exact ID match) in the tracker.
        return ToolCallTracker.getInstance(project).acpRegister(
            toolCallId, acpName, title, argsObj, kind, routingType, toolCallId
        )
    }

    private fun handleStreamingToolCallUpdate(update: SessionUpdate.ToolCallUpdate) {
        val status = update.status()
        val toolCallId = update.toolCallId()
        val result = update.result() ?: update.error()
        val description = update.description()
        val autoDenied = update.autoDenied()
        val denialReason = update.denialReason()
        val arguments = update.arguments()
        val kind = update.kind()?.value()

        val record = ToolCallTracker.getInstance(project).findByAcpId(toolCallId)

        // task_complete: render the summary as agent text instead of updating a chip.
        if (record != null && record.routingType == ToolCallRecord.RoutingType.TASK_COMPLETE) {
            val summary = result ?: description ?: ""
            if (summary.isNotBlank() && !stopped) {
                // Close the current text entry first. If the agent streamed text before tool calls,
                // _currentText still points to that entry, and the summary would join the text
                // before the tool calls; closing makes it a fresh entry after them.
                consolePanel().closeCurrentTextEntry()
                consolePanel().appendText(summary)
            }
            callbacks.appendNewEntries()
            return
        }

        val isSubAgent = record?.routingType == ToolCallRecord.RoutingType.SUB_AGENT
        val isInternal = record?.routingType == ToolCallRecord.RoutingType.SUB_AGENT_INTERNAL
        val recordId = record?.recordId ?: toolCallId

        val uiStatus = when (status) {
            SessionUpdate.ToolCallStatus.COMPLETED -> MessageFormatter.ChipStatus.COMPLETE
            SessionUpdate.ToolCallStatus.FAILED -> MessageFormatter.ChipStatus.FAILED
            else -> MessageFormatter.ChipStatus.RUNNING
        }

        if (isSubAgent) applySubAgentDetails(recordId, arguments)

        updateToolCallUi(
            toolCallId, recordId, uiStatus,
            ToolCallUiUpdate(
                result = result, description = description,
                isSubAgent = isSubAgent, isInternal = isInternal,
                autoDenied = autoDenied, denialReason = denialReason,
                arguments = arguments, title = record?.acpTitle, kind = kind
            )
        )

        if (status == SessionUpdate.ToolCallStatus.COMPLETED || status == SessionUpdate.ToolCallStatus.FAILED) {
            ToolCallTracker.getInstance(project).acpComplete(
                toolCallId, status == SessionUpdate.ToolCallStatus.COMPLETED
            )
            callbacks.appendNewEntries()
        }
    }

    /**
     * OpenCode sends a sub-agent's tool_call with empty input (title "task" or "subagent") and only
     * reveals the sub-agent type, description and prompt in a later tool_call_update; this applies them
     * to the chip, the section label and the prompt bubble.
     */
    private fun applySubAgentDetails(recordId: String, arguments: String?) {
        val details = SubAgentArguments.parse(arguments) ?: return
        subAgentSessions.describe(recordId, details.description)
        consolePanel().updateSubAgentDetails(recordId, details.agentType, details.description, details.prompt)
    }

    private data class ToolCallUiUpdate(
        val result: String?, val description: String?,
        val isSubAgent: Boolean, val isInternal: Boolean,
        val autoDenied: Boolean = false, val denialReason: String? = null,
        val arguments: String? = null, val title: String? = null, val kind: String? = null
    )

    private fun updateToolCallUi(toolCallId: String, recordId: String, uiStatus: String, update: ToolCallUiUpdate) {
        if (update.isSubAgent) {
            if (uiStatus == MessageFormatter.ChipStatus.RUNNING) {
                // Sub-agent is still in progress — chip is already in running state from addSubAgentEntry;
                // calling updateSubAgentResult here would prematurely complete the chip in the JS layer.
                return
            }
            endSubAgentToolCall(toolCallId, recordId, uiStatus, update)
        } else if (update.isInternal) {
            consolePanel().updateSubAgentToolCall(
                recordId,
                uiStatus,
                update.result,
                update.description,
                update.autoDenied,
                update.denialReason,
                update.arguments
            )
        } else {
            consolePanel().updateToolCall(
                recordId, uiStatus,
                ChatPanelApi.ToolCallUpdate(
                    details = update.result,
                    description = update.description,
                    autoDenied = update.autoDenied,
                    denialReason = update.denialReason,
                    arguments = update.arguments,
                    title = update.title,
                    kind = update.kind
                )
            )
        }
    }

    /**
     * The sub-agent's tool call has completed or failed. Usually the sub-agent is done; one started in the
     * background ([AbstractClient.backgroundSubAgentSessionId]) keeps its chip running until its session
     * reports that it finished ([handleChildSessionStatus]).
     */
    private fun endSubAgentToolCall(toolCallId: String, recordId: String, uiStatus: String, update: ToolCallUiUpdate) {
        activeSubAgentStack.remove(toolCallId)
        if (activeSubAgentStack.isEmpty()) {
            agentManager.client.setSubAgentActive(false)
            AgentNudgeService.getInstance(project).setNudgesHeld(false)
            agentManager.settings.setActiveAgentLabel(null)
            consolePanel().setCurrentAgent(
                agentManager.activeProfile.displayName,
                agentManager.activeProfile.id,
                agentManager.activeProfile.clientCssClass
            )
        }
        val backgroundSessionId = if (uiStatus == MessageFormatter.ChipStatus.COMPLETE) {
            agentManager.client.backgroundSubAgentSessionId(update.result)
        } else {
            null
        }
        if (backgroundSessionId != null) {
            // The chip's popup shows what the launch returned; the section shows the running note.
            consolePanel().updateSubAgentToolCall(recordId, MessageFormatter.ChipStatus.RUNNING, update.result, null, false, null)
            subAgentSessions.launchedInBackground(recordId, backgroundSessionId)?.let {
                finishBackgroundSubAgent(it, MessageFormatter.ChipStatus.COMPLETE, BACKGROUND_CONTINUED_NOTE)
            }
            consolePanel().updateSubAgentResult(
                recordId, MessageFormatter.ChipStatus.RUNNING, BACKGROUND_RUNNING_NOTE, update.description
            )
            subAgentSessions.takeEndedBeforeLaunch(recordId)?.let { (finished, end) -> endBackgroundSubAgent(finished, end) }
            return
        }
        subAgentSessions.forget(recordId)
        consolePanel().updateSubAgentResult(
            recordId,
            uiStatus,
            update.result,
            update.description,
            update.autoDenied,
            update.denialReason
        )
        captureSubAgentTranscript(recordId, update.result)
    }

    private fun finishBackgroundSubAgents(status: String, note: String) {
        subAgentSessions.takeAll().forEach { finishBackgroundSubAgent(it, status, note) }
    }

    /**
     * Ends a background sub-agent's chip with [status] and replaces its "working in the background" note
     * with [note]. Its tool calls end with the same status unless the agent already completed them.
     */
    private fun finishBackgroundSubAgent(sub: SubAgentSessions.Finished, status: String, note: String) {
        val tracker = ToolCallTracker.getInstance(project)
        val success = status == MessageFormatter.ChipStatus.COMPLETE
        for (child in sub.children) {
            val state = tracker.findByAcpId(child.acpId)?.state
            if (state == ToolCallRecord.State.COMPLETED || state == ToolCallRecord.State.FAILED) continue
            consolePanel().updateSubAgentToolCall(child.recordId, status, null, null, false, null)
            tracker.acpComplete(child.acpId, success)
        }
        consolePanel().updateSubAgentResult(sub.recordId, status, note)
    }

    /**
     * Fetches the finished sub-agent's own conversation from the client, when the client has one to
     * offer, and hands it to the chat panel, which stores it with the sub-agent entry. Done once, here,
     * so the UI only ever renders what is already in the conversation store.
     */
    private fun captureSubAgentTranscript(subAgentId: String, result: String?) {
        val client = agentManager.client
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val children: List<EntryData>? = client.loadSubAgentTranscript(subAgentId, result)
                if (!children.isNullOrEmpty()) consolePanel().setSubAgentTranscript(subAgentId, children)
            } catch (e: IOException) {
                log.warn("Could not load the conversation of sub-agent $subAgentId", e)
                consolePanel().addErrorEntry("Could not load the subagent's conversation: ${e.message}")
            }
        }
    }

    private fun handlePromptError(e: Exception) {
        val c = PromptErrorClassifier.classify(
            exception = e,
            turnHadContent = turnHadContent,
            isAuthenticationError = { authService.isAuthenticationError(it) },
            isClientHealthy = agentManager.isClientHealthy,
        )

        if (c.shouldRestorePrompt) {
            consolePanel().removePromptEntry(pendingPromptEntryId)
        }

        consolePanel().cancelAllRunning()
        consolePanel().finishResponse(turnToolCallCount, turnModelId, "")
        callbacks.appendNewEntries()

        if (c.shouldRestorePrompt) {
            callbacks.restorePromptText(pendingRawText)
        }

        if (c.isAuthError) {
            log.info("Authentication error detected: ${c.displayMessage}")
            log.debug("Authentication error stack trace", e)
            authService.markAuthError(c.displayMessage)
            copilotBanner()?.triggerCheck()
            consolePanel().addErrorEntry("Error: ${c.displayMessage}")
            return
        }

        if (!c.isRecoverable) {
            if (c.isProcessCrashWithRecovery) {
                log.info("Agent process crashed but recovered — preserving session ...")
            } else {
                agentManager.client.dropCurrentSession()
                sessionSettings.forget()
                // Fresh agent session next prompt: stop diffing cost against the dropped
                // session's cumulative total.
                resetCumulativeCostTracking()
            }
            callbacks.updateSessionInfo()
        }

        if (!stopped) {
            consolePanel().addErrorEntry("Error: ${c.displayMessage}")
        }
        if (!c.isCancelled) {
            val bannerMsg = if (c.shouldRestorePrompt)
                "${c.displayMessage} — your message has been restored to the input box"
            else c.displayMessage
            statusBanner()?.showError(bannerMsg, "Reconnect") { reconnectAfterError() }
        }
        e.printStackTrace()
    }

    private fun reconnectAfterError() {
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                agentManager.restart()
                ApplicationManager.getApplication().invokeLater {
                    statusBanner()?.showInfo("Reconnected — ready for a new message.")
                }
            } catch (ex: Exception) {
                log.warn("Reconnect failed", ex)
                ApplicationManager.getApplication().invokeLater {
                    statusBanner()?.showError("Reconnect failed: ${ex.message ?: "unknown error"}")
                }
            }
        }
    }

    /**
     * Captures the current HEAD commit hash. Returns null if git is unavailable or the
     * working directory is not a git repository.
     *
     * Antipattern (DESIGN-PRINCIPLES.md): ProcessBuilder for git commands. Should use git4idea APIs
     * (e.g. GitRepositoryManager.getInstance(project).repositories). Kept because adding an optional
     * dependency on the git4idea plugin requires careful class-loading setup for these UI-layer utilities.
     */
    private fun captureGitHead(): String? {
        return try {
            val pb = ProcessBuilder("git", "rev-parse", "HEAD")
                .directory(java.io.File(project.basePath ?: return null))
            pb.environment()["GIT_TERMINAL_PROMPT"] = "0"
            val proc = pb.start()
            val output = proc.inputStream.bufferedReader().readText().trim()
            proc.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
            if (proc.exitValue() == 0 && output.matches(Regex("[0-9a-f]{40}"))) output else null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Captures the current git branch. Returns null when the
     * working directory is not a git repository, git is unavailable, or HEAD is detached
     * (e.g. mid-rebase, on a tagged commit). The chart UI treats null as "unattributed"
     * and excludes those turns from the per-branch comparison view.
     *
     * Uses {@code symbolic-ref --short -q HEAD} so detached HEAD exits non-zero rather
     * than returning the literal string "HEAD" (which {@code rev-parse --abbrev-ref}
     * would return and which would otherwise need to be filtered out as a magic value).
     */
    private fun captureGitBranch(): String? {
        return try {
            val pb = ProcessBuilder("git", "symbolic-ref", "--short", "-q", "HEAD")
                .directory(java.io.File(project.basePath ?: return null))
            pb.environment()["GIT_TERMINAL_PROMPT"] = "0"
            val proc = pb.start()
            val output = proc.inputStream.bufferedReader().readText().trim()
            proc.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
            if (proc.exitValue() == 0 && output.isNotEmpty()) output else null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Collects commit hashes made since [turnStartHeadHash]. Returns an empty list if git
     * is unavailable, the repository hasn't changed, or the start hash was not captured.
     */
    private fun collectTurnCommits(): List<String> {
        val startHash = turnStartHeadHash ?: return emptyList()
        return try {
            val pb = ProcessBuilder("git", "log", "--format=%H", "$startHash..HEAD")
                .directory(java.io.File(project.basePath ?: return emptyList()))
            pb.environment()["GIT_TERMINAL_PROMPT"] = "0"
            val proc = pb.start()
            val output = proc.inputStream.bufferedReader().readText().trim()
            proc.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
            if (proc.exitValue() != 0) return emptyList()
            output.lines().filter { it.matches(Regex("[0-9a-f]{40}")) }
        } catch (_: Exception) {
            emptyList()
        }
    }
}
