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
import com.udnahc.opentasks.data.model.TaskStatus
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

internal class PocketBaseTransaction(
    private val session: PocketBaseSession,
    private val gateway: SyncRecordGateway,
    private val reservation: String?,
) : SyncTransaction {
    override suspend fun writeRecords(
        targets: Set<FirebaseKey>,
        operationId: String,
        dependencies: Set<FirebaseKey>,
        uncertainRevisions: Map<String, Long>?,
        importId: String?,
        compute: (Map<FirebaseKey, FirebaseRecord?>) -> Map<FirebaseKey, Map<String, JsonPrimitive>>,
    ): Map<String, Long> {
        if (importId != reservation) stalePocketBase()
        require(operationId.isNotBlank() && (targets + dependencies).size <= 16)
        require(targets.size == 1 || importId == null && targets.size == 2 &&
            targets.map { it.collection }.toSet() == setOf("tasks", "task_completions"))
        val ordered = targets.sortedBy { it.path }
        if (uncertainRevisions != null) {
            require(uncertainRevisions.keys == targets.map { it.path }.toSet() && uncertainRevisions.values.all { it > 0 })
            if (confirmed(operationId, uncertainRevisions)) return uncertainRevisions
        }
        repeat(3) {
            val records = (targets + dependencies).associateWithTo(mutableMapOf()) { key ->
                gateway.read(key.collection, key.id)
            }
            if (targets.any { records[it]?.operationId == operationId }) {
                val observed = ordered.associate { key ->
                    val row = records[key] ?: uncertain(uncertainRevisions)
                    if (row.operationId != operationId || row.importId != importId) uncertain(uncertainRevisions)
                    key.path to row.revision
                }
                if (uncertainRevisions != null && observed != uncertainRevisions) uncertain(uncertainRevisions)
                if (!confirmed(operationId, observed)) uncertain(observed)
                return observed
            }
            val expected = ordered.associate { key ->
                val revision = (records[key]?.revision ?: 0L) + 1
                if (revision <= 0) malformed()
                key.path to revision
            }
            if (uncertainRevisions != null && expected != uncertainRevisions) uncertain(uncertainRevisions)
            if (importId != null && targets.any { records[it] != null }) stalePocketBase()
            val updates = compute(records)
            if (updates.isEmpty()) return emptyMap()
            require(updates.keys == targets)
            validate(records, updates)
            val request = buildJsonObject {
                put("operationId", operationId)
                // Stable order and exact DTO text are part of the server's replay fingerprint.
                putJsonArray("checks") {
                    for (key in records.keys.sortedBy { it.path }) add(buildJsonObject {
                        put("collection", key.collection)
                        put("id", key.id)
                        put("revision", (records[key]?.revision ?: 0L).toString())
                    })
                }
                putJsonArray("writes") {
                    for (key in ordered) add(buildJsonObject {
                        put("collection", key.collection)
                        put("id", key.id)
                        put("payload", JsonObject(updates.getValue(key)).toString())
                    })
                }
            }
            if (commit(request, operationId, expected)) return expected
        }
        throw BackendException(BackendFailure.CONTENTION)
    }

    // Only a confirmed stale check returns false. A missing receipt permits one byte-identical proposal.
    private suspend fun commit(request: JsonObject, operationId: String, expected: Map<String, Long>): Boolean {
        repeat(2) {
            try {
                checkReceipt(session.sync("write", reservation, request), operationId, expected)
                return true
            } catch (error: BackendException) {
                when (error.failure) {
                    BackendFailure.CONTENTION -> return false
                    BackendFailure.CONNECTIVITY, BackendFailure.TEMPORARY,
                    BackendFailure.MALFORMED, BackendFailure.TOO_LARGE -> {
                        if (confirmed(operationId, expected)) return true
                    }
                    else -> throw error
                }
            }
        }
        uncertain(expected)
    }

    private suspend fun validate(
        records: MutableMap<FirebaseKey, FirebaseRecord?>,
        updates: Map<FirebaseKey, Map<String, JsonPrimitive>>,
    ) {
        suspend fun liveParent(key: FirebaseKey) {
            // Seed callbacks can omit dependencies. Include their observed revisions in this same write.
            if (key !in records) {
                require(records.size < 16)
                records[key] = gateway.read(key.collection, key.id)
            }
            if (records[key]?.fields?.get("isDeleted") != JsonPrimitive(false)) stalePocketBase()
        }
        for ((key, values) in updates) {
            val fields = JsonObject(values)
            require(fields.requiredString("id") == key.id)
            val live = when (fields["isDeleted"]) {
                JsonPrimitive(true) -> false
                JsonPrimitive(false) -> true
                else -> malformed()
            }
            val current = records[key]
            // Whole-record adapters can select a newer live edit over a remote tombstone,
            // while deleted tasks and attachments remain immutable tombstones.
            if ((key.collection == "tasks" || key.collection == "attachments") &&
                current?.fields?.get("isDeleted") == JsonPrimitive(true)
            ) {
                stalePocketBase()
            }
            when (key.collection) {
                "task_tags" -> if (live) {
                    val task = fields.requiredString("taskId")
                    val tag = fields.requiredString("tagId")
                    require(key.id == "$task:$tag")
                    liveParent(FirebaseKey("tasks", task))
                    liveParent(FirebaseKey("tags", tag))
                }
                "attachments" -> if (live) liveParent(FirebaseKey("tasks", fields.requiredString("ownerId")))
                "task_completions" -> {
                    if (current != null) stalePocketBase()
                    if (reservation == null) {
                        val taskKey = FirebaseKey("tasks", fields.requiredString("taskId"))
                        val task = updates[taskKey] ?: stalePocketBase()
                        val previous = records[taskKey]?.fields
                        val event = JsonPrimitive(key.id)
                        if (!live || task["lifecycleId"] != event || previous?.get("lifecycleId") == event ||
                            previous?.get("status") == JsonPrimitive(TaskStatus.DONE.name) ||
                            previous?.get("isDeleted") == JsonPrimitive(true)
                        ) stalePocketBase()
                    }
                }
            }
        }
    }

    private suspend fun confirmed(operationId: String, expected: Map<String, Long>): Boolean {
        try {
            val response = session.sync("operation", reservation, buildJsonObject { put("operationId", operationId) })
            if (response["receipt"] == JsonNull) return false
            checkReceipt(response, operationId, expected)
            return true
        } catch (error: BackendException) {
            if (error.destinationChanged) throw error
            if (error.failure == BackendFailure.REJECTED || error.failure == BackendFailure.STALE) throw error
            uncertain(expected)
        }
    }

    private fun checkReceipt(response: JsonObject, operationId: String, expected: Map<String, Long>) {
        val receipt = response["receipt"] as? JsonObject ?: malformed()
        if (receipt.requiredString("operationId") != operationId ||
            receipt.wireString("importId") != reservation.orEmpty()
        ) malformed()
        val changes = receipt["changes"] as? JsonArray ?: malformed()
        if (changes.size != expected.size) malformed()
        var time: Long? = null
        val seen = mutableSetOf<String>()
        for (item in changes) {
            val change = item as? JsonObject ?: malformed()
            val collection = change.requiredString("collection")
            val path = "$collection/${change.requiredString("id")}"
            val changedAt = decimal(change.requiredString("changedAt"))
            val revision = change.positive("revision")
            if (collection !in firebaseCollections || !seen.add(path) || revision != expected[path] ||
                (reservation != null || collection == "task_completions") && revision != 1L ||
                time != null && time != changedAt
            ) malformed()
            time = changedAt
        }
    }

    private fun uncertain(expected: Map<String, Long>?): Nothing =
        throw BackendException(BackendFailure.UNCERTAIN, uncertainRevisions = expected)
}
