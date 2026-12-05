package net.jkraemer.hermes.core.chat

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.jkraemer.hermes.core.options.ModelRef
import net.jkraemer.hermes.core.options.setYolo
import net.jkraemer.hermes.core.options.switchModel
import net.jkraemer.hermes.core.rpc.ConnectionState
import net.jkraemer.hermes.core.rpc.RpcError
import net.jkraemer.hermes.core.rpc.RpcException
import net.jkraemer.hermes.core.rpc.userMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

private val NOW = Instant.parse("2026-01-01T00:00:00Z")

private fun resumeResult(
    messages: String = "[]",
    prompts: String = "[]",
    extra: String = "",
    running: Boolean = false,
) = """{"session_id":"live1","stored_session_id":"stored1","messages":$messages,"running":$running,"prompts":$prompts$extra}"""

/** An approval prompt without `timeout_s`, so its deadline comes from the server's config. */
private const val APPROVAL_PROMPT =
    """{"kind":"approval","prompt_id":"p1","execution_generation":1,"command":"rm x","description":"","choices":["once","deny","session","always"]}"""

private const val CLARIFY_PROMPT =
    """{"kind":"clarify","prompt_id":"c1","execution_generation":1,"question":"Colour?","choices":["red","blue"],"multi_select":true}"""

private const val SINGLE_CLARIFY_PROMPT =
    """{"kind":"clarify","prompt_id":"c1","execution_generation":1,"question":"Colour?","choices":["red","blue"],"multi_select":false}"""

private const val RESOLVED = """{"status":"resolved","prompt_id":"p1"}"""

@OptIn(ExperimentalCoroutinesApi::class)
class ChatControllerTest {
    private val logLines = CopyOnWriteArrayList<String>()

    private fun test(block: suspend kotlinx.coroutines.test.TestScope.(FakePeer, ChatController) -> Unit) =
        runTest(UnconfinedTestDispatcher()) {
            val peer = FakePeer()
            var submissions = 0
            block(peer, ChatController(peer, backgroundScope, log = { logLines += it }, newSubmissionId = { "s${++submissions}" }) { NOW })
        }

    /** Like [test], but [setUp] scripts the peer before the controller sees the connection ready. */
    private fun testWith(setUp: (FakePeer) -> Unit, block: suspend kotlinx.coroutines.test.TestScope.(FakePeer, ChatController) -> Unit) =
        runTest(UnconfinedTestDispatcher()) {
            val peer = FakePeer().also(setUp)
            block(peer, ChatController(peer, backgroundScope) { NOW })
        }

    private fun deadlineAfterApprovalRequest(peer: FakePeer, chat: ChatController, extraParams: String = ""): Instant {
        peer.on("session.create", resumeResult())
        runBlocking { chat.startNew() }
        peer.event("approval.request", """{"kind":"approval","prompt_id":"p1","execution_generation":1,"command":"ls","choices":["once","deny"]$extraParams}""")
        return (chat.state.value.items.single() as ChatItem.Approval).deadline
    }

    private val ChatController.approval get() = state.value.items.single() as ChatItem.Approval
    private val ChatController.clarify get() = state.value.items.single() as ChatItem.Clarify

    @Test fun approvalDeadlineUsesTheServersConfiguredTimeout() = testWith({ peer ->
        peer.on("config.get", """{"config":{"approvals":{"mode":"manual","timeout":120},"other":{"x":1}}}""")
    }) { peer, chat ->
        assertEquals(listOf(obj("""{"key":"full"}""")), peer.configCalls)
        assertEquals(NOW.plusSeconds(120), deadlineAfterApprovalRequest(peer, chat))
    }

    @Test fun approvalTimeoutInTheRequestWinsOverTheConfiguredOne() = testWith({ peer ->
        peer.on("config.get", """{"config":{"approvals":{"timeout":120}}}""")
    }) { peer, chat ->
        assertEquals(NOW.plusSeconds(45), deadlineAfterApprovalRequest(peer, chat, ""","timeout_s":45"""))
    }

    @Test fun approvalTimeoutAcceptsTheEdgesOfTheValidRange() {
        for (seconds in listOf(1L, 86_400L)) {
            testWith({ it.on("config.get", """{"config":{"approvals":{"timeout":$seconds}}}""") }) { peer, chat ->
                assertEquals(NOW.plusSeconds(seconds), deadlineAfterApprovalRequest(peer, chat))
            }
        }
    }

    @Test fun approvalTimeoutInTheRequestFallsBackToTheConfiguredOneWhenOutOfRange() = testWith({ peer ->
        peer.on("config.get", """{"config":{"approvals":{"timeout":120}}}""")
    }) { peer, chat ->
        assertEquals(NOW.plusSeconds(120), deadlineAfterApprovalRequest(peer, chat, ""","timeout_s":1e30"""))
    }

    @Test fun approvalTimeoutFallsBackTo300WhenTheConfigCallFails() = testWith({ peer ->
        peer.on("config.get") { throw IOException("dropped") }
    }) { peer, chat ->
        assertEquals(NOW.plusSeconds(300), deadlineAfterApprovalRequest(peer, chat))
    }

