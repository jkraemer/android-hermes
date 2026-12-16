package net.jkraemer.hermes.settings

import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** What a draft belongs to. */
sealed interface DraftKey {
    data class Chat(val sessionId: String) : DraftKey

    /** The new chat that has no message yet; there is only ever one. */
    data object NewChat : DraftKey

    /** The reply box of a cron job's feed. */
    data class JobReply(val jobId: String) : DraftKey
}

/** Text typed but not sent, by what it was typed in; kept on the phone, never sent to Hermes, and never expiring. */
class DraftStore(private val prefs: SharedPreferences) {
    private val _drafts = MutableStateFlow(read())
    val drafts: StateFlow<Map<DraftKey, String>> = _drafts.asStateFlow()

    /** The draft for [key]; empty when there is none. */
    fun draft(key: DraftKey): String = _drafts.value[key].orEmpty()

    /** Keeps [text] as the draft for [key]; blank text removes it. */
    fun save(key: DraftKey, text: String) {
        if (text.isBlank()) {
            _drafts.update { it - key }
            prefs.edit().remove(key.prefKey).apply()
        } else {
            _drafts.update { it + (key to text) }
            prefs.edit().putString(key.prefKey, text).apply()
        }
    }

    private fun read(): Map<DraftKey, String> =
        prefs.all.mapNotNull { (name, value) -> keyOf(name)?.let { key -> (value as? String)?.let { key to it } } }.toMap()

    private companion object {
        const val CHAT_PREFIX = "draft:chat:"
        const val NEW_CHAT = "draft:new"
        const val JOB_REPLY_PREFIX = "draft:job:"

        val DraftKey.prefKey: String
            get() = when (this) {
                is DraftKey.Chat -> CHAT_PREFIX + sessionId
                DraftKey.NewChat -> NEW_CHAT
                is DraftKey.JobReply -> JOB_REPLY_PREFIX + jobId
            }

        // Ids may contain colons, so only the prefix is split off.
        fun keyOf(name: String): DraftKey? = when {
            name == NEW_CHAT -> DraftKey.NewChat
            name.startsWith(CHAT_PREFIX) -> DraftKey.Chat(name.removePrefix(CHAT_PREFIX))
            name.startsWith(JOB_REPLY_PREFIX) -> DraftKey.JobReply(name.removePrefix(JOB_REPLY_PREFIX))
            else -> null
        }
    }
}
