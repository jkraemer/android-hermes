package net.jkraemer.hermes.core.chat

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import net.jkraemer.hermes.core.commands.CommandOutcome
import net.jkraemer.hermes.core.commands.commandCatalogFrom
import net.jkraemer.hermes.core.commands.parseSlashCommand
import net.jkraemer.hermes.core.commands.runCommand
import net.jkraemer.hermes.core.options.ModelRef
import net.jkraemer.hermes.core.options.RecordingModelDefaults
import net.jkraemer.hermes.core.options.runModelCommand
import net.jkraemer.hermes.core.rpc.RpcError
import net.jkraemer.hermes.core.rpc.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

private val NOW = Instant.parse("2026-01-01T00:00:00Z")

private const val SESSION = """{"session_id":"live1","stored_session_id":"stored1","messages":[],"running":false,"open_requests":[],
    "info":{"model":"a","provider":"p","reasoning_effort":"","fast":false,"yolo":false}}"""

private val CATALOG = commandCatalogFrom(
    obj(
        """
        {
          "canon": {
            "/title": "/title", "/new": "/new", "/reset": "/new", "/stop": "/stop", "/context": "/context",
            "/compress": "/compress", "/model": "/model", "/reasoning": "/reasoning", "/fast": "/fast", "/yolo": "/yolo",
            "/undo": "/undo", "/loop": "/loop", "/a": "/a", "/b": "/b"
          },
          "skills": {"/arxiv": {"usage": 1, "origin": "bundled"}}
        }
        """.trimIndent(),
    ),
)

@OptIn(ExperimentalCoroutinesApi::class)
class ChatControllerCommandsTest {
    private fun test(block: suspend (FakePeer, ChatController) -> Unit) = runTest(UnconfinedTestDispatcher()) {
        val peer = FakePeer()
        peer.on("session.create", SESSION)
        peer.on("prompt.submit", "{}")
        var submissions = 0
        val chat = ChatController(peer, backgroundScope, newSubmissionId = { "s${++submissions}" }) { NOW }
        chat.startNew()
        block(peer, chat)
    }

    private val defaults = RecordingModelDefaults()

    private suspend fun ChatController.run(text: String, defaults: RecordingModelDefaults = this@ChatControllerCommandsTest.defaults) =
        runCommand(parseSlashCommand(text)!!, CATALOG, defaults.defaults)

    private fun FakePeer.methods() = calls.map { it.first }.filter { it != "session.create" }

    private fun ChatController.items() = state.value.items

    private fun refused(code: Int, message: String): suspend (JsonObject) -> Nothing = { throw RpcException(RpcError(code, message)) }

    @Test
    fun titleRunsThroughSlashExec() = test { peer, chat ->
        peer.on("slash.exec", """{"type":"exec","output":"Session title set: hello"}""")
        assertEquals(CommandOutcome.Done, chat.run("/title hello"))
        assertEquals(listOf("slash.exec"), peer.methods())
        assertEquals(obj("""{"session_id":"live1","command":"title hello"}"""), peer.calls.last().second)
        assertEquals(listOf(ChatItem.Notice("Session title set: hello")), chat.items())
    }

    @Test
    fun newAndStopAreLocal() = test { peer, chat ->
        peer.on("session.interrupt", "{}")
        assertEquals(CommandOutcome.NewChat, chat.run("/new"))
        assertEquals(CommandOutcome.NewChat, chat.run("/reset"))
        assertTrue(peer.methods().isEmpty())
        assertEquals(CommandOutcome.Done, chat.run("/stop"))
        assertEquals(listOf("session.interrupt"), peer.methods())
    }

    @Test
    fun bareOptionCommandsOpenTheSheet() = test { peer, chat ->
        for (name in listOf("/model", "/reasoning", "/fast", "/yolo")) assertEquals(name, CommandOutcome.OpenOptions, chat.run(name))
        assertTrue(peer.methods().isEmpty())
    }

