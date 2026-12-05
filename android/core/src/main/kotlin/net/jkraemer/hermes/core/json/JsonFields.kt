package net.jkraemer.hermes.core.json

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/** The string this element holds; null for anything else, a number or boolean included. */
internal fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

/** The string under [key]; null when it is absent or not a string. */
internal fun JsonObject.text(key: String): String? = this[key].text()

/** The whole number under [key]; null when it is absent or not a number, a number written as a string included. */
internal fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull

/** Whether [key] holds true; absent or anything else is false. */
internal fun JsonObject.flag(key: String): Boolean = (this[key] as? JsonPrimitive)?.booleanOrNull == true
