package net.jkraemer.hermes.core.rpc

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/**
 * [reason] is the machine-readable cause Hermes sends in the error's `data`, such as `SESSION_NOT_OWNED`; [data] is
 * that object whole, as some refusals carry more (a revision conflict, the session's current fences).
 */
data class RpcError(val code: Int, val message: String, val reason: String? = null, val data: JsonObject? = null)

class RpcException(val error: RpcError) : Exception(error.message)

/** Hermes' reason for a request refused because another Hermes process (a terminal, Desktop) owns the chat. */
const val SESSION_NOT_OWNED = "SESSION_NOT_OWNED"

/**
 * What to tell the user about this failure. For an ownership refusal that is the first line of Hermes' message,
 * its plain sentence; the second line holds details for logs (process, surface). Anything else keeps its message.
 */
fun Throwable.userMessage(): String? =
    if (this is RpcException && error.reason == SESSION_NOT_OWNED) error.message.lineSequence().first() else message

sealed interface RpcFrame {
    data class Response(val id: Long, val result: JsonElement?, val error: RpcError?) : RpcFrame

    /** [payload] is an empty object when the server sent none. */
    data class Event(val type: String, val sessionId: String?, val seq: Long?, val payload: JsonObject) : RpcFrame
}

private fun JsonElement?.asString(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

/**
 * Returns null for anything that is not a frame this client understands; never throws. Server
 * requests (`sudo`, `secret`, …) are among them: Hermes sends them to every viewer of a session and
 * the first answer settles them, so the app leaves them to a client that can answer.
 */
fun parseFrame(line: String): RpcFrame? {
    val root = try {
        Json.parseToJsonElement(line) as? JsonObject
    } catch (e: Exception) {
        null
    } ?: return null
    val id = root["id"] as? JsonPrimitive
    val method = root["method"].asString()
    val params = root["params"] as? JsonObject
    return when {
        method == "event" -> {
            if (params == null) return null
            val type = params["type"].asString() ?: return null
            RpcFrame.Event(
                type = type,
                // Hermes sends "" for an event that belongs to no session.
                sessionId = params["session_id"].asString()?.takeIf { it.isNotEmpty() },
                seq = (params["seq"] as? JsonPrimitive)?.longOrNull,
                payload = params["payload"] as? JsonObject ?: JsonObject(emptyMap()),
            )
        }
        method == null && id != null && !id.isString -> {
            val responseId = id.longOrNull ?: return null
            val error = (root["error"] as? JsonObject)?.let {
                val data = it["data"] as? JsonObject
                RpcError(
                    (it["code"] as? JsonPrimitive)?.intOrNull ?: return null,
                    it["message"].asString().orEmpty(),
                    data?.get("reason").asString(),
                    data,
                )
            }
            RpcFrame.Response(responseId, root["result"], error)
        }
        else -> null
    }
}
