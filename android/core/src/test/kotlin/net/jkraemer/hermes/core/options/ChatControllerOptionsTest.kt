package net.jkraemer.hermes.core.options

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import net.jkraemer.hermes.core.chat.ChatController
import net.jkraemer.hermes.core.chat.FakePeer
import net.jkraemer.hermes.core.chat.obj
import net.jkraemer.hermes.core.rpc.ConnectionState
import net.jkraemer.hermes.core.rpc.RpcError
import net.jkraemer.hermes.core.rpc.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.Instant

private val NOW = Instant.parse("2026-01-01T00:00:00Z")

private const val INFO = """{"model":"a","provider":"p","reasoning_effort":"","fast":false,"yolo":false}"""

private fun resume(info: String = INFO) =
    """{"session_id":"live1","stored_session_id":"stored1","messages":[],"running":false,"open_requests":[],"info":$info}"""

private val BASE = SessionOptions("a", "p", "", fast = false, yolo = false)

@OptIn(ExperimentalCoroutinesApi::class)
class ChatControllerOptionsTest {
    /** A chat resumed on [info]; [configSet] answers every `config.set` call. */
    private fun test(
        info: String = INFO,
        configSet: String = """{"key":"x","value":"x"}""",
        block: suspend (FakePeer, ChatController) -> Unit,
    ) = runTest(UnconfinedTestDispatcher()) {
        val peer = FakePeer()
        peer.on("session.resume", resume(info))
        peer.on("config.set", configSet)
        val chat = ChatController(peer, backgroundScope) { NOW }
        chat.open("stored1")
        block(peer, chat)
    }

    private fun FakePeer.configCalls() = calls.filter { it.first == "config.set" }.map { it.second }

    private fun options(chat: ChatController) = chat.state.value.options

    @Test
    fun optionsFollowSessionInfo() = test { peer, chat ->
        assertEquals(BASE, options(chat))

        peer.event("session.info", """{"model":"b","provider":"p","reasoning_effort":"low","fast":true,"yolo":false}""", seq = 1)
        assertEquals(SessionOptions("b", "p", "low", fast = true, yolo = false), options(chat))

        peer.event("session.info", """{"model":"other"}""", seq = 2, session = "live2")
        assertEquals("b", options(chat)?.model)
    }

    @Test
    fun lazyInfoLeavesOptionsAsTheyWere() = test { peer, chat ->
        peer.event("session.info", """{"lazy":true}""", seq = 1)

        assertEquals(BASE, options(chat))
    }

    private fun FakePeer.mutations() = calls.filter { it.first == "session.mutate" }.map { it.second }

    /** A mutation's params without its `request_id`, which is fresh per call; asserts that it has one. */
    private fun JsonObject.withoutRequestId(): JsonObject {
        assertTrue("no request_id: $this", (this["request_id"] as? JsonPrimitive)?.content.orEmpty().isNotEmpty())
        return JsonObject(this - "request_id")
    }

    private fun conflict(reason: String, revision: Long, generation: Long) = RpcException(
        RpcError(4001, "stale", reason, obj("""{"reason":"$reason","revision":$revision,"execution_generation":$generation}""")),
    )

    @Test
    fun pickIsASessionMutation() = test { peer, chat ->
        peer.on("session.mutate", """{"revision":3,"execution_generation":2,"operation":"model","model":"m","provider":"p2"}""")

        val switch = chat.switchModel(ModelRef(provider = "p2", model = "m"))

        assertEquals(ModelSwitch.Applied(null, "m", "session"), switch)
        assertEquals(
            listOf(obj("""{"session_id":"live1","expected_revision":0,"expected_generation":0,"operation":"model","payload":{"model":"m","provider":"p2"}}""")),
            peer.mutations().map { it.withoutRequestId() },
        )
        assertTrue(peer.configCalls().isEmpty())
        assertEquals(3L, chat.revision)
        assertEquals(2L, chat.executionGeneration)
        assertEquals(BASE.copy(model = "m", provider = "p2"), options(chat))
    }

