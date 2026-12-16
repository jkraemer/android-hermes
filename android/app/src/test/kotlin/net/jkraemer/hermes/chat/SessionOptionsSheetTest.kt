package net.jkraemer.hermes.chat

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isNotEnabled
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.assertIsDisplayed
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.JsonPrimitive
import net.jkraemer.hermes.core.options.ModelRef
import net.jkraemer.hermes.core.rpc.ConnectionState
import net.jkraemer.hermes.settings.DraftStore
import net.jkraemer.hermes.settings.SeenStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.time.Instant

private val NOW = Instant.parse("2026-11-05T12:00:00Z")

private val FLASH = ModelRef("openrouter", "deepseek/deepseek-v4-flash")
private val SONNET = ModelRef("openrouter", "anthropic/claude-sonnet-5")
private val GONE = ModelRef("openrouter", "retired/model")

private fun resumeWith(info: String?, running: Boolean = false) =
    """{"session_id":"live1","stored_session_id":"stored1","messages":[],"running":$running,"prompts":[]${info?.let { ""","info":$it""" }.orEmpty()}}"""

private fun info(
    reasoning: String = "high",
    fast: Boolean = false,
    yolo: Boolean = false,
    model: String = FLASH.model,
    approvalMode: String = "manual",
) = """{"model":"$model","provider":"openrouter","reasoning_effort":"$reasoning","fast":$fast,"yolo":$yolo,"approval_mode":"$approvalMode"}"""

