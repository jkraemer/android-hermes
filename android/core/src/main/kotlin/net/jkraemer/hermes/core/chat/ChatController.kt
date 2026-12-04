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
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.longOrNull
import java.io.IOException
import net.jkraemer.hermes.core.HermesLog
import net.jkraemer.hermes.core.options.SessionOptions
import net.jkraemer.hermes.core.options.sessionOptionsFrom
import net.jkraemer.hermes.core.rpc.RpcException
import net.jkraemer.hermes.core.rpc.ConnectionState
import net.jkraemer.hermes.core.rpc.RpcFrame
import net.jkraemer.hermes.core.rpc.userMessage
import java.time.Instant
import java.util.UUID

/** The part of the RPC connection the chat needs; lets tests drive the controller without a socket. */
interface RpcPeer {
    val state: StateFlow<ConnectionState>
    val events: SharedFlow<RpcFrame.Event>
    val serverRequests: SharedFlow<RpcFrame.ServerRequest>
    suspend fun call(method: String, params: JsonObject = JsonObject(emptyMap()), timeoutMs: Long = 30_000): JsonElement
    suspend fun answer(requestId: String, result: JsonObject)
}

class AnswerRefusedException(requestId: String) : Exception("Request $requestId is not open")

/**
 * The `source` the app creates its chats with. Hermes tailors the model's output hints to it:
 * `cli` says Markdown does not render, `gui` promises widgets the app cannot show; `tui` fits
 * a plain, Markdown-capable text surface.
 */
private const val APP_SURFACE = "tui"

/**
 * One chat session: loads or creates it, keeps [state] up to date from the connection's events
 * and server requests, and sends prompts and answers. It subscribes on construction because the
 * connection does not replay events or requests to late collectors.
 *
 * Hermes keeps no event history to replay, so after a dropped connection the chat attaches again
 * the way it opened: `session.resume` answers a snapshot of the session and the sequence number
 * it reached, and live events newer than that apply on top of it.
 */
