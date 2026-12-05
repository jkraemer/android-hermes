package net.jkraemer.hermes.core.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import net.jkraemer.hermes.core.HermesLog
import net.jkraemer.hermes.core.json.long
import net.jkraemer.hermes.core.json.text
import net.jkraemer.hermes.core.options.SessionOptions
import net.jkraemer.hermes.core.options.sessionOptionsFrom
import net.jkraemer.hermes.core.rpc.RpcException
import net.jkraemer.hermes.core.rpc.ConnectionState
import net.jkraemer.hermes.core.rpc.RpcFrame
import java.time.Instant
import java.util.UUID

/** The part of the RPC connection the chat needs; lets tests drive the controller without a socket. */
interface RpcPeer {
    val state: StateFlow<ConnectionState>
    val events: SharedFlow<RpcFrame.Event>
    suspend fun call(method: String, params: JsonObject = JsonObject(emptyMap()), timeoutMs: Long = 30_000): JsonElement
}

class AnswerRefusedException(promptId: String) : Exception("Prompt $promptId is not open")

/**
 * The `source` the app creates its chats with. Hermes tailors the model's output hints to it:
 * `cli` says Markdown does not render, `gui` promises widgets the app cannot show; `tui` fits
 * a plain, Markdown-capable text surface.
 */
private const val APP_SURFACE = "tui"

/** The reasons Hermes refuses a mutation fenced by an out-of-date revision or generation; the refusal carries the current ones. */
private val STALE_FENCES = setOf("revision_conflict", "stale_generation")

/**
 * The events that tell the session's current fences. Turns move them without a mutation, and `session.info` is the
 * only place Hermes tells a viewer the revision a later mutation must present.
 */
private val FENCE_EVENTS = setOf("session.info", "session.updated")

/** The event that tells a client its subscription to the session ended while its socket stays open. */
private const val REPLAY_GAP = "session.replay_gap"

/**
 * One chat session: loads or creates it, keeps [state] up to date from the connection's events,
 * and sends prompts and answers. It subscribes on construction because the connection does not
 * replay events to late collectors.
 *
 * Hermes keeps no event history to replay, so after a dropped connection the chat attaches again
 * the way it opened: `session.resume` answers a snapshot of the session and the sequence number
 * it reached, and live events newer than that apply on top of it.
 */
