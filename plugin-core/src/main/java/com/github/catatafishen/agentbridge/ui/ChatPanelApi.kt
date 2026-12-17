package com.github.catatafishen.agentbridge.ui

import com.github.catatafishen.agentbridge.bridge.EntryData
import com.github.catatafishen.agentbridge.bridge.NudgeSource
import com.github.catatafishen.agentbridge.bridge.PermissionResponse
import com.intellij.openapi.Disposable
import javax.swing.JComponent

data class TurnStatsData @JvmOverloads constructor(
    val durationMs: Long, val inputTokens: Int, val outputTokens: Int, val costUsd: Double,
    val toolCallCount: Int, val linesAdded: Int, val linesRemoved: Int,
    val model: String, val multiplier: String, val commitHashes: List<String> = emptyList(),
    val gitBranchAtStart: String? = null,
    val gitBranchAtEnd: String? = null,
    /** The entry ID of the prompt this turn belongs to; empty for legacy/unknown turns. */
    val promptEntryId: String = "",
    /** Tokens the conversation fills after this turn, and the model's window; null when the agent cannot tell. */
    val contextUsed: Long? = null,
    val contextSize: Long? = null,
    val gitCommitAtStart: String? = null,
    val gitCommitAtEnd: String? = null,
)

/**
 * Public API for the chat console panel.
 * AgenticCopilotToolWindowContent programs against this interface.
 */
interface ChatPanelApi : Disposable {

    /** The Swing component to embed in the tool window. */
    val component: JComponent

    /** Callback invoked when the user clicks a quick-reply button. */
    var onQuickReply: ((String) -> Unit)?

    // ── User messages ──────────────────────────────────────────────

    fun addPromptEntry(
        text: String,
        contextFiles: List<Triple<String, String, Int>>? = null,
        bubbleHtml: String? = null
    ): String

    fun removePromptEntry(entryId: String)

    fun setCodeChangeStats(linesAdded: Int, linesRemoved: Int) { /* no-op default */
    }

    fun setCurrentModel(modelId: String)
    fun setCurrentProfile(profileId: String)
    fun setCurrentAgent(agentName: String, profileId: String, clientType: String = "")

    /**
     * Records context file references. Default is a no-op; implementations may
     * override to track files for export or history persistence.
     */
    fun addContextFilesEntry(files: List<Pair<String, String>>) { /* no-op default */
    }

    /**
     * Displays image thumbnails below the most recently added user message bubble.
     * Called after [addPromptEntry] when the prompt includes image attachments.
     * Default is a no-op; implementations that can render images should override.
     */
    fun addImageThumbnails(images: List<ImageAttachment>) { /* no-op default */
    }

    /** Resolved image attachment ready for thumbnail display. */
    data class ImageAttachment(val name: String, val base64Data: String, val mimeType: String)

    // ── Agent text (streaming) ─────────────────────────────────────

    fun startStreaming()
    fun appendText(text: String)
    fun appendThinkingText(text: String)
    fun collapseThinking()

    /**
     * Closes the current streaming text entry so the next [appendText] call creates a fresh
     * entry with a new ID.
     *
     * Must be called before appending content that must be stored as a distinct DB record
     * (e.g. a task_complete summary that follows tool calls whose text was already persisted).
     */
    fun closeCurrentTextEntry()

    // ── Tool calls ─────────────────────────────────────────────────

    fun addToolCallEntry(
        id: String,
        title: String,
        arguments: String? = null,
        kind: String? = null,
        isMcpHandled: Boolean = false
    )

    data class ToolCallUpdate(
        val details: String? = null,
        val description: String? = null,
        val kind: String? = null,
        val autoDenied: Boolean = false,
        val denialReason: String? = null,
        val arguments: String? = null,
        val title: String? = null
    )

    fun updateToolCall(id: String, status: String, update: ToolCallUpdate = ToolCallUpdate())

    // ── Sub-agents ─────────────────────────────────────────────────

    data class SubAgentInitialState(
        val result: String? = null,
        val status: String? = null,
        val description: String? = null,
        val autoDenied: Boolean = false,
        val denialReason: String? = null
    )