    @Test
    fun typedModelRuns() = test { peer, chat ->
        peer.on("session.mutate", """{"revision":1,"execution_generation":0,"model":"gpt-5","provider":"openai"}""")
        assertEquals(CommandOutcome.Done, chat.run("/model gpt-5"))
        assertEquals(obj("""{"model":"gpt-5"}"""), peer.calls.last().second["payload"])
        assertEquals(listOf(ChatItem.Notice("Model: gpt-5 (session)")), chat.items())

        peer.on("session.mutate", """{"status":"deferred","model":"gpt-5","revision":1,"execution_generation":0}""")
        chat.run("/model gpt-5")
        assertEquals(ChatItem.Notice("Model: gpt-5 from the next message"), chat.items().last())
        assertTrue(defaults.mains().isEmpty())
    }

    @Test
    fun typedGlobalModelSetsTheDefaultToo() = test { peer, chat ->
        peer.on("session.mutate", """{"revision":1,"execution_generation":0,"operation":"model","model":"m","provider":"p"}""")

        assertEquals(CommandOutcome.Done, chat.run("/model m --provider p --global"))

        assertEquals(listOf("session.mutate"), peer.methods())
        assertEquals(obj("""{"model":"m","provider":"p"}"""), peer.calls.last().second["payload"])
        assertEquals(listOf(ModelRef(provider = "p", model = "m")), defaults.mains())
        assertEquals(JsonPrimitive(true), defaults.bodies.single()["confirm_expensive_model"])
        assertEquals(listOf(ChatItem.Notice("Model: m (global)")), chat.items())
    }

    @Test
    fun globalPickWithoutAKnownProviderLeavesTheDefault() = test { peer, chat ->
        peer.on("session.mutate", """{"status":"deferred","model":"gpt-5","revision":1,"execution_generation":0}""")

        assertEquals(CommandOutcome.Done, chat.run("/model gpt-5 --global"))

        assertTrue(defaults.mains().isEmpty())
        assertEquals(
            listOf(
                ChatItem.Notice("Model: gpt-5 from the next message"),
                ChatItem.Notice("Default model unchanged: add --provider <name> to set it"),
            ),
            chat.items(),
        )
    }

    @Test
    fun aFailedDefaultShowsTheSessionSwitchFirst() = test { peer, chat ->
        val refusing = RecordingModelDefaults("""{"ok":false}""")
        peer.on("session.mutate", """{"revision":1,"execution_generation":0,"model":"m","provider":"p"}""")

        assertEquals(CommandOutcome.Done, chat.run("/model m --provider p --global", refusing))

        assertEquals(listOf(ModelRef(provider = "p", model = "m")), refusing.mains())
        assertEquals(
            listOf(ChatItem.Notice("Model: m (session)"), ChatItem.Error("Couldn't set the default model: Hermes did not set the default model")),
            chat.items(),
        )
    }

    @Test
    fun deferredGlobalPickLetsHermesCheckThePrice() = test { peer, chat ->
        peer.on("session.mutate", """{"status":"deferred","model":"m","revision":1,"execution_generation":0}""")

        chat.run("/model m --provider p --global")

        assertEquals(listOf(ModelRef(provider = "p", model = "m")), defaults.mains())
        assertTrue("confirm_expensive_model" !in defaults.bodies.single())
        assertEquals(listOf(ChatItem.Notice("Model: m from the next message"), ChatItem.Notice("Default model: m")), chat.items())
    }

    @Test
    fun aConfirmedDeferredGlobalPickSkipsThePriceCheck() = test { peer, chat ->
        peer.on("session.mutate", """{"status":"deferred","model":"m","revision":1,"execution_generation":0}""")

        chat.runModelCommand("m --provider p --global", defaults.defaults, confirm = "tok")

        assertEquals(listOf(ModelRef(provider = "p", model = "m")), defaults.mains())
        assertEquals(JsonPrimitive(true), defaults.bodies.single()["confirm_expensive_model"])
    }

    @Test
    fun aConfirmedPickShowsItsNoticeOnce() = test { peer, chat ->
        peer.on("session.mutate", """{"revision":1,"execution_generation":0,"model":"m","provider":"p"}""")

        chat.runModelCommand("m", defaults.defaults, confirm = "tok")

        assertEquals(listOf(ChatItem.Notice("Model: m (session)")), chat.items())
    }

