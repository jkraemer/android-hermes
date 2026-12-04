package net.jkraemer.hermes.core.options

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import net.jkraemer.hermes.core.bodyOf
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/** Hermes' default model, the one new sessions start on. [client] must carry the login's session cookies. */
class ModelDefaults(private val baseUrl: HttpUrl, private val client: OkHttpClient) {
    private val jsonMediaType = "application/json".toMediaType()

    /**
     * Makes [ref] Hermes' main model. [confirmed] skips Hermes' expensive-model check, for a model the session switch
     * already passed it with or the user confirmed; otherwise Hermes checks the price, and a model it would ask about
     * throws a [ConfirmationRequiredException] with Hermes' message, the default left as it was. Any other refusal
     * throws an [IOException].
     */
    suspend fun setMain(ref: ModelRef, confirmed: Boolean) = withContext(Dispatchers.IO) {
        val body = buildJsonObject {
            put("scope", "main")
            put("provider", ref.provider)
            put("model", ref.model)
            if (confirmed) put("confirm_expensive_model", true)
        }.toString()
        val url = baseUrl.newBuilder().addPathSegments("api/model/set").build()
        val answer = Json.parseToJsonElement(client.bodyOf(Request.Builder().url(url).post(body.toRequestBody(jsonMediaType)).build())).jsonObject
        if (answer.flag("ok")) return@withContext
        val message = (answer["confirm_message"] as? JsonPrimitive)?.contentOrNull
        if (answer.flag("confirm_required")) throw ConfirmationRequiredException(message.orEmpty())
        throw IOException(message ?: "Hermes did not set the default model")
    }

    private fun JsonObject.flag(key: String) = (this[key] as? JsonPrimitive)?.booleanOrNull == true
}

/** Hermes would set the default model only once the user confirmed it; [message] says why. */
class ConfirmationRequiredException(message: String) : Exception(message)
