package net.jkraemer.hermes.settings

import android.content.Context
import net.jkraemer.hermes.Screen
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
class LastScreenStoreTest {
    private val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("last-screen-test", Context.MODE_PRIVATE)
    private val at = Instant.parse("2026-11-05T12:00:00Z")

    @Test
    fun aRecordedScreenIsReadBackWithItsTime() {
        val screen = Screen.Sessions(back = Screen.Chat("a", "T", key = "k"))
        LastScreenStore(prefs).record(screen, at)

        assertEquals(LastScreen(screen, at), LastScreenStore(prefs).last())
    }

    @Test
    fun aDamagedOrOldRecordReadsAsNone() {
        for (saved in listOf("""{"screen":"chat"}""", "not json")) {
            prefs.edit().putString("last_screen", saved).putLong("last_screen_at", at.toEpochMilli()).commit()
            assertEquals(saved, null, LastScreenStore(prefs).last())
        }
    }

    @Test
    fun nothingRecordedReadsAsNone() {
        assertEquals(null, LastScreenStore(prefs).last())
    }
}
