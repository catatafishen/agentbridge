package com.github.catatafishen.agentbridge.client.koog

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.prompt.Prompt
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.*
import ai.koog.prompt.streaming.StreamFrame
import ai.koog.utils.time.KoogClock
import com.github.catatafishen.agentbridge.bridge.EntryData
import com.github.catatafishen.agentbridge.model.ContentBlock
import com.github.catatafishen.agentbridge.model.SessionUpdate
import com.github.catatafishen.agentbridge.psi.ToolImage
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.diagnostic.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runInterruptible
import java.util.*

/** Streams one model response. A seam over Koog's [PromptExecutor] so the loop is testable without a network. */
fun interface ModelStreamer {
    fun stream(prompt: Prompt, tools: List<ToolDescriptor>): Flow<StreamFrame>
}

/** [ModelStreamer] backed by a Koog executor and a fixed model. */
class ExecutorStreamer(private val executor: PromptExecutor, private val model: LLModel) : ModelStreamer {
    override fun stream(prompt: Prompt, tools: List<ToolDescriptor>): Flow<StreamFrame> =
        executor.executeStreaming(prompt, model, tools)
}

/** How a turn ended and what it cost, in the vocabulary of the rest of the plugin (ACP stop reasons). */
data class TurnResult(val stopReason: String, val inputTokens: Long?, val outputTokens: Long?)

/**
 * One chat conversation: history plus the agent loop.
 *
 * Each turn sends the history to the model, streams the answer to the UI, runs any tool calls through
 * the [ToolBackend] and repeats until the model answers without calling a tool. The loop is ours, built
 * on Koog's provider clients and message model, because it must (a) keep history across turns,
 * (b) stream into the chat as it arrives, (c) be cancellable from the Stop button, and (d) send every
 * tool call through AgentBridge's existing permission path. Koog's agent graph offers none of that
 * more simply.
 *
 * Not thread-safe: one turn at a time per conversation.
 */