    /** Turns move the fences without a mutation; Hermes tells viewers the new ones in `session.info`. */
    @Test
    fun aPickAfterATurnIsFencedByWhatSessionInfoSaid() = test { peer, chat ->
        peer.on("session.mutate", """{"revision":4,"execution_generation":3,"model":"m","provider":"p"}""")

        peer.event("session.info", """{"stored_session_id":"live1","pending":[],"running":false,"execution_generation":3,"revision":3}""", seq = 1)
        chat.switchModel(ModelRef(provider = "p", model = "m"))

        assertEquals(listOf(3L, 3L), peer.mutations().single().let { listOf(it.long("expected_revision"), it.long("expected_generation")) })
    }

    @Test
    fun sessionUpdatedTellsTheFencesToo() = test { peer, chat ->
        peer.event("session.updated", """{"revision":7,"execution_generation":2,"operation":"model","model":"m"}""", seq = 1)

        assertEquals(listOf(7L, 2L), listOf(chat.revision, chat.executionGeneration))
    }

    @Test
    fun fencesOfAnotherSessionOrAnOldEventAreNotTaken() = test { peer, chat ->
        peer.event("session.info", """{"revision":3,"execution_generation":1}""", seq = 5)
        peer.event("session.info", """{"revision":9,"execution_generation":9}""", seq = 6, session = "live2")
        peer.event("session.info", """{"revision":8,"execution_generation":8}""", seq = 4)
        peer.event("session.info", """{"revision":8}""", seq = 7)

        assertEquals(listOf(3L, 1L), listOf(chat.revision, chat.executionGeneration))
    }

    @Test
    fun switchModelReportsTheWarning() = test { peer, chat ->
        peer.on("session.mutate", """{"revision":1,"execution_generation":0,"model":"gpt-5","provider":"openrouter","warning":"no pricing"}""")

        assertEquals(ModelSwitch.Applied("no pricing", "gpt-5", "session"), chat.switchModel(ModelRef("openrouter", "gpt-5")))
    }

    @Test
    fun conflictRetriesOnceWithTheFreshFences() = test { peer, chat ->
        var attempts = 0
        peer.on("session.mutate") {
            if (++attempts == 1) throw conflict("revision_conflict", 4, 2)
            obj("""{"revision":5,"execution_generation":2,"model":"m","provider":"p"}""")
        }

        assertEquals(ModelSwitch.Applied(null, "m", "session"), chat.switchModel(ModelRef(provider = "p", model = "m")))

        val (first, second) = peer.mutations()
        assertEquals(listOf(0L, 0L), listOf(first.long("expected_revision"), first.long("expected_generation")))
        assertEquals(listOf(4L, 2L), listOf(second.long("expected_revision"), second.long("expected_generation")))
        assertNotEquals(first["request_id"], second["request_id"])
        assertEquals(5L, chat.revision)

        peer.on("session.mutate") { throw conflict("revision_conflict", 7, 3) }
        try {
            chat.switchModel(ModelRef(provider = "p", model = "n"))
            fail("expected RpcException")
        } catch (e: RpcException) {
            assertEquals("revision_conflict", e.error.reason)
        }
        assertEquals(4, peer.mutations().size)
        assertEquals("m", options(chat)?.model)
    }

    @Test
    fun staleGenerationRetriesToo() = test { peer, chat ->
        var attempts = 0
        peer.on("session.mutate") {
            if (++attempts == 1) throw conflict("stale_generation", 0, 1)
            obj("""{"revision":1,"execution_generation":1,"model":"m","provider":"p"}""")
        }

        chat.switchModel(ModelRef(provider = "p", model = "m"))

        assertEquals(1L, peer.mutations().last().long("expected_generation"))
    }

    @Test
    fun otherRefusalsAreNotRetried() = test { peer, chat ->
        peer.on("session.mutate") { throw RpcException(RpcError(4001, "bad", "invalid_params")) }

        try {
            chat.switchModel(ModelRef(provider = "p", model = "m"))
            fail("expected RpcException")
        } catch (e: RpcException) {
            assertEquals("invalid_params", e.error.reason)
        }
        assertEquals(1, peer.mutations().size)
    }