    fun addSubAgentEntry(
        id: String, agentType: String, description: String, prompt: String?,
        initialState: SubAgentInitialState = SubAgentInitialState()
    )

    fun updateSubAgentResult(
        id: String, status: String, result: String?, description: String? = null,
        autoDenied: Boolean = false, denialReason: String? = null
    )

    /**
     * Shows how full the context window of a nested session is, as a gauge in its header. Either figure may be null
     * when the agent cannot tell. Live display only: it is not stored with the conversation.
     */
    fun updateSubAgentContext(id: String, used: Long?, size: Long?) { /* no-op default */
    }

    /**
     * Supplies the type, description and prompt of a sub-agent whose entry was created without them
     * (OpenCode reveals them in a later tool_call_update). Null or blank values keep what the entry has.
     * Safe to call repeatedly with the same values.
     */
    fun updateSubAgentDetails(id: String, agentType: String?, description: String?, prompt: String?)

    /**
     * Attaches the sub-agent's own conversation ([EntryData.Text], [EntryData.Thinking] and
     * [EntryData.ToolCall] entries, in order) so its section can show it. Called once the
     * sub-agent has finished, and again on history replay.
     */
    fun setSubAgentTranscript(id: String, children: List<EntryData>)

    // ── Sub-agent internal tool calls ──────────────────────────────

    fun addSubAgentToolCall(
        subAgentId: String,
        toolId: String,
        title: String,
        arguments: String? = null,
        kind: String? = null
    )

    /** [arguments] are the tool's inputs when the agent reveals them only in this update (OpenCode). */
    fun updateSubAgentToolCall(
        toolId: String, status: String, details: String? = null, description: String? = null,
        autoDenied: Boolean = false, denialReason: String? = null, arguments: String? = null
    )

    /**
     * Streams a chunk of the sub-agent's own text into its section, while it works. Text after the sub-agent's
     * tool calls or reasoning starts a new bubble below them unless it goes on with the same [messageId]
     * ([com.github.catatafishen.agentbridge.session.SubAgentTextBreaks]). With the section's reasoning and tool
     * calls, it is stored with the sub-agent's entry when the sub-agent ends.
     */
    fun appendSubAgentText(subAgentId: String, text: String, messageId: String?)

    /**
     * Streams a chunk of the sub-agent's reasoning into its section: one collapsed thought chip in each chip strip,
     * opened by a click, like the main agent's finished thoughts.
     */
    fun appendSubAgentThought(subAgentId: String, text: String)

    // ── Status / errors ────────────────────────────────────────────

    /** Callback invoked to display a transient status banner (error/info). */
    var onStatusMessage: ((type: String, message: String) -> Unit)?

    fun addErrorEntry(message: String)
    fun addInfoEntry(message: String)

    // ── Session management ─────────────────────────────────────────

    fun hasContent(): Boolean
    fun addSessionSeparator(timestamp: String, agent: String = "")
    fun showPlaceholder(text: String)
    fun clear()

    // ── Turn lifecycle ─────────────────────────────────────────────

    fun finishResponse(toolCallCount: Int = 0, modelId: String = "", multiplier: String = "1x")
    fun emitTurnStats(stats: TurnStatsData)

    /**
     * Renders the end-of-turn button strip. A reply button invokes [onQuickReply] with its text;
     * an action button runs its tool via [ButtonActionRunner] without involving the LLM.
     */
    fun showButtonStrip(strip: ButtonStrip)
    fun disableQuickReplies()
    fun cancelAllRunning()

    // ── Conversation export / persistence ──────────────────────────

    fun getConversationText(): String
    fun getCompressedSummary(maxChars: Int = 8000): String
    fun getConversationHtml(): String
    fun getLastResponseText(): String

    // ── Debug / introspection ──────────────────────────────────────

    /** Returns the full HTML of the JCEF page (live DOM), or null if unavailable. */
    fun getPageHtml(): String?

    // ── Permission requests ────────────────────────────────────────