    @Test fun approvalTimeoutFallsBackTo300WhenTheServerRefusesTheConfigCall() = testWith({ peer ->
        peer.on("config.get") { throw RpcException(RpcError(5000, "nope")) }
    }) { peer, chat ->
        assertEquals(NOW.plusSeconds(300), deadlineAfterApprovalRequest(peer, chat))
    }

    @Test fun approvalTimeoutFallsBackTo300WhenTheConfigHasNoUsableValue() {
        for (config in listOf(
            """{"config":{}}""",
            """{"config":{"approvals":{}}}""",
            """{"config":{"approvals":{"timeout":"soon"}}}""",
            """{"config":{"approvals":{"timeout":0}}}""",
            """{"config":{"approvals":{"timeout":-5}}}""",
            """{"config":{"approvals":{"timeout":1e30}}}""",
            """{"config":{"approvals":{"timeout":86401}}}""",
            """{"config":{"approvals":{"timeout":0.5}}}""",
            """{"config":{"approvals":null}}""",
            """{"config":"x"}""",
            """{}""",
        )) {
            testWith({ it.on("config.get", config) }) { peer, chat ->
                assertEquals(config, NOW.plusSeconds(300), deadlineAfterApprovalRequest(peer, chat))
            }
        }
    }

    @Test fun approvalTimeoutIsReadAgainWhenTheConnectionBecomesReadyAgain() = testWith({ peer ->
        peer.on("config.get", """{"config":{"approvals":{"timeout":60}}}""")
    }) { peer, chat ->
        peer.on("config.get", """{"config":{"approvals":{"timeout":90}}}""")

        dropConnection(peer)

        assertEquals(2, peer.configCalls.size)
        assertEquals(NOW.plusSeconds(90), deadlineAfterApprovalRequest(peer, chat))
    }

    @Test fun approvalTimeoutGoesBackTo300WhenTheConfigCannotBeReadAgain() = testWith({ peer ->
        peer.on("config.get", """{"config":{"approvals":{"timeout":60}}}""")
    }) { peer, chat ->
        peer.on("config.get") { throw IOException("dropped") }

        dropConnection(peer)

        assertEquals(NOW.plusSeconds(300), deadlineAfterApprovalRequest(peer, chat))
    }

    @Test fun approvalTimeoutUsesTheConfiguredValueForReplayedRequestsToo() = testWith({ peer ->
        peer.on("config.get", """{"config":{"approvals":{"timeout":120}}}""")
    }) { peer, chat ->
        peer.on("session.resume", resumeResult(prompts = "[$APPROVAL_PROMPT]"))
        chat.open("stored1")

        assertEquals(NOW.plusSeconds(120), chat.approval.deadline)
    }

    @Test fun openFeedsTranscript() = test { peer, chat ->
        peer.on("session.resume", resumeResult("""[{"role":"user","text":"hi"},{"role":"assistant","text":"yo"}]"""))

        chat.open("stored1")

        assertEquals("stored1", peer.calls.first().second["session_id"]!!.jsonPrimitive.content)
        assertEquals("live1", chat.state.value.liveSessionId)
        assertEquals("stored1", chat.state.value.storedSessionId)
        assertEquals(listOf(ChatItem.User("hi"), ChatItem.Assistant("yo", streaming = false)), chat.state.value.items)
    }

    @Test fun openReplaysPendingApproval() = test { peer, chat ->
        peer.on("session.resume", resumeResult(prompts = "[$APPROVAL_PROMPT]"))

        chat.open("stored1")

        val card = chat.approval
        assertEquals("p1", card.promptId)
        assertEquals(1, card.executionGeneration)
        assertEquals("rm x", card.command)
        assertEquals(null, card.description)
        assertEquals(CardStatus.Open, card.status)
        assertEquals(NOW.plusSeconds(APPROVAL_TIMEOUT_SECONDS), card.deadline)
    }

    @Test fun reopenShowsOpenPrompts() = test { peer, chat ->
        peer.on("session.resume", resumeResult("""[{"role":"user","text":"pick"}]""", prompts = "[$CLARIFY_PROMPT]", running = true))

        chat.open("stored1")

        assertEquals(
            listOf(
                ChatItem.User("pick"),
                ChatItem.Clarify("c1", 1, listOf(ClarifyQuestion("c1", "Colour?", listOf("red", "blue"), multiSelect = true)), CardStatus.Open),
            ),
            chat.state.value.items,
        )
    }

    @Test fun sendAddsUserItemThenSubmits() = test { peer, chat ->
        peer.on("session.create", resumeResult())
        var itemsAtSubmit: List<ChatItem>? = null
        peer.on("prompt.submit") { itemsAtSubmit = chat.state.value.items; obj("{}") }
        chat.startNew()

        chat.send("hello")

        assertEquals(listOf<ChatItem>(ChatItem.User("hello")), itemsAtSubmit)
        assertEquals("prompt.submit", peer.calls.last().first)
        assertEquals(obj("""{"session_id":"live1","text":"hello","submission_id":"s1"}"""), peer.calls.last().second)
        assertTrue(chat.state.value.running)
    }

    @Test fun startNewCreatesATuiSession() = test { peer, chat ->
        peer.on("session.create", resumeResult())

        chat.startNew()

        assertEquals(obj("""{"source":"tui"}"""), peer.calls.single { it.first == "session.create" }.second)
    }

