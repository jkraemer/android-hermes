package net.jkraemer.hermes.core.chat

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import net.jkraemer.hermes.core.options.patched
import net.jkraemer.hermes.core.options.sessionOptionsFrom
import net.jkraemer.hermes.core.rpc.RpcFrame
import java.time.Instant

fun reduce(state: ChatState, input: ChatInput): ChatState = when (input) {
    is ChatInput.Transcript -> state.copy(items = transcriptItems(input.messages), running = input.running)
    is ChatInput.UserSent -> state.copy(items = state.items + ChatItem.User(input.text, input.displayKind), running = true)
    is ChatInput.ItemAdded -> state.copy(items = state.items + input.item)
    is ChatInput.Event -> reduceEvent(state, input)
    is ChatInput.Prompt -> addPromptCard(state, input)
    is ChatInput.Responded -> state.updateCard(input.promptId, ::takesOwnAnswer) { input.status }
    is ChatInput.OptionsRead -> state.copy(options = input.options)
    is ChatInput.OptionsChanged -> state.copy(options = state.options?.patched(input.patch))
}

/** Hermes' reply to this client's answer is the truth about the prompt; it replaces the guess a settlement event led to. */
private fun takesOwnAnswer(status: CardStatus): Boolean =
    status == CardStatus.Open || status == CardStatus.Cancelled(ANSWERED_ELSEWHERE)

/** The prompt an approval or clarify card answers; null for any other item. */
private val ChatItem.cardPromptId: String?
    get() = when (this) {
        is ChatItem.Approval -> promptId
        is ChatItem.Clarify -> promptId
        else -> null
    }

