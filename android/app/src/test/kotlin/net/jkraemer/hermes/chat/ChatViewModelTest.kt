package net.jkraemer.hermes.chat

import android.content.Context
import android.os.Looper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import net.jkraemer.hermes.core.chat.ApprovalChoice
import net.jkraemer.hermes.core.options.ModelRef
import net.jkraemer.hermes.core.rpc.ConnectionState
import net.jkraemer.hermes.core.chat.ChatItem
import net.jkraemer.hermes.settings.DraftKey
import net.jkraemer.hermes.settings.DraftStore
import net.jkraemer.hermes.settings.NeedsAnswerStore
import net.jkraemer.hermes.settings.SeenStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Instant

private val NOW = Instant.parse("2026-11-05T12:00:00Z")
private const val OPEN_APPROVAL =
    """{"session_id":"live1","stored_session_id":"stored1","messages":[],"running":true,"prompts":[
        {"kind":"approval","prompt_id":"p1","execution_generation":1,"command":"rm x","choices":["once","deny"]}]}"""

private const val OPEN_CLARIFY =
    """{"session_id":"live1","stored_session_id":"stored1","messages":[],"running":true,"prompts":[
        {"kind":"clarify","prompt_id":"c1","execution_generation":1,"question":"Colour?","choices":["red"],"multi_select":false}]}"""

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChatViewModelTest {
    private val peer = FakePeer()
    private val needsAnswer = MutableStateFlow(emptySet<String>())
    private lateinit var seenStore: SeenStore
    private lateinit var pushed: NeedsAnswerStore
    private lateinit var drafts: DraftStore
    private var storeNow = NOW
    private val visibleSession = MutableStateFlow<String?>(null)

    @Before
    fun setUp() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("hermes-vm-test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        seenStore = SeenStore(prefs)
        pushed = NeedsAnswerStore(prefs) { storeNow }
        drafts = DraftStore(prefs)
    }

    private val followed = mutableListOf<String>()
    private var followFailure: Exception? = null

    private fun viewModel(id: String? = "stored1", pendingMessage: String? = null) =
        ChatViewModel(
            peer, id, null, needsAnswer, seenStore, pendingMessage = pendingMessage, pushed = pushed, visibleSession = visibleSession,
            follow = { sessionId -> followFailure?.let { throw it }; followed += sessionId }, modelDefaults = unusedModelDefaults(),
            drafts = drafts,
        ) { NOW }

    private fun submitted() = peer.calls.filter { it.first == "prompt.submit" }.map { (it.second["text"] as kotlinx.serialization.json.JsonPrimitive).content }

    /** Lets the view model's coroutines, which run on the main looper, catch up. */
    private fun settle() {
        repeat(5) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** Settles until [done], for work that also runs off the main looper. */
    private fun settleUntil(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!done()) {
            check(System.currentTimeMillis() < deadline) { "timed out" }
            settle()
        }
    }

    @Test
    fun aClosedChatDoesNotOpenWhenTheConnectionReturns() {
        peer.state.value = ConnectionState.Connecting
        val chat = viewModel()
        settle()
        chat.close()

        peer.state.value = ConnectionState.Ready
        settle()

        assertTrue(peer.calls.none { it.first == "session.resume" || it.first == "session.create" })
    }

    @Test
    fun aClosedNewChatDoesNotCreateASession() {
        peer.state.value = ConnectionState.Connecting
        val chat = viewModel(id = null)
        settle()
        chat.close()

        peer.state.value = ConnectionState.Ready
        settle()

        assertTrue(peer.calls.none { it.first == "session.create" })
    }

    @Test
    fun aChatClosedWhileOpeningStaysOutOfNeedsAnswerAndSeenStore() {
        peer.resume = OPEN_APPROVAL
        val gate = CompletableDeferred<Unit>()
        peer.openGate = gate
        val chat = viewModel()
        chat.setVisible(true)
        settle()
        assertTrue(peer.calls.any { it.first == "session.resume" })
        chat.close()

        gate.complete(Unit)
        settle()

        assertTrue(needsAnswer.value.isEmpty())
        assertTrue(seenStore.lastOpened().isEmpty())
    }

    @Test
    fun aChatClosedWithAnOpenApprovalHandsItToThePushStoreUntilItsDeadline() {
        peer.resume = OPEN_APPROVAL
        val chat = viewModel()
        settle()
        val deadline = chat.chat.value.items.filterIsInstance<ChatItem.Approval>().single().deadline

        chat.close()

        assertEquals(emptySet<String>(), needsAnswer.value)
        assertEquals(setOf("stored1"), pushed.sessions.value)
        storeNow = deadline.minusSeconds(1)
        pushed.dropExpired()
        assertEquals(setOf("stored1"), pushed.sessions.value)
        storeNow = deadline
        pushed.dropExpired()
        assertEquals(emptySet<String>(), pushed.sessions.value)
    }

    @Test
    fun aChatClosedWithAnOpenQuestionHandsItToThePushStoreForAnHour() {
        peer.resume = OPEN_CLARIFY
        val chat = viewModel()
        settle()

        chat.close()

        assertEquals(emptySet<String>(), needsAnswer.value)
        storeNow = NOW.plusSeconds(3599)
        pushed.dropExpired()
        assertEquals(setOf("stored1"), pushed.sessions.value)
        storeNow = NOW.plusSeconds(3600)
        pushed.dropExpired()
        assertEquals(emptySet<String>(), pushed.sessions.value)
    }

    @Test
    fun theChatsPushedSessionIsNotClearedWhileItsRequestsAreStillLoading() {
        peer.resume = OPEN_APPROVAL
        pushed.add("stored1", "r1", NOW.plusSeconds(300))
        val gate = CompletableDeferred<Unit>()
        peer.openGate = gate
        viewModel()
        settle()

        Thread { gate.complete(Unit) }.start()
        settleUntil { needsAnswer.value.contains("stored1") }
        settle()

        assertEquals(setOf("stored1"), pushed.sessions.value)
    }

    @Test
    fun aChatOpenedWithoutOpenRequestsClearsThePushedSessionOnceOpen() {
        peer.resume = """{"session_id":"live1","stored_session_id":"stored1","messages":[],"running":false,"prompts":[]}"""
        pushed.add("stored1", "r1", NOW.plusSeconds(300))
        val gate = CompletableDeferred<Unit>()
        peer.openGate = gate
        viewModel()
        settle()
        assertEquals(setOf("stored1"), pushed.sessions.value)

        Thread { gate.complete(Unit) }.start()
        settleUntil { pushed.sessions.value.isEmpty() }
    }

    @Test
    fun aChatWithoutAnOpenCardTakesItsSessionOutOfNeedsAnswerAndThePushStore() {
        peer.resume = """{"session_id":"live1","stored_session_id":"stored1","messages":[],"running":false,"prompts":[]}"""
        needsAnswer.value = setOf("stored1", "other")
        pushed.add("stored1", "r1", NOW.plusSeconds(300))
        pushed.add("other", "r2", NOW.plusSeconds(300))

        viewModel()
        settle()

        assertEquals(setOf("other"), needsAnswer.value)
        assertEquals(setOf("other"), pushed.sessions.value)
    }

    @Test
    fun aChatWithAnOpenCardLeavesThePushStoreAlone() {
        peer.resume = OPEN_APPROVAL
        pushed.add("stored1", "r1", NOW.plusSeconds(300))

        viewModel()
        settle()

        assertEquals(setOf("stored1"), pushed.sessions.value)
    }

    @Test
    fun theSessionOnScreenIsTheOneOfTheVisibleChat() {
        peer.resume = """{"session_id":"live1","stored_session_id":"stored1","messages":[],"running":false,"prompts":[]}"""
        val chat = viewModel()
        settle()
        assertNull(visibleSession.value)

        chat.setVisible(true)
        settle()
        assertEquals("stored1", visibleSession.value)

        chat.setVisible(false)
        settle()
        assertNull(visibleSession.value)

        chat.setVisible(true)
        settle()
        chat.close()
        assertNull(visibleSession.value)
    }

    @Test
    fun aReplyCompletedWhileNotVisibleIsMarkedSeenOnceVisible() {
        peer.resume = """{"session_id":"live1","stored_session_id":"stored1","messages":[],"running":true,"prompts":[]}"""
        val chat = viewModel()
        settle()
        assertFalse(seenStore.lastOpened().containsKey("stored1"))

        chat.setVisible(true)
        settle()
        assertEquals(NOW, seenStore.lastOpened()["stored1"])
    }

    @Test
    fun aReplyCompletingInTheBackgroundIsNotMarkedSeen() {
        peer.resume = """{"session_id":"live1","stored_session_id":"stored1","messages":[],"running":true,"prompts":[]}"""
        val chat = viewModel()
        chat.setVisible(true)
        settle()
        chat.setVisible(false)
        seenStore.markOpened("stored1", Instant.EPOCH)

        peer.event("message.complete", """{"text":"done"}""")
        settle()

        assertEquals(Instant.EPOCH, seenStore.lastOpened()["stored1"])
    }

    @Test
    fun finishedRepliesAreParsedOnceAndKeptForTheChat() {
        peer.resume = """{"session_id":"live1","stored_session_id":"stored1","messages":[
            {"role":"user","text":"hi"},{"role":"assistant","text":"# Hello\n\nThere."}],"running":false,"prompts":[]}"""
        val chat = viewModel()
        settleUntil { chat.parsedReplies.value.isNotEmpty() }
        val parsed = chat.parsedReplies.value.getValue("# Hello\n\nThere.")
        assertEquals("# Hello\n\nThere.", parsed.content)

        peer.event("message.delta", """{"text":"More"}""")
        settle()

        assertSame(parsed, chat.parsedReplies.value["# Hello\n\nThere."])
    }

    @Test
    fun aStreamingReplyIsParsedOnlyOnceItIsFinished() {
        peer.resume = """{"session_id":"live1","stored_session_id":"stored1","messages":[],"running":true,"prompts":[]}"""
        val chat = viewModel()
        settle()
        peer.event("message.delta", """{"text":"Hel"}""")
        settle()
        assertTrue(chat.parsedReplies.value.isEmpty())

        peer.event("message.complete", """{"text":"Hello"}""")
        settleUntil { chat.parsedReplies.value.isNotEmpty() }

        assertEquals(setOf("Hello"), chat.parsedReplies.value.keys)
    }

    @Test
    fun aPendingMessageIsSentOnceTheChatIsOpen() {
        peer.state.value = ConnectionState.Connecting
        viewModel(pendingMessage = "What was the second mail?")
        settle()
        assertEquals(emptyList<String>(), submitted())

        peer.state.value = ConnectionState.Ready
        settleUntil { submitted().isNotEmpty() }

        assertEquals(listOf("What was the second mail?"), submitted())
        assertTrue(peer.calls.indexOfFirst { it.first == "session.resume" } < peer.calls.indexOfFirst { it.first == "prompt.submit" })
    }

    @Test
    fun aPendingMessageIsSentOnlyOnceWhenTheChatIsOpenedAgain() {
        val chat = viewModel(pendingMessage = "hello")
        settleUntil { submitted().isNotEmpty() }

        chat.retryOpen()
        settleUntil { peer.calls.count { it.first == "session.resume" } == 2 }
        settle()

        assertEquals(listOf("hello"), submitted())
    }

    @Test
    fun aPendingMessageWaitsForARetryAfterAFailedOpenAndIsSentOnce() {
        peer.refusing = setOf("session.resume")
        val chat = viewModel(pendingMessage = "hello")
        settleUntil { chat.openFailed.value }
        assertEquals(emptyList<String>(), submitted())

        peer.refusing = emptySet()
        chat.retryOpen()
        settleUntil { submitted().isNotEmpty() }
        chat.retryOpen()
        settleUntil { peer.calls.count { it.first == "session.resume" } == 3 }
        settle()

        assertEquals(listOf("hello"), submitted())
    }

    private fun methods() = peer.calls.map { it.first }

    @Test
    fun theCatalogIsLoadedOnceTheChatIsOpen() {
        val chat = viewModel()
        settleUntil { chat.commands.value != null }

        assertEquals(listOf("/title", "/compress", "/new", "/context", "/arxiv"), chat.commands.value!!.entries.map { it.name })
        val live = peer.calls.first { it.first == "commands.catalog" }.second["session_id"]
        assertEquals("\"live1\"", live.toString())
    }

    @Test
    fun unknownSlashTextIsSentAsPrompt() {
        val chat = viewModel()
        settleUntil { chat.commands.value != null }

        chat.send("/etc/hosts looks wrong")
        settleUntil { submitted().isNotEmpty() }

        assertEquals(listOf("/etc/hosts looks wrong"), submitted())
        assertFalse("slash.exec" in methods())
    }

    @Test
    fun globalConfigCommandIsSentAsPrompt() {
        val chat = viewModel()
        settleUntil { chat.commands.value != null }

        chat.send("/personality pirate")
        settleUntil { submitted().isNotEmpty() }

        assertEquals(listOf("/personality pirate"), submitted())
        assertFalse("slash.exec" in methods())
    }

    @Test
    fun knownCommandRunsCommand() {
        val chat = viewModel()
        settleUntil { chat.commands.value != null }

        chat.send("/title X")
        settleUntil { "slash.exec" in methods() }

        assertEquals("\"title X\"", peer.calls.first { it.first == "slash.exec" }.second["command"].toString())
        assertTrue(submitted().isEmpty())
    }

    /** `/title` publishes no event; the chat reads the title Hermes stored, which may differ from what was typed. */
    @Test
    fun aTitleCommandShowsTheTitleHermesStored() {
        val chat = viewModel()
        settleUntil { chat.commands.value != null }
        peer.results["session.info"] = """{"title":"Renamed","model":"m"}"""

        chat.send("/title  Renamed ")
        settleUntil { chat.title.value == "Renamed" }

        assertEquals(obj("""{"session_id":"live1"}"""), peer.calls.single { it.first == "session.info" }.second)
    }

    @Test
    fun aTitleCommandWithoutANameLeavesTheTitle() {
        val chat = viewModel()
        settleUntil { chat.commands.value != null }

        chat.send("/title")
        settleUntil { "slash.exec" in methods() }
        settle()

        assertTrue("session.info" !in methods())
    }

    @Test
    fun commandWaitsForCatalog() {
        val gate = CompletableDeferred<Unit>()
        peer.catalogGate = gate
        val chat = viewModel()
        settleUntil { "commands.catalog" in methods() }

        chat.send("/title X")
        settle()
        assertFalse("slash.exec" in methods())
        assertTrue(submitted().isEmpty())

        gate.complete(Unit)
        settleUntil { "slash.exec" in methods() }

        assertEquals(1, methods().count { it == "commands.catalog" })
        assertTrue(submitted().isEmpty())
    }

    @Test
    fun plainTextDoesNotWaitForTheCatalog() {
        peer.catalogGate = CompletableDeferred()
        val chat = viewModel()
        settleUntil { "commands.catalog" in methods() }

        chat.send("hello")
        settleUntil { submitted().isNotEmpty() }

        assertEquals(listOf("hello"), submitted())
    }

    @Test
    fun aCommandIsNeverSentAsPromptWhenTheCatalogCannotBeLoaded() {
        peer.failing = setOf("commands.catalog")
        val chat = viewModel()
        settleUntil { "commands.catalog" in methods() }

        chat.send("/title X")
        settleUntil { chat.message.value != null }

        assertEquals("Couldn't load commands", chat.message.value)
        assertFalse("slash.exec" in methods())
        assertTrue(submitted().isEmpty())
    }

    @Test
    fun openingTheMenuRetriesAFailedCatalogLoad() {
        peer.failing = setOf("commands.catalog")
        val chat = viewModel()
        settleUntil { "commands.catalog" in methods() }
        settle()
        assertNull(chat.commands.value)

        peer.failing = emptySet()
        chat.menuOpened()
        settleUntil { chat.commands.value != null }
    }

    @Test
    fun outcomesBecomeEffects() {
        val chat = viewModel()
        settleUntil { chat.commands.value != null }

        chat.send("/new")
        settleUntil { chat.effect.value != null }
        assertEquals(ChatEffect.NewChat, chat.effect.value)

        chat.effectHandled()
        assertNull(chat.effect.value)
    }

    private val flash = ModelRef("openrouter", "deepseek/deepseek-v4-flash")

    @Test
    fun aCleanSwitchKeepsAnErrorShowing() {
        val chat = viewModel()
        settleUntil { chat.chat.value.liveSessionId != null }
        peer.refusing = setOf("config.set")
        chat.setFast(true)
        settleUntil { chat.message.value != null }
        val error = chat.message.value

        peer.refusing = emptySet()
        peer.results["session.mutate"] = """{"revision":1,"execution_generation":0,"model":"${flash.model}","provider":"openrouter"}"""
        chat.switchModel(flash)
        settleUntil { peer.calls.any { it.first == "session.mutate" } }
        settle()

        assertEquals(error, chat.message.value)
    }

    @Test
    fun aConfirmedPickIsSentWithTheConfirmToken() {
        val chat = viewModel()
        settleUntil { chat.chat.value.liveSessionId != null }
        peer.results["session.mutate"] = """{"status":"confirmation_required","confirm_required":true,"confirm":"tok","confirm_message":"costly"}"""
        chat.switchModel(flash)
        settleUntil { chat.pendingConfirmation.value != null }
        assertEquals("costly", chat.pendingConfirmation.value?.message)

        peer.results["session.mutate"] = """{"revision":1,"execution_generation":0,"model":"${flash.model}","provider":"openrouter"}"""
        chat.confirmModel()
        settleUntil { peer.calls.count { it.first == "session.mutate" } == 2 }

        assertEquals(
            obj("""{"model":"${flash.model}","provider":"openrouter","confirm":"tok"}"""),
            peer.calls.last { it.first == "session.mutate" }.second["payload"],
        )
        assertNull(chat.pendingConfirmation.value)
    }

    @Test
    fun aTypedPickAskedAboutAgainWaitsForTheNewConfirmation() {
        val chat = viewModel()
        settleUntil { chat.commands.value != null }
        peer.results["session.mutate"] = """{"status":"confirmation_required","confirm_required":true,"confirm":"tok1","confirm_message":"costly"}"""
        chat.send("/model m")
        settleUntil { chat.pendingConfirmation.value != null }

        // Hermes binds the token to the session's revision, which moved meanwhile.
        peer.results["session.mutate"] = """{"status":"confirmation_required","confirm_required":true,"confirm":"tok2","confirm_message":"still costly"}"""
        chat.confirmModel()
        settleUntil { chat.pendingConfirmation.value != null }
        val pending = chat.pendingConfirmation.value!!
        assertEquals(listOf("still costly", "tok2", "true"), listOf(pending.message, pending.confirm, pending.inChat.toString()))

        peer.results["session.mutate"] = """{"revision":2,"execution_generation":0,"model":"m","provider":"p"}"""
        chat.confirmModel()
        settleUntil { peer.calls.count { it.first == "session.mutate" } == 3 }
        assertEquals(obj("""{"model":"m","confirm":"tok2"}"""), peer.calls.last { it.first == "session.mutate" }.second["payload"])
    }

    @Test
    fun aFailedModelLoadIsRecordedAndTriedAgain() {
        val chat = viewModel()
        settleUntil { chat.chat.value.liveSessionId != null }
        peer.refusing = setOf("model.options")

        chat.loadModelCatalog()
        settleUntil { chat.modelCatalogFailed.value }
        assertNull(chat.modelCatalog.value)

        peer.refusing = emptySet()
        peer.results["model.options"] = """{"providers":[]}"""
        chat.loadModelCatalog()
        settleUntil { chat.modelCatalog.value != null }
        assertFalse(chat.modelCatalogFailed.value)
    }

    @Test
    fun aDeferredSwitchIsNoLongerNotedOnceTheNextTurnStarts() {
        peer.resume = """{"session_id":"live1","stored_session_id":"stored1","messages":[],"running":true,"prompts":[]}"""
        peer.results["session.mutate"] = """{"status":"deferred","model":"${flash.model}","revision":0,"execution_generation":0}"""
        val chat = viewModel()
        settleUntil { chat.chat.value.running }
        chat.switchModel(flash)
        settleUntil { chat.switchDeferred.value }

        peer.event("message.complete", """{"text":"done"}""")
        settleUntil { !chat.chat.value.running }
        assertTrue(chat.switchDeferred.value)

        chat.send("next")
        settleUntil { !chat.switchDeferred.value }
    }

    @Test
    fun aNewChatFollowsItsStoredSessionWhenTheFirstMessageIsSent() {
        val chat = viewModel(id = null)
        settleUntil { chat.chat.value.storedSessionId != null }
        assertEquals(emptyList<String>(), followed)

        chat.send("hello")
        settleUntil { followed.isNotEmpty() }

        assertEquals(listOf("stored1"), followed)
    }

    @Test
    fun aChatStartsWithItsStoredDraft() {
        drafts.save(DraftKey.Chat("stored1"), "half a thought")

        assertEquals("half a thought", viewModel("stored1").draft)
    }

    @Test
    fun whatTheComposerReportsIsSavedForTheChat() {
        val chat = viewModel("stored1")

        chat.draftChanged("abc")
        assertEquals(mapOf(DraftKey.Chat("stored1") to "abc"), drafts.drafts.value)

        chat.draftChanged("")
        assertEquals(emptyMap<DraftKey, String>(), drafts.drafts.value)
    }

    @Test
    fun aNewChatKeepsItsDraftInTheNewChatSlotUntilItsFirstMessage() {
        drafts.save(DraftKey.NewChat, "earlier")
        val chat = viewModel(id = null)
        settleUntil { chat.chat.value.storedSessionId != null }
        assertEquals("earlier", chat.draft)

        // Hermes gave the session its id already, but nothing was said in it.
        chat.draftChanged("hello")
        assertEquals(mapOf(DraftKey.NewChat to "hello"), drafts.drafts.value)

        // What the composer reports when it sends.
        chat.draftChanged("")
        chat.send("hello")
        settleUntil { chat.chat.value.items.isNotEmpty() }
        chat.draftChanged("next")

        assertEquals(mapOf(DraftKey.Chat("stored1") to "next"), drafts.drafts.value)
    }

    @Test
    fun theDraftIsWhatTheStoreHoldsWhenTheComposerAsks() {
        val chat = viewModel("stored1")

        drafts.save(DraftKey.Chat("stored1"), "typed elsewhere")

        assertEquals("typed elsewhere", chat.draft)
    }

    @Test
    fun aNoticeInANewChatDoesNotMakeItsDraftTheSessions() {
        peer.results["slash.exec"] = """{"output":"Title set"}"""
        val chat = viewModel(id = null)
        settleUntil { chat.commands.value != null }
        chat.send("/title X")
        settleUntil { chat.chat.value.items.isNotEmpty() }

        // Nothing was said to Hermes, so the session is not listed: the text stays the new chat's.
        chat.draftChanged("hello")

        assertEquals(mapOf(DraftKey.NewChat to "hello"), drafts.drafts.value)
    }

    @Test
    fun furtherMessagesDoNotFollowAgain() {
        val chat = viewModel()
        settleUntil { chat.chat.value.storedSessionId != null }

        chat.send("one")
        settleUntil { followed.isNotEmpty() }
        chat.send("two")
        settleUntil { submitted().size == 2 }
        settle()

        assertEquals(listOf("stored1"), followed)
    }

    @Test
    fun aCommandFollowsToo() {
        val chat = viewModel()
        settleUntil { chat.commands.value != null }

        chat.send("/title Hi")
        settleUntil { followed.isNotEmpty() }

        assertEquals(listOf("stored1"), followed)
    }

    @Test
    fun openingAChatWithoutSendingFollowsNothing() {
        val chat = viewModel()
        settleUntil { chat.chat.value.storedSessionId != null }
        settle()

        assertEquals(emptyList<String>(), followed)
    }

    @Test
    fun aFailingFollowStillSendsTheMessageWithoutAMessage() {
        followFailure = java.io.IOException("offline")
        val chat = viewModel()
        settleUntil { chat.chat.value.storedSessionId != null }

        chat.send("hello")
        settleUntil { submitted().isNotEmpty() }
        settle()

        assertEquals(listOf("hello"), submitted())
        assertNull(chat.message.value)
    }

    @Test
    fun aFollowThatFailedIsTriedAgainWithTheNextMessage() {
        followFailure = java.io.IOException("offline")
        val chat = viewModel()
        settleUntil { chat.chat.value.storedSessionId != null }
        chat.send("one")
        settleUntil { submitted().size == 1 }
        settle()

        followFailure = null
        chat.send("two")
        settleUntil { followed.isNotEmpty() }

        assertEquals(listOf("stored1"), followed)
    }
}
