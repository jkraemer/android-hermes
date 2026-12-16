package net.jkraemer.hermes.settings

import android.content.SharedPreferences
import net.jkraemer.hermes.Screen
import net.jkraemer.hermes.decodeScreen
import net.jkraemer.hermes.encode
import java.time.Instant

/** The screen the app showed when it last left the foreground, and when that was. */
data class LastScreen(val screen: Screen, val at: Instant)

/** Remembers where the app was left, so that coming back soon after reopens it there. */
class LastScreenStore(private val prefs: SharedPreferences) {
    fun record(screen: Screen, at: Instant) {
        prefs.edit().putString(SCREEN_KEY, screen.encode()).putLong(AT_KEY, at.toEpochMilli()).apply()
    }

    /** Null when nothing was recorded, or what was is unreadable. */
    fun last(): LastScreen? {
        val screen = decodeScreen(prefs.getString(SCREEN_KEY, null) ?: return null) ?: return null
        val at = prefs.getLong(AT_KEY, -1).takeIf { it >= 0 } ?: return null
        return LastScreen(screen, Instant.ofEpochMilli(at))
    }

    private companion object {
        const val SCREEN_KEY = "last_screen"
        const val AT_KEY = "last_screen_at"
    }
}