private fun JsonElement?.string(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
private fun JsonElement?.boolean(): Boolean? = (this as? JsonPrimitive)?.booleanOrNull

private fun transcriptItems(messages: List<JsonObject>): List<ChatItem> {
    val items = mutableListOf<ChatItem>()
    for (message in messages) {
        val text = message["text"].string() ?: message["content"].string() ?: ""
        when (message["role"].string()) {
            "user" -> items += ChatItem.User(text, message["display_kind"].string())
            "assistant" -> items += ChatItem.Assistant(text, streaming = false)
            "tool" -> {
                val call = ToolCall(
                    toolId = message["tool_call_id"].string() ?: "",
                    name = message["name"].string() ?: "",
                    summary = null,
                    done = true,
                    failed = false,
                )
                val last = items.lastOrNull()
                if (last is ChatItem.Tools) items[items.lastIndex] = ChatItem.Tools(last.calls + call)
                else items += ChatItem.Tools(listOf(call))
            }
        }
    }
    return items
}

private fun reduceEvent(state: ChatState, input: ChatInput.Event): ChatState {
    val event = input.event
    if (state.liveSessionId != null && event.sessionId != null && event.sessionId != state.liveSessionId) return state
    val seq = event.seq
    if (seq != null && seq <= state.lastSeq) return state
    val applied = applyEvent(state, input)
    return if (seq != null) applied.copy(lastSeq = seq) else applied
}

private fun applyEvent(state: ChatState, input: ChatInput.Event): ChatState {
    val event = input.event
    val payload = event.payload
    return when (event.type) {
        "message.start" -> {
            // Text must follow the tool lines already shown, so a stale empty item is replaced, not reused in place.
            val items = withoutEmptyStreaming(state.items)
            if (items.any { it is ChatItem.Assistant && it.streaming }) state.copy(items = items)
            else state.copy(items = items + ChatItem.Assistant("", streaming = true))
        }
        "session.info" -> sessionOptionsFrom(payload)?.let { state.copy(options = it) } ?: state
        "message.delta" -> appendDelta(state, payload["text"].string() ?: "")
        "message.complete" -> completeMessage(state, payload)
        "error" -> state.copy(items = withoutEmptyStreaming(state.items) + ChatItem.Error(payload["message"].string() ?: "error"), running = false)
        "tool.start" -> startTool(state, payload)
        "tool.complete" -> completeTool(state, payload)
        "approval.request", "clarify.request" ->
            addPromptCard(state, ChatInput.Prompt(payload, input.receivedAt, input.approvalTimeoutSeconds))
        // Sent for any answer, this client's too; an answered card keeps its status.
        "approval.settled", "clarify.settled" -> {
            val id = payload["prompt_id"].string() ?: return state
            state.updateCard(id) { CardStatus.Cancelled(ANSWERED_ELSEWHERE) }
        }
        else -> state
    }
}

/** A turn that opens with tool calls leaves a streaming assistant item with no text; it must not outlive the turn. */
private fun withoutEmptyStreaming(items: List<ChatItem>): List<ChatItem> =
    items.filterNot { it is ChatItem.Assistant && it.streaming && it.markdown.isEmpty() }

private fun appendDelta(state: ChatState, text: String): ChatState {
    val last = state.items.lastOrNull()
    val items = if (last is ChatItem.Assistant && last.streaming) {
        state.items.dropLast(1) + last.copy(markdown = last.markdown + text)
    } else {
        state.items + ChatItem.Assistant(text, streaming = true)
    }
    return state.copy(items = items)
}

private fun completeMessage(state: ChatState, payload: JsonObject): ChatState {
    val text = payload["text"].string()
    var items = withoutEmptyStreaming(state.items)
    val index = items.indexOfLast { it is ChatItem.Assistant && it.streaming }
    if (index >= 0) {
        val streaming = items[index] as ChatItem.Assistant
        items = items.toMutableList().also { it[index] = ChatItem.Assistant(text ?: streaming.markdown, streaming = false) }
    } else if (text != null) {
        items = items + ChatItem.Assistant(text, streaming = false)
    }
    payload["error"].string()?.let { items = items + ChatItem.Error(it) }
    return state.copy(items = items, running = false)
}

private fun startTool(state: ChatState, payload: JsonObject): ChatState {
    val call = ToolCall(
        toolId = payload["tool_id"].string() ?: return state,
        name = payload["name"].string() ?: "",
        summary = null,
        done = false,
        failed = false,
    )
    val last = state.items.lastOrNull()
    val items = if (last is ChatItem.Tools) state.items.dropLast(1) + ChatItem.Tools(last.calls + call)
    else state.items + ChatItem.Tools(listOf(call))
    return state.copy(items = items)
}

/** The ToolCompletePayload schema has no error field; Hermes may still flag failures via `error` or `status`. */
private fun isFailure(payload: JsonObject): Boolean {
    val error = payload["error"]
    val flagged = when {
        error == null || error is JsonNull -> false
        error is JsonPrimitive && !error.isString -> error.booleanOrNull == true
        error is JsonPrimitive -> error.content.isNotEmpty()
        else -> true
    }
    return flagged || payload["status"].string() == "error"
}

private fun completeTool(state: ChatState, payload: JsonObject): ChatState {
    val toolId = payload["tool_id"].string() ?: return state
    val summary = payload["summary"].string()
    val failed = isFailure(payload)
    return state.copy(items = state.items.map { item ->
        if (item is ChatItem.Tools && item.calls.any { it.toolId == toolId }) {
            ChatItem.Tools(item.calls.map {
                if (it.toolId == toolId) it.copy(summary = summary, done = true, failed = failed) else it
            })
        } else item
    })
}

/** Adds the card for [prompt] unless the chat already shows one for its prompt id. */
private fun addPromptCard(state: ChatState, prompt: ChatInput.Prompt): ChatState {
    val payload = prompt.payload
    val promptId = payload["prompt_id"].string() ?: return state
    val generation = (payload["execution_generation"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull ?: return state
    if (state.items.any { it.cardPromptId == promptId }) return state
    val item = when (payload["kind"].string()) {
        "approval" -> approvalItem(promptId, generation, payload, prompt.receivedAt, prompt.approvalTimeoutSeconds)
        "clarify" -> clarifyItem(promptId, generation, payload)
        else -> return state
    }
    return state.copy(items = state.items + item)
}

/** Hermes always offers these two; it lists the choices it offers, so they stand in only for a missing list. */
private val BASE_APPROVAL_CHOICES = listOf(ApprovalChoice.ONCE, ApprovalChoice.DENY)

private fun approvalItem(
    promptId: String,
    generation: Long,
    payload: JsonObject,
    receivedAt: Instant,
    defaultTimeoutSeconds: Long,
): ChatItem.Approval {
    val choices = (payload["choices"] as? JsonArray)?.mapNotNull { choice ->
        ApprovalChoice.entries.firstOrNull { it.wire == choice.string() }
    } ?: BASE_APPROVAL_CHOICES
    val timeoutSeconds = approvalTimeoutOrNull((payload["timeout_s"] as? JsonPrimitive)?.doubleOrNull) ?: defaultTimeoutSeconds
    return ChatItem.Approval(
        promptId = promptId,
        executionGeneration = generation,
        command = payload["command"].string() ?: "",
        description = payload["description"].string()?.takeIf { it.isNotEmpty() },
        choices = choices,
        deadline = receivedAt.plusSeconds(timeoutSeconds),
        status = CardStatus.Open,
    )
}

private fun clarifyItem(promptId: String, generation: Long, payload: JsonObject): ChatItem.Clarify {
    val question = ClarifyQuestion(
        qid = promptId,
        question = payload["question"].string() ?: "",
        choices = (payload["choices"] as? JsonArray)?.mapNotNull { it.string() }.orEmpty(),
        multiSelect = payload["multi_select"].boolean() ?: false,
    )
    return ChatItem.Clarify(promptId, generation, listOf(question), CardStatus.Open)
}

/**
 * Updates the status of the card for prompt [promptId] when [replaces] accepts its current status;
 * by default only an open card changes, and answered or closed cards are kept.
 */
private fun ChatState.updateCard(
    promptId: String,
    replaces: (CardStatus) -> Boolean = { it == CardStatus.Open },
    status: () -> CardStatus,
): ChatState =
    copy(items = items.map { item ->
        when {
            item is ChatItem.Approval && item.promptId == promptId && replaces(item.status) -> item.copy(status = status())
            item is ChatItem.Clarify && item.promptId == promptId && replaces(item.status) -> item.copy(status = status())
            else -> item
        }
    })
