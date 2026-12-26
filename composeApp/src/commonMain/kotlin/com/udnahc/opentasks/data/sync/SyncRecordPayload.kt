package com.udnahc.opentasks.data.sync

import com.udnahc.opentasks.data.auth.FirebaseException
import com.udnahc.opentasks.data.auth.FirebaseFailure
import com.udnahc.opentasks.data.auth.firebaseSegment
import com.udnahc.opentasks.data.auth.malformed
import com.udnahc.opentasks.data.model.SubtaskDecodeResult
import com.udnahc.opentasks.data.model.SyncOwner
import com.udnahc.opentasks.data.model.decodeSubtaskItems
import com.udnahc.opentasks.data.model.syncStateJson
import com.udnahc.opentasks.data.sync.records.TaskRecord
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

private fun <R : SyncRecord> R.rawFields(
    serializer: KSerializer<R>,
): Map<String, JsonPrimitive> {
    firebaseSegment(id)
    val body = syncStateJson.encodeToJsonElement(serializer, this).jsonObject
    return body.mapValues { it.value.jsonPrimitive }
}

internal fun <R : SyncRecord> R.fields(
    serializer: KSerializer<R>, pocketBase: Boolean = false,
): Map<String, JsonPrimitive> {
    val values = rawFields(serializer)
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

internal fun Char.isSyncWhitespace(): Boolean =
    this in '\u0009'..'\u000D' ||
        this in '\u001C'..'\u001F' ||
        this == ' ' ||
        this == '\u00A0' ||
        this == '\u1680' ||
        this in '\u2000'..'\u200A' ||
        this == '\u2028' ||
        this == '\u2029' ||
        this == '\u202F' ||
        this == '\u205F' ||
        this == '\u3000' ||
        this == '\uFEFF'

internal fun String.isSyncBlank(): Boolean = all { it.isSyncWhitespace() }

internal fun hasStrictSubtaskIdentities(raw: String): Boolean =
    raw.isBlank() || raw == "[]" || raw.decodeSubtaskItems() is SubtaskDecodeResult.Valid

internal fun <R : SyncRecord> R.writeFields(
    serializer: KSerializer<R>,
    pocketBase: Boolean = false,
    allowLegacySubtasks: Boolean = false,
): Map<String, JsonPrimitive> {
    if (pocketBase && this is TaskRecord && !isDeleted && !allowLegacySubtasks &&
        !hasStrictSubtaskIdentities(subtasks)
    ) {
        malformed()
    }
    val values = fields(serializer, pocketBase)
    if (values.oversized(pocketBase)) throw FirebaseException(FirebaseFailure.TOO_LARGE)
    return values
}

internal fun <R : SyncRecord> R.exceedsWriteLimit(serializer: KSerializer<R>, pocketBase: Boolean = false): Boolean =
    fields(serializer, pocketBase).oversized(pocketBase)

private val canonicalizedNestedJsonFields = setOf("subtasks", "tagIds", "linkedNoteIds")

internal fun <R : SyncRecord> FirebaseRecord.decode(serializer: KSerializer<R>): R = try {
    val record = syncStateJson.decodeFromJsonElement(serializer, JsonObject(fields))
    // Kotlin JSON also accepts quoted numbers. Require exact scalar types and complete keys.
    // Validate against unmodified decoded fields so already-stored server tombstones above the
    // outgoing compaction threshold still decode without stalling collection pull checkpoints.
    val expectedFields = record.rawFields(serializer)
    if (record.id != id || expectedFields.keys != fields.keys) malformed()
    for ((key, expectedValue) in expectedFields) {
        val rawValue = fields.getValue(key)
        if (rawValue == expectedValue) continue
        if (key in canonicalizedNestedJsonFields && rawValue.isString && expectedValue.isString) {
            if (key == "subtasks" && (rawValue.content.isBlank() || hasDuplicateJsonObjectKeys(rawValue.content))) {
                malformed()
            }
            continue
        }
        malformed()
    }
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
    require(!hasDuplicateJsonObjectKeys(text))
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

/**
 * Strictly scans raw JSON text and returns true if any JSON object (at any nesting depth)
 * contains duplicate member names after JSON string unescaping.
 */
internal fun hasDuplicateJsonObjectKeys(text: String): Boolean {
    var i = 0
    val n = text.length

    fun skipWhitespace() {
        while (i < n && (text[i] == ' ' || text[i] == '\t' || text[i] == '\r' || text[i] == '\n')) i++
    }

    fun readString(): String? {
        if (i >= n || text[i] != '"') return null
        val start = i
        i++
        while (i < n) {
            val c = text[i++]
            if (c == '\\') {
                if (i >= n) return null
                i++
            } else if (c == '"') {
                return try {
                    Json.decodeFromString(serializer<String>(), text.substring(start, i))
                } catch (_: Exception) {
                    null
                }
            }
        }
        return null
    }

    fun scanValue(): Boolean {
        skipWhitespace()
        if (i >= n) return false
        return when (text[i]) {
            '{' -> {
                i++
                val seen = mutableSetOf<String>()
                skipWhitespace()
                if (i < n && text[i] == '}') {
                    i++
                    return false
                }
                while (i < n) {
                    skipWhitespace()
                    val key = readString() ?: return false
                    if (!seen.add(key)) return true
                    skipWhitespace()
                    if (i >= n || text[i] != ':') return false
                    i++
                    if (scanValue()) return true
                    skipWhitespace()
                    if (i >= n) return false
                    if (text[i] == ',') {
                        i++
                    } else if (text[i] == '}') {
                        i++
                        return false
                    } else {
                        return false
                    }
                }
                false
            }
            '[' -> {
                i++
                skipWhitespace()
                if (i < n && text[i] == ']') {
                    i++
                    return false
                }
                while (i < n) {
                    if (scanValue()) return true
                    skipWhitespace()
                    if (i >= n) return false
                    if (text[i] == ',') {
                        i++
                    } else if (text[i] == ']') {
                        i++
                        return false
                    } else {
                        return false
                    }
                }
                false
            }
            '"' -> {
                readString()
                false
            }
            else -> {
                while (i < n && text[i] !in charArrayOf(',', ']', '}', ' ', '\t', '\r', '\n')) i++
                false
            }
        }
    }

    return scanValue()
}