class KoogConversation(
    private val streamer: ModelStreamer,
    private val tools: ToolBackend,
    private val systemPrompt: () -> String,
    /** Most tool calls one turn may make, or 0 for no limit. Read at the start of each turn. */
    private val maxToolCalls: () -> Int = { 0 },
    private val clock: KoogClock = KoogClock.System,
    private val restoreBudgetChars: Int = KoogHistory.DEFAULT_BUDGET_CHARS,
    /** The model's context window in tokens, or null when unknown (then nothing is trimmed). Read every request. */
    private val contextWindow: () -> Long? = { null },
    /** Whether the selected model can be sent images. When false they become a text note. Read every turn. */
    private val acceptsImages: () -> Boolean = { true },
) {
    private val history = mutableListOf<Message>()

    /**
     * The provider's own count of what the conversation filled after the last response, or null when not known
     * (new or resumed conversation, provider without usage, or just after a trim made the figure stale).
     */
    private var lastContextUsed: Long? = null

    private var pendingRestore: List<EntryData>? = null

    /**
     * Seeds this new conversation from a stored one. The conversion happens at the start of the first turn,
     * when the tool list is known: a stored call is only kept if this agent has that tool.
     */
    fun restore(entries: List<EntryData>) {
        check(history.isEmpty() && pendingRestore == null) { "Only a new conversation can be restored" }
        pendingRestore = entries
    }

    suspend fun runTurn(user: List<ContentBlock>, onUpdate: (SessionUpdate) -> Unit): TurnResult {
        val specs = tools.listTools()
        applyPendingRestore(specs)
        history += Message.User(PromptText.toParts(user, acceptsImages()), RequestMetaInfo.create(clock))
        val descriptors = specs.map(KoogToolSchemas::toDescriptor)
        val specsByName = specs.associateBy { it.name }
        val system = systemPrompt()
        val overheadChars =
            system.length.toLong() + specs.sumOf { it.name.length + it.description.length + it.inputSchema.toString().length }

        var inputTokens = 0L
        var outputTokens = 0L
        var sawUsage = false
        var contextUsed: Long?
        var toolCalls = 0
        val limit = maxToolCalls()

        // No fixed step cap: a turn ends when the model stops calling tools, the user stops it, or the configured
        // tool-call limit is reached. Context growth is bounded by compaction, not by counting steps.
        while (true) {
            currentCoroutineContext().ensureActive()
            compactHistory(overheadChars, onUpdate)
            val request = prompt("koog") {
                system(system)
                // The model can change between turns; images stored while a vision model was selected must not
                // reach one that rejects them. History keeps them, so switching back shows them again.
                messages(PromptText.forModel(history.toList(), acceptsImages()))
            }
            val frames = mutableListOf<StreamFrame>()
            streamer.stream(request, descriptors).collect { frame ->
                frames += frame
                emitStreamingUpdate(frame, onUpdate)
            }
            val assistant = assemble(frames)
            assistant.metaInfo.inputTokensCount?.let { inputTokens += it; sawUsage = true }
            assistant.metaInfo.outputTokensCount?.let { outputTokens += it; sawUsage = true }
            // What the next request has to carry: this request's prompt plus its answer. Overwritten every step
            // (also with null) so a stale figure from an earlier step is never shown as current.
            contextUsed =
                assistant.metaInfo.inputTokensCount?.let { it.toLong() + (assistant.metaInfo.outputTokensCount ?: 0) }
            lastContextUsed = contextUsed
            // Live gauge: report the occupancy after every request, not only at the end of the turn.
            val liveWindow = contextWindow()?.takeIf { it > 0 }
            if (contextUsed != null && liveWindow != null) {
                onUpdate(SessionUpdate.SessionUsage(contextUsed, liveWindow, null, null))
            }

            val calls = assistant.parts.filterIsInstance<MessagePart.Tool.Call>()
            if (calls.isEmpty()) {
                history += assistant
                return result(
                    stopReasonFor(assistant.finishReason),
                    sawUsage,
                    inputTokens,
                    outputTokens,
                    contextUsed,
                    onUpdate
                )
            }
            // The per-turn limit also caps one response with many parallel calls: only the remaining budget runs,
            // and every other call still gets a result so the history stays valid for the provider.
            val budget = if (limit > 0) (limit - toolCalls).coerceAtLeast(0) else Int.MAX_VALUE
            val canSeeImages = acceptsImages()
            val executed = calls.mapIndexed { index, call ->
                if (index < budget) executeCall(call, specsByName[call.tool], canSeeImages, onUpdate)
                else ExecutedCall(skippedCall(call), emptyList())
            }
            // Recorded only now, together with the results. If the user stops the turn while a tool runs,
            // history must not keep tool calls that have no results: providers reject such a history, which
            // would break every later turn of the session.
            history += withValidArguments(assistant)
            history += Message.User(
                executed.map { it.result } + executed.flatMap { it.imageParts },
                RequestMetaInfo.create(clock),
            )
            // Checked only after the results are recorded, so the history stays valid for the next turn.
            toolCalls += calls.size
            if (limit > 0 && toolCalls >= limit) {
                return result(STOP_MAX_STEPS, sawUsage, inputTokens, outputTokens, contextUsed, onUpdate)
            }
        }
    }

    /**
     * Trims the history in place when the next request would not comfortably fit the model's window, and tells the user.
     * Done before a request, so the history the model sees is the one that was checked. Trimmed text stays trimmed:
     * the same cut is not repeated on every step.
     */
    private fun compactHistory(overheadChars: Long, onUpdate: (SessionUpdate) -> Unit) {
        val window = contextWindow()?.takeIf { it > 0 }
        val compacted = if (window != null) {
            KoogCompaction.compact(history.toList(), window, overheadChars)
        } else {
            // No known window, but the image byte cap still applies: the provider's body limit does not depend on it.
            val (capped, cut) = KoogCompaction.capImageBytes(history.toList(), KoogCompaction.MAX_IMAGE_BYTES)
            KoogCompaction.Compacted(capped, cut, 0)
        }
        if (!compacted.changed) return
        history.clear()
        history += compacted.messages
        val what = listOfNotNull(
            compacted.shrunkResults.takeIf { it > 0 }?.let { "$it old tool result(s) shortened" },
            compacted.droppedTurns.takeIf { it > 0 }?.let { "$it oldest exchange(s) dropped" },
        ).joinToString(", ")
        log.info("Koog trimmed the conversation to fit a ${window ?: "unknown"}-token context window: $what")
        val before = lastContextUsed
        // The figure describes the history before the trim, so it must not be reported again for the trimmed one.
        lastContextUsed = null
        onUpdate(
            SessionUpdate.Banner(
                compactionMessage(what, before, window ?: 0),
                SessionUpdate.BannerLevel.WARNING,
                SessionUpdate.ClearOn.NEXT_SUCCESS,
            )
        )
    }

    private fun applyPendingRestore(specs: List<McpToolSpec>) {
        val entries = pendingRestore ?: return
        pendingRestore = null
        val restored = KoogHistory.restore(entries, specs.mapTo(HashSet()) { it.name }, restoreBudgetChars, clock)
        history += restored.messages
        log.info(
            "Koog resumed the previous conversation: ${restored.messages.size} message(s) from ${entries.size} stored " +
                "entries; ${restored.droppedTurns} oldest turn(s) left out to fit the budget; " +
                "${restored.skippedToolCalls} tool call(s) skipped because this agent has no such tool"
        )
    }

    private fun emitStreamingUpdate(frame: StreamFrame, onUpdate: (SessionUpdate) -> Unit) {
        when (frame) {
            is StreamFrame.TextDelta ->
                if (frame.text.isNotEmpty()) onUpdate(SessionUpdate.AgentMessageChunk(listOf(ContentBlock.Text(frame.text))))

            is StreamFrame.ReasoningDelta ->
                frame.text?.takeIf { it.isNotEmpty() }
                    ?.let { onUpdate(SessionUpdate.AgentThoughtChunk(listOf(ContentBlock.Thinking(it)))) }

            else -> Unit
        }
    }

    /** The result for a call that was not run because the turn's tool-call limit was reached. */
    private fun skippedCall(call: MessagePart.Tool.Call) = MessagePart.Tool.Result(
        id = call.id,
        tool = call.tool,
        output = "Not run: the per-turn tool-call limit was reached.",
        isError = true,
    )

    /** A tool result, plus the parts carrying the images it returned (empty when there are none or they are not sent). */
    private class ExecutedCall(val result: MessagePart.Tool.Result, val imageParts: List<MessagePart.RequestPart>)

    private suspend fun executeCall(
        call: MessagePart.Tool.Call,
        spec: McpToolSpec?,
        acceptsImages: Boolean,
        onUpdate: (SessionUpdate) -> Unit,
    ): ExecutedCall {
        val callId = call.id ?: ("koog-" + UUID.randomUUID())
        val kind = SessionUpdate.ToolKind.fromString(spec?.kind)
        onUpdate(
            SessionUpdate.ToolCall(
                callId, spec?.displayName ?: call.tool, call.tool, kind,
                call.args.takeIf { it.isNotBlank() && it != "{}" }, null, null, null, null, null,
            )
        )
        val arguments = parseArguments(call.args)
        val outcome = if (arguments == null) {
            ToolOutcome("Error: the arguments for ${call.tool} are not a valid JSON object: ${call.args}", true)
        } else {
            runInterruptible(Dispatchers.IO) { tools.call(call.tool, arguments, callId) }
        }
        onUpdate(
            SessionUpdate.ToolCallUpdate(
                callId,
                if (outcome.isError) SessionUpdate.ToolCallStatus.FAILED else SessionUpdate.ToolCallStatus.COMPLETED,
                outcome.text.takeIf { !outcome.isError },
                outcome.text.takeIf { outcome.isError },
                null, false, null, call.args.takeIf { it.isNotBlank() }, kind,
            )
        )
        val output = outcome.text + PromptText.toolImageNote(outcome.images, acceptsImages).orEmpty()
        return ExecutedCall(
            MessagePart.Tool.Result(id = callId, tool = call.tool, output = output, isError = outcome.isError),
            PromptText.toolImageParts(call.tool, outcome.images, acceptsImages),
        )
    }

    private fun result(
        stopReason: String,
        sawUsage: Boolean,
        input: Long,
        output: Long,
        contextUsed: Long?,
        onUpdate: (SessionUpdate) -> Unit,
    ): TurnResult {
        if (sawUsage) {
            val size = contextWindow()?.takeIf { it > 0 }
            onUpdate(SessionUpdate.TurnUsage(input.toInt(), output.toInt(), null, contextUsed, size))
        }
        return TurnResult(stopReason, input.takeIf { sawUsage }, output.takeIf { sawUsage })
    }

    companion object {
        private val log = Logger.getInstance(KoogConversation::class.java)

        const val STOP_END_TURN = "end_turn"
        const val STOP_MAX_TOKENS = "max_tokens"
        const val STOP_MAX_STEPS = "max_turn_requests"

        /** The trim warning; names the real fill level when the provider reported one. */
        @JvmStatic
        fun compactionMessage(what: String, usedTokens: Long?, windowTokens: Long): String {
            val known = usedTokens?.takeIf { it > 0 && windowTokens > 0 }
            val situation = if (known != null) {
                "The conversation filled about ${Math.round(known * 100.0 / windowTokens)}% of the model's context window " +
                    "($known of $windowTokens tokens)"
            } else {
                "The conversation was close to the model's context limit"
            }
            return "$situation, so older parts were trimmed ($what)."
        }

        /** Maps a provider finish reason to an ACP stop reason. A cut-off answer is reported, not hidden. */
        @JvmStatic
        fun stopReasonFor(finishReason: String?): String = when (finishReason?.lowercase()) {
            "length", "max_tokens" -> STOP_MAX_TOKENS
            else -> STOP_END_TURN
        }

        /**
         * Collects streamed frames into the assistant message. Equivalent to Koog's `toMessageResponse()`
         * except that tool-call arguments are kept as the raw text the model sent: Koog's version parses
         * them eagerly and throws on malformed JSON, which would abort the whole turn. Here a malformed
         * call is answered with an error the model can learn from.
         */
        @JvmStatic
        internal fun assemble(frames: List<StreamFrame>): Message.Assistant {
            var end: StreamFrame.End? = null
            val parts = frames.mapNotNull<StreamFrame, MessagePart.ResponsePart> { frame ->
                when (frame) {
                    is StreamFrame.ReasoningComplete -> MessagePart.Reasoning(
                        id = frame.id, content = frame.content, summary = frame.summary, encrypted = frame.encrypted,
                    )

                    is StreamFrame.TextComplete -> MessagePart.Text(frame.text)
                    is StreamFrame.ToolCallComplete -> MessagePart.Tool.Call(
                        // Copilot rejects the whole request ("tool call must have a tool call ID and function name")
                        // if any call in the history lacks an id or name, so never let a blank one in.
                        id = frame.id?.takeIf { it.isNotBlank() } ?: ("koog-" + UUID.randomUUID()),
                        tool = frame.name.ifBlank { "unknown_tool" },
                        args = frame.content,
                    )

                    is StreamFrame.End -> {
                        end = frame
                        null
                    }

                    else -> null
                }
            }
            return Message.Assistant(
                parts = parts,
                finishReason = end?.finishReason,
                metaInfo = end?.metaInfo ?: ResponseMetaInfo.Empty,
            )
        }

        /**
         * Replaces tool-call arguments that are not a JSON object with `{}` before the message goes into
         * the history. The history is sent to the provider on every request, and a provider rejects a
         * request whose earlier tool call carries unparsable arguments. The model has already been told
         * (in the tool result) what it got wrong.
         */
        @JvmStatic
        internal fun withValidArguments(message: Message.Assistant): Message.Assistant {
            if (message.parts.none { it is MessagePart.Tool.Call && parseArguments(it.args) == null }) return message
            val fixed = message.parts.map { part ->
                if (part is MessagePart.Tool.Call && parseArguments(part.args) == null) {
                    MessagePart.Tool.Call(id = part.id, tool = part.tool, args = "{}")
                } else {
                    part
                }
            }
            return message.copy(parts = fixed)
        }

        /**
         * Parses model-produced tool arguments. Blank means "no arguments"; anything that is not a JSON
         * object returns null so the model is told its call was malformed instead of the turn crashing.
         */
        @JvmStatic
        fun parseArguments(raw: String): JsonObject? {
            if (raw.isBlank()) return JsonObject()
            return try {
                JsonParser.parseString(raw).takeIf { it.isJsonObject }?.asJsonObject
            } catch (_: com.google.gson.JsonParseException) {
                null
            }
        }
    }
}

