package net.jkraemer.hermes.core.chat

import kotlinx.serialization.json.JsonObject
import net.jkraemer.hermes.core.json.text
import net.jkraemer.hermes.core.options.OptionsPatch
import net.jkraemer.hermes.core.options.SessionOptions
import net.jkraemer.hermes.core.rpc.RpcFrame
import java.time.Instant

/** Used when neither the prompt nor the server's config says how long Hermes waits for an answer. */
const val APPROVAL_TIMEOUT_SECONDS = 300L

private const val MAX_APPROVAL_TIMEOUT_SECONDS = 86_400.0

/** [seconds] as a whole timeout when it is within 1 s..24 h, else null: the server's value is not trusted blindly. */
fun approvalTimeoutOrNull(seconds: Double?): Long? =
    seconds?.takeIf { it >= 1.0 && it <= MAX_APPROVAL_TIMEOUT_SECONDS }?.toLong()

enum class ApprovalChoice(val wire: String) { ONCE("once"), SESSION("session"), ALWAYS("always"), DENY("deny") }

sealed interface CardStatus {
    data object Open : CardStatus
    data class Answered(val label: String) : CardStatus
    data object Expired : CardStatus
    data class Cancelled(val reason: String) : CardStatus
}

/** The reason a card shows when Hermes settled its prompt without this client's answer. */
internal const val ANSWERED_ELSEWHERE = "answered elsewhere"

data class ToolCall(val toolId: String, val name: String, val summary: String?, val done: Boolean, val failed: Boolean)

data class ClarifyQuestion(val qid: String, val question: String, val choices: List<String>, val multiSelect: Boolean)

sealed interface ChatItem {
    /**
     * A user row. [displayKind] is Hermes' type for a row it wrote itself in the user's place, such as a
     * `model_switch` marker; null for what the user wrote. `skill_invocation` is what the user wrote too, shown as
     * the skill they invoked. [sendFailed] marks a row this client sent that Hermes did not take, so Hermes'
     * transcript does not have it.
     */
    data class User(val text: String, val displayKind: String? = null, val sendFailed: Boolean = false) : ChatItem {
        /** Whether the user wrote it. */
        val isOwn: Boolean get() = isOwnUserMessage(displayKind)
    }
    data class Assistant(val markdown: String, val streaming: Boolean) : ChatItem

    /** Consecutive tool calls share one item. */
    data class Tools(val calls: List<ToolCall>) : ChatItem

    /**
     * A command Hermes asks the user to approve. [promptId] and [executionGeneration] name the prompt
     * in `approval.respond`, and a prompt delivered twice is deduplicated on [promptId]. Hermes emits
     * nothing when a prompt times out, so the card stops taking answers at [deadline].
     */
    data class Approval(
        val promptId: String,
        val executionGeneration: Long,
        val command: String,
        val description: String?,
        val choices: List<ApprovalChoice>,
        val deadline: Instant,
        val status: CardStatus,
    ) : ChatItem

    /**
     * A question Hermes asks the user, answered with `clarify.respond` naming [promptId] and
     * [executionGeneration]. A prompt holds one question, whose `qid` is the [promptId].
     */
    data class Clarify(
        val promptId: String,
        val executionGeneration: Long,
        val questions: List<ClarifyQuestion>,
        val status: CardStatus,
    ) : ChatItem

    data class Error(val message: String) : ChatItem

    /** A line from Hermes about a command the user ran; local to the app, not part of the stored transcript. */
    data class Notice(val text: String) : ChatItem
}

data class ChatState(
    val liveSessionId: String? = null,
    val storedSessionId: String? = null,
    val items: List<ChatItem> = emptyList(),
    val running: Boolean = false,
    val lastSeq: Long = 0,
    /** The replay epoch of the snapshot the chat adopted; [lastSeq] only means something within one epoch. */
    val replayEpoch: String? = null,
    /** Null until Hermes has told the session's options; a lazy session has none yet. */
    val options: SessionOptions? = null,
)

/**
 * The title a `session.info` [event] gives this chat's session, or null when it names none or another session. One
 * that carries `stored_session_id` names its session by that; Hermes' republish after an auto-title carries none and
 * is the live session's by the event's own session id.
 */
fun ChatState.titleIn(event: RpcFrame.Event): String? {
    if (event.type != "session.info") return null
    val stored = event.payload.text("stored_session_id")
    val ours = if (stored != null) stored == storedSessionId else event.sessionId != null && event.sessionId == liveSessionId
    return if (ours) event.payload.text("title")?.takeIf { it.isNotBlank() } else null
}

sealed interface ChatInput {
    /** The messages of a `session.resume` / `session.create` result. */
    data class Transcript(val messages: List<JsonObject>, val running: Boolean) : ChatInput
    /** The user's [row], added as the chat sends it. */
    data class UserSent(val row: ChatItem.User) : ChatInput

    /** Hermes did not take the send of [row], the instance [UserSent] added, for the reason in [message]. */
    data class SendFailed(val row: ChatItem.User, val message: String) : ChatInput

    /** A local line appended to the chat, such as a command's notice or error. */
    data class ItemAdded(val item: ChatItem) : ChatInput

    /** An event from Hermes; a prompt it opens takes its deadline from [receivedAt]. */
    data class Event(
        val event: RpcFrame.Event,
        val receivedAt: Instant,
        /** How long Hermes waits for an approval whose prompt does not say. */
        val approvalTimeoutSeconds: Long = APPROVAL_TIMEOUT_SECONDS,
    ) : ChatInput

    /**
     * A prompt for the user, the payload of an `approval.request` / `clarify.request` event or an
     * entry of the open `prompts` in a `session.resume` / `session.create` result.
     */
    data class Prompt(
        val payload: JsonObject,
        val receivedAt: Instant,
        /** How long Hermes waits for an approval whose prompt does not say. */
        val approvalTimeoutSeconds: Long = APPROVAL_TIMEOUT_SECONDS,
    ) : ChatInput

    /**
     * How Hermes took this client's answer to prompt [promptId]. [status] also replaces the guess
     * that another client answered it, as Hermes announces the settlement before it replies.
     */
    data class Responded(val promptId: String, val status: CardStatus) : ChatInput

    /** The options Hermes reported for the session, replacing what the chat knew. */
    data class OptionsRead(val options: SessionOptions) : ChatInput

    /** The fields a successful option call reported; ignored while the chat has no options to change. */
    data class OptionsChanged(val patch: OptionsPatch) : ChatInput
}