    @Test fun everySendCarriesItsOwnSubmissionId() = test { peer, chat ->
        peer.on("session.create", resumeResult())
        peer.on("prompt.submit", "{}")
        chat.startNew()

        chat.send("one")
        chat.send("two")

        assertEquals(
            listOf(
                obj("""{"session_id":"live1","text":"one","submission_id":"s1"}"""),
                obj("""{"session_id":"live1","text":"two","submission_id":"s2"}"""),
            ),
            peer.calls.filter { it.first == "prompt.submit" }.map { it.second },
        )
    }

    @Test fun answeringAnApprovalCallsApprovalRespond() = test { peer, chat ->
        peer.on("session.resume", resumeResult(prompts = "[$APPROVAL_PROMPT]"))
        peer.on("approval.respond", RESOLVED)
        chat.open("stored1")

        chat.answerApproval("p1", ApprovalChoice.DENY)

        assertEquals(
            listOf(obj("""{"session_id":"live1","execution_generation":1,"prompt_id":"p1","choice":"deny"}""")),
            peer.callsOf("approval.respond").map { it.second },
        )
        assertEquals(CardStatus.Answered("Denied"), chat.approval.status)
    }

    @Test fun ownAnswerIsNotTakenForOneFromAnotherClient() = test { peer, chat ->
        peer.on("session.resume", resumeResult(prompts = "[$APPROVAL_PROMPT]"))
        peer.on("approval.respond") {
            // Hermes broadcasts the settlement before it answers the call that caused it.
            peer.event("approval.settled", """{"prompt_id":"p1","execution_generation":1}""", seq = 1)
            obj(RESOLVED)
        }
        chat.open("stored1")

        chat.answerApproval("p1", ApprovalChoice.ONCE)

        assertEquals(CardStatus.Answered("Allowed once"), chat.approval.status)
    }

    @Test fun alreadyResolvedApprovalIsNotAnError() = runTest(UnconfinedTestDispatcher()) {
        var now = NOW
        val peer = FakePeer()
        val chat = ChatController(peer, backgroundScope) { now }
        peer.on("session.resume", resumeResult(prompts = "[$APPROVAL_PROMPT]"))
        peer.on("approval.respond", """{"status":"already_resolved","prompt_id":"p1"}""")
        chat.open("stored1")

        chat.answerApproval("p1", ApprovalChoice.ONCE)

        assertEquals(CardStatus.Cancelled("answered elsewhere"), chat.approval.status)

        chat.open("stored1")
        peer.on("approval.respond") {
            // Hermes settles a timed-out prompt only when it is next touched; the tap reached it too late.
            now = NOW.plusSeconds(APPROVAL_TIMEOUT_SECONDS)
            obj("""{"status":"already_resolved","prompt_id":"p1"}""")
        }

        chat.answerApproval("p1", ApprovalChoice.ONCE)

        assertEquals(CardStatus.Expired, chat.approval.status)
    }

    @Test fun answerApprovalLabels() = test { peer, chat ->
        peer.on("session.resume", resumeResult(prompts = "[$APPROVAL_PROMPT]"))
        peer.on("approval.respond", RESOLVED)
        val labels = mapOf(
            ApprovalChoice.ONCE to "Allowed once",
            ApprovalChoice.SESSION to "Allowed for this session",
            ApprovalChoice.ALWAYS to "Always allowed",
            ApprovalChoice.DENY to "Denied",
        )
        for ((choice, label) in labels) {
            chat.open("stored1")
            chat.answerApproval("p1", choice)
            assertEquals(CardStatus.Answered(label), chat.approval.status)
        }
        assertEquals(listOf("once", "session", "always", "deny"), peer.callsOf("approval.respond").map { it.second["choice"]!!.jsonPrimitive.content })
    }

    @Test fun answerAfterSettledIsRefused() = test { peer, chat ->
        peer.on("session.resume", resumeResult(prompts = "[$APPROVAL_PROMPT]"))
        chat.open("stored1")
        peer.event("approval.settled", """{"prompt_id":"p1","execution_generation":1}""", seq = 1)

        try {
            chat.answerApproval("p1", ApprovalChoice.ONCE)
            fail("expected AnswerRefusedException")
        } catch (_: AnswerRefusedException) {
        }
        assertTrue(peer.callsOf("approval.respond").isEmpty())
    }

    @Test fun answerTwiceAndUnknownCardAreRefused() = test { peer, chat ->
        peer.on("session.resume", resumeResult(prompts = "[$APPROVAL_PROMPT]"))
        peer.on("approval.respond", RESOLVED)
        chat.open("stored1")
        chat.answerApproval("p1", ApprovalChoice.DENY)

        for (id in listOf("p1", "p-nope")) {
            try {
                chat.answerApproval(id, ApprovalChoice.ONCE)
                fail("expected AnswerRefusedException for $id")
            } catch (_: AnswerRefusedException) {
            }
        }
        assertEquals(1, peer.callsOf("approval.respond").size)
    }