    @Test
    fun expensivePickAsksAndRetriesWithTheToken() = test { peer, chat ->
        peer.on(
            "session.mutate",
            """{"session_id":"live1","operation":"model","status":"confirmation_required","confirm_required":true,"confirm":"tok",
                "confirm_message":"costly","target_model":"m","target_provider":"p"}""",
        )

        val switch = chat.switchModel(ModelRef(provider = "p", model = "m"))

        assertEquals(ModelSwitch.NeedsConfirmation("costly", confirm = "tok"), switch)
        assertEquals(BASE, options(chat))

        peer.on("session.mutate", """{"revision":1,"execution_generation":0,"model":"m","provider":"p"}""")
        assertEquals(ModelSwitch.Applied(null, "m", "session"), chat.switchModel(ModelRef(provider = "p", model = "m"), confirm = "tok"))
        assertEquals(obj("""{"model":"m","provider":"p","confirm":"tok"}"""), peer.mutations().last()["payload"])
    }

    @Test
    fun busySessionDefersThePick() = test { peer, chat ->
        peer.on("session.mutate", """{"session_id":"live1","operation":"model","status":"deferred","model":"m","revision":0,"execution_generation":0}""")

        val switch = chat.switchModel(ModelRef(provider = "p", model = "m"))

        assertEquals(ModelSwitch.Deferred(null, "m"), switch)
        assertEquals("m", options(chat)?.model)
    }

    @Test
    fun aResultWithoutAModelLeavesTheModelShown() = test { peer, chat ->
        peer.on("session.mutate", """{"revision":1,"execution_generation":0}""")

        chat.switchModel(ModelRef(provider = "p2", model = "m"))

        assertEquals("a", options(chat)?.model)
    }

    @Test
    fun aResultWithoutAProviderShowsThePickedOne() = test { peer, chat ->
        peer.on("session.mutate", """{"revision":1,"execution_generation":0,"model":"m"}""")

        chat.switchModel(ModelRef(provider = "p2", model = "m"))

        assertEquals(BASE.copy(model = "m", provider = "p2"), options(chat))
    }

    @Test
    fun aDeferredPickTakesTheFencesItReports() = test { peer, chat ->
        peer.on("session.mutate", """{"status":"deferred","model":"m","revision":4,"execution_generation":3}""")

        chat.switchModel(ModelRef(provider = "p", model = "m"))

        assertEquals(4L, chat.revision)
        assertEquals(3L, chat.executionGeneration)
    }

    @Test
    fun reasoningFastYoloParams() = test { peer, chat ->
        // Each answer differs from what was asked wherever it can, so the options must come from the answer.
        peer.on("config.set", """{"key":"reasoning","value":"medium"}""")
        chat.setReasoning("high")
        peer.on("config.set", """{"key":"fast","value":"ultrafast"}""")
        chat.setFast(true)
        peer.on("config.set", """{"key":"yolo","value":"1","scope":"session"}""")
        chat.setYolo(true)

        assertEquals(
            listOf(
                obj("""{"key":"reasoning","session_id":"live1","value":"high"}"""),
                obj("""{"key":"fast","session_id":"live1","value":"fast"}"""),
                obj("""{"key":"yolo","session_id":"live1","value":"1"}"""),
            ),
            peer.configCalls(),
        )
        assertEquals(BASE.copy(reasoning = "medium", fast = true, yolo = true), options(chat))

        peer.on("config.set", """{"key":"fast","value":"normal"}""")
        chat.setFast(false)
        peer.on("config.set", """{"key":"yolo","value":"0","scope":"session"}""")
        chat.setYolo(false)
        assertEquals(
            listOf(
                obj("""{"key":"fast","session_id":"live1","value":"normal"}"""),
                obj("""{"key":"yolo","session_id":"live1","value":"0"}"""),
            ),
            peer.configCalls().takeLast(2),
        )
        assertEquals(BASE.copy(reasoning = "medium"), options(chat))
    }

