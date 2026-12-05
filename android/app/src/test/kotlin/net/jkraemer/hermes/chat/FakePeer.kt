package net.jkraemer.hermes.chat

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import net.jkraemer.hermes.core.chat.RpcPeer
import net.jkraemer.hermes.core.options.ModelDefaults
import net.jkraemer.hermes.core.rpc.ConnectionState
import net.jkraemer.hermes.core.rpc.RpcError
import net.jkraemer.hermes.core.rpc.RpcException
import net.jkraemer.hermes.core.rpc.RpcFrame
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.util.concurrent.CopyOnWriteArrayList

internal fun obj(json: String) = Json.parseToJsonElement(json) as JsonObject

/** Model defaults for a chat whose tests never type `/model --global`; a request would fail to connect. */
internal fun unusedModelDefaults() = ModelDefaults("http://hermes.test/".toHttpUrl(), OkHttpClient())

/** A Hermes connection with scripted answers; events are pushed by the test. */
internal class FakePeer : RpcPeer {
    override val state = MutableStateFlow<ConnectionState>(ConnectionState.Ready)
    override val events = MutableSharedFlow<RpcFrame.Event>(extraBufferCapacity = 64)

    val calls = CopyOnWriteArrayList<Pair<String, JsonObject>>()
    /** When set, opening a session waits for it. */
    var openGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    var failing = emptySet<String>()
    /** Methods Hermes answers with an error response. */
    var refusing = emptySet<String>()
    /** What Hermes answers the [refusing] methods with. */
    var refusal = RpcError(4007, "session not found")
    /** Answers by method, instead of the empty object. */
    val results = mutableMapOf<String, String>()
    /** When set, loading the command catalogue waits for it. */
    var catalogGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    var resume = """{"session_id":"live1","stored_session_id":"stored1","messages":[],"running":false,"open_requests":[]}"""

    override suspend fun call(method: String, params: JsonObject, timeoutMs: Long): JsonElement {
        calls += method to params
        if (method == "session.resume" || method == "session.create") openGate?.await()
        if (method == "commands.catalog") catalogGate?.await()
        if (method in failing) throw java.io.IOException("socket closed")
        if (method in refusing) throw RpcException(refusal)
        return Json.parseToJsonElement(
            results[method] ?: when (method) {
                "commands.catalog" -> COMMANDS_CATALOG
                "session.resume", "session.create" -> resume
                else -> "{}"
            },
        )
    }

    fun event(type: String, payload: String = "{}", seq: Long? = null) {
        events.tryEmit(RpcFrame.Event(type, "live1", seq, obj(payload)))
    }
}

/** What Hermes offers: a few session commands, one that only prefills, and a skill. */
internal const val COMMANDS_CATALOG = """
    {
      "pairs": [["/arxiv", "Search arXiv"]],
      "canon": {
        "/title": "/title", "/compress": "/compress", "/new": "/new", "/model": "/model",
        "/context": "/context", "/personality": "/personality"
      },
      "categories": [
        {"name": "Session", "pairs": [
          ["/title", "Set a title (usage: /title [name])"],
          ["/compress", "Compress the context"],
          ["/new", "Start a new chat"],
          ["/context", "Show the context size"]
        ]}
      ],
      "skills": {"/arxiv": {"usage": 1, "origin": "bundled"}}
    }
"""