    @Test fun answerClarifySingleSelectSendsString() = test { peer, chat ->
        peer.on("session.resume", resumeResult(prompts = "[$SINGLE_CLARIFY_PROMPT]"))
        peer.on("clarify.respond", """{"status":"resolved","prompt_id":"c1"}""")
        chat.open("stored1")

        chat.answerClarify("c1", mapOf("c1" to listOf("red")))

        assertEquals(
            listOf(obj("""{"session_id":"live1","execution_generation":1,"prompt_id":"c1","answer":"red"}""")),
            peer.callsOf("clarify.respond").map { it.second },
        )
        assertEquals(CardStatus.Answered("Answered"), chat.clarify.status)
    }

    @Test fun clarifyAnswerIsOneString() = test { peer, chat ->
        peer.on("session.resume", resumeResult(prompts = "[$CLARIFY_PROMPT]"))
        peer.on("clarify.respond", """{"status":"resolved","prompt_id":"c1"}""")
        chat.open("stored1")

        chat.answerClarify("c1", mapOf("c1" to listOf("red", "", "my own")))

        assertEquals(
            listOf(obj("""{"session_id":"live1","execution_generation":1,"prompt_id":"c1","answer":"red, my own"}""")),
            peer.callsOf("clarify.respond").map { it.second },
        )
        assertEquals(CardStatus.Answered("Answered"), chat.clarify.status)
    }

    @Test fun alreadyResolvedClarifyIsNotAnError() = test { peer, chat ->
        peer.on("session.resume", resumeResult(prompts = "[$CLARIFY_PROMPT]"))
        peer.on("clarify.respond", """{"status":"already_resolved","prompt_id":"c1"}""")
        chat.open("stored1")

        chat.answerClarify("c1", mapOf("c1" to listOf("red")))

        assertEquals(CardStatus.Cancelled("answered elsewhere"), chat.clarify.status)
    }

    @Test fun answerClarifyAfterSettledIsRefused() = test { peer, chat ->
        peer.on("session.resume", resumeResult(prompts = "[$CLARIFY_PROMPT]"))
        chat.open("stored1")
        peer.event("clarify.settled", """{"prompt_id":"c1","execution_generation":1}""", seq = 1)

        try {
            chat.answerClarify("c1", mapOf("c1" to listOf("red")))
            fail("expected AnswerRefusedException")
        } catch (_: AnswerRefusedException) {
        }
        assertTrue(peer.callsOf("clarify.respond").isEmpty())
    }

    @Test fun liveApprovalRequestBecomesCard() = test { peer, chat ->
        peer.on("session.create", resumeResult())
        chat.startNew()

        peer.event("approval.request", APPROVAL_PROMPT, seq = 1)

        assertEquals("p1", chat.approval.promptId)
    }

    @Test fun theTitleIsReadFromTheSessionsInfo() = test { peer, chat ->
        peer.on("session.create", resumeResult())
        chat.startNew()
        peer.on("session.info", """{"title":"Named","model":"m"}""")

        assertEquals("Named", chat.readTitle())
        assertEquals(obj("""{"session_id":"live1"}"""), peer.callsOf("session.info").single().second)

        peer.on("session.info", """{"title":null,"model":"m"}""")
        assertEquals(null, chat.readTitle())
    }

    @Test fun interruptCallsSessionInterrupt() = test { peer, chat ->
        peer.on("session.create", resumeResult())
        peer.on("session.interrupt", "{}")
        chat.startNew()

        chat.interrupt()

        assertEquals("session.interrupt" to obj("""{"session_id":"live1"}"""), peer.calls.last())
    }

    private fun dropConnection(peer: FakePeer) {
        peer.state.value = ConnectionState.Connecting
        peer.state.value = ConnectionState.Ready
    }

    @Test fun openAnchorsTheReplayPositionAtTheSnapshot() = test { peer, chat ->
        peer.on("session.resume", resumeResult(extra = ""","last_sequence":40"""))

        chat.open("stored1")

        assertEquals(40, chat.state.value.lastSeq)
        assertEquals(listOf("session.resume"), peer.calls.map { it.first })
    }

    @Test fun adoptKeepsTheFences() = test { peer, chat ->
        peer.on("session.resume", resumeResult(extra = ""","revision":3,"execution_generation":2"""))

        chat.open("stored1")

        assertEquals(3, chat.revision)
        assertEquals(2, chat.executionGeneration)
    }

    @Test fun aDroppedConnectionResumesTheSession() = test { peer, chat ->
        peer.on("session.create", resumeResult())
        chat.startNew()
        peer.on("session.resume", resumeResult("""[{"role":"user","text":"hi"},{"role":"assistant","text":"yo"}]""", extra = ""","last_sequence":4"""))
        val before = peer.calls.size

        dropConnection(peer)

        assertEquals(listOf("session.resume" to obj("""{"session_id":"stored1"}""")), peer.calls.drop(before))
        assertEquals("live1", chat.state.value.liveSessionId)
        assertEquals(listOf(ChatItem.User("hi"), ChatItem.Assistant("yo", streaming = false)), chat.state.value.items)
    }

