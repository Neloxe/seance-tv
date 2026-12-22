package tv.seance.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

val json = Json { ignoreUnknownKeys = true; isLenient = true }

/** Lecture tolérante : les fournisseurs mélangent nombres et textes, listes et objets. */
val JsonElement?.obj: JsonObject? get() = this as? JsonObject
fun JsonObject?.text(key: String): String? = (this?.get(key) as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
fun JsonObject?.filled(key: String): String? = text(key)?.takeIf { it.isNotBlank() }
fun JsonObject?.number(key: String): Double? = (this?.get(key) as? JsonPrimitive)?.let { it.doubleOrNull ?: it.content.trim().toDoubleOrNull() }
fun JsonObject?.int(key: String): Int? = number(key)?.toInt()
fun JsonObject?.child(key: String): JsonObject? = this?.get(key).obj
fun JsonObject?.objects(key: String): List<JsonObject> = this?.get(key).items()
/** Éléments d'une liste, ou valeurs d'un objet qui en tient lieu. */
fun JsonElement?.items(): List<JsonObject> = when (this) {
    is JsonArray -> mapNotNull { it as? JsonObject }
    is JsonObject -> values.mapNotNull { it as? JsonObject }
    else -> emptyList()
}
