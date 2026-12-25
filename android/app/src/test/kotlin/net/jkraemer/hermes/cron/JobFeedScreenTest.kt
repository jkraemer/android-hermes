package net.jkraemer.hermes.cron

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import kotlinx.coroutines.CompletableDeferred
import net.jkraemer.hermes.core.push.NotificationRule
import net.jkraemer.hermes.sessions.FakeSource
import net.jkraemer.hermes.sessions.cronRun
import net.jkraemer.hermes.settings.DraftKey
import net.jkraemer.hermes.settings.DraftStore
import net.jkraemer.hermes.settings.SeenStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime

private const val USE_REQUESTED_SIZE = "robolectric.windowManager.useRequestedSize"

private val NOW = ZonedDateTime.of(2026, 11, 7, 12, 0, 0, 0, ZoneOffset.UTC).toInstant()

private fun at(day: Int, hour: Int, minute: Int): Instant = ZonedDateTime.of(2026, 11, day, hour, minute, 0, 0, ZoneOffset.UTC).toInstant()

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h2000dp")
class JobFeedScreenTest {
    @get:Rule val compose = createComposeRule()

    // Robolectric gives a wrap-content window the full display width unless told otherwise; a dialog over this
    // wider-than-320dp screen then flips between two widths on every layout pass and Compose never goes idle.
    @Before fun sizeWindowsAsRequested() {
        System.setProperty(USE_REQUESTED_SIZE, "true")
    }

    @After fun resetWindowSizing() {
        System.clearProperty(USE_REQUESTED_SIZE)
    }

    private val source = FakeSource()
    private val openedRuns = mutableListOf<String>()
    private val replies = mutableListOf<Pair<String, String>>()
    private var menus = 0
    private var currentRule: NotificationRule = NotificationRule.Always
    private val savedRules = mutableListOf<NotificationRule>()
    private val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("hermes-test", Context.MODE_PRIVATE)
    private val drafts = DraftStore(prefs)
    private lateinit var seen: SeenStore
    private lateinit var viewModel: JobFeedViewModel

    /** Job j1 with runs today 10:03, today 09:00 (silent), yesterday 08:05 and Nov 3 07:21, and one still running. */
    private fun jobWithRuns() {
        source.runs = mapOf(
            "j1" to listOf(
                net.jkraemer.hermes.core.cron.CronRun("running", at(7, 11, 0), running = true, archived = false),
                cronRun("r4", at(7, 10, 3)),
                cronRun("r3", at(7, 9, 0)),
                cronRun("r2", at(6, 8, 5)),
                cronRun("r1", at(3, 7, 21)),
            ),
        )
        source.replies = mapOf(
            "r4" to "Two **new** mails.", "r3" to "[SILENT]", "r2" to "Backups done.", "r1" to "The oldest report.",
        )
    }

    /** Whether the feed is on screen; taking it off and back is what a rotation does to its composition. */
    private val onScreen = mutableStateOf(true)

    /** [restoration], when given, sets the content so that a test can emulate the screen being recreated. */
    private fun show(restoration: StateRestorationTester? = null, seenUntil: Instant? = null) {
        seen = SeenStore(prefs) { NOW.minusSeconds(30 * 86_400L) }
        seenUntil?.let { seen.markJobSeen("j1", it) }
        viewModel = JobFeedViewModel(source, "j1", seen, drafts)
        val setContent: (@androidx.compose.runtime.Composable () -> Unit) -> Unit = restoration?.let { it::setContent } ?: compose::setContent
        setContent {
            if (onScreen.value) MaterialTheme {
                JobFeedScreen(
                    viewModel,
                    name = "Attention Check",
                    onOpenMenu = { menus++ },
                    onOpenRun = { openedRuns += it },
                    onReply = { run, text -> replies += run to text },
                    rule = currentRule,
                    onSaveRule = { savedRules += it },
                    clock = Clock.fixed(NOW, ZoneOffset.UTC),
                    keyboardVisible = false,
                )
            }
        }
    }

    /** Replies are parsed off the main thread; each poll also runs what is queued on the main looper. */
    private fun waitForEntries(count: Int) = compose.waitUntil(10_000) {
        ShadowLooper.idleMainLooper()
        viewModel.state.value.entries.size == count && viewModel.parsedReplies.value.size == count
    }