    @Test
    fun aDefaultNeedingConfirmationIsLeftUnchanged() = test { peer, chat ->
        val asking = RecordingModelDefaults("""{"ok":false,"confirm_required":true,"confirm_message":"costly"}""")
        peer.on("session.mutate", """{"status":"deferred","model":"m","revision":1,"execution_generation":0}""")

        assertEquals(CommandOutcome.Done, chat.run("/model m --provider p --global", asking))

        assertEquals(
            listOf(ChatItem.Notice("Model: m from the next message"), ChatItem.Notice("Default model unchanged: costly")),
            chat.items(),
        )
    }

    @Test
    fun costlyModelAsksForConfirmation() = test { peer, chat ->
        peer.on("session.mutate", """{"status":"confirmation_required","confirm_required":true,"confirm":"tok","confirm_message":"costly"}""")
        assertEquals(CommandOutcome.ConfirmModel("gpt-5 --global", "costly", "tok"), chat.run("/model gpt-5 --global"))
        assertTrue(chat.items().isEmpty())
        assertTrue(defaults.mains().isEmpty())
    }

    @Test
    fun typedOptionsRun() = test { peer, chat ->
        peer.on("config.set") { params ->
            obj("""{"key":"${(params["key"] as kotlinx.serialization.json.JsonPrimitive).content}","value":"${
                mapOf("reasoning" to "high", "yolo" to "1", "fast" to "fast")[(params["key"] as kotlinx.serialization.json.JsonPrimitive).content]
            }"}""")
        }
        chat.run("/reasoning high")
        chat.run("/yolo on --global")
        chat.run("/fast on")
        assertEquals(
            listOf(
                ChatItem.Notice("Reasoning: high"),
                ChatItem.Notice("YOLO: 1 (global default)"),
                ChatItem.Notice("Fast mode: fast"),
            ),
            chat.items(),
        )
    }

    @Test
    fun execOutputBecomesNotice() = test { peer, chat ->
        peer.on("slash.exec", """{"output":"Context: 12k tokens"}""")
        assertEquals(CommandOutcome.Done, chat.run("/context"))
        assertEquals(ChatItem.Notice("Context: 12k tokens"), chat.items().last())
        assertEquals(obj("""{"session_id":"live1","command":"context"}"""), peer.calls.last().second)
    }

    @Test
    fun execCommandCarriesItsArgument() = test { peer, chat ->
        peer.on("slash.exec", """{"output":"ok"}""")
        chat.run("/compress focus on the API")
        assertEquals(obj("""{"session_id":"live1","command":"compress focus on the API"}"""), peer.calls.last().second)
    }

    @Test
    fun warningIsShownAfterOutput() = test { peer, chat ->
        peer.on("slash.exec", """{"output":"x","warning":"y"}""")
        chat.run("/context")
        assertEquals(listOf(ChatItem.Notice("x"), ChatItem.Notice("y")), chat.items())
    }

    @Test
    fun skillFallsBackToDispatch() = test { peer, chat ->
        peer.on("slash.exec", refused(4018, "skill command: use command.dispatch for /arxiv"))
        peer.on("command.dispatch", """{"type":"skill","message":"LONG SKILL PROMPT","display":"/arxiv llm agents","name":"arxiv"}""")
        assertEquals(CommandOutcome.Done, chat.run("/arxiv llm agents"))
        assertEquals(listOf("slash.exec", "command.dispatch", "prompt.submit"), peer.methods())
        assertEquals(obj("""{"session_id":"live1","name":"arxiv","arg":"llm agents"}"""), peer.calls.first { it.first == "command.dispatch" }.second)
        assertEquals(obj("""{"session_id":"live1","text":"LONG SKILL PROMPT","submission_id":"s1"}"""), peer.calls.last().second)
        assertEquals(listOf(ChatItem.User("/arxiv llm agents", displayKind = "skill_invocation")), chat.items())
    }

