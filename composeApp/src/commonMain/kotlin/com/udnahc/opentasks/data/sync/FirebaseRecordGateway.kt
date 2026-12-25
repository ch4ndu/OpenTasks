package com.udnahc.opentasks.data.sync

import com.udnahc.opentasks.data.auth.FirebaseException
import com.udnahc.opentasks.data.auth.FirebaseFailure
import com.udnahc.opentasks.data.auth.FirebaseReply
import com.udnahc.opentasks.data.auth.FirebaseService
import com.udnahc.opentasks.data.auth.FirebaseSession
import com.udnahc.opentasks.data.auth.firebaseSegment
import com.udnahc.opentasks.data.auth.malformed
import com.udnahc.opentasks.data.auth.requiredString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.time.Instant

internal val firebaseCollections = listOf(
    "categories", "tags", "tasks", "attachments", "task_tags", "notes", "countdowns", "task_completions",
    "habits", "habit_checks",
)

internal data class FirebaseKey(val collection: String, val id: String) {
    init {
        require(collection in firebaseCollections)
        firebaseSegment(id)
    }

    val path: String get() = "$collection/$id"
}

internal class FirebaseRecord(
    val id: String,
    val changedAt: String,
    val revision: Long,
    val operationId: String,
    val updateTime: String,
    val fields: Map<String, JsonPrimitive>,
    val importId: String? = null,
)

internal data class FirebaseCursor(val changedAt: String, val documentId: String? = null)

internal class FirebasePage(
    val records: List<FirebaseRecord>,
    val last: FirebaseCursor?,
    val hasMore: Boolean,
)