    /**
     * Show a permission request bubble in the chat pane with Deny / Allow / Allow for Session buttons.
     * [reqId] is a unique ID for this request. [onRespond] is called with the user's choice.
     */
    fun showPermissionRequest(
        reqId: String,
        toolDisplayName: String,
        description: String,
        onRespond: (PermissionResponse) -> Unit
    )

    /**
     * Show an ask-user bubble with quick-reply options. The user can also type a free-form response.
     *
     * The bubble renders a live countdown (driven by [deadlineEpochMs]) and an
     * "I need more time" button. When the user clicks that button, [onExtend] is invoked;
     * the new deadline it returns is pushed back to the JS countdown.
     *
     * If a previous ask-user request is still open, its [onSuperseded] is invoked so the
     * tool that issued it can complete its waiter (typically with a "cancelled" terminal state).
     */
    fun showAskUserRequest(
        reqId: String,
        question: String,
        options: List<String>,
        deadlineEpochMs: Long,
        onRespond: (String) -> Unit,
        onExtend: () -> Long,
        onSuperseded: () -> Unit,
    )

    /**
     * Like [showAskUserRequest] but with styled reply buttons and tool-running action buttons.
     * A reply click responds with the reply text; an action click runs the tool and responds with
     * a summary of its result, so the blocked agent continues.
     */
    fun showAskUserButtons(
        reqId: String,
        question: String,
        strip: ButtonStrip,
        deadlineEpochMs: Long,
        onRespond: (String) -> Unit,
        onExtend: () -> Long,
        onSuperseded: () -> Unit,
    )

    /**
     * Resolves the currently pending ask-user request with [answer], as if the user had clicked
     * a quick-reply button. Returns `true` if a request was pending and was resolved; `false` if
     * there is no active ask-user request (e.g., it already timed out or was already answered).
     */
    fun resolvePendingAskUser(answer: String): Boolean

    /**
     * Shows a live "Sleeping… Xs / Ys" countdown for a running `sleep` tool call, with
     * "+10s", "+30s" and "Skip" buttons that act through [controls]. The agent is never told
     * which of them was used.
     *
     * [deadlineEpochMs] is the absolute epoch-ms at which the sleep ends. Call
     * [endSleepRequest] with the same [reqId] when the tool returns, however it ended.
     */
    fun showSleepRequest(reqId: String, deadlineEpochMs: Long, controls: SleepControls)

    /** Removes the sleep countdown shown for [reqId]. Safe to call for an unknown or stale id. */
    fun endSleepRequest(reqId: String)

    /**
     * Shows a message that tool call [operation] is paused until [fileCount] edited files are
     * reviewed, with buttons that act through [controls]. The message stays in the chat after it
     * stops being relevant; [endReviewPending] only greys its buttons out.
     * Default is a no-op for panels that cannot render it.
     */
    fun showReviewPending(reqId: String, operation: String, fileCount: Int, controls: ReviewPendingControls) {
        /* no-op default */
    }

    /**
     * Marks the message shown for [reqId] as no longer pending: buttons are disabled and the text says
     * whether the gate [released] the tool call (every edit it waited on was approved or reverted, which
     * does not mean they were approved) or the wait ended some other way (revert-and-cancel, timeout).
     * Safe to call for an unknown or already-ended id.
     */
    fun endReviewPending(reqId: String, released: Boolean) { /* no-op default */
    }

    fun showNudgeBubble(id: String, text: String, source: NudgeSource = NudgeSource.HUMAN)
    fun resolveNudgeBubble(id: String)
    fun removeNudgeBubble(id: String)
    fun addNudgeEntry(id: String, text: String, source: NudgeSource = NudgeSource.HUMAN)

    fun showQueuedMessage(id: String, text: String, caption: String? = null)

    /** Updates the small caption (e.g. a countdown) shown above a queued message; no-op if it isn't shown. */
    fun updateQueuedMessageCaption(id: String, caption: String)
    fun removeQueuedMessage(id: String)
    fun removeQueuedMessageByText(text: String)
}