    @Test fun aReconnectAfterWhichNothingHappenedKeepsTheChat() = test { peer, chat ->
        peer.on("session.create", resumeResult(extra = ""","last_sequence":3,"revision":1,"execution_generation":1"""))
        peer.on("prompt.submit") { throw IOException("Connection closed") }
        chat.startNew()
        runCatching { chat.send("lost") }
        chat.show(ChatItem.Notice("Reasoning: high"))
        val before = chat.state.value.items
        peer.on(
            "session.resume",
            resumeResult(extra = ""","last_sequence":3,"revision":2,"execution_generation":1,"info":{"model":"m","provider":"p"}"""),
        )

        dropConnection(peer)

        assertEquals(
            listOf(ChatItem.User("lost", sendFailed = true), ChatItem.Error("Connection closed"), ChatItem.Notice("Reasoning: high")),
            chat.state.value.items,
        )
        assertTrue(before == chat.state.value.items)
        assertEquals("m", chat.state.value.options?.model)
        assertEquals(2, chat.revision)
    }

    @Test fun anUnchangedReconnectStillShowsAnOpenPromptOnce() = test { peer, chat ->
        peer.on("session.resume", resumeResult(prompts = "[$APPROVAL_PROMPT]", extra = ""","last_sequence":3""", running = true))
        chat.open("stored1")

        dropConnection(peer)

        assertEquals("p1", chat.approval.promptId)
    }

    @Test fun aReconnectAfterWhichTheSessionMovedOnRebuildsItAndKeepsTheAppsOwnLines() = test { peer, chat ->
        peer.on("session.resume", resumeResult("""[{"role":"user","text":"q"}]""", prompts = "[$APPROVAL_PROMPT]", extra = ""","last_sequence":2""", running = true))
        peer.on("approval.respond", RESOLVED)
        peer.on("prompt.submit") { throw RpcException(RpcError(4009, "session busy")) }
        chat.open("stored1")
        chat.answerApproval("p1", ApprovalChoice.DENY)
        chat.show(ChatItem.Notice("Model: m (session)"))
        runCatching { chat.send("lost") }
        peer.event("clarify.request", CLARIFY_PROMPT, seq = 3)
        peer.on(
            "session.resume",
            resumeResult(
                """[{"role":"user","text":"q"},{"role":"assistant","text":"a"}]""",
                prompts = "[$CLARIFY_PROMPT]",
                extra = ""","last_sequence":9""",
                running = true,
            ),
        )

        dropConnection(peer)

        val items = chat.state.value.items
        assertEquals(
            listOf(
                ChatItem.User("q"),
                ChatItem.Assistant("a", streaming = false),
                ChatItem.Notice("Model: m (session)"),
                ChatItem.User("lost", sendFailed = true),
                ChatItem.Error("session busy"),
            ),
            items.filter { it !is ChatItem.Approval && it !is ChatItem.Clarify },
        )
        assertEquals(listOf("Approval", "Notice", "User", "Error", "Clarify"), items.drop(2).map { it.javaClass.simpleName })
        assertEquals(CardStatus.Answered("Denied"), items.filterIsInstance<ChatItem.Approval>().single().status)
        assertEquals(CardStatus.Open, items.filterIsInstance<ChatItem.Clarify>().single().status)
    }

    @Test fun aReconnectWhoseRunningStateChangedRebuildsTheChat() = test { peer, chat ->
        peer.on("session.create", resumeResult(extra = ""","last_sequence":3""", running = true))
        chat.startNew()
        peer.on("session.resume", resumeResult("""[{"role":"assistant","text":"done"}]""", extra = ""","last_sequence":3"""))

        dropConnection(peer)

        assertEquals(listOf<ChatItem>(ChatItem.Assistant("done", streaming = false)), chat.state.value.items)
    }

    @Test fun eventsDuringTheResumeApplyOnceAfterIt() = test { peer, chat ->
        peer.on("session.create", resumeResult())
        chat.startNew()
        val resumeAsked = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        peer.on("session.resume") {
            resumeAsked.complete(Unit)
            release.await()
            Json.parseToJsonElement(resumeResult("""[{"role":"assistant","text":"a"}]""", extra = ""","last_sequence":40""", running = true))
        }

        dropConnection(peer)
        assertTrue("the resume must be in flight while the events arrive", resumeAsked.isCompleted)
        peer.event("message.delta", """{"text":"b"}""", seq = 41)
        peer.event("message.delta", """{"text":"stale"}""", seq = 39)
        release.complete(Unit)

        assertEquals(
            listOf<ChatItem>(ChatItem.Assistant("a", streaming = false), ChatItem.Assistant("b", streaming = true)),
            chat.state.value.items,
        )
        assertEquals(41, chat.state.value.lastSeq)
    }

    /** Hermes attaches the client before it answers, so events after its snapshot can arrive ahead of the answer. */
    @Test fun eventsDuringTheOpenApplyOnceAfterIt() = test { peer, chat ->
        val release = CompletableDeferred<Unit>()
        peer.on("session.resume") {
            release.await()
            Json.parseToJsonElement(resumeResult("""[{"role":"assistant","text":"a"}]""", extra = ""","last_sequence":40""", running = true))
        }

        val opening = launch { chat.open("stored1") }
        peer.event("message.delta", """{"text":"b"}""", seq = 41)
        peer.event("message.delta", """{"text":"stale"}""", seq = 39)
        release.complete(Unit)
        opening.join()

        assertEquals(
            listOf<ChatItem>(ChatItem.Assistant("a", streaming = false), ChatItem.Assistant("b", streaming = true)),
            chat.state.value.items,
        )
        assertEquals(41, chat.state.value.lastSeq)
    }

