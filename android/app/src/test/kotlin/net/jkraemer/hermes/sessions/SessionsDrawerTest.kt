package net.jkraemer.hermes.sessions

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.MutableStateFlow
import androidx.compose.ui.test.SemanticsMatcher
import net.jkraemer.hermes.settings.DraftKey
import net.jkraemer.hermes.settings.SeenStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Clock
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h4000dp")
class SessionsDrawerTest {
    @get:Rule val compose = createComposeRule()

    private val source = FakeSource()
    private val drafts = MutableStateFlow(emptyMap<DraftKey, String>())
    private val searches = mutableListOf<Unit>()
    private val newChats = mutableListOf<Unit>()
    private val viewAlls = mutableListOf<Unit>()
    private val settingsOpened = mutableListOf<Unit>()
    private val opened = mutableListOf<Pair<String, String?>>()
    private val openedCron = mutableListOf<Boolean>()
    private val openedJobs = mutableListOf<Pair<String, String>>()

    private fun show(sessions: List<net.jkraemer.hermes.core.sessions.SessionSummary>) {
        source.sessions = sessions
        source.total = sessions.size
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("hermes-test", Context.MODE_PRIVATE)
        val viewModel = SessionListViewModel(
            source, MutableStateFlow(emptySet()), SeenStore(prefs) { NOW.minusSeconds(86_400) }, Clock.fixed(NOW, ZoneOffset.UTC),
            drafts = drafts,
        )
        compose.setContent {
            MaterialTheme {
                val state by viewModel.state.collectAsStateWithLifecycle()
                SessionsDrawerContent(
                    state.drawer,
                    drafts = state.drafts,
                    onSearch = { searches += Unit },
                    onNewChat = { newChats += Unit },
                    onOpenChat = { id, title, cron ->
                        opened += id to title
                        openedCron += cron
                    },
                    onOpenJob = { id, name -> openedJobs += id to name },
                    onViewAll = { viewAlls += Unit },
                    onOpenSettings = { settingsOpened += Unit },
                )
            }
        }
        viewModel.refresh()
    }

    private fun waitForText(text: String) = compose.waitUntil(10_000) {
        compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
    }

    @Test
    fun settingsRowOpensSettings() {
        show(listOf(session("a")))
        waitForText("a")

        compose.onNodeWithText("Settings").performClick()

        assertEquals(1, settingsOpened.size)
        assertEquals(0, viewAlls.size)
    }

    @Test
    fun headerHasTheTitleASearchIconAndAPlusIcon() {
        show(listOf(session("a")))
        waitForText("a")
        compose.onNodeWithText("Hermes").assertIsDisplayed()
        compose.onNodeWithContentDescription("Search").performClick()
        compose.onNodeWithContentDescription("New chat").performClick()
        assertEquals(1, searches.size)
        assertEquals(1, newChats.size)
    }

    @Test
    fun showsAllPinnedSessionsAndTheTenNewestOthersThenViewAll() {
        val pins = (1..12).map { session("pin$it", pinned = true, lastActive = NOW.minusSeconds(it * 60L)) }
        val others = (1..14).map { session("s$it", lastActive = NOW.minusSeconds(3_600L + it * 60)) }
        show(pins + others)
        waitForText("pin1")

        compose.onNodeWithText("Pinned").assertIsDisplayed()
        compose.onNodeWithText("Recents").assertIsDisplayed()
        (1..12).forEach { compose.onNodeWithText("pin$it").assertIsDisplayed() }
        (1..10).forEach { compose.onNodeWithText("s$it").assertIsDisplayed() }
        (11..14).forEach { compose.onAllNodes(hasText("s$it")).assertCountEquals(0) }

        compose.onNodeWithText("View all").performClick()
        assertEquals(1, viewAlls.size)
    }

    @Test
    fun withoutPinnedSessionsThereIsNoPinnedSection() {
        show(listOf(session("a")))
        waitForText("a")
        compose.onAllNodes(hasText("Pinned")).assertCountEquals(0)
    }

    @Test
    fun withoutAnySessionsNothingButTheHeaderIsShown() {
        show(emptyList())
        compose.waitForIdle()
        compose.onNodeWithText("Hermes").assertIsDisplayed()
        compose.onAllNodes(hasText("Pinned")).assertCountEquals(0)
        compose.onAllNodes(hasText("Recents")).assertCountEquals(0)
    }

