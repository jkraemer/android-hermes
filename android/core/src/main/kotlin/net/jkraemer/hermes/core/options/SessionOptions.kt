package net.jkraemer.hermes.core.options

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import net.jkraemer.hermes.core.chat.ChatController
import net.jkraemer.hermes.core.chat.ChatInput
import net.jkraemer.hermes.core.chat.ChatItem

/**
 * What a chat session runs on. [reasoning] is "" for Hermes' default and "none" for off. [yolo] is what Hermes
 * applies: on when the session's flag is, or when [approvalsOff] (Hermes' global approvals mode) is.
 */
data class SessionOptions(
    val model: String,
    val provider: String,
    val reasoning: String,
    val fast: Boolean,
    val yolo: Boolean,
    val approvalsOff: Boolean = false,
)

/** The fields of [SessionOptions] a call's result tells; null leaves a field as it was. */
data class OptionsPatch(
    val model: String? = null,
    val provider: String? = null,
    val reasoning: String? = null,
    val fast: Boolean? = null,
    val yolo: Boolean? = null,
    val approvalsOff: Boolean? = null,
)

/** The reasoning levels the options sheet offers; the display words of `/reasoning` (show, hide, ...) are not levels. */
val REASONING_LEVELS = listOf("none", "minimal", "low", "medium", "high", "xhigh", "max", "ultra")

/** The options in a session's `info` object, or null for a lazy session's, which carries no model yet. */
fun sessionOptionsFrom(info: JsonObject): SessionOptions? {
    val model = info.text("model")?.takeIf { it.isNotBlank() } ?: return null
    return SessionOptions(
        model = model,
        provider = info.text("provider").orEmpty(),
        reasoning = info.text("reasoning_effort").orEmpty(),
        fast = info.flag("fast"),
        yolo = info.flag("yolo"),
        approvalsOff = info.text("approval_mode") == "off",
    )
}

internal fun SessionOptions.patched(patch: OptionsPatch) = SessionOptions(
    model = patch.model ?: model,
    provider = patch.provider ?: provider,
    reasoning = patch.reasoning ?: reasoning,
    fast = patch.fast ?: fast,
    yolo = patch.yolo?.let { it || (patch.approvalsOff ?: approvalsOff) } ?: yolo,
    approvalsOff = patch.approvalsOff ?: approvalsOff,
)

sealed interface ModelSwitch {
    /** The switch took effect; [scope] is where Hermes recorded it. */
    data class Applied(val warning: String?, val model: String, val scope: String) : ModelSwitch

    /** A turn is running; Hermes applies the switch when the next one starts. */
    data class Deferred(val warning: String?, val model: String) : ModelSwitch

    /** Hermes applied nothing and asks the user to confirm first; [confirm] is the token that confirms this switch. */
    data class NeedsConfirmation(val message: String, val confirm: String) : ModelSwitch
}

/** A typed option command's outcome; [global] when it changed Hermes' default as well as the session. */
data class OptionChange(val value: String, val global: Boolean)

private const val MODEL_CALL_TIMEOUT_MS = 60_000L
private const val GLOBAL_FLAG = "--global"
private const val SESSION_FLAG = "--session"
private const val PROVIDER_FLAG = "--provider"
private const val SESSION_SCOPE = "session"
private const val GLOBAL_SCOPE = "global"

/**
 * Switches the session's model only; the global default is left alone. [confirm] is the token of a
 * [ModelSwitch.NeedsConfirmation] for the same model that the user accepted.
 */
suspend fun ChatController.switchModel(ref: ModelRef, confirm: String? = null): ModelSwitch =
    modelSwitch(mutateModel(ref.model, ref.provider, confirm), ref.provider, SESSION_SCOPE)

