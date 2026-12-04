package net.jkraemer.hermes.core.rpc

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RpcFrameTest {
    @Test
    fun parsesResponse() {
        val frame = parseFrame("""{"jsonrpc":"2.0","id":7,"result":{"ok":true}}""")

        assertEquals(RpcFrame.Response(7, buildJsonObject { put("ok", true) }, null), frame)
    }

    @Test
    fun parsesErrorResponse() {
        val frame = parseFrame("""{"jsonrpc":"2.0","id":8,"error":{"code":-32601,"message":"nope"}}""")

        assertEquals(RpcFrame.Response(8, null, RpcError(-32601, "nope")), frame)
    }

    @Test
    fun anErrorKeepsItsReason() {
        val frame = parseFrame(
            """{"jsonrpc":"2.0","id":9,"error":{"code":4090,"message":"This chat is open elsewhere.","data":{"reason":"SESSION_NOT_OWNED"}}}""",
        )
        val data = buildJsonObject { put("reason", "SESSION_NOT_OWNED") }
        assertEquals(RpcFrame.Response(9, null, RpcError(4090, "This chat is open elsewhere.", reason = "SESSION_NOT_OWNED", data = data)), frame)
    }

    @Test
    fun errorKeepsItsData() {
        val frame = parseFrame(
            """{"jsonrpc":"2.0","id":11,"error":{"code":4001,"message":"stale","data":{"reason":"revision_conflict","revision":1,"execution_generation":1}}}""",
        )
        val data = buildJsonObject {
            put("reason", "revision_conflict")
            put("revision", 1)
            put("execution_generation", 1)
        }
        assertEquals(RpcFrame.Response(11, null, RpcError(4001, "stale", reason = "revision_conflict", data = data)), frame)
    }

    @Test
    fun anErrorWithoutDataHasNoReason() {
        val frame = parseFrame("""{"jsonrpc":"2.0","id":10,"error":{"code":5000,"message":"boom","data":"not an object"}}""")
        assertEquals(RpcFrame.Response(10, null, RpcError(5000, "boom")), frame)
    }

    @Test
    fun parsesEventWithSeq() {
        val frame = parseFrame(
            """{"jsonrpc":"2.0","method":"event","params":{"type":"message.delta","session_id":"s1","seq":12,"payload":{"text":"hi"}}}""",
        )

        assertEquals(
            RpcFrame.Event("message.delta", "s1", 12, buildJsonObject { put("text", "hi") }),
            frame,
        )
    }

    @Test
    fun eventWithoutPayloadParses() {
        val frame = parseFrame("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready"}}""")

        assertEquals(RpcFrame.Event("gateway.ready", null, null, JsonObject(emptyMap())), frame)
    }

    @Test
    fun serverRequestIsIgnored() {
        assertNull(parseFrame("""{"jsonrpc":"2.0","id":"srq-0123456789ab","method":"sudo","params":{"session_id":"s1"}}"""))
        // A numeric id does not make a request a response to one of the client's calls.
        assertNull(parseFrame("""{"jsonrpc":"2.0","id":7,"method":"sudo","params":{}}"""))
    }

    @Test
    fun unknownFramesAreIgnored() {
        assertNull(parseFrame("""{"foo":1}"""))
        assertNull(parseFrame("not json"))
        assertNull(parseFrame("""{"jsonrpc":"2.0","method":"event","params":{}}"""))
        assertNull(parseFrame("[1,2]"))
        assertNull(parseFrame(""))
    }

    @Test
    fun blankSessionIdOfGlobalEventParsesAsNull() {
        val frame = parseFrame(
            """{"jsonrpc":"2.0","method":"event","params":{"type":"approval.cancelled","session_id":"","payload":{"request_ids":["r1"]}}}""",
        ) as RpcFrame.Event

        assertNull(frame.sessionId)
    }
}