    @Test
    fun sendDirectiveShowsNoticeAndSubmits() = test { peer, chat ->
        peer.on("slash.exec", """{"type":"send","message":"m","notice":"n"}""")
        chat.run("/context")
        assertEquals(listOf(ChatItem.Notice("n"), ChatItem.User("m")), chat.items())
        assertEquals(obj("""{"session_id":"live1","text":"m","submission_id":"s1"}"""), peer.calls.last().second)
    }

    @Test
    fun sendDirectiveShowsItsDisplayInsteadOfTheMessage() = test { peer, chat ->
        peer.on("slash.exec", """{"type":"send","message":"LONG PROMPT","display":"/context"}""")
        chat.run("/context")
        assertEquals(listOf(ChatItem.User("/context")), chat.items())
        assertEquals(obj("""{"session_id":"live1","text":"LONG PROMPT","submission_id":"s1"}"""), peer.calls.last().second)
    }

    @Test
    fun blankSendDisplayFallsBackToTheMessage() = test { peer, chat ->
        peer.on("slash.exec", """{"type":"send","message":"m","display":"  "}""")
        chat.run("/context")
        assertEquals(listOf(ChatItem.User("m")), chat.items())
    }

    @Test
    fun blankSkillDisplayFallsBackToTheTypedCommand() = test { peer, chat ->
        peer.on("slash.exec", refused(4018, "skill command"))
        peer.on("command.dispatch", """{"type":"skill","message":"LONG SKILL PROMPT","display":" ","name":"arxiv"}""")
        chat.run("/arxiv llm agents")
        assertEquals(listOf(ChatItem.User("/arxiv llm agents", displayKind = "skill_invocation")), chat.items())
    }

    @Test
    fun aliasIsFollowed() = test { peer, chat ->
        peer.on("slash.exec") { params ->
            if ((params["command"] as kotlinx.serialization.json.JsonPrimitive).content == "context please") obj("""{"type":"alias","target":"compress"}""")
            else obj("""{"output":"compressed"}""")
        }
        chat.run("/context please")
        assertEquals(obj("""{"session_id":"live1","command":"compress please"}"""), peer.calls.last().second)
        assertEquals(listOf(ChatItem.Notice("compressed")), chat.items())
    }

    @Test
    fun aliasLoopStopsAfterThreeHops() = test { peer, chat ->
        peer.on("slash.exec", """{"type":"alias","target":"loop"}""")
        assertEquals(CommandOutcome.Done, chat.run("/loop"))
        assertEquals(4, peer.methods().size)
        assertEquals(listOf(ChatItem.Notice("Command alias loop: /loop")), chat.items())
    }

    @Test
    fun prefillIsReturned() = test { peer, chat ->
        peer.on("slash.exec", """{"type":"prefill","message":"last message"}""")
        assertEquals(CommandOutcome.Prefill("last message"), chat.run("/undo"))
    }

    @Test
    fun refusedCommandShowsError() = test { peer, chat ->
        peer.on("slash.exec", refused(4018, "skill command"))
        peer.on("command.dispatch", refused(4009, "session busy — wait"))
        assertEquals(CommandOutcome.Done, chat.run("/arxiv x"))
        assertEquals(ChatItem.Error("session busy — wait"), chat.items().last())
    }

    @Test
    fun failedSkillSubmitShowsOneError() = test { peer, chat ->
        peer.on("slash.exec", refused(4018, "skill command"))
        peer.on("command.dispatch", """{"type":"skill","message":"P","display":"/arxiv x","name":"arxiv"}""")
        peer.on("prompt.submit", refused(4009, "session busy"))
        chat.run("/arxiv x")
        assertEquals(listOf(ChatItem.User("/arxiv x", "skill_invocation", sendFailed = true), ChatItem.Error("session busy")), chat.items())
    }

    @Test
    fun noticesSurviveLaterEvents() = test { peer, chat ->
        peer.on("slash.exec", """{"output":"hello"}""")
        chat.run("/context")
        peer.event("message.delta", """{"text":"hi"}""", seq = 1)
        assertEquals(listOf(ChatItem.Notice("hello"), ChatItem.Assistant("hi", streaming = true)), chat.items())
    }
}