    @Test fun eventsDuringTheCreateApplyAfterIt() = test { peer, chat ->
        val release = CompletableDeferred<Unit>()
        peer.on("session.create") { release.await(); Json.parseToJsonElement(resumeResult()) }

        val starting = launch { chat.startNew() }
        peer.event("session.info", """{"model":"m","provider":"p"}""", seq = 1)
        release.complete(Unit)
        starting.join()

        assertEquals("m", chat.state.value.options?.model)
    }

    @Test fun aFailedOpenDropsWhatArrivedMeanwhile() = test { peer, chat ->
        val release = CompletableDeferred<Unit>()
        peer.on("session.resume") { release.await(); throw IOException("dropped") }

        val opening = launch { runCatching { chat.open("stored1") } }
        peer.event("message.delta", """{"text":"b"}""", seq = 1)
        release.complete(Unit)
        opening.join()
        peer.on("session.resume", resumeResult())
        chat.open("stored1")

        assertTrue(chat.state.value.items.isEmpty())
    }

    @Test fun aFailedResumeKeepsTheChatAndDropsWhatArrivedMeanwhile() = test { peer, chat ->
        peer.on("session.create", resumeResult("""[{"role":"assistant","text":"a"}]"""))
        chat.startNew()
        val release = CompletableDeferred<Unit>()
        peer.on("session.resume") { release.await(); throw IOException("dropped again") }

        dropConnection(peer)
        peer.event("message.delta", """{"text":"b"}""", seq = 1)
        release.complete(Unit)

        assertEquals(listOf<ChatItem>(ChatItem.Assistant("a", streaming = false)), chat.state.value.items)
        assertEquals(0, chat.state.value.lastSeq)
    }

    /** A chat whose reconnect resync is waiting for [release] to answer its `session.resume`. */
    private suspend fun resumingChat(peer: FakePeer, chat: ChatController, release: CompletableDeferred<Unit>, fails: Boolean = false) {
        peer.on("session.create", resumeResult())
        peer.on("prompt.submit", "{}")
        peer.on("session.interrupt", "{}")
        chat.startNew()
        peer.on("session.resume") {
            release.await()
            if (fails) throw IOException("dropped again")
            Json.parseToJsonElement(resumeResult())
        }
        dropConnection(peer)
    }

    private fun FakePeer.callsOf(method: String) = calls.filter { it.first == method }

    @Test fun aSendRightAfterTheReconnectWaitsForTheResume() = test { peer, chat ->
        val release = CompletableDeferred<Unit>()
        resumingChat(peer, chat, release)

        val sending = launch { chat.send("x") }
        assertTrue("no prompt.submit before the session is resumed", peer.callsOf("prompt.submit").isEmpty())
        release.complete(Unit)
        sending.join()

        assertEquals(1, peer.callsOf("prompt.submit").size)
    }

    @Test fun anInterruptRightAfterTheReconnectWaitsForTheResume() = test { peer, chat ->
        val release = CompletableDeferred<Unit>()
        resumingChat(peer, chat, release)

        val interrupting = launch { chat.interrupt() }
        assertTrue(peer.callsOf("session.interrupt").isEmpty())
        release.complete(Unit)
        interrupting.join()

        assertEquals(1, peer.callsOf("session.interrupt").size)
    }

    /** A chat attached as `live1` whose reconnect resync waits for [release]; the resume attaches it as `live2` on fences 5 and 2. */
    private suspend fun reattachingElsewhere(peer: FakePeer, chat: ChatController, release: CompletableDeferred<Unit>, prompts: String = "[]") {
        peer.on("session.resume") {
            release.await()
            Json.parseToJsonElement(
                resumeResult(prompts = prompts, extra = ""","revision":5,"execution_generation":2""").replace("\"live1\"", "\"live2\""),
            )
        }
        dropConnection(peer)
    }

    @Test fun anOptionChangeRightAfterTheReconnectNamesTheResumedSession() = test { peer, chat ->
        peer.on("session.create", resumeResult())
        peer.on("config.set", """{"key":"yolo","value":"1"}""")
        chat.startNew()
        val release = CompletableDeferred<Unit>()
        reattachingElsewhere(peer, chat, release)

        val setting = launch { chat.setYolo(true) }
        assertTrue(peer.callsOf("config.set").isEmpty())
        release.complete(Unit)
        setting.join()

        assertEquals(listOf(obj("""{"key":"yolo","session_id":"live2","value":"1"}""")), peer.callsOf("config.set").map { it.second })
    }

    @Test fun aModelPickRightAfterTheReconnectIsFencedByTheResumedSession() = test { peer, chat ->
        peer.on("session.create", resumeResult())
        peer.on("session.mutate", """{"revision":6,"execution_generation":2,"model":"m","provider":"p"}""")
        chat.startNew()
        val release = CompletableDeferred<Unit>()
        reattachingElsewhere(peer, chat, release)

        val picking = launch { chat.switchModel(ModelRef(provider = "p", model = "m")) }
        assertTrue(peer.callsOf("session.mutate").isEmpty())
        release.complete(Unit)
        picking.join()

        val mutation = peer.callsOf("session.mutate").single().second
        assertEquals(
            listOf("live2", "5", "2"),
            listOf("session_id", "expected_revision", "expected_generation").map { mutation[it]!!.jsonPrimitive.content },
        )
    }

