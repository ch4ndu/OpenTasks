package com.udnahc.opentasks.data.sync

import com.udnahc.opentasks.data.auth.BackendException
import com.udnahc.opentasks.data.auth.BackendFailure
import com.udnahc.opentasks.data.auth.PocketBaseSession
import com.udnahc.opentasks.data.auth.decimal
import com.udnahc.opentasks.data.auth.malformed
import com.udnahc.opentasks.data.auth.positive
import com.udnahc.opentasks.data.auth.requiredString
import com.udnahc.opentasks.data.auth.stalePocketBase
import com.udnahc.opentasks.data.auth.wireString
import com.udnahc.opentasks.data.sync.records.CategoryRecord
import com.udnahc.opentasks.data.sync.records.CountdownRecord
import com.udnahc.opentasks.data.sync.records.HabitCheckRecord
import com.udnahc.opentasks.data.sync.records.HabitRecord
import com.udnahc.opentasks.data.sync.records.NoteRecord
import com.udnahc.opentasks.data.sync.records.TagRecord
import com.udnahc.opentasks.data.sync.records.TaskCompletionRecord
import com.udnahc.opentasks.data.sync.records.TaskRecord
import com.udnahc.opentasks.data.sync.records.TaskTagRecord
import com.udnahc.opentasks.data.sync.records.attachment
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class PocketBaseRecordGateway(
    private val session: PocketBaseSession,
    private val importId: String?,
    private val unclaimed: Boolean,
) : SyncRecordGateway {
    override suspend fun read(collection: String, id: String): FirebaseRecord? {
        val key = FirebaseKey(collection, id)
        val result = session.sync("get", importId, buildJsonObject {
            put("collection", key.collection)
            put("id", key.id)
        })
        if (result["record"] == JsonNull) return null
        val record = decode(result["record"] as? JsonObject ?: malformed(), collection)
        if (record.id != id) malformed()
        checkClaim()
        return record
    }

    override suspend fun page(
        collection: String, cursor: FirebaseCursor?, limit: Int, knownRevision: (String) -> Long?,
    ): FirebasePage {
        require(collection in firebaseCollections && limit in 1..100)
        var previousTime = decimal(cursor?.changedAt ?: "0")
        var previousId = cursor?.documentId?.let { FirebaseKey(collection, it).id }
        val result = try {
            session.sync("page", importId, buildJsonObject {
                put("collection", collection)
                put("changedAt", previousTime.toString())
                put("afterId", previousId.orEmpty())
                put("limit", limit)
            })
        } catch (error: BackendException) {
            if (error.failure != BackendFailure.TOO_LARGE || limit == 1) throw error
            // No rows were accepted. Retry the same boundary and validate against the smaller request.
            return page(collection, cursor, limit / 2, knownRevision)
        }
        val rows = result["records"] as? JsonArray ?: malformed()
        val more = when (result["hasMore"]) {
            JsonPrimitive(true) -> true
            JsonPrimitive(false) -> false
            else -> malformed()
        }
        if (rows.size > limit || more && rows.size != limit) malformed()
        val seen = mutableSetOf<String>()
        val accepted = mutableListOf<FirebaseRecord>()
        for (row in rows) {
            val record = decode(row as? JsonObject ?: malformed(), collection)
            val time = decimal(record.changedAt)
            if (!seen.add(record.id) || time < previousTime ||
                time == previousTime && record.id <= previousId.orEmpty()
            ) malformed()
            val known = knownRevision(record.id) ?: 0L
            if (record.revision < known) stalePocketBase()
            if (record.revision > known) accepted += record
            previousId = record.id
            previousTime = time
        }
        if (rows.isEmpty()) return FirebasePage(emptyList(), cursor, false)
        checkClaim()
        return FirebasePage(accepted, FirebaseCursor(previousTime.toString(), previousId), more)
    }

    private suspend fun checkClaim() {
        if (unclaimed && session.namespace.read()?.state != FirebaseNamespaceState.READY) stalePocketBase()
    }

    private fun decode(row: JsonObject, collection: String): FirebaseRecord {
        if (row.requiredString("collection") != collection) malformed()
        val id = row.requiredString("id")
        val revision = row.positive("revision")
        val time = decimal(row.requiredString("changedAt")).toString()
        val operation = row.requiredString("operationId")
        val seeded = row.wireString("importId").ifEmpty { null }
        if (seeded != null && (seeded.isBlank() || revision != 1L) ||
            collection == "task_completions" && revision != 1L
        ) malformed()
        if (importId != null && seeded != importId) stalePocketBase()
        return try {
            FirebaseKey(collection, id)
            val payload = Json.parseToJsonElement(row.requiredString("payload")) as? JsonObject ?: malformed()
            val fields = payload.mapValues { it.value as? JsonPrimitive ?: malformed() }
            val record = FirebaseRecord(id, time, revision, operation, revision.toString(), fields, seeded)
            when (collection) {
                "categories" -> record.decode(CategoryRecord.serializer())
                "tags" -> record.decode(TagRecord.serializer())
                "tasks" -> record.decode(TaskRecord.serializer())
                "attachments" -> record.attachment()
                "task_tags" -> record.decode(TaskTagRecord.serializer())
                "notes" -> record.decode(NoteRecord.serializer())
                "countdowns" -> record.decode(CountdownRecord.serializer())
                "task_completions" -> record.decode(TaskCompletionRecord.serializer())
                "habits" -> record.decode(HabitRecord.serializer())
                "habit_checks" -> record.decode(HabitCheckRecord.serializer())
                else -> malformed()
            }
            record
        } catch (_: IllegalArgumentException) {
            malformed()
        }
    }
}