/** Turns the chat UI's content blocks into what a chat-completions model receives. */
object PromptText {
    /**
     * The request parts for one user message: text (consecutive text blocks joined) and, when the model can see
     * them, images as real attachments in their original position. An image the model cannot take, or one
     * with unusable data, becomes a note, so the model and the user both know it was not seen.
     */
    @JvmStatic
    fun toParts(blocks: List<ContentBlock>, acceptsImages: Boolean = true): List<MessagePart.RequestPart> {
        val parts = mutableListOf<MessagePart.RequestPart>()
        val text = mutableListOf<String>()
        fun flushText() {
            if (text.isNotEmpty()) parts += MessagePart.Text(text.joinToString("\n\n"))
            text.clear()
        }
        for (block in blocks) {
            val image = (block as? ContentBlock.Image)?.let { imageOrNote(it, acceptsImages) }
            when (image) {
                is MessagePart.Attachment -> {
                    flushText()
                    parts += image
                }

                is MessagePart.Text -> text += image.text
                else -> describe(block)?.let { text += it }
            }
        }
        flushText()
        // A message with no content at all still has to be a valid request.
        return parts.ifEmpty { listOf(MessagePart.Text("")) }
    }

    @JvmStatic
    fun flatten(blocks: List<ContentBlock>): String = blocks.mapNotNull(::describe).joinToString("\n\n")

