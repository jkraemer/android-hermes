package net.jkraemer.hermes.chat

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ComposerTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val sent = mutableListOf<String>()
    private val changes = mutableListOf<String>()

    private fun show(draft: String = "", prefill: String? = null, restoration: StateRestorationTester? = null) {
        val content = @Composable {
            MaterialTheme {
                Composer(
                    running = false,
                    canSend = true,
                    onSend = { sent += it },
                    onStop = {},
                    keyboardVisible = false,
                    prefill = prefill,
                    onPrefillShown = {},
                    commands = null,
                    slashMenu = false,
                    draft = draft,
                    onDraftChange = { changes += it },
                )
            }
        }
        if (restoration != null) restoration.setContent(content) else compose.setContent(content)
    }

    private fun fieldText() =
        compose.onNodeWithTag("composer").fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    @Test
    fun theClearButtonShowsOnlyWithTextAndEmptiesTheFieldWithoutSending() {
        show()
        compose.onAllNodesWithContentDescription("Clear message").assertCountEquals(0)

        compose.onNodeWithTag("composer").performTextInput("half a thought")
        compose.onAllNodesWithContentDescription("Clear message").assertCountEquals(1)
        compose.onNodeWithContentDescription("Clear message").performClick()

        assertEquals("", fieldText())
        compose.onAllNodesWithContentDescription("Clear message").assertCountEquals(0)
        assertEquals(emptyList<String>(), sent)
    }

    @Test
    fun theFieldStartsWithTheDraftAndTheCursorAtItsEnd() {
        show(draft = "half a")
        assertEquals("half a", fieldText())

        compose.onNodeWithTag("composer").performTextInput(" thought")

        assertEquals("half a thought", fieldText())
        assertEquals(listOf("half a thought"), changes)
    }

    @Test
    fun clearingAndSendingReportAnEmptyField() {
        show(draft = "x")
        compose.onNodeWithContentDescription("Clear message").performClick()
        compose.onNodeWithTag("composer").performTextInput("hello")
        compose.onNodeWithContentDescription("Send").performClick()

        assertEquals(listOf("", "hello", ""), changes)
        assertEquals(listOf("hello"), sent)
    }

    @Test
    fun aPrefillIsReportedAsTheDraft() {
        show(prefill = "/model ")

        assertEquals(listOf("/model "), changes)
    }

    @Test
    fun aRestoredComposerKeepsWhatWasTypedNotTheDraft() {
        // The restoration stands in for a rotation.
        val restoration = StateRestorationTester(compose)
        show(draft = "stored", restoration = restoration)
        compose.onNodeWithTag("composer").performTextInput(" more")

        restoration.emulateSavedInstanceStateRestore()

        assertEquals("stored more", fieldText())
    }
}