/**
 * Typed `/model <args>`, with [args] `<model> [--provider <p>] [--global|--session]`, which tells the chat what it
 * did. The session switches in every case; `--global` also makes the model Hermes' default through [defaults], with
 * the provider Hermes resolved for the session when none was typed. Hermes needs a provider for its default, so
 * without one the default stays as it was; so it does when Hermes wants a confirmation for a model the session pick
 * did not get past its price check (a deferred pick). The chat shows what became of the session before what became
 * of the default, so a refused default does not read as a failed switch. [confirm] is as for [switchModel]; a
 * switch that still needs confirmation tells the chat nothing yet.
 */
suspend fun ChatController.runModelCommand(args: String, defaults: ModelDefaults, confirm: String? = null): ModelSwitch {
    val words = args.trim().split(WHITESPACE).filter { it.isNotEmpty() }
    val providerAt = words.indexOf(PROVIDER_FLAG)
    val typedProvider = if (providerAt >= 0) words.getOrNull(providerAt + 1) else null
    val global = GLOBAL_FLAG in words
    val model = words.filterIndexed { i, word ->
        word != GLOBAL_FLAG && word != SESSION_FLAG && (providerAt < 0 || i !in providerAt..providerAt + 1)
    }.joinToString(" ")
    require(model.isNotEmpty()) { "Usage: /model <model> [--provider <provider>] [--global]" }
    val result = mutateModel(model, typedProvider, confirm)
    val sessionSwitch = modelSwitch(result, typedProvider, SESSION_SCOPE)
    if (sessionSwitch is ModelSwitch.NeedsConfirmation) return sessionSwitch
    val provider = typedProvider ?: result.text("provider")?.takeIf { it.isNotBlank() }
    if (!global || provider == null) {
        showModelSwitch(sessionSwitch)
        if (global) show(ChatItem.Notice("Default model unchanged: add $PROVIDER_FLAG <name> to set it"))
        return sessionSwitch
    }
    // A deferred pick has not been through Hermes' expensive-model check yet; an applied or confirmed one has.
    val confirmed = sessionSwitch is ModelSwitch.Applied || confirm != null
    val switch = try {
        defaults.setMain(ModelRef(provider = provider, model = result.text("model") ?: model), confirmed)
        if (sessionSwitch is ModelSwitch.Applied) sessionSwitch.copy(scope = GLOBAL_SCOPE) else sessionSwitch
    } catch (e: CancellationException) {
        throw e
    } catch (e: ConfirmationRequiredException) {
        showModelSwitch(sessionSwitch)
        show(ChatItem.Notice("Default model unchanged: ${e.message}"))
        return sessionSwitch
    } catch (e: Exception) {
        showModelSwitch(sessionSwitch)
        show(ChatItem.Error("Couldn't set the default model: ${e.message ?: e.javaClass.simpleName}"))
        return sessionSwitch
    }
    showModelSwitch(switch)
    return switch
}

suspend fun ChatController.setReasoning(level: String) {
    require(level in REASONING_LEVELS) { "Not a reasoning level: $level" }
    applyOptions(optionsPatchFor("reasoning", configSet(sessionParams("reasoning", level)).text("value").orEmpty()))
}

suspend fun ChatController.setFast(on: Boolean) {
    val reported = configSet(sessionParams("fast", if (on) "fast" else "normal")).text("value").orEmpty()
    applyOptions(OptionsPatch(fast = reported in FAST_WORDS))
}

/** Sets YOLO with an explicit value: Hermes toggles on any other word. */
suspend fun ChatController.setYolo(on: Boolean) {
    applyOptions(optionsPatchFor("yolo", configSet(sessionParams("yolo", if (on) "1" else "0")).text("value").orEmpty()))
}

/**
 * Typed `/reasoning`, `/fast` or `/yolo` with [arg] ([key] is "reasoning", "fast" or "yolo"). A `--global` token
 * makes the change Hermes' default as well as the session's; without it only the session changes.
 */