class ChatController(
    private val peer: RpcPeer,
    private val scope: CoroutineScope,
    private val log: HermesLog = HermesLog.None,
    private val newSubmissionId: () -> String = { UUID.randomUUID().toString() },
    private val clock: () -> Instant = Instant::now,
) {
    private val _state = MutableStateFlow(ChatState())
    val state: StateFlow<ChatState> = _state.asStateFlow()

    // Every state change happens under [lock]. While an open or resync waits for its snapshot, live
    // events are held back, as the snapshot replaces the chat they would be applied to.
    private val lock = Any()
    private var heldEvents: MutableList<ChatInput.Event>? = null

    /**
     * Completed while the session is attached to the current socket; replaced by an open one when
     * the controller sees the connection drop, and completed when the resync after it ends.
     */
    private var reattached = CompletableDeferred(Unit)

    /** The session's settings revision, a fence Hermes checks a session mutation against. */
    @Volatile internal var revision: Long = 0

    /** The session's run generation, a fence Hermes checks prompt answers and mutations against. */
    @Volatile internal var executionGeneration: Long = 0

    /** How long Hermes waits for an approval whose prompt does not say, as the server's config says; read on every Ready. */
    @Volatile private var approvalTimeoutSeconds = APPROVAL_TIMEOUT_SECONDS

    private val collectors: List<Job>
    @Volatile private var resync: Job? = null

    init {
        collectors = listOf(
            scope.launch(start = CoroutineStart.UNDISPATCHED) { peer.events.collect(::onEvent) },
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                var dropped = false
                peer.state.collect { connection ->
                    if (connection == ConnectionState.Connecting) {
                        dropped = true
                        resync?.cancel()
                        armReattachGate()
                    } else if (connection == ConnectionState.Ready) {
                        scope.launch { loadApprovalTimeout() }
                        if (dropped) {
                            dropped = false
                            startResync()
                        }
                    }
                }
            },
        )
    }

    /** Session calls wait from here until the next resync ends. */
    private fun armReattachGate() {
        synchronized(lock) { if (reattached.isCompleted) reattached = CompletableDeferred() }
    }

    /** Resumes the session after its events stopped reaching this client; replaces a resync still running. */
    private fun startResync() {
        synchronized(lock) {
            // A cancelled resync must have released the hold before the next one takes it.
            val previous = resync
            resync = scope.launch {
                previous?.cancelAndJoin()
                resyncAfterDrop()
                // Not reached when cancelled by a newer drop, whose resync completes it instead.
                synchronized(lock) { reattached.complete(Unit) }
            }
        }
    }

    suspend fun open(storedSessionId: String) = attach(storedSessionId) { resume(storedSessionId) }

    suspend fun startNew() = attach(requestedStoredId = null) { peer.call("session.create", buildJsonObject { put("source", APP_SURFACE) }) }

    private suspend fun resume(storedSessionId: String) = peer.call("session.resume", buildJsonObject { put("session_id", storedSessionId) })

    /**
     * Attaches the chat to the session [request] answers with, a `session.resume` / `session.create` result, as
     * [adopt] does for [reattaching]. Hermes
     * attaches this client before it answers, so live events can arrive ahead of the answer: they are held and applied
     * after it, those its snapshot already contains being dropped by their sequence number. A failed request discards
     * them, as the chat they would apply to was not attached.
     */
    private suspend fun attach(requestedStoredId: String?, reattaching: Boolean = false, request: suspend () -> JsonElement) {
        synchronized(lock) { heldEvents = mutableListOf() }
        var attached = false
        try {
            adopt(request().jsonObject, requestedStoredId, reattaching)
            attached = true
        } finally {
            synchronized(lock) {
                val held = heldEvents.also { heldEvents = null }
                if (attached) held?.forEach(::apply)
            }
        }
    }

    suspend fun send(text: String) = submit(text)

    /** Submits [text] to the model; the chat shows [shownAs] in a row of [displayKind] instead when it differs. */
    internal suspend fun submit(text: String, shownAs: String = text, displayKind: String? = null) {
        // Before the user row is added: the resume replaces the chat.
        awaitReattached()
        val live = requireLiveSession()
        val row = ChatItem.User(shownAs, displayKind)
        feed(ChatInput.UserSent(row))
        try {
            peer.call("prompt.submit", buildJsonObject {
                put("session_id", live)
                put("text", text)
                put("submission_id", newSubmissionId())
            })
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            feed(ChatInput.SendFailed(row, e.message ?: "Sending failed"))
            throw e
        }
    }

    suspend fun answerApproval(promptId: String, choice: ApprovalChoice) {
        awaitReattached()
        // Past its deadline Hermes has already denied the prompt; a late answer would only be misreported.
        val card = _state.value.items.firstOrNull {
            it is ChatItem.Approval && it.promptId == promptId && it.status == CardStatus.Open && clock().isBefore(it.deadline)
        } as ChatItem.Approval? ?: throw AnswerRefusedException(promptId)
        val result = peer.call("approval.respond", buildJsonObject {
            put("session_id", requireLiveSession())
            put("execution_generation", card.executionGeneration)
            put("prompt_id", promptId)
            put("choice", choice.wire)
        }).jsonObject
        feed(ChatInput.Responded(promptId, statusAfterAnswer(result, CardStatus.Answered(choice.label), card.deadline)))
    }

    /**
     * Answers clarify prompt [promptId] with the values in [answers] under its question's qid, the
     * prompt id: Hermes takes one string, so the values are joined and blank ones dropped.
     */
    suspend fun answerClarify(promptId: String, answers: Map<String, List<String>>) {
        awaitReattached()
        val card = _state.value.items.firstOrNull {
            it is ChatItem.Clarify && it.promptId == promptId && it.status == CardStatus.Open
        } as ChatItem.Clarify? ?: throw AnswerRefusedException(promptId)
        val result = peer.call("clarify.respond", buildJsonObject {
            put("session_id", requireLiveSession())
            put("execution_generation", card.executionGeneration)
            put("prompt_id", promptId)
            put("answer", answers[promptId].orEmpty().filter { it.isNotBlank() }.joinToString(", "))
        }).jsonObject
        feed(ChatInput.Responded(promptId, statusAfterAnswer(result, CardStatus.Answered("Answered"), deadline = null)))
    }

    /**
     * The card's status after Hermes replied to an answer. `already_resolved` is no failure: the
     * prompt had timed out, which Hermes settles silently, when the card's [deadline] has passed,
     * and was answered by another client otherwise.
     */
    private fun statusAfterAnswer(result: JsonObject, answered: CardStatus, deadline: Instant?): CardStatus = when {
        result.text("status") != "already_resolved" -> answered
        deadline != null && !clock().isBefore(deadline) -> CardStatus.Expired
        else -> CardStatus.Cancelled(ANSWERED_ELSEWHERE)
    }

    /** The session's title as Hermes stored it, null while it has none; Hermes announces no event when `/title` sets it. */
    suspend fun readTitle(): String? =
        call("session.info") { put("session_id", requireLiveSession()) }.text("title")?.takeIf { it.isNotBlank() }

    suspend fun interrupt() {
        awaitReattached()
        peer.call("session.interrupt", buildJsonObject { put("session_id", requireLiveSession()) })
    }

    fun close() {
        resync?.cancel()
        collectors.forEach { it.cancel() }
        synchronized(lock) { reattached.complete(Unit) }
    }

    internal fun liveSessionId(): String = requireLiveSession()

    /**
     * A session call of [method]. Its [params] are built once a resync after a dropped connection has ended, as they
     * name the session and its fences, which the resync may change.
     */
    internal suspend fun call(method: String, timeoutMs: Long = 30_000, params: JsonObjectBuilder.() -> Unit): JsonObject {
        awaitReattached()
        return peer.call(method, buildJsonObject(params), timeoutMs).jsonObject
    }

    /** A `config.set` call, its [params] built as for [call]; the result is Hermes' key/value answer. */
    internal suspend fun configSet(params: JsonObjectBuilder.() -> Unit): JsonObject = call("config.set", params = params)

    /**
     * A `session.mutate` of [operation] with [payload], fenced by the session's [revision] and [executionGeneration];
     * the fences in the result become the session's. A refusal for stale fences means another client changed the
     * session meanwhile: it carries the current fences, and the mutation is tried once more on them. A second
     * refusal is thrown.
     */
    internal suspend fun mutate(operation: String, payload: JsonObject, timeoutMs: Long = 30_000): JsonObject {
        val result = try {
            mutateOnce(operation, payload, timeoutMs)
        } catch (e: RpcException) {
            val current = e.error.data
            if (e.error.reason !in STALE_FENCES || current == null || !adoptFences(current)) throw e
            mutateOnce(operation, payload, timeoutMs)
        }
        adoptFences(result)
        return result
    }

    /** The request id is fresh per attempt: Hermes takes a repeated one for a retry of the same request. */
    private suspend fun mutateOnce(operation: String, payload: JsonObject, timeoutMs: Long): JsonObject =
        call("session.mutate", timeoutMs) {
            put("session_id", requireLiveSession())
            put("request_id", UUID.randomUUID().toString())
            put("expected_revision", revision)
            put("expected_generation", executionGeneration)
            put("operation", operation)
            put("payload", payload)
        }

    /** Takes the fences [source] tells, if it tells both; a result that committed nothing tells none. */
    private fun adoptFences(source: JsonObject): Boolean {
        val newRevision = source.long("revision") ?: return false
        val newGeneration = source.long("execution_generation") ?: return false
        synchronized(lock) {
            revision = newRevision
            executionGeneration = newGeneration
        }
        return true
    }

    /**
     * Waits for a resync after a dropped connection or a replay gap to end, as Hermes refuses session
     * calls on a socket the session has not been resumed on. A call made once the connection is Ready
     * cannot slip past it: the wait is armed when the controller sees Connecting (or the gap), and
     * RpcConnection stays Connecting for at least its reconnect delay and handshake before Ready. A
     * call made while the connection is not Ready does not wait, as no resync can run then. A call
     * already waiting rides through another drop: it waits on until the resync after that drop ends,
     * or until [close].
     */
    private suspend fun awaitReattached() {
        if (peer.state.value != ConnectionState.Ready) return
        synchronized(lock) { reattached }.await()
    }

    /**
     * For an approval prompt without a usable `timeout_s`, `approvals.timeout` of Hermes' config is
     * what it waits for. Only that value is read, the rest of the config is dropped. Anything
     * unusable, a failed call included, means the default.
     */
    private suspend fun loadApprovalTimeout() {
        val config = try {
            peer.call("config.get", buildJsonObject { put("key", "full") }).jsonObject["config"]
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        val seconds = (((config as? JsonObject)?.get("approvals") as? JsonObject)?.get("timeout") as? JsonPrimitive)
            ?.takeIf { !it.isString }?.doubleOrNull
        approvalTimeoutSeconds = approvalTimeoutOrNull(seconds) ?: APPROVAL_TIMEOUT_SECONDS
    }

    private fun requireLiveSession(): String =
        checkNotNull(_state.value.liveSessionId) { "No chat session is open" }

    /** Adds [item], a local line such as a command's notice or error, to the chat. */
    internal fun show(item: ChatItem) = feed(ChatInput.ItemAdded(item))

    internal fun feed(input: ChatInput) {
        synchronized(lock) { _state.value = reduce(_state.value, input) }
    }

    private fun onEvent(event: RpcFrame.Event) {
        if (event.type == REPLAY_GAP) {
            onReplayGap(event)
            return
        }
        val input = ChatInput.Event(event, clock(), approvalTimeoutSeconds)
        synchronized(lock) {
            heldEvents?.let { it += input; return }
            if (_state.value.liveSessionId != null) apply(input)
        }
    }

    /**
     * Hermes ended this client's subscription to the session because its backlog overflowed, but kept the socket:
     * the chat missed events as after a dropped connection, and resyncs the same way.
     */
    private fun onReplayGap(event: RpcFrame.Event) {
        val live = _state.value.liveSessionId
        if (live == null || event.sessionId != live) return
        armReattachGate()
        startResync()
    }

    /** Applies a live event to the chat; one of [FENCE_EVENTS] the chat accepts also tells the session's fences. */
    private fun apply(input: ChatInput.Event) {
        synchronized(lock) {
            val before = _state.value
            feed(input)
            val event = input.event
            val fresh = event.seq.let { it == null || it > before.lastSeq }
            if (event.type in FENCE_EVENTS && event.sessionId == before.liveSessionId && fresh) adoptFences(event.payload)
        }
    }

    /**
     * Replaces the chat with the session in a `session.resume` / `session.create` result. The
     * result's `last_sequence` is the last event the snapshot contains, so events up to it are
     * dropped as already shown; its `revision` and `execution_generation` are the session's fences,
     * and its `prompts` are those still waiting for the user, each shown as a card, once.
     *
     * When [reattaching] after the chat missed events, the lines only this client has survive: a snapshot that shows
     * nothing happened meanwhile (the chat's replay epoch, last sequence and running state) leaves the chat's items as
     * they are, and otherwise those lines follow the snapshot's transcript in their order. The epoch is part of the
     * check because Hermes restarts a session's sequence at 0 in a new epoch, so equal sequences only match within one;
     * a snapshot without an epoch never matches.
     */
    private fun adopt(result: JsonObject, requestedStoredId: String?, reattaching: Boolean) {
        val messages = (result["messages"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        val running = (result["running"] as? JsonPrimitive)?.booleanOrNull ?: false
        synchronized(lock) {
            val current = _state.value
            val attached = ChatState(
                liveSessionId = result.text("session_id"),
                storedSessionId = result.text("stored_session_id") ?: requestedStoredId,
                lastSeq = result.long("last_sequence") ?: 0,
                replayEpoch = result.text("replay_epoch"),
                options = optionsIn(result),
            )
            _state.value = if (reattaching && attached.replayEpoch != null && attached.replayEpoch == current.replayEpoch &&
                attached.lastSeq == current.lastSeq && running == current.running
            ) {
                attached.copy(items = current.items, running = running)
            } else {
                val rebuilt = reduce(attached, ChatInput.Transcript(messages, running))
                if (reattaching) rebuilt.copy(items = rebuilt.items + current.items.filter { it.isOnlyInThisClient }) else rebuilt
            }
            revision = result.long("revision") ?: 0
            executionGeneration = result.long("execution_generation") ?: 0
            val receivedAt = clock()
            for (prompt in (result["prompts"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()) {
                feed(ChatInput.Prompt(prompt, receivedAt, approvalTimeoutSeconds))
            }
        }
    }

    /** A line Hermes' snapshot of the session cannot reproduce: one the app wrote, a closed card, an unsent row. */
    private val ChatItem.isOnlyInThisClient: Boolean
        get() = when (this) {
            is ChatItem.Notice, is ChatItem.Error -> true
            is ChatItem.Approval -> status != CardStatus.Open
            is ChatItem.Clarify -> status != CardStatus.Open
            is ChatItem.User -> sendFailed
            is ChatItem.Assistant, is ChatItem.Tools -> false
        }

    private fun optionsIn(result: JsonObject): SessionOptions? =
        (result["info"] as? JsonObject)?.let(::sessionOptionsFrom)

    /**
     * After a dropped socket or a replay gap the chat may have missed events, and Hermes replays none:
     * the session is resumed by its stored id, and the chat catches up with Hermes' snapshot while
     * keeping the lines only it has (see [adopt]). Live events that arrive meanwhile are applied after
     * it, those the snapshot already contains being dropped by their sequence number.
     */
    private suspend fun resyncAfterDrop() {
        val stored: String
        synchronized(lock) {
            if (_state.value.liveSessionId == null) return
            stored = _state.value.storedSessionId ?: return
        }
        // An unfinished resync discards what it held: the chat it would apply to is out of date.
        try {
            attach(stored, reattaching = true) { resume(stored) }
            log.log("resync: resumed")
        } catch (e: CancellationException) {
            throw e
        } catch (e: RpcException) {
            log.log("resync: resume refused (${e.error.code} ${e.error.message})")
        } catch (e: Exception) {
            // Dropped again or an unusable answer; the next return to Ready resumes again.
            log.log("resync: incomplete (${e.javaClass.simpleName})")
        }
    }

    private val ApprovalChoice.label: String
        get() = when (this) {
            ApprovalChoice.ONCE -> "Allowed once"
            ApprovalChoice.SESSION -> "Allowed for this session"
            ApprovalChoice.ALWAYS -> "Always allowed"
            ApprovalChoice.DENY -> "Denied"
        }
}