internal class FirebaseRecordGateway(
    private val session: FirebaseSession,
    private val unclaimed: Boolean = false,
) : SyncRecordGateway {
    internal val documents = "projects/${session.options.projectId}/databases/(default)/documents"
    internal val owner = "$documents/users/${session.uid}"

    internal fun name(key: FirebaseKey) = "$owner/${key.path}"

    internal fun taskName(id: String) = name(FirebaseKey("tasks", id))

    override suspend fun read(collection: String, id: String): FirebaseRecord? = read(name(FirebaseKey(collection, id)))

    suspend fun taskPage(
        cursor: FirebaseCursor? = null,
        limit: Int = 50,
        knownRevision: (String) -> Long? = { null },
    ): FirebasePage = page("tasks", cursor, limit, knownRevision)

    // Start a new pass with only the durable timestamp. Keep the ID only while paging that pass.
    override suspend fun page(
        collection: String,
        cursor: FirebaseCursor?,
        limit: Int,
        knownRevision: (String) -> Long?,
    ): FirebasePage {
        require(collection in firebaseCollections && limit in 1..200)
        var previousTime = cursor?.let { instant(it.changedAt) }
        var previousId = cursor?.documentId
        val query = buildJsonObject {
            putJsonObject("structuredQuery") {
                putJsonArray("from") { add(buildJsonObject { put("collectionId", collection) }) }
                putJsonArray("orderBy") {
                    for (field in listOf("changedAt", "__name__")) {
                        add(buildJsonObject {
                            putJsonObject("field") { put("fieldPath", field) }
                            put("direction", "ASCENDING")
                        })
                    }
                }
                if (cursor != null) putJsonObject("startAt") {
                    put("before", cursor.documentId == null)
                    putJsonArray("values") {
                        add(buildJsonObject { put("timestampValue", cursor.changedAt) })
                        cursor.documentId?.let { id ->
                            add(buildJsonObject { put("referenceValue", name(FirebaseKey(collection, id))) })
                        }
                    }
                }
                put("limit", limit)
            }
        }
        val reply = session.request(
            FirebaseService.FIRESTORE, "v1/$owner:runQuery", query.toString().encodeToByteArray(),
            limit = 4 * 1024 * 1024, retryRead = true,
        )
        reply.requireSuccess()
        if (reply.status != 200) malformed()
        val rows = reply.array()
        if (rows.isEmpty() || rows.size > limit) malformed()
        val records = mutableListOf<FirebaseRecord>()
        val seen = mutableSetOf<String>()
        for ((index, element) in rows.withIndex()) {
            val row = element as? JsonObject ?: malformed()
            if ("error" in row || "transaction" in row ||
                ("skippedResults" in row && row["skippedResults"] != JsonPrimitive(0)) ||
                ("done" in row && (index != rows.lastIndex || row["done"] != JsonPrimitive(true)))
            ) malformed()
            timestamp(row, "readTime")
            if ("document" !in row && rows.size == 1 && row.keys.all { it == "readTime" || it == "done" }) {
                return FirebasePage(emptyList(), cursor, false)
            }
            val document = row["document"] as? JsonObject ?: malformed()
            val id = document.requiredString("name").substringAfterLast('/')
            val key = try {
                FirebaseKey(collection, id)
            } catch (_: IllegalArgumentException) {
                malformed()
            }
            if (!seen.add(id)) malformed()
            val record = decode(document, name(key))
            if (collection == "tasks") {
                val title = record.fields["title"]
                val deleted = record.fields["isDeleted"]
                if (title == null || !title.isString || title.content.isEmpty() ||
                    deleted == null || deleted.isString || deleted.booleanOrNull == null
                ) malformed()
            }
            val time = instant(record.changedAt)
            if (previousTime != null && (time < previousTime ||
                    (time == previousTime && previousId != null && id <= previousId))) malformed()
            previousTime = time
            previousId = id
            records += record
        }
        requireReadyAfterRead()
        val last = records.last()
        return FirebasePage(
            records.filter { it.revision > (knownRevision(it.id) ?: 0L) },
            FirebaseCursor(last.changedAt, last.id),
            records.size == limit,
        )
    }

    // Task-only checkpoint probe. Production writes use FirebaseTransaction.writeRecords with the account marker.
    suspend fun write(
        collection: String,
        id: String,
        operationId: String,
        uncertainRevision: Long? = null,
        compute: (FirebaseRecord?) -> Map<String, JsonPrimitive>,
    ): Long {
        require(collection == "tasks" && operationId.isNotBlank())
        val name = taskName(id)
        var current = read(name)
        if (current?.operationId == operationId) {
            if (uncertainRevision != null && current.revision != uncertainRevision) malformed()
            return current.revision
        }

        for (attempt in 1..3) {
            val revision = (current?.revision ?: 0L) + 1
            // After a lost reply, only the original predecessor is safe to retry against.
            if (uncertainRevision != null && revision != uncertainRevision) {
                throw FirebaseException(FirebaseFailure.UNCERTAIN, uncertainRevision)
            }
            if (revision <= 0) malformed()
            val write = writeJson(name, current?.updateTime, revision, operationId, compute(current))
            try {
                commit(listOf(write))
                return revision
            } catch (error: FirebaseException) {
                when (error.failure) {
                    FirebaseFailure.CONTENTION -> {
                        current = read(name)
                        if (current?.operationId == operationId) {
                            if (current.revision != revision) malformed()
                            return revision
                        }
                    }
                    FirebaseFailure.CONNECTIVITY, FirebaseFailure.TEMPORARY,
                    FirebaseFailure.MALFORMED, FirebaseFailure.TOO_LARGE -> {
                        // An intervening writer may already have replaced our operation. Never replay it blindly.
                        val observed = try {
                            read(name)
                        } catch (readError: FirebaseException) {
                            if (readError.failure == FirebaseFailure.STALE || readError.failure == FirebaseFailure.REJECTED) {
                                throw readError
                            }
                            null
                        }
                        if (observed?.operationId == operationId && observed.revision == revision) return revision
                        throw FirebaseException(FirebaseFailure.UNCERTAIN, revision)
                    }
                    else -> throw error
                }
            }
        }
        throw FirebaseException(FirebaseFailure.CONTENTION)
    }

    private suspend fun read(name: String): FirebaseRecord? {
        val document = getDocument(name) ?: return null
        requireReadyAfterRead()
        return decode(document, name)
    }

    // An import can start after the missing marker read. Do not expose even a cursor until it is ready.
    private suspend fun requireReadyAfterRead() {
        if (unclaimed && session.namespace.read()?.state != FirebaseNamespaceState.READY) {
            throw FirebaseException(FirebaseFailure.STALE)
        }
    }

    internal suspend fun getMarker(): JsonObject? = getDocument(owner)

    private suspend fun getDocument(name: String): JsonObject? {
        val reply = session.request(FirebaseService.FIRESTORE, "v1/$name", limit = 2 * 1024 * 1024, retryRead = true)
        if (reply.status == 404 && (reply.json()["error"] as? JsonObject)?.requiredString("status") == "NOT_FOUND") {
            return null
        }
        reply.requireSuccess()
        if (reply.status != 200) malformed()
        return reply.json()
    }

    internal fun decode(document: JsonObject, name: String): FirebaseRecord {
        if (document.requiredString("name") != name) malformed()
        val fields = document["fields"] as? JsonObject ?: malformed()
        val id = name.substringAfterLast('/')
        if ((fields["id"] as? JsonObject)?.requiredString("stringValue") != id) malformed()
        if (fields.values.any { (it as? JsonObject)?.size != 1 }) malformed()
        val revision = (fields["revision"] as? JsonObject)?.requiredString("integerValue")?.toLongOrNull()
            ?.takeIf { it > 0 } ?: malformed()
        val operationId = (fields["operationId"] as? JsonObject)?.requiredString("stringValue") ?: malformed()
        val importId = fields["importId"]?.let { (it as? JsonObject)?.requiredString("stringValue") ?: malformed() }
        return FirebaseRecord(
            id,
            timestamp(fields["changedAt"] as? JsonObject ?: malformed(), "timestampValue"),
            revision,
            operationId,
            timestamp(document, "updateTime"),
            fields.filterKeys { it !in managed }.mapValues { (_, value) ->
                val typed = value as? JsonObject ?: malformed()
                val entry = typed.entries.singleOrNull() ?: malformed()
                val scalar = entry.value as? JsonPrimitive ?: malformed()
                when (entry.key) {
                    "stringValue" -> scalar.takeIf { it.isString }
                    "integerValue" -> scalar.takeIf { it.isString }?.longOrNull?.let { JsonPrimitive(it) }
                    "booleanValue" -> scalar.takeIf { !it.isString && it.booleanOrNull != null }
                    "nullValue" -> scalar.takeIf { it == JsonNull || it == JsonPrimitive("NULL_VALUE") }?.let { JsonNull }
                    else -> null
                } ?: malformed()
            },
            importId,
        )
    }

    internal fun writeJson(
        name: String,
        updateTime: String?,
        revision: Long,
        operationId: String,
        fields: Map<String, JsonPrimitive>,
        importId: String? = null,
    ): JsonObject = buildJsonObject {
        val documentKey = recordKey(name)
        require(revision > 0 && operationId.isNotBlank() && fields["id"] == JsonPrimitive(documentKey.id))
        putJsonObject("update") {
            put("name", name)
            putJsonObject("fields") {
                for ((key, value) in fields) {
                    require(key !in managed)
                    putJsonObject(key) {
                        when {
                            value == JsonNull -> put("nullValue", JsonNull)
                            value.isString -> put("stringValue", value)
                            value.booleanOrNull != null -> put("booleanValue", value)
                            else -> put("integerValue", requireNotNull(value.longOrNull).toString())
                        }
                    }
                }
                putJsonObject("revision") { put("integerValue", revision.toString()) }
                putJsonObject("operationId") { put("stringValue", operationId) }
                if (importId != null) putJsonObject("importId") { put("stringValue", importId) }
            }
        }
        putJsonObject("currentDocument") {
            if (updateTime == null) put("exists", false) else put("updateTime", updateTime)
        }
        putJsonArray("updateTransforms") {
            add(buildJsonObject {
                put("fieldPath", "changedAt")
                put("setToServerValue", "REQUEST_TIME")
            })
        }
    }

    private fun recordKey(name: String): FirebaseKey {
        val path = name.removePrefix("$owner/").split('/')
        require(name.startsWith("$owner/") && path.size == 2)
        return FirebaseKey(path[0], path[1])
    }

    internal suspend fun commit(writes: List<JsonObject>, transaction: String? = null) {
        for (write in writes) {
            val update = write["update"] as? JsonObject ?: malformed()
            val name = update.requiredString("name")
            require(write["currentDocument"] is JsonObject)
            if (name == owner) {
                require(transaction != null && write.keys == setOf("update", "currentDocument"))
            } else {
                val key = recordKey(name)
                require(transaction != null || key.collection == "tasks")
                require(write.keys == setOf("update", "currentDocument", "updateTransforms"))
            }
        }
        val body = buildJsonObject {
            put("writes", JsonArray(writes))
            if (transaction != null) put("transaction", transaction)
        }.toString().encodeToByteArray()
        val reply = session.request(FirebaseService.FIRESTORE, "v1/$documents:commit", body)
        checkStatus(reply)
        val results = reply.json()["writeResults"] as? JsonArray ?: malformed()
        if (results.size != writes.size) malformed()
        for ((index, item) in results.withIndex()) {
            val result = item as? JsonObject ?: malformed()
            timestamp(result, "updateTime")
            if ("updateTransforms" !in writes[index]) continue
            val transform = (result["transformResults"] as? JsonArray)?.singleOrNull() as? JsonObject ?: malformed()
            timestamp(transform, "timestampValue")
        }
    }

    internal fun checkStatus(reply: FirebaseReply) {
        if (reply.status in setOf(400, 404, 409, 412)) {
            val status = (reply.json()["error"] as? JsonObject)?.requiredString("status")
            if (status in setOf("ABORTED", "ALREADY_EXISTS", "FAILED_PRECONDITION", "NOT_FOUND")) {
                throw FirebaseException(FirebaseFailure.CONTENTION)
            }
        }
        reply.requireSuccess()
        if (reply.status != 200) malformed()
    }

    internal fun timestamp(document: JsonObject, key: String): String {
        val text = document.requiredString(key)
        instant(text)
        return text
    }

    private fun instant(text: String): Instant = try {
        Instant.parse(text)
    } catch (_: IllegalArgumentException) {
        malformed()
    }

    private companion object {
        val managed = setOf("revision", "operationId", "changedAt", "importId")
    }
}