    private fun waitForText(text: String) = compose.waitUntil(10_000) {
        ShadowLooper.idleMainLooper()
        compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
    }

    private fun composerText() =
        compose.onNodeWithTag("composer").fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    private fun top(matcher: SemanticsMatcher) = compose.onNode(matcher, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.top

    @Test
    fun theTopBarHasTheMenuAndTheJobsNameButNoNewChat() {
        jobWithRuns()
        show()
        compose.onNodeWithText("Attention Check").assertIsDisplayed()
        compose.onNodeWithContentDescription("Menu").performClick()
        assertEquals(1, menus)
        compose.onAllNodes(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.ContentDescription, listOf("New chat"))).assertCountEquals(0)
    }

    @Test
    fun eachReportedRunShowsItsTimeAboveItsReplyOldestAtTheTop() {
        jobWithRuns()
        show()
        waitForEntries(3)
        compose.waitForIdle()

        val oldest = top(hasText("The oldest report."))
        val middle = top(hasText("Backups done."))
        val newest = top(hasText("Two new mails."))
        assertTrue("$oldest < $middle < $newest", oldest < middle && middle < newest)
        assertTrue(top(hasText("Nov 3, ", substring = true)) < oldest)
        assertTrue(top(hasText("Yesterday ", substring = true)) < middle)
        assertTrue(top(hasText("Today ", substring = true)) < newest)
    }

    @Test
    fun silentRunsAndRunsStillGoingAreNotShown() {
        jobWithRuns()
        show()
        waitForEntries(3)
        compose.onAllNodesWithText("[SILENT]", substring = true).assertCountEquals(0)
        assertEquals(listOf("r1", "r2", "r4"), viewModel.state.value.entries.map { it.sessionId })
    }

    @Test
    fun aReplyIsRenderedAsMarkdown() {
        jobWithRuns()
        show()
        waitForEntries(3)
        compose.onNodeWithText("Two new mails.").assertIsDisplayed()
        compose.onAllNodesWithText("**", substring = true).assertCountEquals(0)
    }

    @Test
    fun showTheWholeRunOpensThatRunsChat() {
        jobWithRuns()
        show()
        waitForEntries(3)
        val buttons = compose.onAllNodes(hasText("Show the whole run") and hasClickAction()).fetchSemanticsNodes()
        assertEquals(3, buttons.size)
        // The newest entry is the lowest on screen.
        val lowest = buttons.maxBy { it.boundsInRoot.top }
        compose.onNode(SemanticsMatcher("node ${lowest.id}") { it.id == lowest.id }).performClick()
        assertEquals(listOf("r4"), openedRuns)
    }

    @Test
    fun aJobThatNeverReportedAnythingSaysSoAndCannotBeAnswered() {
        source.runs = mapOf("j1" to listOf(cronRun("r1", at(7, 10, 3))))
        source.replies = mapOf("r1" to "[SILENT]")
        show()
        waitForText("Nothing reported yet")
        compose.onNodeWithTag("composer").performTextInput("hello")
        compose.onNodeWithContentDescription("Send").assertIsNotEnabled()
    }

    @Test
    fun aProgressIndicatorShowsUntilTheFirstReplyIsIn() {
        jobWithRuns()
        val gate = CompletableDeferred<Unit>()
        source.replyGate = gate
        show()
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("feed-loading")).fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithText("Nothing reported yet").assertCountEquals(0)