suspend fun ChatController.runOptionCommand(key: String, arg: String): OptionChange {
    val words = arg.trim().split(WHITESPACE).filter { it.isNotEmpty() }
    val global = GLOBAL_FLAG in words
    val value = words.filter { it != GLOBAL_FLAG }.joinToString(" ")
    // Hermes ignores a fast scope; the default is written by a call without a session.
    if (global && key == "fast") configSet(buildJsonObject { put("key", key); put("value", value) })
    val result = configSet(buildJsonObject {
        put("key", key)
        put("session_id", liveSessionId())
        put("value", value)
        if (global && key != "fast") put("scope", "global")
    })
    val reported = result.text("value").orEmpty()
    // A global YOLO is Hermes' approvals mode; no session.info need follow when the session has no agent yet.
    val patch = optionsPatchFor(key, reported)
    applyOptions(if (global && key == "yolo") patch.copy(approvalsOff = patch.yolo) else patch)
    return OptionChange(reported, global)
}

/** The reported values of a service tier faster than normal. */
private val FAST_WORDS = setOf("fast", "ultrafast")

private val WHITESPACE = Regex("\\s+")

/** What a reported option value means for the options; display words (`/reasoning show`) change none. */
private fun optionsPatchFor(key: String, reported: String) = when (key) {
    "reasoning" -> OptionsPatch(reasoning = reported.takeIf { it in REASONING_LEVELS })
    "fast" -> OptionsPatch(fast = when (reported) {
        in FAST_WORDS -> true
        "normal" -> false
        else -> null
    })
    "yolo" -> OptionsPatch(yolo = when (reported) {
        "1" -> true
        "0" -> false
        else -> null
    })
    else -> OptionsPatch()
}

private suspend fun ChatController.mutateModel(model: String, provider: String?, confirm: String?): JsonObject =
    mutate(
        "model",
        buildJsonObject {
            put("model", model)
            provider?.let { put("provider", it) }
            confirm?.let { put("confirm", it) }
        },
        MODEL_CALL_TIMEOUT_MS,
    )

/**
 * What a model mutation's [result] means; an accepted switch patches the options from it, so the chat shows the
 * model even before Hermes sends the session's info. [scope] is where the switch was asked to apply.
 */
private fun ChatController.modelSwitch(result: JsonObject, provider: String?, scope: String): ModelSwitch {
    val status = result.text("status")
    if (status == "confirmation_required") {
        return ModelSwitch.NeedsConfirmation(result.text("confirm_message").orEmpty(), result.text("confirm").orEmpty())
    }
    val model = result.text("model").orEmpty()
    val warning = result.text("warning")?.takeIf { it.isNotBlank() }
    applyOptions(OptionsPatch(model = model, provider = result.text("provider") ?: provider))
    return if (status == "deferred") ModelSwitch.Deferred(warning, model) else ModelSwitch.Applied(warning, model, scope)
}

/** Tells the chat what a typed `/model` switch did. */
private fun ChatController.showModelSwitch(switch: ModelSwitch) {
    when (switch) {
        is ModelSwitch.Applied -> {
            show(ChatItem.Notice("Model: ${switch.model}" + if (switch.scope.isEmpty()) "" else " (${switch.scope})"))
            switch.warning?.let { show(ChatItem.Notice(it)) }
        }
        is ModelSwitch.Deferred -> {
            show(ChatItem.Notice("Model: ${switch.model} from the next message"))
            switch.warning?.let { show(ChatItem.Notice(it)) }
        }
        is ModelSwitch.NeedsConfirmation -> Unit
    }
}

private fun ChatController.show(item: ChatItem) = feed(ChatInput.ItemAdded(item))

private fun ChatController.sessionParams(key: String, value: String) = buildJsonObject {
    put("key", key)
    put("session_id", liveSessionId())
    put("value", value)
}

private fun ChatController.applyOptions(patch: OptionsPatch) = feed(ChatInput.OptionsChanged(patch))

private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

private fun JsonObject.flag(key: String): Boolean = (this[key] as? JsonPrimitive)?.booleanOrNull == true