    /** The attachment for an image, or a text note when the model cannot take it or its data is unusable. */
    private fun imageOrNote(block: ContentBlock.Image, acceptsImages: Boolean): MessagePart.RequestPart {
        if (!acceptsImages) return MessagePart.Text(IMAGE_NOT_SEEN)
        return imagePart(block) ?: MessagePart.Text(IMAGE_UNUSABLE)
    }

    private fun imagePart(block: ContentBlock.Image): MessagePart.Attachment? =
        imageAttachment(block.data(), block.mimeType())

    /** An image attachment from base64 data (a `data:` URL prefix is tolerated), or null when unusable. */
    @JvmStatic
    fun imageAttachment(base64Data: String, mimeType: String): MessagePart.Attachment? {
        val mime = mimeType.trim().lowercase()
        val data = base64Data.trim().removePrefix("data:$mime;base64,")
        if (!mime.startsWith("image/") || data.isEmpty()) return null
        val source = AttachmentSource.Image(
            content = AttachmentContent.Binary.Base64(data),
            format = mime.substringAfter('/').substringBefore('+'),
            mimeType = mime,
        )
        return MessagePart.Attachment(source)
    }

    /**
     * The parts that carry images a tool returned. Chat-completions APIs accept only text in a tool message, so
     * the images travel in the same user message as the tool results, each introduced by a line naming the call.
     * When the model cannot take images, nothing is attached; [toolImageNote] then tells it why.
     */
    @JvmStatic
    fun toolImageParts(
        toolName: String,
        images: List<ToolImage>,
        acceptsImages: Boolean
    ): List<MessagePart.RequestPart> {
        if (!acceptsImages || images.isEmpty()) return emptyList()
        val attachments = images.mapNotNull { imageAttachment(it.base64Data(), it.mimeType()) }
        if (attachments.isEmpty()) return emptyList()
        return listOf(MessagePart.Text("$TOOL_IMAGES_MARKER $toolName]")) + attachments
    }