        gate.complete(Unit)
        waitForEntries(3)
        compose.waitForIdle()
        compose.onAllNodes(hasTestTag("feed-loading")).assertCountEquals(0)
    }

    @Test
    fun aReplyThatFailsToLoadLeavesOnlyThatRunOut() {
        jobWithRuns()
        source.failingReplies = setOf("r2")
        show()
        waitForEntries(2)
        assertEquals(listOf("r1", "r4"), viewModel.state.value.entries.map { it.sessionId })
    }

    @Test
    fun runsThatFailToLoadOfferARetry() {
        source.failure = java.io.IOException("timeout")
        show()
        waitForText("Couldn't load the runs")
        source.failure = null
        jobWithRuns()
        compose.onNode(hasText("Retry") and hasClickAction()).performClick()
        waitForEntries(3)
    }

    @Test
    fun theComposerOffersNoCommandsButton() {
        jobWithRuns()
        show()
        waitForEntries(3)
        compose.onNodeWithTag("composer").performTextInput("hello")

        compose.onNodeWithContentDescription("Send").assertIsEnabled()
        compose.onAllNodes(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.ContentDescription, listOf("Commands"))).assertCountEquals(0)
    }

    @Test
    fun sendingAReplyHandsItToTheNewestReportedRun() {
        jobWithRuns()
        show()
        waitForEntries(3)
        compose.onNodeWithTag("composer").performTextInput("What was the second mail?")
        compose.onNodeWithContentDescription("Send").assertIsEnabled()
        compose.onNodeWithContentDescription("Send").performClick()
        assertEquals(listOf("r4" to "What was the second mail?"), replies)
    }

    @Test
    fun theReplyBoxStartsWithTheJobsDraft() {
        drafts.save(DraftKey.JobReply("j1"), "thanks, and")
        jobWithRuns()
        show()

        assertEquals("thanks, and", composerText())
    }

    @Test
    fun typingAReplyKeepsItAsTheJobsDraftAndSendingClearsIt() {
        jobWithRuns()
        show()
        waitForEntries(3)
        compose.onNodeWithTag("composer").performTextInput("more please")
        compose.waitForIdle()
        assertEquals(mapOf(DraftKey.JobReply("j1") to "more please"), drafts.drafts.value)

        compose.onNodeWithContentDescription("Send").performClick()
        compose.waitForIdle()

        assertEquals(emptyMap<DraftKey, String>(), drafts.drafts.value)
    }

    @Test
    fun openingTheFeedMarksTheJobSeenUpToItsNewestReportedRun() {
        jobWithRuns()
        show()
        waitForEntries(3)
        assertEquals(at(7, 10, 3), seen.jobSeenUntil("j1"))
    }

    @Test
    fun theComposerSitsBelowTheNewestEntry() {
        jobWithRuns()
        show()
        waitForEntries(3)
        compose.waitForIdle()
        val newest = compose.onNode(hasText("Two new mails.") and hasAnyAncestor(hasTestTag("job-feed")), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val composer = compose.onNodeWithTag("composer-box").fetchSemanticsNode().boundsInRoot
        assertTrue("$newest overlaps the composer $composer", newest.bottom <= composer.top)
    }

    /** A report several screens long, its paragraphs told apart by [name]. */
    private fun longReport(name: String) =
        (1..80).joinToString("\n\n") { "$name paragraph $it says something useful, long enough to wrap over several lines." }

    private fun paragraph(name: String, n: Int) = hasText("$name paragraph $n says", substring = true) and hasAnyAncestor(hasTestTag("job-feed"))

    /** The feed of [jobWithRuns], with [longRuns] reporting a long report each, seen up to [seenUntil]. */
    private fun showWithLongReports(vararg longRuns: String, seenUntil: Instant, restoration: StateRestorationTester? = null) {
        jobWithRuns()
        source.replies = source.replies + longRuns.associateWith { longReport(it) }
        show(restoration, seenUntil)
        waitForEntries(3)
        compose.waitForIdle()
    }

    /** The post of run [name], whose time begins with [day], begins at the top of the feed: its time, then its first paragraph. */
    private fun assertStartsAtTheTop(name: String, day: String) {
        val below = top(hasText("$day ", substring = true) and hasAnyAncestor(hasTestTag("job-feed"))) - compose.onNodeWithTag("job-feed").fetchSemanticsNode().boundsInRoot.top
        val most = with(compose.density) { 32.dp.toPx() }
        assertTrue("$name starts $below px below the top, at most $most", below in 0f..most)
        compose.onNode(paragraph(name, 1)).assertIsDisplayed()
        compose.onNode(paragraph(name, 80)).assertIsNotDisplayed()
    }

    @Test
    fun theFeedOpensAtTheTopOfItsFirstUnreadPost() {
        showWithLongReports("r4", seenUntil = at(6, 8, 5))

        assertStartsAtTheTop("r4", "Today")
    }

    @Test
    fun withSeveralUnreadPostsTheFeedOpensAtTheOldestOne() {
        showWithLongReports("r2", "r4", seenUntil = at(3, 7, 21))

        assertStartsAtTheTop("r2", "Yesterday")
        compose.onNode(paragraph("r4", 1)).assertIsNotDisplayed()
    }

    @Test
    fun aShortFirstUnreadPostStaysAtTheTopAsTheLongerOnesAfterItAreLaidOut() {
        showWithLongReports("r4", seenUntil = at(3, 7, 21))
        // Every reply's parse has landed and been laid out.
        ShadowLooper.idleMainLooper()
        compose.waitForIdle()

        val below = top(hasText("Yesterday ", substring = true) and hasAnyAncestor(hasTestTag("job-feed"))) - compose.onNodeWithTag("job-feed").fetchSemanticsNode().boundsInRoot.top
        val most = with(compose.density) { 32.dp.toPx() }
        assertTrue("the short post starts $below px below the top, at most $most", below in 0f..most)
        compose.onNode(hasText("Backups done.") and hasAnyAncestor(hasTestTag("job-feed"))).assertIsDisplayed()
        compose.onNode(paragraph("r4", 80)).assertIsNotDisplayed()
    }

    @Test
    fun aShortFirstUnreadPostStaysAtTheTopWhenALongerUnreadOneArrivesLast() {
        jobWithRuns()
        source.replies = source.replies + ("r4" to longReport("r4"))
        val r4 = CompletableDeferred<Unit>()
        source.runReplyGates = mapOf("r4" to r4)
        show(seenUntil = at(3, 7, 21))
        waitForEntries(2)
        compose.waitForIdle()

        // The last unread reply decides where the feed starts, while that reply's own parse is still to come.
        r4.complete(Unit)
        waitForEntries(3)
        compose.waitForIdle()

        val below = top(hasText("Yesterday ", substring = true) and hasAnyAncestor(hasTestTag("job-feed"))) - compose.onNodeWithTag("job-feed").fetchSemanticsNode().boundsInRoot.top
        val most = with(compose.density) { 32.dp.toPx() }
        assertTrue("the short post starts $below px below the top, at most $most", below in 0f..most)
    }

    @Test
    fun aFeedWithNothingUnreadOpensAtItsEnd() {
        showWithLongReports("r4", seenUntil = at(7, 10, 3))

        compose.onNode(paragraph("r4", 80)).assertIsDisplayed()
        compose.onNode(paragraph("r4", 1)).assertIsNotDisplayed()
    }

    @Test
    fun aRecreatedFeedDoesNotJumpToItsFirstUnreadPostAgain() {
        val restoration = StateRestorationTester(compose)
        showWithLongReports("r4", seenUntil = at(6, 8, 5), restoration = restoration)
        compose.onNodeWithTag("job-feed").performScrollToIndex(0)
        compose.waitForIdle()
        compose.onNode(paragraph("r4", 80)).assertIsDisplayed()

        // What a rotation does: the screen is composed anew from its saved state, with the same view model.
        restoration.emulateSavedInstanceStateRestore()
        compose.waitForIdle()

        compose.onNode(paragraph("r4", 80)).assertIsDisplayed()
        compose.onNode(paragraph("r4", 1)).assertIsNotDisplayed()
    }

    @Test
    fun aFeedComingBackFromARunDoesNotJumpToItsFirstUnreadPostAgain() {
        showWithLongReports("r4", seenUntil = at(6, 8, 5))
        compose.onNodeWithTag("job-feed").performScrollToIndex(0)
        compose.waitForIdle()

        // Away in a run's chat and back: the screen is composed anew, with the same view model.
        onScreen.value = false
        compose.waitForIdle()
        onScreen.value = true
        compose.waitForIdle()
        ShadowLooper.idleMainLooper()
        compose.waitForIdle()

        compose.onNode(paragraph("r4", 1)).assertIsNotDisplayed()
    }

    @Test
    fun aRecreatedFeedDoesNotReadItsRunsAgain() {
        jobWithRuns()
        val restoration = StateRestorationTester(compose)
        show(restoration)
        waitForEntries(3)

        // What a rotation does: the screen is composed anew from its saved state, with the same view model.
        restoration.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        waitForText("Two new mails.")
        ShadowLooper.idleMainLooper()

        assertEquals(listOf("j1"), source.runsCalls)
    }

    @Test
    fun comingBackToTheFeedReadsItsNewRunsAndKeepsWhatItShows() {
        jobWithRuns()
        show()
        waitForEntries(3)
        // The entries come from the view model, which loads on its own; the screen's effects run with its frames.
        compose.waitForIdle()
        val gate = CompletableDeferred<Unit>()

        // Away, e.g. in a run's chat, while the job ran again.
        onScreen.value = false
        compose.waitForIdle()
        source.runs = mapOf("j1" to listOf(cronRun("r5", at(7, 11, 30))) + source.runs.getValue("j1"))
        source.replies = source.replies + ("r5" to "A third mail.")
        source.replyCalls.clear()
        source.replyGate = gate
        onScreen.value = true
        // A state written outside composition reaches the recomposer once the test lets the UI settle.
        compose.waitForIdle()

        compose.waitUntil(10_000) { ShadowLooper.idleMainLooper(); source.runsCalls.size == 2 }
        // While the new reply is on its way, the feed shows what it did, with no progress indicator.
        assertEquals(listOf("r1", "r2", "r4"), viewModel.state.value.entries.map { it.sessionId })
        compose.onAllNodes(hasTestTag("feed-loading")).assertCountEquals(0)
        gate.complete(Unit)
        waitForEntries(4)
        assertEquals(listOf("r1", "r2", "r4", "r5"), viewModel.state.value.entries.map { it.sessionId })
        // Only the new run's reply was read; the others were kept, the silent one's included.
        assertEquals(listOf("r5"), source.replyCalls)
    }

    @Test
    fun repliesAreReadSeveralAtATimeButNoMoreThanFour() {
        source.runs = mapOf("j1" to (1..10).map { cronRun("r$it", at(7, 10, 0).minusSeconds(it * 3_600L)) })
        source.replies = (1..10).associate { "r$it" to "Report $it" }
        val gate = CompletableDeferred<Unit>()
        source.replyGate = gate
        show()

        compose.waitUntil(10_000) { source.repliesInFlight == 4 }
        Thread.sleep(200)
        compose.waitForIdle()
        assertEquals(4, source.mostRepliesInFlight)

        gate.complete(Unit)
        waitForEntries(10)
        assertEquals(4, source.mostRepliesInFlight)
    }

    private fun openDialog() = compose.onNodeWithContentDescription("Notifications").performClick()

    @Test
    fun theNotificationsButtonOpensTheDialogForTheJobAndSaveReportsTheChosenRule() {
        jobWithRuns()
        currentRule = NotificationRule.Always
        show()
        openDialog()

        compose.onNodeWithText("Notifications for Attention Check").assertIsDisplayed()
        compose.onNodeWithText("Off").performClick()
        compose.onNodeWithText("Save").performClick()

        assertEquals(listOf<NotificationRule>(NotificationRule.Off), savedRules)
        compose.onNodeWithText("Notifications for Attention Check").assertDoesNotExist()
    }

    @Test
    fun aTypedExpressionIsSavedAsAMatchRule() {
        jobWithRuns()
        show()
        openDialog()
        compose.onNodeWithText("Only when the report matches").performClick()
        compose.onNodeWithTag("rule-field").performTextInput("ALERT|FAIL")
        compose.onNodeWithText("Save").performClick()

        assertEquals(listOf<NotificationRule>(NotificationRule.Match("ALERT|FAIL")), savedRules)
    }

    @Test
    fun theStoredExpressionIsShownAndAnInvalidOneBlocksSave() {
        jobWithRuns()
        currentRule = NotificationRule.Match("ALERT")
        show()
        openDialog()
        compose.onNodeWithTag("rule-field").assertTextEquals("Regular expression", "ALERT")

        compose.onNodeWithTag("rule-field").performTextClearance()
        compose.onNodeWithTag("rule-field").performTextInput("(")
        compose.onNodeWithText("Not a valid regular expression").assertIsDisplayed()
        compose.onNodeWithText("Save").assertIsNotEnabled()

        compose.onNodeWithTag("rule-field").performTextClearance()
        compose.onNodeWithTag("rule-field").performTextInput("fine")
        compose.onNodeWithText("Save").assertIsEnabled()
        assertEquals(emptyList<NotificationRule>(), savedRules)
    }

    @Test
    fun cancelLeavesTheRuleAlone() {
        jobWithRuns()
        show()
        openDialog()
        compose.onNodeWithText("Off").performClick()
        compose.onNodeWithText("Cancel").performClick()

        assertEquals(emptyList<NotificationRule>(), savedRules)
        compose.onNodeWithText("Notifications for Attention Check").assertDoesNotExist()
    }
}
