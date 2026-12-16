package net.jkraemer.hermes.settings

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class DraftStoreTest {
    private val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("drafts-test", Context.MODE_PRIVATE)

    @Test
    fun aSavedDraftIsReadBackByANewStore() {
        DraftStore(prefs).save(DraftKey.Chat("s:1"), "half a thought")

        assertEquals("half a thought", DraftStore(prefs).draft(DraftKey.Chat("s:1")))
    }

    @Test
    fun eachKindOfKeyHasItsOwnDraft() {
        val store = DraftStore(prefs)
        store.save(DraftKey.Chat("j1"), "chat")
        store.save(DraftKey.JobReply("j1"), "reply")
        store.save(DraftKey.NewChat, "new")

        assertEquals(
            mapOf(DraftKey.Chat("j1") to "chat", DraftKey.JobReply("j1") to "reply", DraftKey.NewChat to "new"),
            DraftStore(prefs).drafts.value,
        )
    }

    @Test
    fun blankTextRemovesTheDraft() {
        val store = DraftStore(prefs)
        store.save(DraftKey.Chat("a"), "x")
        store.save(DraftKey.Chat("a"), "  \n")

        assertEquals("", store.draft(DraftKey.Chat("a")))
        assertEquals(emptyMap<DraftKey, String>(), DraftStore(prefs).drafts.value)
    }

    @Test
    fun theFlowFollowsEverySave() {
        val store = DraftStore(prefs)
        store.save(DraftKey.Chat("a"), "x")
        assertEquals(mapOf(DraftKey.Chat("a") to "x"), store.drafts.value)

        store.save(DraftKey.Chat("a"), "")
        assertEquals(emptyMap<DraftKey, String>(), store.drafts.value)
    }

    @Test
    fun otherSettingsInTheSameFileAreNotDrafts() {
        prefs.edit().putString("favorite_models", "[]").putLong("seen_baseline", 1).apply()

        assertEquals(emptyMap<DraftKey, String>(), DraftStore(prefs).drafts.value)
    }
}