    /** Jobs called after their ids, each with one run [minutesAgo] that reported something, or nothing when null. */
    private fun jobs(vararg jobs: Pair<String, Long?>) {
        source.jobs = jobs.map { cronJob(it.first) }
        source.runs = jobs.associate { (id, minutesAgo) -> id to listOfNotNull(minutesAgo?.let { cronRun("$id-run", NOW.minusSeconds(it * 60)) }) }
        source.replies = jobs.associate { "${it.first}-run" to "Report" }
    }

    @Test
    fun entriesShowOnlyTheTitleAKindIconAndTheUnreadDot() {
        jobs("Nightly" to 2L)
        show(listOf(session("a", title = "Chat title", preview = "a preview", lastActive = NOW.minusSeconds(60))))
        waitForText("Chat title")
        expandScheduled()
        waitForText("Nightly")

        compose.onAllNodes(hasText("a preview")).assertCountEquals(0)
        compose.onAllNodes(hasText("minute", substring = true)).assertCountEquals(0)
        compose.onAllNodes(hasContentDescription("Chat")).assertCountEquals(1)
        compose.onAllNodes(hasContentDescription("Cron job")).assertCountEquals(1)
        compose.onAllNodes(hasTestTag("unread-dot"), useUnmergedTree = true).assertCountEquals(2)
    }

    /** The Scheduled section starts collapsed; tapping its heading shows the jobs. */
    private fun expandScheduled() {
        compose.onNodeWithText("Scheduled").performClick()
        compose.waitForIdle()
    }

    @Test
    fun scheduledIsCollapsedByDefault() {
        jobs("Nightly" to 2L)
        show(listOf(session("a", title = "Chat title")))
        waitForText("Scheduled")
        waitForText("Chat title")
        compose.onAllNodes(hasText("Nightly")).assertCountEquals(0)
        compose.onAllNodes(hasContentDescription("Show scheduled jobs")).assertCountEquals(1)
    }

    @Test
    fun tappingScheduledShowsAndHidesTheJobs() {
        jobs("Nightly" to 2L)
        show(listOf(session("a", title = "Chat title")))
        waitForText("Scheduled")
        expandScheduled()
        waitForText("Nightly")
        compose.onAllNodes(hasContentDescription("Hide scheduled jobs")).assertCountEquals(1)
        compose.onNodeWithText("Scheduled").performClick()
        compose.waitForIdle()
        compose.onAllNodes(hasText("Nightly")).assertCountEquals(0)
    }

    private fun markers(matcher: SemanticsMatcher = hasTestTag("draft-marker")) =
        compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().size

