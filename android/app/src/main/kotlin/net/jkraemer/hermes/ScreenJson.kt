package net.jkraemer.hermes

import org.json.JSONObject

/** The screen as text, to keep it across rotation and process death, and as where the app was left. */
internal fun Screen.encode(): String = toJson().toString()

/** The screen [saved] by [encode]; null for nothing saved, or text saved by another version or damaged, which is not worth a crash. */
internal fun decodeScreen(saved: String): Screen? = runCatching { if (saved.isEmpty()) null else JSONObject(saved).toScreen() }.getOrNull()

private fun Screen.toJson(): JSONObject = when (this) {
    Screen.Login -> JSONObject().put("screen", "login")
    is Screen.Sessions -> JSONObject().put("screen", "sessions").apply { back?.let { put("back", it.toJson()) } }
    is Screen.Chat -> JSONObject().put("screen", "chat").put("key", key).apply {
        storedSessionId?.let { put("id", it) }
        title?.let { put("title", it) }
        fromList?.let { put("from", it.toJson()) }
        if (cron) put("cron", true)
        fromJob?.let { put("job", it.toJson()) }
    }
    is Screen.Job -> JSONObject().put("screen", "job").put("key", key).put("id", jobId).put("name", name).apply {
        back?.let { put("back", it.toJson()) }
    }
    is Screen.Settings -> JSONObject().put("screen", "settings").apply { back?.let { put("back", it.toJson()) } }
    is Screen.FavoriteModels -> JSONObject().put("screen", "favorite-models").apply { back?.let { put("back", it.toJson()) } }
}

private fun JSONObject.toScreen(): Screen = when (getString("screen")) {
    "login" -> Screen.Login
    "sessions" -> Screen.Sessions(optJSONObject("back")?.toScreen()?.also { require(it is Screen.Chat || it is Screen.Job) })
    "job" -> Screen.Job(
        getString("id"),
        getString("name"),
        optJSONObject("back")?.toScreen()?.also { require(it is Screen.Sessions || it is Screen.Chat) },
        getString("key"),
    )
    "settings" -> Screen.Settings(optJSONObject("back")?.toScreen()?.also { require(it is Screen.Sessions || it is Screen.Chat || it is Screen.Job) })
    "favorite-models" -> Screen.FavoriteModels(optJSONObject("back")?.toScreen())
    else -> Screen.Chat(
        optString("id").ifEmpty { null },
        optString("title").ifEmpty { null },
        optJSONObject("from")?.toScreen() as Screen.Sessions?,
        getString("key"),
        optBoolean("cron"),
        optJSONObject("job")?.toScreen() as Screen.Job?,
    )
}