    /**
     * Opens the user message that carries tool images. It marks the message as part of the tool loop, so the Copilot
     * initiator header still says `agent` although the message is sent with the `user` role.
     */
    const val TOOL_IMAGES_MARKER = "[image(s) returned by"

    /** The note appended to a tool result whose images were not sent, or null when nothing was dropped. */
    @JvmStatic
    fun toolImageNote(images: List<ToolImage>, acceptsImages: Boolean): String? = when {
        images.isEmpty() -> null
        !acceptsImages -> "\n[${images.size} image(s) not shown: the selected model does not accept images]"
        else -> null
    }

    /** Stands in for a stored image when the selected model does not accept images. */
    const val IMAGE_NOT_SHOWN = "[image not shown: the selected model does not accept images]"

    /**
     * The history as it may be sent to the current model: unchanged when it accepts images, otherwise every
     * attachment replaced by [IMAGE_NOT_SHOWN]. Applied to a copy per request, so the stored history keeps its images.
     */
    @JvmStatic
    fun forModel(messages: List<Message>, acceptsImages: Boolean): List<Message> {
        if (acceptsImages || messages.none { m -> m.parts.any { it is MessagePart.Attachment } }) return messages
        return messages.map { message ->
            if (message !is Message.User || message.parts.none { it is MessagePart.Attachment }) message
            else message.copy(parts = message.parts.map {
                if (it is MessagePart.Attachment) MessagePart.Text(
                    IMAGE_NOT_SHOWN
                ) else it
            })
        }
    }

    private fun describe(block: ContentBlock): String? = when (block) {
        is ContentBlock.Text -> block.text
        is ContentBlock.Resource -> block.resource().let { r ->
            r.text()?.let { text -> "<file path=\"${r.uri()}\">\n$text\n</file>" }
                ?: "[attached resource ${r.uri()} (binary content is not sent)]"
        }

        // A pointer, not content: the model can open it with its own read tools.
        is ContentBlock.ResourceLink -> "[referenced file: ${block.uri()}]"
        is ContentBlock.Image -> IMAGE_NOT_SEEN
        is ContentBlock.Audio -> "[audio attachment is not supported by this agent]"
        is ContentBlock.Thinking -> null
    }

    private const val IMAGE_NOT_SEEN = "[image attachment not sent: the selected model does not accept images]"
    private const val IMAGE_UNUSABLE = "[image attachment not sent: it has no usable image data]"
}