    /** How many draft markers are on the same line as [title], after it. */
    private fun markersBeside(title: String): Int {
        val text = compose.onNodeWithText(title, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        return compose.onAllNodes(hasTestTag("draft-marker"), useUnmergedTree = true).fetchSemanticsNodes().count {
            val marker = it.boundsInRoot
            marker.left >= text.right && marker.top < text.bottom && marker.bottom > text.top
        }
    }

    @Test
    fun drawerRowsShowThePencil() {
        drafts.value = mapOf(DraftKey.Chat("a") to "x", DraftKey.JobReply("Nightly") to "y")
        jobs("Nightly" to 2L)
        show(listOf(session("a", title = "Chat title", lastActive = NOW.minusSeconds(86_400 * 2)), session("b", title = "Other")))
        waitForText("Chat title")
        expandScheduled()
        waitForText("Nightly")

        assertEquals(2, markers())
        assertEquals(1, markersBeside("Chat title"))
        assertEquals(1, markersBeside("Nightly"))
        assertEquals(0, markersBeside("Other"))
    }

    @Test
    fun theCollapsedScheduledHeadingShowsThePencilWhenAJobHasADraft() {
        drafts.value = mapOf(DraftKey.JobReply("Nightly") to "y")
        jobs("Nightly" to 2L)
        show(listOf(session("a", title = "Chat title")))
        waitForText("Scheduled")
        waitForText("Chat title")
        val onHeading = hasTestTag("draft-marker") and hasAnyAncestor(hasTestTag("scheduled-heading"))
        assertEquals(1, markers(onHeading))
        assertEquals(1, markers())

        expandScheduled()
        waitForText("Nightly")

        // Expanded, the pencil moves from the heading to the job.
        assertEquals(0, markers(onHeading))
        assertEquals(1, markers())
    }

    @Test
    fun collapsedScheduledShowsAnUnreadDotWhenAJobHasAnUnreadReport() {
        jobs("Nightly" to 2L)
        show(listOf(session("a", title = "Chat title", lastActive = NOW.minusSeconds(86_400 * 2))))
        waitForText("Scheduled")
        waitForText("Chat title")
        // The chat predates the seen baseline, so the only unread thing is the job's report, shown on the heading.
        val onHeading = hasTestTag("unread-dot") and hasAnyAncestor(hasTestTag("scheduled-heading"))
        compose.onAllNodes(onHeading, useUnmergedTree = true).assertCountEquals(1)
        compose.onAllNodes(hasTestTag("unread-dot"), useUnmergedTree = true).assertCountEquals(1)
        expandScheduled()
        waitForText("Nightly")
        // Expanded, the dot moves from the heading to the job.
        compose.onAllNodes(onHeading, useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodes(hasTestTag("unread-dot"), useUnmergedTree = true).assertCountEquals(1)
    }

    @Test
    fun scheduledJobsComeFirstNewestReportFirstWithoutThoseThatHaveNothingToShow() {
        jobs("Quiet" to null, "Nightly" to 120L, "Morning" to 5L)
        show(listOf(session("a", title = "Chat title")))
        waitForText("Scheduled")
        expandScheduled()
        waitForText("Nightly")

        val top = { text: String -> compose.onNodeWithText(text).fetchSemanticsNode().boundsInRoot.top }
        assertTrue(top("Hermes") < top("Scheduled"))
        assertTrue(top("Scheduled") < top("Morning"))
        assertTrue(top("Morning") < top("Nightly"))
        assertTrue(top("Nightly") < top("Recents"))
        compose.onAllNodes(hasText("Quiet")).assertCountEquals(0)
    }

    @Test
    fun jobsThatHaveNothingToShowMakeNoScheduledSection() {
        jobs("Quiet" to null)
        show(listOf(session("a", title = "Chat title")))
        waitForText("Chat title")
        compose.onAllNodes(hasText("Scheduled")).assertCountEquals(0)
    }

    @Test
    fun withoutJobsThereIsNoScheduledSection() {
        show(listOf(session("a")))
        waitForText("a")
        compose.onAllNodes(hasText("Scheduled")).assertCountEquals(0)
    }

    @Test
    fun cronRunsAreNotAmongTheRecents() {
        show(listOf(session("a", title = "Chat title"), session("b", title = "Nightly run", source = "cron", lastActive = NOW.minusSeconds(30))))
        waitForText("Chat title")
        compose.onAllNodes(hasText("Nightly run")).assertCountEquals(0)
    }

    @Test
    fun tappingAnEntryOpensItsChat() {
        show(listOf(session("a", title = "Chat title")))
        waitForText("Chat title")
        compose.onNodeWithText("Chat title").performClick()
        assertEquals(listOf<Pair<String, String?>>("a" to "Chat title"), opened)
    }

    @Test
    fun tappingAJobOpensTheJob() {
        jobs("Nightly" to 2L)
        show(listOf(session("a", title = "Chat title")))
        waitForText("Scheduled")
        expandScheduled()
        waitForText("Nightly")
        compose.onNodeWithText("Nightly").performClick()
        assertEquals(listOf("Nightly" to "Nightly"), openedJobs)
        assertEquals(emptyList<Pair<String, String?>>(), opened)
    }

    @Test
    fun aPinnedCronRunIsNotInTheDrawerAndAChatEntryOpensAsAChat() {
        show(listOf(session("a", title = "Chat title"), session("b", title = "Nightly run", source = "cron", pinned = true)))
        waitForText("Chat title")
        compose.onAllNodes(hasText("Nightly run")).assertCountEquals(0)
        compose.onNodeWithText("Chat title").performClick()
        assertEquals(listOf(false), openedCron)
    }
}
