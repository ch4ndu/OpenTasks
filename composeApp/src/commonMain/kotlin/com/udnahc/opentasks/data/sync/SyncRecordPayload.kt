package com.udnahc.opentasks.data.sync

import com.udnahc.opentasks.data.auth.FirebaseException
import com.udnahc.opentasks.data.auth.FirebaseFailure
import com.udnahc.opentasks.data.auth.firebaseSegment
import com.udnahc.opentasks.data.auth.malformed
import com.udnahc.opentasks.data.model.SyncOwner
import com.udnahc.opentasks.data.model.syncStateJson
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.*
import kotlinx.serialization.serializer

internal const val POCKETBASE_SERIALIZED_LIMIT = 1_048_576
internal val SyncOwner.isPocketBase: Boolean get() = projectId.startsWith("pb1:")

internal interface SyncRecord {
    val id: String
    val isDeleted: Boolean
    val updatedAt: Long
}

// Acknowledgement snapshots must match the same tombstone used for seed comparison and writes.
internal val syncRecordJson = SyncRecordJson()

internal class SyncRecordJson {
    fun <R : SyncRecord> encodeToString(serializer: KSerializer<R>, record: R, pocketBase: Boolean = false): String =
        if (record.isDeleted) JsonObject(record.fields(serializer, pocketBase)).toString()
        else syncStateJson.encodeToString(serializer, record)

    inline fun <reified R : SyncRecord> encodeToString(record: R, pocketBase: Boolean = false) =
        encodeToString(serializer<R>(), record, pocketBase)

    inline fun <reified R : SyncRecord> decodeFromString(text: String) = syncStateJson.decodeFromString<R>(text)
}

// Keep the document byte budget. PocketBase also counts the serialized payload including JSON escapes.
private fun Map<String, JsonPrimitive>.oversized(pocketBase: Boolean) =
    values.sumOf { it.content.encodeToByteArray().size.toLong() } > 1_040_000L ||
        pocketBase && JsonObject(this).toString().length > POCKETBASE_SERIALIZED_LIMIT

internal fun <R : SyncRecord> R.fields(
    serializer: KSerializer<R>, pocketBase: Boolean = false,
): Map<String, JsonPrimitive> {
    firebaseSegment(id)
    val body = syncStateJson.encodeToJsonElement(serializer, this).jsonObject
    val values = body.mapValues { it.value.jsonPrimitive }
    if (!isDeleted || !values.oversized(pocketBase)) return values
    // Keep identity, timestamps, lifecycle and parent links. Only the deleted wire copy loses payload.
    return values.mapValues { (key, value) ->
        when (key) {
            "title", "name", "categoryName" -> JsonPrimitive("…")
            "content", "location", "url", "organizer", "eventStatus", "attendees", "durationReminders",
            "dateReminders", "reminders", "recurrenceDaysOfWeek" -> JsonPrimitive("")
            "tagIds", "linkedNoteIds", "subtasks" -> JsonPrimitive("[]")
            "icon" -> JsonPrimitive("inbox")
            "section", "sourceExternalId", "color" -> JsonNull
            else -> value
        }
    }
}

internal fun <R : SyncRecord> R.writeFields(
    serializer: KSerializer<R>, pocketBase: Boolean = false,
): Map<String, JsonPrimitive> {
    val values = fields(serializer, pocketBase)
    if (values.oversized(pocketBase)) throw FirebaseException(FirebaseFailure.TOO_LARGE)
    return values
}

internal fun <R : SyncRecord> R.exceedsWriteLimit(serializer: KSerializer<R>, pocketBase: Boolean = false): Boolean =
    fields(serializer, pocketBase).oversized(pocketBase)

internal fun <R : SyncRecord> FirebaseRecord.decode(serializer: KSerializer<R>): R = try {
    val record = syncStateJson.decodeFromJsonElement(serializer, JsonObject(fields))
    // Kotlin JSON also accepts quoted numbers. Require the exact scalar types and complete keys.
    if (record.id != id || record.fields(serializer) != fields) malformed()
    record
} catch (_: IllegalArgumentException) {
    malformed()
}

internal object SubtaskArrayStringSerializer : KSerializer<String> {
    override val descriptor = PrimitiveSerialDescriptor("SubtaskArrayString", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: String) = encoder.encodeString(normalizeSubtasks(value).ifEmpty { "[]" })

    override fun deserialize(decoder: Decoder) = normalizeSubtasks(decoder.decodeString())
}

internal fun normalizeSubtasks(text: String): String {
    if (text.isBlank()) return ""
    val items = Json.parseToJsonElement(text).jsonArray
    if (items.isEmpty()) return ""
    return JsonArray(items.map { item ->
        val row = item.jsonObject
        require(row.keys == setOf("id", "text", "isChecked"))
        val id = row.getValue("id").jsonPrimitive
        val label = row.getValue("text").jsonPrimitive
        val checked = row.getValue("isChecked").jsonPrimitive
        require(id.isString && label.isString && !checked.isString && checked.booleanOrNull != null)
        buildJsonObject {
            put("id", id)
            put("text", label)
            put("isChecked", checked)
        }
    }).toString()
}
