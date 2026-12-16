package net.jkraemer.hermes

import net.jkraemer.hermes.settings.LastScreen
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Duration
import java.time.Instant

class LaunchScreenTest {
    private val now = Instant.parse("2026-11-05T12:00:00Z")

    private fun assertNewChat(screen: Screen) = assertEquals(null, (screen as Screen.Chat).storedSessionId)

    @Test fun theScreenLeftUnderThirtyMinutesAgoReopens() {
        val left = Screen.Chat("a", "Morning", key = "k")
        assertEquals(left, launchScreen(LastScreen(left, now - Duration.ofMinutes(29)), now))
    }

    @Test fun anyScreenReopensNotOnlyChats() {
        val left = Screen.Job("j1", "Nightly", key = "k")
        assertEquals(left, launchScreen(LastScreen(left, now - Duration.ofMinutes(5)), now))
    }

    @Test fun thirtyMinutesAwayOrMoreStartsANewChat() {
        assertNewChat(launchScreen(LastScreen(Screen.Chat("a"), now - Duration.ofMinutes(30)), now))
        assertNewChat(launchScreen(LastScreen(Screen.Chat("a"), now - Duration.ofHours(5)), now))
    }

    @Test fun nothingRecordedStartsANewChat() = assertNewChat(launchScreen(null, now))
}
