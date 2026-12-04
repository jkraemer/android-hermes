package net.jkraemer.hermes.core.options

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import java.util.concurrent.CopyOnWriteArrayList

/** A real [defaults] whose requests never leave the test: each body is recorded and answered with [answer]. */
internal class RecordingModelDefaults(answer: String = """{"ok":true}""") {
    val bodies: MutableList<JsonObject> = CopyOnWriteArrayList()

    val defaults = ModelDefaults(
        "http://hermes.test/".toHttpUrl(),
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            bodies += Json.parseToJsonElement(Buffer().also { request.body!!.writeTo(it) }.readUtf8()).jsonObject
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(answer.toResponseBody("application/json".toMediaType())).build()
        }.build(),
    )

    /** The models [defaults] was asked to make Hermes' main model, in order. */
    fun mains(): List<ModelRef> = bodies.map { ModelRef(provider = it.text("provider"), model = it.text("model")) }

    private fun JsonObject.text(key: String) = (this[key] as JsonPrimitive).content
}