class ChatController(
    private val peer: RpcPeer,
    scope: CoroutineScope,
    private val log: HermesLog = HermesLog.None,
    private val newSubmissionId: () -> String = { UUID.randomUUID().toString() },
    private val clock: () -> Instant = Instant::now,
) {
    private val _state = MutableStateFlow(ChatState())
    val state: StateFlow<ChatState> = _state.asStateFlow()

    // Every state change happens under [lock]. While a resync waits for its snapshot, live events
    // are held back, as the snapshot replaces the chat they would be applied to.
    private val lock = Any()
    private var heldEvents: MutableList<RpcFrame.Event>? = null

    /**
     * Completed while the session is attached to the current socket; replaced by an open one when
     * the controller sees the connection drop, and completed when the resync after it ends.
     */
    private var reattached = CompletableDeferred(Unit)

    /** The session's settings revision, a fence Hermes checks a session mutation against. */
    @Volatile internal var revision: Long = 0

    /** The session's run generation, a fence Hermes checks prompt answers and mutations against. */
    @Volatile internal var executionGeneration: Long = 0

    /** How long Hermes waits for an approval, as the server's config says; read on every Ready. */
    @Volatile private var approvalTimeoutSeconds = APPROVAL_TIMEOUT_SECONDS

    private val collectors: List<Job>
    private var resync: Job? = null

    init {
        collectors = listOf(
            scope.launch(start = CoroutineStart.UNDISPATCHED) { peer.events.collect(::onEvent) },
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                peer.serverRequests.collect { request ->
                    synchronized(lock) {
                        if (_state.value.liveSessionId != null) feed(requestInput(request))
                    }
                }
            },
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                var dropped = false
                peer.state.collect { connection ->
                    if (connection == ConnectionState.Connecting) {
                        dropped = true
                        resync?.cancel()
                        synchronized(lock) { if (reattached.isCompleted) reattached = CompletableDeferred() }
                    } else if (connection == ConnectionState.Ready) {
                        scope.launch { loadApprovalTimeout() }
                        if (dropped) {
                            dropped = false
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
                }
            },
        )
    }

    suspend fun open(storedSessionId: String) {
        adopt(peer.call("session.resume", buildJsonObject { put("session_id", storedSessionId) }).jsonObject, storedSessionId)
    }

    suspend fun startNew() {
        adopt(peer.call("session.create", buildJsonObject { put("source", APP_SURFACE) }).jsonObject, null)
    }

    suspend fun send(text: String) = submit(text)

    /** Submits [text] to the model; the chat shows [shownAs] in a row of [displayKind] instead when it differs. */
    internal suspend fun submit(text: String, shownAs: String = text, displayKind: String? = null) {
        // Before the user row is added: the resume replaces the chat.
        awaitReattached()
        val live = requireLiveSession()
        feed(ChatInput.UserSent(shownAs, displayKind))
        try {
            peer.call("prompt.submit", buildJsonObject {
                put("session_id", live)
                put("text", text)
                put("submission_id", newSubmissionId())
            })
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            feed(ChatInput.Event(RpcFrame.Event("error", live, null, buildJsonObject { put("message", e.userMessage() ?: "Sending failed") })))
            throw e
        }
    }

    suspend fun answerApproval(requestId: String, choice: ApprovalChoice) {
        awaitReattached()
        // Past its deadline Hermes has already denied the request; a late answer would only be misreported.
        val open = _state.value.items.any {
            it is ChatItem.Approval && it.requestId == requestId && it.status == CardStatus.Open && clock().isBefore(it.deadline)
        }
        if (!open) throw AnswerRefusedException(requestId)
        peer.answer(requestId, buildJsonObject { put("choice", choice.wire) })
        feed(ChatInput.Answered(requestId, choice.label))
    }

    suspend fun answerClarify(requestId: String, answers: Map<String, List<String>>) {
        awaitReattached()
        val card = _state.value.items.firstOrNull {
            it is ChatItem.Clarify && it.requestId == requestId && it.status == CardStatus.Open
        } as ChatItem.Clarify? ?: throw AnswerRefusedException(requestId)
        val multiSelect = card.questions.associate { it.qid to it.multiSelect }
        peer.answer(requestId, buildJsonObject {
            put("answers", buildJsonObject {
                for ((qid, values) in answers) {
                    val multi = multiSelect[qid] ?: throw IllegalArgumentException("Unknown question $qid")
                    if (multi) put(qid, buildJsonArray { values.forEach { add(JsonPrimitive(it)) } })
                    else put(qid, values.firstOrNull().orEmpty())
                }
            })
        })
        feed(ChatInput.Answered(requestId, "Answered"))
    }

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

    internal suspend fun call(method: String, params: JsonObject, timeoutMs: Long = 30_000): JsonObject {
        awaitReattached()
        return peer.call(method, params, timeoutMs).jsonObject
    }

    /** A `config.set` call; the result is Hermes' key/value answer. */
    internal suspend fun configSet(params: JsonObject, timeoutMs: Long = 30_000): JsonObject {
        awaitReattached()
        return peer.call("config.set", params, timeoutMs).jsonObject
    }

    /**
     * Waits for a resync after a dropped connection to end, as Hermes refuses session calls on a
     * socket the session has not been resumed on. A call made once the connection is Ready cannot
     * slip past it: the wait is armed when the controller sees Connecting, and RpcConnection stays
     * Connecting for at least its reconnect delay and handshake before Ready. While the connection
     * is not Ready no resync can run, so the call goes ahead and fails as it would have.
     */
    private suspend fun awaitReattached() {
        if (peer.state.value != ConnectionState.Ready) return
        synchronized(lock) { reattached }.await()
    }

    private fun requestInput(request: RpcFrame.ServerRequest) =
        ChatInput.Request(request, clock(), approvalTimeoutSeconds)

    /**
     * Hermes does not send the approval timeout with the request; `approvals.timeout` of its config
     * is what it waits for. Only that value is read, the rest of the config is dropped. Anything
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

    internal fun feed(input: ChatInput) {
        synchronized(lock) { _state.value = reduce(_state.value, input) }
    }

    private fun onEvent(event: RpcFrame.Event) {
        synchronized(lock) {
            heldEvents?.let { it += event; return }
            if (_state.value.liveSessionId != null) feed(ChatInput.Event(event))
        }
    }

    /**
     * Replaces the chat with the session in a `session.resume` / `session.create` result. The
     * result's `last_sequence` is the last event the snapshot contains, so events up to it are
     * dropped as already shown; its `revision` and `execution_generation` are the session's fences.
     */
    private fun adopt(result: JsonObject, requestedStoredId: String?) {
        val messages = (result["messages"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        val running = (result["running"] as? JsonPrimitive)?.booleanOrNull ?: false
        synchronized(lock) {
            _state.value = reduce(
                ChatState(
                    liveSessionId = result.string("session_id"),
                    storedSessionId = result.string("stored_session_id") ?: requestedStoredId,
                    lastSeq = result.long("last_sequence") ?: 0,
                    options = optionsIn(result),
                ),
                ChatInput.Transcript(messages, running),
            )
            revision = result.long("revision") ?: 0
            executionGeneration = result.long("execution_generation") ?: 0
        }
        // Not settled: the chat was rebuilt from this result, and a request that arrived since must keep its card.
        feedOpenRequests(result)
    }

    private fun optionsIn(result: JsonObject): SessionOptions? =
        (result["info"] as? JsonObject)?.let(::sessionOptionsFrom)

    /**
     * Adds a card for each request in the result's `open_requests`. Only open_requests are
     * replayed: they carry the srq id an answer must target. session.resume's pending_approval
     * cannot be answered by a response frame.
     */
    private fun feedOpenRequests(result: JsonObject) {
        val open = result["open_requests"] as? JsonArray ?: return
        for (element in open) {
            val request = element as? JsonObject ?: continue
            val id = request.string("id") ?: continue
            feed(requestInput(
                RpcFrame.ServerRequest(
                    id = id,
                    method = request.string("method") ?: continue,
                    params = request["params"] as? JsonObject ?: JsonObject(emptyMap()),
                ),
            ))
        }
    }

    /**
     * After a dropped socket the chat may have missed events, and Hermes replays none: the session
     * is resumed by its stored id, which replaces the chat with Hermes' snapshot. Live events that
     * arrive meanwhile are applied after it, those the snapshot already contains being dropped by
     * their sequence number.
     */
    private suspend fun resyncAfterDrop() {
        val stored: String
        synchronized(lock) {
            if (_state.value.liveSessionId == null) return
            stored = _state.value.storedSessionId ?: return
            heldEvents = mutableListOf()
        }
        var complete = false
        try {
            try {
                open(stored)
                log.log("resync: resumed")
                complete = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: RpcException) {
                log.log("resync: resume refused (${e.error.code} ${e.error.message})")
            } catch (e: Exception) {
                // Dropped again or an unusable answer; the next return to Ready resumes again.
                log.log("resync: incomplete (${e.javaClass.simpleName})")
            }
        } finally {
            // An unfinished resync discards what it held: the chat it would apply to is out of date.
            synchronized(lock) {
                val held = heldEvents.also { heldEvents = null }
                if (complete) held?.forEach { feed(ChatInput.Event(it)) }
            }
        }
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private fun JsonObject.long(key: String): Long? =
        (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull

    private val ApprovalChoice.label: String
        get() = when (this) {
            ApprovalChoice.ONCE -> "Allowed once"
            ApprovalChoice.SESSION -> "Allowed for this session"
            ApprovalChoice.ALWAYS -> "Always allowed"
            ApprovalChoice.DENY -> "Denied"
        }
}
