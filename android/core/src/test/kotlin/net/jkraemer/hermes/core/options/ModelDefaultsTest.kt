package net.jkraemer.hermes.core.options

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.IOException

class ModelDefaultsTest {
    private val server = MockWebServer()
    private lateinit var defaults: ModelDefaults

    @Before
    fun setUp() {
        server.start()
        defaults = ModelDefaults(server.url("/"), OkHttpClient())
    }

    @After
    fun tearDown() = server.shutdown()

    @Test
    fun setMainPostsTheMainAssignment() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"ok":true,"scope":"main","provider":"p","model":"m"}"""))

        defaults.setMain(ModelRef(provider = "p", model = "m"), confirmed = true)

        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/model/set", request.requestUrl!!.encodedPath)
        assertEquals(
            Json.parseToJsonElement("""{"scope":"main","provider":"p","model":"m","confirm_expensive_model":true}"""),
            Json.parseToJsonElement(request.body.readUtf8()),
        )
    }

    @Test
    fun anUnconfirmedModelIsLeftToHermesPriceCheck() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"ok":true}"""))

        defaults.setMain(ModelRef(provider = "p", model = "m"), confirmed = false)

        assertEquals(
            Json.parseToJsonElement("""{"scope":"main","provider":"p","model":"m"}"""),
            Json.parseToJsonElement(server.takeRequest().body.readUtf8()),
        )
    }

    @Test
    fun aConfirmationRequiredAnswerIsReported() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"ok":false,"confirm_required":true,"confirm_message":"costly"}"""))

        try {
            defaults.setMain(ModelRef(provider = "p", model = "m"), confirmed = false)
            fail("expected ConfirmationRequiredException")
        } catch (e: ConfirmationRequiredException) {
            assertEquals("costly", e.message)
        }
    }

    @Test
    fun aRefusalThrows() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"ok":false}"""))

        try {
            defaults.setMain(ModelRef(provider = "p", model = "m"), confirmed = true)
            fail("expected IOException")
        } catch (e: IOException) {
            assertEquals("Hermes did not set the default model", e.message)
        }
    }
}
