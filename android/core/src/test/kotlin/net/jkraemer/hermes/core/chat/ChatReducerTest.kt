package net.jkraemer.hermes.core.chat

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.Json
import net.jkraemer.hermes.core.rpc.RpcFrame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import java.time.Instant

class ChatReducerTest {
    private val now = Instant.parse("2026-11-05T12:00:00Z")
    private val empty = ChatState(liveSessionId = "live")

    private fun obj(json: String) = Json.parseToJsonElement(json) as JsonObject

    private fun event(type: String, payload: String = "{}", seq: Long? = null, session: String? = "live") =
        ChatInput.Event(RpcFrame.Event(type, session, seq, obj(payload)), now)

    private fun prompt(payload: String) = ChatInput.Prompt(obj(payload), now)

    private fun run(state: ChatState, vararg inputs: ChatInput) = inputs.fold(state) { s, i -> reduce(s, i) }

    /** The card an approval prompt with [fields] (besides its id, kind and generation) opens. */
    private fun approval(fields: String = """"command":"rm x"""") =
        run(empty, prompt("""{"kind":"approval","prompt_id":"p1","execution_generation":1,$fields}""")).items.single() as ChatItem.Approval

    private val ChatState.statuses: List<CardStatus>
        get() = items.map { (it as? ChatItem.Approval)?.status ?: (it as ChatItem.Clarify).status }

    @Test fun aTranscriptUserRowKeepsItsDisplayKind() {
        val messages = listOf(
            obj("""{"role":"user","text":"/attention-check","display_kind":"skill_invocation"}"""),
            obj("""{"role":"user","text":"[Note: model switched]","display_kind":"model_switch"}"""),
            obj("""{"role":"user","text":"thanks"}"""),
        )
        val state = reduce(empty, ChatInput.Transcript(messages, running = false))
        assertEquals(
            listOf(
                ChatItem.User("/attention-check", displayKind = "skill_invocation"),
                ChatItem.User("[Note: model switched]", displayKind = "model_switch"),
                ChatItem.User("thanks"),
            ),
            state.items,
        )
    }

    @Test fun transcriptMapsRoles() {
        val messages = listOf(
            obj("""{"role":"user","text":"hi","unknown":1}"""),
            obj("""{"role":"assistant","content":"hello"}"""),
            obj("""{"role":"tool","name":"ls","tool_call_id":"t1","text":"out"}"""),
            obj("""{"role":"tool","name":"cat","tool_call_id":"t2"}"""),
        )
        val state = reduce(empty, ChatInput.Transcript(messages, running = true))
        assertEquals(
            listOf(
                ChatItem.User("hi"),
                ChatItem.Assistant("hello", streaming = false),
                ChatItem.Tools(listOf(ToolCall("t1", "ls", null, true, false), ToolCall("t2", "cat", null, true, false))),
            ),
            state.items,
        )
        assertEquals(true, state.running)
    }

    @Test fun deltasAccumulateIntoStreamingAssistant() {
        val state = run(
            empty,
            ChatInput.UserSent(ChatItem.User("q")),
            event("message.start", seq = 1),
            event("message.delta", """{"text":"Hel"}""", seq = 2),
            event("message.delta", """{"text":"lo"}""", seq = 3),
        )
        assertEquals(listOf(ChatItem.User("q"), ChatItem.Assistant("Hello", streaming = true)), state.items)
        assertEquals(true, state.running)
    }

    @Test fun completeFinalisesText() {
        val state = run(
            empty,
            event("message.start"),
            event("message.delta", """{"text":"He"}"""),
            event("message.complete", """{"text":"Hello","status":"complete"}"""),
        )
        assertEquals(listOf(ChatItem.Assistant("Hello", streaming = false)), state.items)
        assertEquals(false, state.running)
    }

    @Test fun completeWithErrorAddsErrorItem() {
        val state = run(
            empty.copy(running = true),
            event("message.start"),
            event("message.complete", """{"text":"","error":"boom"}"""),
        )
        assertEquals(listOf(ChatItem.Assistant("", streaming = false), ChatItem.Error("boom")), state.items)
        assertEquals(false, state.running)
    }

    @Test fun errorEventAddsErrorItemAndEndsTheTurn() {
        val state = run(
            empty.copy(running = true),
            event("message.start"),
            event("error", """{"message":"provider down"}"""),
        )
        assertEquals(listOf<ChatItem>(ChatItem.Error("provider down")), state.items)
        assertEquals(false, state.running)
    }

    @Test fun consecutiveToolsShareOneItem() {
        val state = run(
            empty,
            event("tool.start", """{"tool_id":"a","name":"ls"}"""),
            event("tool.start", """{"tool_id":"b","name":"cat"}"""),
            event("message.start"),
            event("tool.start", """{"tool_id":"c","name":"rm"}"""),
        )
        assertEquals(3, state.items.size)
        assertEquals(listOf("a", "b"), (state.items[0] as ChatItem.Tools).calls.map { it.toolId })
        assertEquals(listOf("c"), (state.items[2] as ChatItem.Tools).calls.map { it.toolId })
    }

    @Test fun toolCompleteMarksDone() {
        val state = run(
            empty,
            event("tool.start", """{"tool_id":"a","name":"ls"}"""),
            event("tool.start", """{"tool_id":"b","name":"cat"}"""),
            event("tool.complete", """{"tool_id":"a","name":"ls","summary":"3 files"}"""),
        )
        assertEquals(
            ChatItem.Tools(listOf(ToolCall("a", "ls", "3 files", true, false), ToolCall("b", "cat", null, false, false))),
            state.items.single(),
        )
    }

    @Test fun toolCompleteWithErrorMarksFailed() {
        val state = run(
            empty,
            event("tool.start", """{"tool_id":"a","name":"ls"}"""),
            event("tool.start", """{"tool_id":"b","name":"cat"}"""),
            event("tool.start", """{"tool_id":"c","name":"rm"}"""),
            event("tool.complete", """{"tool_id":"a","error":"denied"}"""),
            event("tool.complete", """{"tool_id":"b","status":"error"}"""),
            event("tool.complete", """{"tool_id":"c","error":null,"status":"ok"}"""),
        )
        assertEquals(listOf(true, true, false), (state.items.single() as ChatItem.Tools).calls.map { it.failed })
    }

    @Test fun staleSeqIsIgnored() {
        val state = run(empty, event("message.start", seq = 5), event("message.delta", """{"text":"x"}""", seq = 5))
        assertEquals(listOf(ChatItem.Assistant("", streaming = true)), state.items)
        assertEquals(5, state.lastSeq)
        val later = run(state, event("message.delta", """{"text":"y"}""", seq = 6), event("message.delta", """{"text":"z"}""", seq = 4))
        assertEquals("y", (later.items.single() as ChatItem.Assistant).markdown)
        assertEquals(6, later.lastSeq)
    }

    @Test fun nullSeqIsAppliedWithoutAdvancing() {
        val state = run(empty.copy(lastSeq = 3), event("message.start", seq = null))
        assertEquals(1, state.items.size)
        assertEquals(3, state.lastSeq)
    }

    @Test fun otherSessionEventsAreIgnored() {
        val state = run(empty, event("message.start", seq = 9, session = "other"))
        assertEquals(empty, state)
    }

    @Test fun anApprovalRequestEventAddsACard() {
        val state = run(
            empty,
            event(
                "approval.request",
                """{"kind":"approval","prompt_id":"p1","execution_generation":1,"command":"rm -rf /tmp/x","description":"dangerous deletion",
                   "choices":["once","deny","session","always"],"timeout_s":300}""",
                seq = 7,
            ),
        )
        assertEquals(
            ChatItem.Approval(
                promptId = "p1",
                executionGeneration = 1,
                command = "rm -rf /tmp/x",
                description = "dangerous deletion",
                choices = listOf(ApprovalChoice.ONCE, ApprovalChoice.DENY, ApprovalChoice.SESSION, ApprovalChoice.ALWAYS),
                deadline = now.plusSeconds(300),
                status = CardStatus.Open,
            ),
            state.items.single(),
        )
        assertEquals(7, state.lastSeq)
    }

    @Test fun aRepeatedRequestKeepsOneCard() {
        val payload = """{"kind":"approval","prompt_id":"p1","execution_generation":1,"command":"c","choices":["once","deny"]}"""
        val state = run(empty, event("approval.request", payload, seq = 1), prompt(payload))
        assertEquals(1, state.items.size)
    }

    @Test fun aClarifyRequestEventAddsAOneQuestionCard() {
        val state = run(
            empty,
            event(
                "clarify.request",
                """{"kind":"clarify","prompt_id":"c1","execution_generation":2,"question":"Choose one:",
                   "choices":["red (Recommended)","blue"],"multi_select":false,"timeout_s":600}""",
            ),
        )
        assertEquals(
            ChatItem.Clarify(
                promptId = "c1",
                executionGeneration = 2,
                questions = listOf(ClarifyQuestion("c1", "Choose one:", listOf("red (Recommended)", "blue"), multiSelect = false)),
                status = CardStatus.Open,
            ),
            state.items.single(),
        )
    }

    @Test fun settledLeavesAnAnsweredCardAndClosesAnOpenOne() {
        val cards = run(
            empty,
            prompt("""{"kind":"approval","prompt_id":"p1","execution_generation":1,"command":"c"}"""),
            prompt("""{"kind":"approval","prompt_id":"p2","execution_generation":1,"command":"c"}"""),
            prompt("""{"kind":"clarify","prompt_id":"c1","execution_generation":1,"question":"Which?"}"""),
            prompt("""{"kind":"clarify","prompt_id":"c2","execution_generation":1,"question":"Which?"}"""),
            ChatInput.Responded("p2", CardStatus.Answered("Denied")),
            ChatInput.Responded("c2", CardStatus.Answered("Answered")),
        )
        val state = run(
            cards,
            event("approval.settled", """{"prompt_id":"p1","execution_generation":1}"""),
            event("approval.settled", """{"prompt_id":"p2","execution_generation":1}"""),
            event("clarify.settled", """{"prompt_id":"c1","execution_generation":1}"""),
            event("clarify.settled", """{"prompt_id":"c2","execution_generation":1}"""),
        )
        assertEquals(
            listOf(
                CardStatus.Cancelled("answered elsewhere"),
                CardStatus.Answered("Denied"),
                CardStatus.Cancelled("answered elsewhere"),
                CardStatus.Answered("Answered"),
            ),
            state.statuses,
        )
    }

    /** Hermes settles a timed-out prompt too, when it next lists the session's prompts. */
    @Test fun aSettlementAtOrPastTheDeadlineExpiresTheCard() {
        fun settledAt(at: Instant) = ChatInput.Event(RpcFrame.Event("approval.settled", "live", null, obj("""{"prompt_id":"p1"}""")), at)
        fun clarifySettledAt(at: Instant) = ChatInput.Event(RpcFrame.Event("clarify.settled", "live", null, obj("""{"prompt_id":"c1"}""")), at)
        val cards = run(
            empty,
            prompt("""{"kind":"approval","prompt_id":"p1","execution_generation":1,"command":"c","timeout_s":60}"""),
            prompt("""{"kind":"clarify","prompt_id":"c1","execution_generation":1,"question":"Which?"}"""),
        )

        assertEquals(CardStatus.Cancelled("answered elsewhere"), run(cards, settledAt(now.plusSeconds(59))).statuses.first())
        assertEquals(CardStatus.Expired, run(cards, settledAt(now.plusSeconds(60))).statuses.first())
        assertEquals(CardStatus.Cancelled("answered elsewhere"), run(cards, clarifySettledAt(now.plusSeconds(86_400))).statuses.last())
    }

    @Test fun aSessionsInfoNamesItsTitle() {
        val chat = ChatState(liveSessionId = "live", storedSessionId = "stored")
        fun info(payload: String, session: String? = "live") = RpcFrame.Event("session.info", session, 3, obj(payload))

        assertEquals("Auto title", chat.titleIn(info("""{"model":"m","title":"Auto title"}""")))
        assertEquals("Named", chat.titleIn(info("""{"stored_session_id":"stored","title":"Named"}""", session = null)))
        assertEquals(null, chat.titleIn(info("""{"model":"m","title":"Other"}""", session = "live2")))
        assertEquals(null, chat.titleIn(info("""{"stored_session_id":"stored2","title":"Other"}""")))
        assertEquals(null, chat.titleIn(info("""{"stored_session_id":"stored","pending":[],"running":false}""")))
        assertEquals(null, chat.titleIn(info("""{"model":"m","title":"  "}""")))
        assertEquals(null, chat.titleIn(RpcFrame.Event("session.updated", "live", 3, obj("""{"title":"x"}"""))))
    }

    @Test fun ownAnswerReplacesTheGuessThatThePromptExpired() {
        val state = run(
            empty,
            prompt("""{"kind":"approval","prompt_id":"p1","execution_generation":1,"command":"c","timeout_s":60}"""),
            ChatInput.Event(RpcFrame.Event("approval.settled", "live", null, obj("""{"prompt_id":"p1"}""")), now.plusSeconds(60)),
            ChatInput.Responded("p1", CardStatus.Answered("Allowed once")),
        )
        assertEquals(listOf(CardStatus.Answered("Allowed once")), state.statuses)
    }

    @Test fun ownAnswerReplacesTheGuessThatAnotherClientAnswered() {
        // Hermes broadcasts the settlement before it answers the respond call that caused it.
        val state = run(
            empty,
            prompt("""{"kind":"approval","prompt_id":"p1","execution_generation":1,"command":"c"}"""),
            prompt("""{"kind":"approval","prompt_id":"p2","execution_generation":1,"command":"c"}"""),
            ChatInput.Responded("p2", CardStatus.Answered("Denied")),
            event("approval.settled", """{"prompt_id":"p1"}"""),
            ChatInput.Responded("p1", CardStatus.Answered("Allowed once")),
            ChatInput.Responded("p2", CardStatus.Expired),
        )
        assertEquals(listOf(CardStatus.Answered("Allowed once"), CardStatus.Answered("Denied")), state.statuses)
    }

    @Test fun approvalUsesOfferedChoices() {
        val item = approval(""""command":"c","choices":["once","deny","bogus"]""")
        assertEquals(listOf(ApprovalChoice.ONCE, ApprovalChoice.DENY), item.choices)
        assertEquals("p1", item.promptId)
        assertEquals(1, item.executionGeneration)
        assertEquals(CardStatus.Open, item.status)
    }

    @Test fun approvalWithoutChoicesOffersOnceAndDeny() {
        assertEquals(listOf(ApprovalChoice.ONCE, ApprovalChoice.DENY), approval().choices)
    }

    @Test fun approvalDeadlineDefaultsTo300s() {
        assertEquals(now.plusSeconds(300), approval().deadline)
        assertEquals(now.plusSeconds(60), approval(""""command":"c","timeout_s":60""").deadline)
    }

    @Test fun approvalDeadlineIgnoresOutOfRangeTimeouts() {
        for (bad in listOf("1e30", "0", "-5", "86401")) {
            assertEquals(bad, now.plusSeconds(300), approval(""""command":"c","timeout_s":$bad""").deadline)
        }
        assertEquals(now.plusSeconds(86_400), approval(""""command":"c","timeout_s":86400""").deadline)
    }

    @Test fun answeredMarksCard() {
        val state = run(
            empty,
            prompt("""{"kind":"approval","prompt_id":"p1","execution_generation":1,"command":"c"}"""),
            ChatInput.Responded("p1", CardStatus.Answered("Allowed once")),
            event("approval.settled", """{"prompt_id":"p1"}"""),
        )
        assertEquals(CardStatus.Answered("Allowed once"), (state.items.single() as ChatItem.Approval).status)
    }

    @Test fun aPromptOfAnotherKindLeavesStateUnchanged() {
        assertSame(empty, reduce(empty, prompt("""{"kind":"secret","prompt_id":"x1","execution_generation":1}""")))
    }

    @Test fun unknownEventLeavesStateUnchanged() {
        assertEquals(empty, reduce(empty, event("session.info", """{"x":1}""")))
        assertEquals(empty.copy(lastSeq = 4), reduce(empty, event("session.info", seq = 4)))
    }

    @Test fun completeDropsEmptyStreamingItemLeftByToolOnlyTurn() {
        val state = run(
            empty,
            ChatInput.UserSent(ChatItem.User("q")),
            event("message.start"),
            event("tool.start", """{"tool_id":"t1","name":"ls"}"""),
            event("tool.complete", """{"tool_id":"t1"}"""),
            event("message.complete", """{"text":"done"}"""),
        )
        assertEquals(
            listOf(
                ChatItem.User("q"),
                ChatItem.Tools(listOf(ToolCall("t1", "ls", null, true, false))),
                ChatItem.Assistant("done", streaming = false),
            ),
            state.items,
        )
    }

    @Test fun completeWithoutTextDropsEmptyStreamingItem() {
        val state = run(empty, event("message.start"), event("message.complete"))
        assertEquals(emptyList<ChatItem>(), state.items)
        assertEquals(false, state.running)
    }

    @Test fun errorDropsEmptyStreamingItem() {
        val state = run(empty, event("message.start"), event("error", """{"message":"boom"}"""))
        assertEquals(listOf<ChatItem>(ChatItem.Error("boom")), state.items)
    }

    @Test fun messageStartReusesEmptyStreamingItem() {
        val state = run(
            empty,
            event("message.start"),
            event("tool.start", """{"tool_id":"t1","name":"ls"}"""),
            event("message.start"),
            event("message.delta", """{"text":"hi"}"""),
        )
        assertEquals(1, state.items.count { it is ChatItem.Assistant })
        assertEquals(ChatItem.Assistant("hi", streaming = true), state.items.last())
    }
}