    @Test
    fun refusedOptionChangeLeavesOptionsUnchanged() = test { peer, chat ->
        peer.on("config.set") { throw RpcException(RpcError(4001, "stale session")) }

        try {
            chat.setYolo(true)
            fail("expected RpcException")
        } catch (e: RpcException) {
            assertEquals(4001, e.error.code)
        }
        assertEquals(BASE, options(chat))
    }

    @Test
    fun displayWordsAreRejected() = test { peer, chat ->
        try {
            chat.setReasoning("show")
            fail("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
        }
        assertTrue(peer.configCalls().isEmpty())
    }

    @Test
    fun typedModelSwitchesTheSessionOnly() = test { peer, chat ->
        val defaults = RecordingModelDefaults()
        peer.on("session.mutate", """{"revision":1,"execution_generation":0,"model":"gpt-5","provider":"openai"}""")

        assertEquals(ModelSwitch.Applied(null, "gpt-5", "session"), chat.runModelCommand("gpt-5 --provider openai --session", defaults.defaults))
        assertEquals(ModelSwitch.Applied(null, "gpt-5", "session"), chat.runModelCommand("gpt-5", defaults.defaults))

        assertEquals(
            listOf(obj("""{"model":"gpt-5","provider":"openai"}"""), obj("""{"model":"gpt-5"}""")),
            peer.mutations().map { it["payload"] },
        )
        assertEquals(BASE.copy(model = "gpt-5", provider = "openai"), options(chat))
        assertTrue(defaults.mains().isEmpty())
    }

    @Test
    fun typedGlobalModelWithoutProviderSetsTheResolvedOne() = test { peer, chat ->
        val defaults = RecordingModelDefaults()
        peer.on("session.mutate", """{"revision":1,"execution_generation":0,"model":"gpt-5","provider":"openai"}""")

        assertEquals(ModelSwitch.Applied(null, "gpt-5", "global"), chat.runModelCommand("gpt-5 --global", defaults.defaults))

        assertEquals(obj("""{"model":"gpt-5"}"""), peer.mutations().single()["payload"])
        assertEquals(listOf(ModelRef(provider = "openai", model = "gpt-5")), defaults.mains())
    }

    @Test
    fun typedModelConfirmation() = test { peer, chat ->
        val defaults = RecordingModelDefaults()
        peer.on("session.mutate", """{"status":"confirmation_required","confirm_required":true,"confirm":"tok","confirm_message":"costly"}""")

        assertEquals(ModelSwitch.NeedsConfirmation("costly", confirm = "tok"), chat.runModelCommand("gpt-5 --global", defaults.defaults))
        assertTrue(defaults.mains().isEmpty())

        peer.on("session.mutate", """{"revision":1,"execution_generation":0,"model":"gpt-5","provider":"openai"}""")
        chat.runModelCommand("gpt-5 --global", defaults.defaults, confirm = "tok")

        assertEquals(
            listOf(obj("""{"model":"gpt-5"}"""), obj("""{"model":"gpt-5","confirm":"tok"}""")),
            peer.mutations().map { it["payload"] },
        )
        assertEquals(listOf(ModelRef(provider = "openai", model = "gpt-5")), defaults.mains())
    }

    @Test
    fun typedModelNeedsAModel() = test { peer, chat ->
        try {
            chat.runModelCommand("--provider openai --global", RecordingModelDefaults().defaults)
            fail("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
        }
        assertTrue(peer.mutations().isEmpty())
    }

    @Test
    fun typedReasoningScopes() = test(configSet = """{"value":"high"}""") { peer, chat ->
        assertEquals(OptionChange("high", true), chat.runOptionCommand("reasoning", "high --global"))
        assertEquals(OptionChange("high", false), chat.runOptionCommand("reasoning", "high"))

        assertEquals(
            listOf(
                obj("""{"key":"reasoning","session_id":"live1","value":"high","scope":"global"}"""),
                obj("""{"key":"reasoning","session_id":"live1","value":"high"}"""),
            ),
            peer.configCalls(),
        )
        assertEquals("high", options(chat)?.reasoning)
    }

    @Test
    fun typedReasoningDisplayWordLeavesTheLevel() = test(configSet = """{"value":"show"}""") { _, chat ->
        assertEquals(OptionChange("show", false), chat.runOptionCommand("reasoning", "show"))

        assertEquals(BASE, options(chat))
    }

    @Test
    fun typedYoloGlobal() = test(configSet = """{"value":"1","scope":"global"}""") { peer, chat ->
        chat.runOptionCommand("yolo", "on --global")

        assertEquals(listOf(obj("""{"key":"yolo","session_id":"live1","value":"on","scope":"global"}""")), peer.configCalls())
        assertEquals(true, options(chat)?.yolo)
    }

    @Test
    fun typedFastGlobalWritesDefaultThenSession() = test(configSet = """{"value":"fast"}""") { peer, chat ->
        chat.runOptionCommand("fast", "on --global")
        chat.runOptionCommand("fast", "on")

        assertEquals(
            listOf(
                obj("""{"key":"fast","value":"on"}"""),
                obj("""{"key":"fast","session_id":"live1","value":"on"}"""),
                obj("""{"key":"fast","session_id":"live1","value":"on"}"""),
            ),
            peer.configCalls(),
        )
        assertEquals(true, options(chat)?.fast)
    }

    private fun dropAndReturn(peer: FakePeer) {
        peer.state.value = ConnectionState.Connecting
        peer.state.value = ConnectionState.Ready
    }

    @Test
    fun reattachTakesOptionsFromTheResumeInfo() = test { peer, chat ->
        peer.on("session.resume", resume("""{"model":"c","provider":"p"}"""))

        dropAndReturn(peer)

        assertEquals("c", options(chat)?.model)
    }

    @Test
    fun reopenTakesWhateverTheInfoSays() = test(configSet = """{"key":"yolo","value":"1","scope":"session"}""") { peer, chat ->
        chat.setYolo(true)
        peer.on("session.resume", resume("""{"lazy":true,"model":"a","provider":"p"}"""))

        dropAndReturn(peer)

        assertEquals(BASE, options(chat))
    }

    @Test
    fun globalYoloOnMarksApprovalsOff() = test(configSet = """{"value":"1","scope":"global"}""") { _, chat ->
        chat.runOptionCommand("yolo", "on --global")
        assertEquals(BASE.copy(yolo = true, approvalsOff = true), options(chat))
    }

    @Test
    fun globalYoloOffClearsApprovalsOff() = test(info = """{"model":"a","provider":"p","reasoning_effort":"","fast":false,"yolo":true,"approval_mode":"off"}""") { peer, chat ->
        peer.on("config.set", """{"value":"0","scope":"global"}""")
        chat.runOptionCommand("yolo", "off --global")
        assertEquals(BASE, options(chat))
    }

    @Test
    fun sessionYoloLeavesApprovalsAlone() = test(configSet = """{"value":"1","scope":"session"}""") { _, chat ->
        chat.runOptionCommand("yolo", "on")
        assertEquals(BASE.copy(yolo = true), options(chat))
    }

    @Test
    fun yoloStaysOnWhileApprovalsAreOff() = test(info = """{"model":"a","provider":"p","reasoning_effort":"","fast":false,"yolo":true,"approval_mode":"off"}""") { peer, chat ->
        peer.on("config.set", """{"key":"yolo","value":"0","scope":"session"}""")
        chat.setYolo(false)
        assertEquals(true, options(chat)?.yolo)

        chat.runOptionCommand("yolo", "off")
        assertEquals(true, options(chat)?.yolo)
    }

    @Test
    fun yoloTurnsOffWhenApprovalsAreNotOff() = test(info = """{"model":"a","provider":"p","reasoning_effort":"","fast":false,"yolo":true,"approval_mode":"manual"}""") { peer, chat ->
        peer.on("config.set", """{"key":"yolo","value":"0","scope":"session"}""")
        chat.setYolo(false)

        assertEquals(false, options(chat)?.yolo)
    }

    private fun JsonObject.long(key: String) = (this[key] as? JsonPrimitive)?.longOrNull
}
