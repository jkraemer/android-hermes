package net.jkraemer.hermes.core.options

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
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
     * Makes [ref] Hermes' main model. It skips Hermes' expensive-model check: the app sets a default only after the
     * session switched to the same model, which passed that check or was confirmed by the user. A refusal throws
     * an [IOException] with Hermes' reason.
     */
    suspend fun setMain(ref: ModelRef) = withContext(Dispatchers.IO) {
        val body = buildJsonObject {
            put("scope", "main")
            put("provider", ref.provider)
            put("model", ref.model)
            put("confirm_expensive_model", true)
        }.toString()
        val url = baseUrl.newBuilder().addPathSegments("api/model/set").build()
        val answer = Json.parseToJsonElement(client.bodyOf(Request.Builder().url(url).post(body.toRequestBody(jsonMediaType)).build())).jsonObject
        if ((answer["ok"] as? JsonPrimitive)?.booleanOrNull != true) {
            throw IOException((answer["confirm_message"] as? JsonPrimitive)?.contentOrNull ?: "Hermes did not set the default model")
        }
    }
}