/** Flash can run fast and cannot switch reasoning off; Sonnet can switch it off; Mini does no reasoning. */
private const val MODEL_OPTIONS = """
    {"providers":[{"slug":"openrouter","name":"OpenRouter","authenticated":true,
      "models":["deepseek/deepseek-v4-flash","anthropic/claude-sonnet-5","mini/mini"],
      "capabilities":{
        "deepseek/deepseek-v4-flash":{"reasoning":true,"can_disable_reasoning":false,"fast":true},
        "anthropic/claude-sonnet-5":{"reasoning":true,"can_disable_reasoning":true,"fast":false},
        "mini/mini":{"reasoning":false,"fast":false}}}]}
"""

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SessionOptionsSheetTest {
    @get:Rule val compose = createComposeRule()

    private val peer = FakePeer()
    private val favorites = MutableStateFlow(listOf(FLASH, SONNET, GONE))
    private var favoriteShortcuts = 0
    private lateinit var viewModel: ChatViewModel

    private fun show(info: String? = info(), running: Boolean = false) {
        peer.resume = resumeWith(info, running)
        peer.results["model.options"] = MODEL_OPTIONS
        peer.results["config.set"] = """{"value":"high"}"""
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("hermes-sheet-test", Context.MODE_PRIVATE)
        viewModel = ChatViewModel(peer, "stored1", "Chat", MutableStateFlow(emptySet()), SeenStore(prefs), favorites = favorites, modelDefaults = unusedModelDefaults(), drafts = DraftStore(prefs)) { NOW }
        compose.setContent {
            MaterialTheme {
                ChatScreen(
                    viewModel,
                    cron = false,
                    onOpenMenu = {},
                    onNewChat = {},
                    onRetryConnect = {},
                    onStoredSessionId = {},
                    onOpenFavorites = { favoriteShortcuts++ },
                    clock = { NOW },
                    keyboardVisible = false,
                )
            }
        }
        waitUntil { viewModel.chat.value.liveSessionId != null }
        compose.onNodeWithTag("composer").requestFocus()
        compose.waitForIdle()
    }

    /** Emitted events and coroutine hand-backs land on the main looper, which waitUntil alone does not run. */
    private fun waitUntil(condition: () -> Boolean) = compose.waitUntil(10_000) {
        ShadowLooper.idleMainLooper()
        condition()
    }

    private fun waitForText(text: String) = waitUntil { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    private fun waitForSheet() = waitUntil { compose.onAllNodes(hasTestTag("options-sheet")).fetchSemanticsNodes().isNotEmpty() }

    private fun openSheet() {
        compose.onNodeWithTag("model-chip").performClick()
        waitForSheet()
    }

    private fun configSets() = peer.calls.filter { it.first == "config.set" }.map { it.second }

    private fun mutations() = peer.calls.filter { it.first == "session.mutate" }.map { it.second }

    private fun String.param(params: kotlinx.serialization.json.JsonObject) = (params[this] as? JsonPrimitive)?.content

    @Test
    fun chipShowsModelAndReasoning() {
        show()
        compose.onNodeWithText("deepseek-v4-flash · high").assertIsDisplayed()
    }

    @Test
    fun chipOmitsDefaultReasoning() {
        show(info(reasoning = ""))
        compose.onNodeWithText("deepseek-v4-flash").assertIsDisplayed()
    }

    @Test
    fun chipSaysOffForNoReasoning() {
        show(info(reasoning = "none"))
        compose.onNodeWithText("deepseek-v4-flash · off").assertIsDisplayed()
    }

    @Test
    fun chipDisabledWithoutOptions() {
        show(info = null)
        compose.onNodeWithTag("model-chip").assertIsNotEnabled()
    }

    @Test
    fun chipDisabledWhileReconnecting() {
        show()
        compose.onNodeWithText("deepseek-v4-flash · high").assertIsEnabled()

        peer.state.value = ConnectionState.Connecting
        waitForText("Reconnecting…")

        compose.onNodeWithText("deepseek-v4-flash · high").assertIsNotEnabled()
    }

    @Test
    fun sheetListsOfferedFavoritesWithCurrentTicked() {
        show()
        openSheet()
        waitForText(SONNET.model)

        compose.onNode(hasText(FLASH.model) and isSelected()).assertIsDisplayed()
        compose.onNode(hasText(SONNET.model)).assertIsNotSelected()
        compose.onNodeWithText(GONE.model).assertDoesNotExist()
    }

    @Test
    fun tappingAnotherFavoriteSwitchesOnlyTheSession() {
        show()
        openSheet()
        waitForText(SONNET.model)
        peer.results["session.mutate"] = """{"revision":1,"execution_generation":0,"model":"${SONNET.model}","provider":"openrouter"}"""

        compose.onNodeWithText(SONNET.model).performClick()
        waitUntil { compose.onAllNodesWithText(SONNET.model).fetchSemanticsNodes().isNotEmpty() && viewModel.chat.value.options?.model == SONNET.model }

        val mutation = mutations().single()
        assertEquals("model", "operation".param(mutation))
        assertEquals("live1", "session_id".param(mutation))
        assertEquals(obj("""{"model":"${SONNET.model}","provider":"openrouter"}"""), mutation["payload"])
        assertTrue(configSets().isEmpty())
        compose.onNode(hasText(SONNET.model) and isSelected()).assertIsDisplayed()
        compose.onNodeWithText("claude-sonnet-5 · high").assertExists()
    }

    @Test
    fun noFavoritesShowsShortcut() {
        favorites.value = emptyList()
        show()
        openSheet()
        waitForText("No favorite models yet")

        compose.onNodeWithText("Choose favorites").performClick()

        assertEquals(1, favoriteShortcuts)
    }

    @Test
    fun confirmationDialog() {
        show()
        openSheet()
        waitForText(SONNET.model)
        peer.results["session.mutate"] = """{"status":"confirmation_required","confirm_required":true,"confirm":"tok","confirm_message":"costly"}"""

        compose.onNodeWithText(SONNET.model).performClick()
        waitForText("costly")
        assertEquals(1, mutations().size)

        peer.results["session.mutate"] = """{"revision":1,"execution_generation":0,"model":"${SONNET.model}","provider":"openrouter"}"""
        compose.onNodeWithText("Switch").performClick()
        waitUntil { mutations().size == 2 }

        assertEquals(obj("""{"model":"${SONNET.model}","provider":"openrouter","confirm":"tok"}"""), mutations().last()["payload"])
        assertTrue(viewModel.chat.value.items.isEmpty())
    }

    @Test
    fun deferredSwitchShowsNote() {
        show()
        openSheet()
        waitForText(SONNET.model)
        peer.results["session.mutate"] = """{"status":"deferred","model":"${SONNET.model}","revision":0,"execution_generation":0}"""

        compose.onNodeWithText(SONNET.model).performClick()

        waitForText("Applies from the next message")
    }

    @Test
    fun reasoningChoices() {
        show(info(reasoning = "high", model = SONNET.model))
        openSheet()
        waitForText("XHigh")

        for (level in listOf("Off", "Minimal", "Low", "Medium", "High", "XHigh", "Max", "Ultra")) compose.onNodeWithText(level).assertExists()
        compose.onNodeWithText("High").assertIsSelected()
        compose.onNodeWithText("Low").assertIsNotSelected()
    }

    @Test
    fun noReasoningChoiceSelectedForTheDefault() {
        show(info(reasoning = "", model = SONNET.model))
        openSheet()
        waitForText("XHigh")

        for (level in listOf("Off", "Minimal", "Low", "Medium", "High", "XHigh", "Max", "Ultra")) compose.onNodeWithText(level).assertIsNotSelected()
    }

    @Test
    fun tappingAReasoningLevelSetsIt() {
        show(info(reasoning = "high"))
        openSheet()
        waitForText("XHigh")
        peer.results["config.set"] = """{"value":"low"}"""

        compose.onNodeWithText("Low").performClick()
        waitUntil { viewModel.chat.value.options?.reasoning == "low" }

        val set = configSets().single()
        assertEquals("reasoning", "key".param(set))
        assertEquals("low", "value".param(set))
        assertEquals("live1", "session_id".param(set))
        assertTrue("scope" !in set)
        compose.onNodeWithText("Low").assertIsSelected()
    }

    @Test
    fun offIsHiddenWhenTheModelCannotDisableReasoning() {
        show()
        openSheet()
        waitForText(SONNET.model)

        compose.onNodeWithText("Off").assertDoesNotExist()
        compose.onNodeWithText("High").assertExists()
    }

    @Test
    fun offIsOfferedWhenTheModelCanDisableReasoning() {
        show(info(model = SONNET.model))
        openSheet()
        waitForText(SONNET.model)
        waitForText("Off")
    }

    @Test
    fun reasoningHiddenForAModelWithoutIt() {
        show(info(model = "mini/mini"))
        openSheet()
        waitForText(FLASH.model)

        compose.onNodeWithText("Reasoning").assertDoesNotExist()
        compose.onNodeWithText("XHigh").assertDoesNotExist()
    }

    @Test
    fun fastShownOnlyWhenModelHasFast() {
        show()
        openSheet()
        waitForText("Fast mode")
        compose.onNodeWithText("Fast mode").assertIsOff()

        peer.event("session.info", info(model = SONNET.model))
        waitUntil { compose.onAllNodesWithText("Fast mode").fetchSemanticsNodes().isEmpty() }
    }

    @Test
    fun fastSwitchSetsFast() {
        show()
        openSheet()
        waitForText("Fast mode")
        peer.results["config.set"] = """{"value":"fast"}"""

        compose.onNodeWithText("Fast mode").performClick()
        waitUntil { viewModel.chat.value.options?.fast == true }

        val set = configSets().single()
        assertEquals("fast", "key".param(set))
        assertEquals("fast", "value".param(set))
        compose.onNodeWithText("Fast mode").assertIsOn()
    }

    @Test
    fun yoloSwitch() {
        show()
        openSheet()
        waitForText("YOLO (skip approvals)")
        compose.onNodeWithText("YOLO (skip approvals)").assertIsOff()
        peer.results["config.set"] = """{"value":"1"}"""

        compose.onNodeWithText("YOLO (skip approvals)").performClick()
        waitUntil { viewModel.chat.value.options?.yolo == true }

        val set = configSets().single()
        assertEquals("yolo", "key".param(set))
        assertEquals("1", "value".param(set))
        assertEquals("live1", "session_id".param(set))
        assertTrue("scope" !in set)
        compose.onNodeWithText("YOLO (skip approvals)").assertIsOn()
        compose.onNodeWithText("YOLO is on for every session in Hermes' config").assertDoesNotExist()
    }

    private val globalYoloCaption = "YOLO is on for every session in Hermes' config"

    @Test
    fun globalYoloIsExplained() {
        show(info(yolo = true, approvalMode = "off"))
        openSheet()
        waitForText("YOLO (skip approvals)")
        peer.results["config.set"] = """{"key":"yolo","value":"0","scope":"session"}"""
        // Hermes sends session.info, reporting YOLO on because of its approvals mode, before it answers the call.
        peer.event("session.info", info(yolo = true, approvalMode = "off"))
        ShadowLooper.idleMainLooper()

        compose.onNodeWithText("YOLO (skip approvals)").performClick()
        waitUntil { configSets().size == 1 }
        compose.waitForIdle()

        compose.onNodeWithText(globalYoloCaption).assertExists()
        compose.onNodeWithText("YOLO (skip approvals)").assertIsOn()
    }

    @Test
    fun globalYoloIsExplainedWithoutSessionInfo() {
        show(info(yolo = true, approvalMode = "off"))
        openSheet()
        waitForText("YOLO (skip approvals)")
        compose.onNodeWithText(globalYoloCaption).assertExists()
        peer.results["config.set"] = """{"key":"yolo","value":"0","scope":"session"}"""

        compose.onNodeWithText("YOLO (skip approvals)").performClick()
        waitUntil { configSets().size == 1 }
        compose.waitForIdle()

        compose.onNodeWithText(globalYoloCaption).assertExists()
        compose.onNodeWithText("YOLO (skip approvals)").assertIsOn()
    }

    @Test
    fun optionsEffectOpensSheet() {
        show()
        compose.onNodeWithTag("composer").performTextInput("/model")
        compose.onNodeWithContentDescription("Send").performClick()
        waitForSheet()
    }

    @Test
    fun failedChangeShowsMessage() {
        show()
        openSheet()
        waitForText(SONNET.model)
        peer.refusing = setOf("config.set", "session.mutate")

        compose.onNodeWithText(SONNET.model).performClick()
        waitForText("Couldn't change the model: session not found")

        compose.onNodeWithText("Low").performScrollTo().performClick()
        waitForText("Couldn't change reasoning: session not found")

        compose.onNodeWithText("Fast mode").performScrollTo().performClick()
        waitForText("Couldn't change fast mode: session not found")

        compose.onNodeWithText("YOLO (skip approvals)").performScrollTo().performClick()
        waitForText("Couldn't change YOLO: session not found")
    }

    @Test
    fun failedConfirmedSwitchShowsTheSheetsMessage() {
        show()
        openSheet()
        waitForText(SONNET.model)
        peer.results["session.mutate"] = """{"status":"confirmation_required","confirm_required":true,"confirm":"tok","confirm_message":"costly"}"""
        compose.onNodeWithText(SONNET.model).performClick()
        waitForText("costly")

        peer.refusing = setOf("session.mutate")
        compose.onNodeWithText("Switch").performClick()

        waitForText("Couldn't change the model: session not found")
    }

    @Test
    fun warningIsShown() {
        show()
        openSheet()
        waitForText(SONNET.model)
        peer.results["session.mutate"] = """{"revision":1,"execution_generation":0,"model":"${SONNET.model}","provider":"openrouter","warning":"big context"}"""

        compose.onNodeWithText(SONNET.model).performClick()

        waitForText("big context")
    }

    /** The node with [text] that lies inside the sheet's own content, not behind it in the chat screen. */
    private fun inSheet(text: String) = hasText(text) and hasAnyAncestor(hasTestTag("options-sheet"))

    private fun waitForTextInSheet(text: String) =
        waitUntil { compose.onAllNodes(inSheet(text)).fetchSemanticsNodes().isNotEmpty() }

    @Test
    fun failuresAndWarningsAreShownInsideTheSheet() {
        show()
        openSheet()
        waitForText(SONNET.model)
        peer.refusing = setOf("session.mutate")

        compose.onNodeWithText(SONNET.model).performClick()
        waitForTextInSheet("Couldn't change the model: session not found")

        peer.refusing = emptySet()
        peer.results["session.mutate"] = """{"revision":1,"execution_generation":0,"model":"${SONNET.model}","provider":"openrouter","warning":"big context"}"""
        compose.onNodeWithText(SONNET.model).performClick()
        waitForTextInSheet("big context")
    }

    @Test
    fun aFailedModelLoadOffersRetry() {
        peer.refusing = setOf("model.options")
        show()
        openSheet()
        waitForText("Couldn't load models")
        compose.onNodeWithText("Reasoning").assertDoesNotExist()

        peer.refusing = emptySet()
        compose.onNodeWithText("Retry").performClick()

        waitForText(SONNET.model)
        compose.onNodeWithText("Couldn't load models").assertDoesNotExist()
    }

    @Test
    fun noReasoningChoicesBeforeTheModelsHaveLoaded() {
        peer.refusing = setOf("model.options")
        show()
        openSheet()
        waitForText("Couldn't load models")

        compose.onNodeWithText("Off").assertDoesNotExist()
        compose.onNodeWithText("High").assertDoesNotExist()
    }

    @Test
    fun controlsAreDisabledWhileNotConnected() {
        show(info(model = SONNET.model))
        openSheet()
        waitForText("XHigh")
        compose.onNodeWithText("YOLO (skip approvals)").assertIsEnabled()

        peer.state.value = ConnectionState.Connecting
        waitUntil { compose.onAllNodes(hasText("YOLO (skip approvals)") and isNotEnabled()).fetchSemanticsNodes().isNotEmpty() }

        compose.onNodeWithText(FLASH.model).assertIsNotEnabled()
        compose.onNodeWithText("Low").assertIsNotEnabled()
        compose.onNodeWithText("Off").assertIsNotEnabled()
    }

    @Test
    fun deferredNoteGoesOnceTheNextTurnStarts() {
        show(running = true)
        openSheet()
        waitForText(SONNET.model)
        peer.results["session.mutate"] = """{"status":"deferred","model":"${SONNET.model}","revision":0,"execution_generation":0}"""
        compose.onNodeWithText(SONNET.model).performClick()
        waitForText("Applies from the next message")

        peer.event("message.complete", """{"text":"done"}""")
        waitUntil { !viewModel.chat.value.running }
        viewModel.send("next")

        waitUntil { compose.onAllNodesWithText("Applies from the next message").fetchSemanticsNodes().isEmpty() }
    }
}