    @Test fun anAnswerRightAfterTheReconnectNamesTheResumedSession() = test { peer, chat ->
        peer.on("session.resume", resumeResult(prompts = "[$APPROVAL_PROMPT]"))
        peer.on("approval.respond", RESOLVED)
        chat.open("stored1")
        val release = CompletableDeferred<Unit>()
        reattachingElsewhere(peer, chat, release, prompts = "[$APPROVAL_PROMPT]")

        val answering = launch { chat.answerApproval("p1", ApprovalChoice.ONCE) }
        assertTrue(peer.callsOf("approval.respond").isEmpty())
        release.complete(Unit)
        answering.join()

        assertEquals("live2", peer.callsOf("approval.respond").single().second["session_id"]!!.jsonPrimitive.content)
    }

    @Test fun aSendWaitingForAFailedResumeGoesAhead() = test { peer, chat ->
        val release = CompletableDeferred<Unit>()
        resumingChat(peer, chat, release, fails = true)

        val sending = launch { chat.send("x") }
        release.complete(Unit)
        sending.join()

        assertEquals(1, peer.callsOf("prompt.submit").size)
    }

    @Test fun aSendWhileDisconnectedDoesNotWaitForTheReconnect() = test { peer, chat ->
        peer.on("session.create", resumeResult())
        peer.on("prompt.submit", "{}")
        chat.startNew()
        peer.state.value = ConnectionState.Connecting

        chat.send("x")

        assertEquals(1, peer.callsOf("prompt.submit").size)
    }

    /** Hermes ends the subscription of a peer whose backlog overflowed but keeps its socket open. */
    @Test fun aReplayGapResumesTheSession() = test { peer, chat ->
        peer.on("session.create", resumeResult())
        chat.startNew()
        peer.on("session.resume", resumeResult("""[{"role":"assistant","text":"missed"}]""", extra = ""","last_sequence":9"""))

        peer.event("session.replay_gap", """{"replay_epoch":"e1","latest_seq":9}""")

        assertEquals(listOf(obj("""{"session_id":"stored1"}""")), peer.callsOf("session.resume").map { it.second })
        assertEquals(listOf<ChatItem>(ChatItem.Assistant("missed", streaming = false)), chat.state.value.items)
        assertEquals(9, chat.state.value.lastSeq)
    }

    @Test fun aSendRightAfterAReplayGapWaitsForTheResume() = test { peer, chat ->
        peer.on("session.create", resumeResult())
        peer.on("prompt.submit", "{}")
        chat.startNew()
        val release = CompletableDeferred<Unit>()
        peer.on("session.resume") { release.await(); Json.parseToJsonElement(resumeResult()) }
        peer.event("session.replay_gap", """{"replay_epoch":"e1","latest_seq":9}""")

        val sending = launch { chat.send("x") }
        assertTrue(peer.callsOf("prompt.submit").isEmpty())
        release.complete(Unit)
        sending.join()

        assertEquals(1, peer.callsOf("prompt.submit").size)
    }

    @Test fun anotherSessionsReplayGapIsIgnored() = test { peer, chat ->
        peer.on("session.create", resumeResult())
        chat.startNew()

        peer.event("session.replay_gap", """{"replay_epoch":"e1","latest_seq":9}""", session = "live2")

        assertTrue(peer.callsOf("session.resume").isEmpty())
    }

    @Test fun readyWithoutPriorDropDoesNotResync() = test { peer, chat ->
        peer.on("session.create", resumeResult())
        chat.startNew()

        peer.state.value = ConnectionState.Ready

        assertEquals(listOf("session.create"), peer.calls.map { it.first })
    }

    @Test fun closeStopsCollecting() = test { peer, chat ->
        peer.on("session.create", resumeResult())
        chat.startNew()

        chat.close()
        peer.event("message.start", seq = 1)

        assertTrue(chat.state.value.items.isEmpty())
    }

    @Test fun logsTheResumeWithoutChatContent() = test { peer, chat ->
        peer.on("session.create", resumeResult())
        chat.startNew()
        peer.on("session.resume", resumeResult("""[{"role":"assistant","text":"TOPSECRET"}]"""))
        logLines.clear()

        dropConnection(peer)

        assertEquals(listOf("resync: resumed"), logLines.toList())
    }

    @Test fun logsWhyTheResumeWasRefused() = test { peer, chat ->
        peer.on("session.create", resumeResult())
        chat.startNew()
        peer.on("session.resume") { throw RpcException(RpcError(4007, "session not found")) }
        logLines.clear()

        dropConnection(peer)

        assertEquals(listOf("resync: resume refused (4007 session not found)"), logLines.toList())
    }

    @Test fun logsAResyncThatCouldNotFinish() = test { peer, chat ->
        peer.on("session.create", resumeResult())
        chat.startNew()
        peer.on("session.resume") { throw IOException("dropped again") }
        logLines.clear()

        dropConnection(peer)

        assertEquals(listOf("resync: incomplete (IOException)"), logLines.toList())
    }

