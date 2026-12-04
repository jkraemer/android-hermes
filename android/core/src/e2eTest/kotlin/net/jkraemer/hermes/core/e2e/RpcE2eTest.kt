package net.jkraemer.hermes.core.e2e

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonPrimitive
import net.jkraemer.hermes.core.rpc.ConnectionState
import net.jkraemer.hermes.core.rpc.RpcConnection
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RpcE2eTest {
    @get:Rule
    val folder = TemporaryFolder()

    private var client: E2eClient? = null

    @After
    fun tearDown() {
        client?.close()
    }

    private suspend fun connect(): RpcConnection =
        E2eClient.connect(folder.newFile()).also { client = it }.rpc

    @Test
    fun connectAndPing() = runBlocking {
        val rpc = connect()

        assertEquals(ConnectionState.Ready, rpc.state.value)
        rpc.call("ping")
        Unit
    }

    @Test
    fun configGetFullCarriesTheApprovalTimeoutOfTheHarnessConfig() = runBlocking {
        val rpc = connect()

        val result = rpc.call("config.get", buildJsonObject { put("key", "full") }).jsonObject

        val timeout = result.getValue("config").jsonObject.getValue("approvals").jsonObject.getValue("timeout").jsonPrimitive
        assertFalse(timeout.isString)
        assertEquals(300.0, timeout.double, 0.0)
    }

    @Test
    fun sessionCreateReturnsIds() = runBlocking {
        val rpc = connect()

        val result = rpc.call("session.create").jsonObject

        assertTrue(result.getValue("session_id").jsonPrimitive.content.isNotEmpty())
        assertTrue(result.getValue("stored_session_id").jsonPrimitive.content.isNotEmpty())
    }

    @Test
    fun resumeAnswersWithTheSnapshotTheAppAttachesFrom() = runBlocking {
        val app = E2eClient.connect(folder.newFile()).also { client = it }
        val chat = app.newChat().also { it.startNew() }
        chat.sendAndAwaitReply("Reply with exactly the word: pong", "pong")

        val result = app.rpc.call("session.resume", buildJsonObject {
            put("session_id", chat.state.value.storedSessionId!!)
        }).jsonObject

        assertTrue("last_sequence: ${result["last_sequence"]}", result.getValue("last_sequence").jsonPrimitive.long > 0)
        assertTrue("prompts: ${result["prompts"]}", result.getValue("prompts") is JsonArray)
        val roles = result.getValue("messages").jsonArray.map { it.jsonObject.getValue("role").jsonPrimitive.content }
        assertTrue("roles: $roles", "user" in roles && "assistant" in roles)
    }

    @Test
    fun reattachKeepsSessionAliveAfterDrop() = runBlocking {
        val app = E2eClient.connect(folder.newFile()).also { client = it }
        val resumed = CompletableDeferred<Unit>()
        val chat = app.newChat { if (it == "resync: resumed") resumed.complete(Unit) }.also { it.startNew() }
        val live = chat.state.value.liveSessionId!!

        app.dropGatewayConnection()
        withTimeout(30_000) { app.rpc.state.first { it == ConnectionState.Connecting } }
        withTimeout(60_000) { app.rpc.state.first { it == ConnectionState.Ready } }
        // Hermes refuses a send on the new connection until the session is resumed on it.
        withTimeout(30_000) { resumed.await() }

        assertEquals("the session must be reattached, not reopened under a new id", live, chat.state.value.liveSessionId)
        chat.sendAndAwaitReply("Reply with exactly the word: pong", "pong")
        Unit
    }
}
