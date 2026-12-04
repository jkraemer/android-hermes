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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.jkraemer.hermes.core.rpc.ConnectionState
import net.jkraemer.hermes.core.rpc.RpcError
import net.jkraemer.hermes.core.rpc.RpcException
import net.jkraemer.hermes.core.rpc.RpcFrame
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
    openRequests: String = "[]",
    extra: String = "",
) = """{"session_id":"live1","stored_session_id":"stored1","messages":$messages,"running":false,"open_requests":$openRequests$extra}"""

private const val APPROVAL_REQUEST =
    """{"id":"srq-1","method":"approval","params":{"session_id":"live1","request_id":"r1","command":"rm x"}}"""

private const val CLARIFY_REQUEST =
    """{"id":"srq-2","method":"clarify","params":{"session_id":"live1","questions":[
        {"qid":"q1","question":"Colour?","choices":["red","blue"],"multi_select":false},
        {"qid":"q2","question":"Sizes?","choices":["a","b","c"],"multi_select":true}]}}"""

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

    private fun approvalRequest(extraParams: String = "") = RpcFrame.ServerRequest(
        "srq-1", "approval", obj("""{"session_id":"live1","request_id":"r1","command":"ls"$extraParams}"""),
    )

    private fun deadlineAfterApprovalRequest(peer: FakePeer, chat: ChatController, extraParams: String = ""): Instant {
        peer.on("session.create", resumeResult())
        runBlocking { chat.startNew() }
        peer.serverRequests.tryEmit(approvalRequest(extraParams))
        return (chat.state.value.items.single() as ChatItem.Approval).deadline
    }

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
        peer.on("session.resume", resumeResult(openRequests = "[$APPROVAL_REQUEST]"))
        chat.open("stored1")

        assertEquals(NOW.plusSeconds(120), (chat.state.value.items.single() as ChatItem.Approval).deadline)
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
        // pending_approval cannot be answered by a response frame; only open_requests are replayed.
        peer.on("session.resume", resumeResult(
            openRequests = "[$APPROVAL_REQUEST]",
            extra = ""","pending_approval":{"request_id":"r1","command":"rm x"}""",
        ))

        chat.open("stored1")

        val card = chat.state.value.items.single() as ChatItem.Approval
        assertEquals("srq-1", card.requestId)
        assertEquals("r1", card.approvalId)
        assertEquals("rm x", card.command)
        assertEquals(CardStatus.Open, card.status)
        assertEquals(NOW.plusSeconds(APPROVAL_TIMEOUT_SECONDS), card.deadline)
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

    @Test fun answerApprovalSendsWireChoice() = test { peer, chat ->
        peer.on("session.resume", resumeResult(openRequests = "[$APPROVAL_REQUEST]"))
        chat.open("stored1")

        chat.answerApproval("srq-1", ApprovalChoice.SESSION)

        assertEquals(listOf("srq-1" to obj("""{"choice":"session"}""")), peer.answers)
        assertEquals(CardStatus.Answered("Allowed for this session"), (chat.state.value.items.single() as ChatItem.Approval).status)
    }

    @Test fun answerApprovalLabels() = test { peer, chat ->
        peer.on("session.resume", resumeResult(openRequests = "[$APPROVAL_REQUEST]"))
        val labels = mapOf(
            ApprovalChoice.ONCE to "Allowed once",
            ApprovalChoice.SESSION to "Allowed for this session",
            ApprovalChoice.ALWAYS to "Always allowed",
            ApprovalChoice.DENY to "Denied",
        )
        for ((choice, label) in labels) {
            chat.open("stored1")
            chat.answerApproval("srq-1", choice)
            assertEquals(CardStatus.Answered(label), (chat.state.value.items.single() as ChatItem.Approval).status)
        }
    }

    @Test fun answerAfterCancelIsRefused() = test { peer, chat ->
        peer.on("session.resume", resumeResult(openRequests = "[$APPROVAL_REQUEST]"))
        chat.open("stored1")
        peer.event("request.cancel", """{"id":"srq-1","method":"approval","reason":"gone"}""", seq = 1)

        try {
            chat.answerApproval("srq-1", ApprovalChoice.ONCE)
            fail("expected AnswerRefusedException")
        } catch (_: AnswerRefusedException) {
        }
        assertTrue(peer.answers.isEmpty())
    }

    @Test fun answerTwiceAndUnknownCardAreRefused() = test { peer, chat ->
        peer.on("session.resume", resumeResult(openRequests = "[$APPROVAL_REQUEST]"))
        chat.open("stored1")
        chat.answerApproval("srq-1", ApprovalChoice.DENY)

        for (id in listOf("srq-1", "srq-nope")) {
            try {
                chat.answerApproval(id, ApprovalChoice.ONCE)
                fail("expected AnswerRefusedException for $id")
            } catch (_: AnswerRefusedException) {
            }
        }
        assertEquals(1, peer.answers.size)
    }

    @Test fun answerClarifySingleSelectSendsString() = test { peer, chat ->
        peer.on("session.resume", resumeResult(openRequests = "[$CLARIFY_REQUEST]"))
        chat.open("stored1")

        chat.answerClarify("srq-2", mapOf("q1" to listOf("red"), "q2" to listOf("a", "c")))

        assertEquals(listOf("srq-2" to obj("""{"answers":{"q1":"red","q2":["a","c"]}}""")), peer.answers)
        assertEquals(CardStatus.Answered("Answered"), (chat.state.value.items.single() as ChatItem.Clarify).status)
    }

    @Test fun answerClarifyAfterCancelIsRefused() = test { peer, chat ->
        peer.on("session.resume", resumeResult(openRequests = "[$CLARIFY_REQUEST]"))
        chat.open("stored1")
        peer.event("request.cancel", """{"id":"srq-2","method":"clarify","reason":"gone"}""", seq = 1)

        try {
            chat.answerClarify("srq-2", mapOf("q1" to listOf("red")))
            fail("expected AnswerRefusedException")
        } catch (_: AnswerRefusedException) {
        }
        assertTrue(peer.answers.isEmpty())
    }

    @Test fun liveServerRequestBecomesCard() = test { peer, chat ->
        peer.on("session.create", resumeResult())
        chat.startNew()

        peer.serverRequests.tryEmit(RpcFrame.ServerRequest("srq-1", "approval", obj("""{"session_id":"live1","request_id":"r1","command":"ls"}""")))

        assertEquals("srq-1", (chat.state.value.items.single() as ChatItem.Approval).requestId)
    }

    @Test fun interruptCallsSessionInterrupt() = test { peer, chat ->
        peer.on("session.create", resumeResult())
        peer.on("session.interrupt", "{}")
        chat.startNew()

        chat.interrupt()

        assertEquals("session.interrupt" to obj("""{"session_id":"live1"}"""), peer.calls.last())
    }

    private fun sinceResult(
        events: String,
        truncated: Boolean = false,
        openRequests: String = "[]",
        latestSeq: Int = 5,
        epoch: String = "e1",
    ) = """{"events":$events,"latest_seq":$latestSeq,"truncated":$truncated,"epoch":"$epoch","open_requests":$openRequests}"""

    private fun delta(seq: Int, text: String) =
        """{"type":"message.delta","session_id":"live1","seq":$seq,"payload":{"text":"$text"}}"""

    private fun dropConnection(peer: FakePeer) {
        peer.state.value = ConnectionState.Connecting
        peer.state.value = ConnectionState.Ready
    }

    @Test fun resyncAfterDropDoesNotDuplicateDeltas() = test { peer, chat ->
        peer.on("session.create", resumeResult())
        chat.startNew()
        peer.event("message.start", seq = 1)
        peer.event("message.delta", """{"text":"a"}""", seq = 2)
        peer.event("message.delta", """{"text":"b"}""", seq = 3)
        peer.on("session.events.since", sinceResult("[${delta(2, "a")},${delta(3, "b")},${delta(4, "c")},${delta(5, "d")}]"))

        dropConnection(peer)

        assertEquals("session.events.since" to obj("""{"session_id":"live1","last_seen":3}"""), peer.calls.last())
        assertEquals(listOf<ChatItem>(ChatItem.Assistant("abcd", streaming = true)), chat.state.value.items)
        assertEquals(5, chat.state.value.lastSeq)
    }

    @Test fun resyncRestoresOpenRequests() = test { peer, chat ->
        peer.on("session.create", resumeResult())
        chat.startNew()
        peer.on("session.events.since", sinceResult("[]", openRequests = "[$APPROVAL_REQUEST]"))

        dropConnection(peer)

        assertEquals("srq-1", (chat.state.value.items.single() as ChatItem.Approval).requestId)
    }

    @Test fun truncatedReplayFallsBackToResume() = test { peer, chat ->
        peer.on("session.create", resumeResult())
        chat.startNew()
        peer.on("session.events.since", sinceResult("[]", truncated = true))
        peer.on("session.resume", resumeResult("""[{"role":"assistant","text":"fresh"}]"""))

        dropConnection(peer)

        assertEquals("session.resume" to obj("""{"session_id":"stored1"}"""), peer.calls.last { it.first == "session.resume" })
        assertEquals(listOf<ChatItem>(ChatItem.Assistant("fresh", streaming = false)), chat.state.value.items)
    }

    @Test fun liveEventsDuringResyncAreAppliedAfterTheReplay() = test { peer, chat ->
        peer.on("session.create", resumeResult())
        chat.startNew()
        peer.event("message.start", seq = 1)
        val release = CompletableDeferred<Unit>()
        peer.on("session.events.since") { release.await(); Json.parseToJsonElement(sinceResult("[${delta(2, "b")}]")) }

        dropConnection(peer)
        peer.event("message.delta", """{"text":"c"}""", seq = 3)
        release.complete(Unit)

        assertEquals(listOf<ChatItem>(ChatItem.Assistant("bc", streaming = true)), chat.state.value.items)
    }

    @Test fun readyWithoutPriorDropDoesNotResync() = test { peer, chat ->
        peer.on("session.create", resumeResult())
        chat.startNew()

        peer.state.value = ConnectionState.Ready

        // session.create plus the probe that anchors the replay position; no resync follows.
        assertEquals(listOf("session.create", "session.events.since"), peer.calls.map { it.first })
    }

    @Test fun closeStopsCollecting() = test { peer, chat ->
        peer.on("session.create", resumeResult())
        chat.startNew()

        chat.close()
        peer.event("message.start", seq = 1)

        assertTrue(chat.state.value.items.isEmpty())
    }

    private fun callNames(peer: FakePeer) = peer.calls.map { it.first }

    @Test fun dropReattachesWithActivateBeforeReplayingEvents() = test { peer, chat ->
        peer.on("session.create", resumeResult())
        chat.startNew()
        peer.on("session.activate", """{"session_id":"live1","messages":[],"running":true,"open_requests":[$APPROVAL_REQUEST]}""")
        peer.on("session.events.since", sinceResult("[]", latestSeq = 0, openRequests = "[$APPROVAL_REQUEST]"))
        val before = peer.calls.size

        dropConnection(peer)

        assertEquals(listOf("session.activate", "session.events.since"), peer.calls.drop(before).map { it.first })
        assertEquals(obj("""{"session_id":"live1","omit_messages":true}"""), peer.calls[before].second)
        val card = chat.state.value.items.single() as ChatItem.Approval
        assertEquals("srq-1", card.requestId)
        assertEquals(CardStatus.Open, card.status)
    }

    @Test fun logsTheReattachAndTheReplayWithoutChatContent() = test { peer, chat ->
        peer.on("session.create", resumeResult())
        chat.startNew()
        peer.event("message.start", seq = 1)
        peer.on("session.events.since", sinceResult("[${delta(2, "TOPSECRET")},${delta(3, "TOPSECRET")}]", latestSeq = 3))
        logLines.clear()

        dropConnection(peer)

        assertEquals(listOf("resync: session.activate ok", "resync: replayed 2 events"), logLines.toList())
    }

    @Test fun logsWhyTheStoredSessionWasReopened() = test { peer, chat ->
        peer.on("session.create", resumeResult())
        chat.startNew()
        peer.on("session.activate") { throw RpcException(RpcError(4007, "session not found")) }
        peer.on("session.resume", resumeResult())
        logLines.clear()

        dropConnection(peer)

        assertEquals(
            listOf("resync: session.activate refused (4007 session not found), reopening", "resync: reopened"),
            logLines.toList(),
        )

        peer.on("session.activate", activateResult())
        peer.on("session.events.since", sinceResult("[]", epoch = "e2", latestSeq = 0))
        logLines.clear()

        dropConnection(peer)

        assertEquals(
            listOf("resync: session.activate ok", "resync: server restarted, reopening", "resync: reopened"),
            logLines.toList(),
        )
    }

    @Test fun logsAResyncThatCouldNotFinish() = test { peer, chat ->
        peer.on("session.create", resumeResult())
        chat.startNew()
        peer.on("session.events.since") { throw IOException("dropped again") }
        logLines.clear()

        dropConnection(peer)

        assertEquals(listOf("resync: session.activate ok", "resync: incomplete (IOException)"), logLines.toList())
    }

    @Test fun reopenedLiveSessionDropDoesNotReplayOldEvents() = test { peer, chat ->
        // session.resume reuses the live sid, so its ring still holds seqs 1-7 from before the open.
        peer.on("session.resume", resumeResult("""[{"role":"assistant","text":"yo"}]"""))
        peer.on("session.events.since", sinceResult("[]", latestSeq = 7))
        chat.open("stored1")
        peer.on("session.events.since", sinceResult((3..7).joinToString(",", "[", "]") { delta(it, "x") }, latestSeq = 7))

        dropConnection(peer)

        assertEquals(listOf<ChatItem>(ChatItem.Assistant("yo", streaming = false)), chat.state.value.items)
        assertEquals(7, chat.state.value.lastSeq)
    }

    @Test fun serverRestartReopensStoredSession() = test { peer, chat ->
        peer.on("session.create", resumeResult())
        chat.startNew()
        peer.on("session.events.since", sinceResult("[]", epoch = "e2", latestSeq = 0))
        peer.on("session.resume", resumeResult("""[{"role":"assistant","text":"fresh"}]"""))

        dropConnection(peer)

        assertEquals("session.resume" to obj("""{"session_id":"stored1"}"""), peer.calls.last { it.first == "session.resume" })
        assertEquals(listOf<ChatItem>(ChatItem.Assistant("fresh", streaming = false)), chat.state.value.items)
    }

    @Test fun lowerLatestSeqThanSeenReopensStoredSession() = test { peer, chat ->
        peer.on("session.create", resumeResult())
        chat.startNew()
        peer.event("message.start", seq = 1)
        peer.event("message.delta", """{"text":"a"}""", seq = 2)
        peer.on("session.events.since", sinceResult("[]", latestSeq = 0))
        peer.on("session.resume", resumeResult("""[{"role":"assistant","text":"fresh"}]"""))

        dropConnection(peer)

        assertEquals(listOf<ChatItem>(ChatItem.Assistant("fresh", streaming = false)), chat.state.value.items)
    }

    @Test fun activateRefusedReopensStoredSession() = test { peer, chat ->
        peer.on("session.create", resumeResult())
        chat.startNew()
        peer.on("session.activate") { throw RpcException(RpcError(4007, "session not found")) }
        peer.on("session.resume", resumeResult("""[{"role":"assistant","text":"fresh"}]"""))

        dropConnection(peer)

        assertEquals(listOf<ChatItem>(ChatItem.Assistant("fresh", streaming = false)), chat.state.value.items)
        assertEquals("live1", chat.state.value.liveSessionId)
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
        assertEquals(ChatItem.User("hello"), chat.state.value.items.first())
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
        peer.on("session.events.since") { params ->
            val from = params["last_seen"]!!.jsonPrimitive.content.toLong().coerceAtMost(emitted.size.toLong()).toInt()
            val snapshot = emitted.toList()
            Json.parseToJsonElement(sinceResult(
                (from + 1..snapshot.size).joinToString(",", "[", "]") { delta(it, snapshot[it - 1]) },
                latestSeq = snapshot.size,
            ))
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
            val arrived = withTimeoutOrNull(20_000) {
                while ((chat.state.value.items.lastOrNull() as? ChatItem.Assistant)?.markdown != expected) delay(20)
            }
            if (arrived == null) {
                // Rare under heavy load and never reproduced: say whether text was lost, doubled or just late.
                val items = chat.state.value.items
                val text = (items.lastOrNull() as? ChatItem.Assistant)?.markdown.orEmpty()
                val diverges = text.zip(expected).indexOfFirst { (a, b) -> a != b }.takeIf { it >= 0 } ?: minOf(text.length, expected.length)
                fail("after 20 s: ${items.size} items, text ${text.length} of ${expected.length} chars, first divergence at $diverges, lastSeq ${chat.state.value.lastSeq}")
            }
            assertEquals(1, chat.state.value.items.size)
        } finally {
            chat.close()
            scope.cancel()
        }
    }

    @Test fun cardsAnsweredElsewhereAreCancelledAfterReattach() = test { peer, chat ->
        peer.on("session.resume", resumeResult(openRequests = "[$APPROVAL_REQUEST,$CLARIFY_REQUEST]"))
        chat.open("stored1")
        // The other client answered both; Hermes lists neither any more and emits no event.
        peer.on("session.activate", activateResult())
        peer.on("session.events.since", sinceResult("[]", latestSeq = 0, openRequests = "[]"))

        dropConnection(peer)

        assertEquals(
            listOf(CardStatus.Cancelled("answered elsewhere"), CardStatus.Cancelled("answered elsewhere")),
            cardStatuses(chat),
        )
    }

    @Test fun cardMissingFromEventsSinceIsCancelled() = test { peer, chat ->
        peer.on("session.resume", resumeResult(openRequests = "[$APPROVAL_REQUEST]"))
        chat.open("stored1")
        peer.on("session.activate", """{"session_id":"live1","messages":[],"running":false,"open_requests":[$APPROVAL_REQUEST]}""")
        peer.on("session.events.since", sinceResult("[]", latestSeq = 0, openRequests = "[]"))

        dropConnection(peer)

        assertEquals(CardStatus.Cancelled("answered elsewhere"), (chat.state.value.items.single() as ChatItem.Approval).status)
    }

    @Test fun answeredCardStillListedGoesBackToOpen() = test { peer, chat ->
        peer.on("session.resume", resumeResult(openRequests = "[$APPROVAL_REQUEST,$CLARIFY_REQUEST]"))
        chat.open("stored1")
        chat.answerApproval("srq-1", ApprovalChoice.ONCE)
        chat.answerClarify("srq-2", mapOf("q1" to listOf("red"), "q2" to listOf("a")))
        // The answer frames were lost: Hermes still waits on both.
        peer.on("session.activate", """{"session_id":"live1","messages":[],"running":false,"open_requests":[$APPROVAL_REQUEST,$CLARIFY_REQUEST]}""")
        peer.on("session.events.since", sinceResult("[]", latestSeq = 0, openRequests = "[$APPROVAL_REQUEST,$CLARIFY_REQUEST]"))

        dropConnection(peer)

        assertEquals(listOf(CardStatus.Open, CardStatus.Open), cardStatuses(chat))
    }

    private fun cardStatuses(chat: ChatController) =
        chat.state.value.items.map { (it as? ChatItem.Approval)?.status ?: (it as ChatItem.Clarify).status }

    private val lateApproval = RpcFrame.ServerRequest(
        "srq-3", "approval", obj("""{"session_id":"live1","request_id":"r3","command":"make"}"""),
    )

    /** Hermes took its snapshot, then a new approval's frame reached the app before the reply did. */
    private suspend fun deliverLateApproval(peer: FakePeer, chat: ChatController) {
        peer.serverRequests.tryEmit(lateApproval)
        chat.state.first { state -> state.items.any { it is ChatItem.Approval && it.requestId == "srq-3" } }
    }

    @Test fun requestArrivingWhileEventsSinceIsAnsweredStaysOpen() = test { peer, chat ->
        peer.on("session.create", resumeResult())
        chat.startNew()
        peer.on("session.events.since") {
            deliverLateApproval(peer, chat)
            Json.parseToJsonElement(sinceResult("[]", latestSeq = 0, openRequests = "[]"))
        }

        dropConnection(peer)

        val card = chat.state.value.items.single() as ChatItem.Approval
        assertEquals("srq-3", card.requestId)
        assertEquals(CardStatus.Open, card.status)
    }

    @Test fun requestArrivingWhileActivateIsAnsweredStaysOpen() = test { peer, chat ->
        peer.on("session.resume", resumeResult(openRequests = "[$APPROVAL_REQUEST]"))
        chat.open("stored1")
        peer.on("session.activate") {
            deliverLateApproval(peer, chat)
            Json.parseToJsonElement(activateResult(openRequests = "[$APPROVAL_REQUEST]"))
        }
        val late = """{"id":"srq-3","method":"approval","params":${lateApproval.params}}"""
        peer.on("session.events.since", sinceResult("[]", latestSeq = 0, openRequests = "[$APPROVAL_REQUEST,$late]"))

        dropConnection(peer)

        assertEquals(listOf("srq-1", "srq-3"), chat.state.value.items.map { (it as ChatItem.Approval).requestId })
        assertEquals(listOf(CardStatus.Open, CardStatus.Open), cardStatuses(chat))
    }

    @Test fun requestThatTimedOutWhileAwayIsExpiredAfterReattach() = test { peer, chat ->
        peer.on("session.resume", resumeResult(openRequests = "[$APPROVAL_REQUEST]"))
        chat.open("stored1")
        // While the app was away Hermes timed the approval out and asked a question that is still open.
        peer.on("session.activate", activateResult(openRequests = "[$CLARIFY_REQUEST]"))
        val timedOut = """{"type":"request.cancel","session_id":"live1","seq":1,"payload":{"id":"srq-1","method":"approval","reason":"timeout"}}"""
        peer.on("session.events.since", sinceResult("[$timedOut]", latestSeq = 1, openRequests = "[$CLARIFY_REQUEST]"))

        dropConnection(peer)

        assertEquals(listOf(CardStatus.Expired, CardStatus.Open), cardStatuses(chat))
    }

    @Test fun cardAnsweredWhileEventsSinceIsInFlightKeepsItsAnswer() = test { peer, chat ->
        peer.on("session.resume", resumeResult(openRequests = "[$APPROVAL_REQUEST]"))
        chat.open("stored1")
        peer.on("session.events.since") {
            // Hermes settles the answer frame at once, but its snapshot was taken before it did.
            chat.answerApproval("srq-1", ApprovalChoice.ONCE)
            Json.parseToJsonElement(sinceResult("[]", latestSeq = 0, openRequests = "[$APPROVAL_REQUEST]"))
        }

        dropConnection(peer)

        assertEquals(listOf("srq-1" to obj("""{"choice":"once"}""")), peer.answers)
        assertEquals(CardStatus.Answered("Allowed once"), (chat.state.value.items.single() as ChatItem.Approval).status)

        // Had that answer frame been lost, the next resync, sent after the answer, reopens the card.
        peer.on("session.events.since", sinceResult("[]", latestSeq = 0, openRequests = "[$APPROVAL_REQUEST]"))

        dropConnection(peer)

        assertEquals(CardStatus.Open, (chat.state.value.items.single() as ChatItem.Approval).status)
    }

    @Test fun cancelHeldWhileEventsSinceIsInFlightShowsItsReason() = test { peer, chat ->
        peer.on("session.resume", resumeResult(openRequests = "[$APPROVAL_REQUEST]"))
        chat.open("stored1")
        peer.on("session.events.since") {
            // Hermes read its replay, then timed the approval out before listing the open requests.
            peer.event("request.cancel", """{"id":"srq-1","method":"approval","reason":"timeout"}""", seq = 1)
            Json.parseToJsonElement(sinceResult("[]", latestSeq = 0, openRequests = "[]"))
        }

        dropConnection(peer)

        assertEquals(CardStatus.Expired, (chat.state.value.items.single() as ChatItem.Approval).status)
    }

    @Test fun answerApprovalAfterDeadlineIsRefused() = runTest(UnconfinedTestDispatcher()) {
        var now = NOW
        val peer = FakePeer()
        val chat = ChatController(peer, backgroundScope) { now }
        peer.on("session.resume", resumeResult(openRequests = "[$APPROVAL_REQUEST]"))
        chat.open("stored1")
        now = NOW.plusSeconds(APPROVAL_TIMEOUT_SECONDS)

        try {
            chat.answerApproval("srq-1", ApprovalChoice.ONCE)
            fail("expected AnswerRefusedException")
        } catch (_: AnswerRefusedException) {
        }
        assertTrue(peer.answers.isEmpty())
        assertEquals(CardStatus.Open, (chat.state.value.items.single() as ChatItem.Approval).status)
    }
}

private const val OWNED_ELSEWHERE = "This chat is open in another Hermes window/terminal. Use it there, or start a new chat here."