    @Test fun failedSendAddsErrorAndStopsRunning() = test { peer, chat ->
        peer.on("session.create", resumeResult())
        peer.on("prompt.submit") { throw IOException("Connection closed") }
        chat.startNew()

        try {
            chat.send("hello")
            fail("expected the send to fail")
        } catch (_: IOException) {
        }

        assertFalse(chat.state.value.running)
        assertEquals(ChatItem.User("hello", sendFailed = true), chat.state.value.items.first())
        assertEquals(ChatItem.Error("Connection closed"), chat.state.value.items.last())
    }

    @Test fun aSendRefusedBecauseAnotherHermesOwnsTheChatSaysSoPlainly() = test { peer, chat ->
        peer.on("session.create", resumeResult())
        peer.on("prompt.submit") {
            throw RpcException(RpcError(4090, "$OWNED_ELSEWHERE\nDetails: session s1 opened by cli 0m ago.", reason = "SESSION_NOT_OWNED"))
        }
        chat.startNew()

        try {
            chat.send("hello")
            fail("expected the send to be refused")
        } catch (_: RpcException) {
        }

        assertEquals(ChatItem.Error(OWNED_ELSEWHERE), chat.state.value.items.last())
    }

    @Test fun anOwnershipRefusalReadsAsHermesFirstLineAndOtherErrorsAsTheyAre() {
        val owned = RpcException(RpcError(4090, "$OWNED_ELSEWHERE\nDetails: x", reason = "SESSION_NOT_OWNED"))
        assertEquals(OWNED_ELSEWHERE, owned.userMessage())
        assertEquals("line one\nline two", RpcException(RpcError(5000, "line one\nline two")).userMessage())
        assertEquals("Connection closed", IOException("Connection closed").userMessage())
        assertEquals(null, IllegalStateException().userMessage())
    }

    @Test fun eventsAcrossRepeatedResyncsOnRealThreadsAreAppliedOnceInOrder() = runBlocking {
        // Producer, collector and resync coroutines run on separate threads. A smoke test, not a
        // proof: the window for a lost event is a few instructions wide, so a mutant that flushes
        // outside the lock was not caught in 3 runs. The locking itself is by construction (one
        // lock around every state change and around the hold/flush decision).
        val total = 3000
        val peer = FakePeer()
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val chat = ChatController(peer, scope) { NOW }
        peer.on("session.create", resumeResult())
        chat.startNew()
        val emitted = CopyOnWriteArrayList<String>()
        peer.on("session.resume") {
            // Hermes' snapshot: the reply so far as one message, and the sequence it reached.
            val snapshot = emitted.toList()
            val messages = if (snapshot.isEmpty()) "[]" else """[{"role":"assistant","text":"${snapshot.joinToString("")}"}]"""
            Json.parseToJsonElement(resumeResult(messages, extra = ""","last_sequence":${snapshot.size}""", running = true))
        }
        try {
            val producer = launch(Dispatchers.Default) {
                for (i in 1..total) {
                    val char = ('a' + i % 26).toString()
                    emitted += char
                    peer.event("message.delta", """{"text":"$char"}""", seq = i.toLong())
                    if (i % 50 == 0) yield()
                }
            }
            while (producer.isActive) {
                dropConnection(peer)
                delay(1)
            }
            dropConnection(peer)
            val expected = (1..total).joinToString("") { ('a' + it % 26).toString() }
            // The last resume's snapshot and the deltas after it may show as two messages; their text must be the reply once.
            fun shownText() = chat.state.value.items.joinToString("") { (it as ChatItem.Assistant).markdown }
            val arrived = withTimeoutOrNull(20_000) {
                while (shownText() != expected) delay(20)
            }
            if (arrived == null) {
                // Rare under heavy load and never reproduced: say whether text was lost, doubled or just late.
                val items = chat.state.value.items
                val text = shownText()
                val diverges = text.zip(expected).indexOfFirst { (a, b) -> a != b }.takeIf { it >= 0 } ?: minOf(text.length, expected.length)
                fail("after 20 s: ${items.size} items, text ${text.length} of ${expected.length} chars, first divergence at $diverges, lastSeq ${chat.state.value.lastSeq}")
            }
        } finally {
            chat.close()
            scope.cancel()
        }
    }

    @Test fun answerApprovalAfterDeadlineIsRefused() = runTest(UnconfinedTestDispatcher()) {
        var now = NOW
        val peer = FakePeer()
        val chat = ChatController(peer, backgroundScope) { now }
        peer.on("session.resume", resumeResult(prompts = "[$APPROVAL_PROMPT]"))
        chat.open("stored1")
        now = NOW.plusSeconds(APPROVAL_TIMEOUT_SECONDS)

        try {
            chat.answerApproval("p1", ApprovalChoice.ONCE)
            fail("expected AnswerRefusedException")
        } catch (_: AnswerRefusedException) {
        }
        assertTrue(peer.callsOf("approval.respond").isEmpty())
        assertEquals(CardStatus.Open, chat.approval.status)
    }
}

private const val OWNED_ELSEWHERE = "This chat is open in another Hermes window/terminal. Use it there, or start a new chat here."
