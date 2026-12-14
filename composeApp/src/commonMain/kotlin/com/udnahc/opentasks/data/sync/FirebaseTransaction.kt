package com.udnahc.opentasks.data.sync

import com.udnahc.opentasks.data.auth.FirebaseException
import com.udnahc.opentasks.data.auth.FirebaseFailure
import com.udnahc.opentasks.data.auth.FirebaseService
import com.udnahc.opentasks.data.auth.FirebaseSession
import com.udnahc.opentasks.data.auth.malformed
import com.udnahc.opentasks.data.auth.requiredString
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class FirebaseTransaction(private val session: FirebaseSession) : SyncTransaction {
    private val gateway = FirebaseRecordGateway(session)
    private val namespace = session.namespace

    // The checkpoint probe uses operator-created task-only rules and bare task IDs.
    suspend fun write(
        taskIds: Set<String>,
        operationId: String,
        uncertainRevisions: Map<String, Long>? = null,
        compute: (Map<String, FirebaseRecord?>) -> Map<String, Map<String, JsonPrimitive>>,
    ): Map<String, Long> = writeBatch(
        taskIds.mapTo(mutableSetOf()) { FirebaseKey("tasks", it) }, emptySet(), operationId,
        uncertainRevisions, importId = null, checkpoint = true,
    ) { records ->
        compute(records.mapKeys { it.key.id }).mapKeys { FirebaseKey("tasks", it.key) }
    }

    // Revision maps use FirebaseKey.path, including on UNCERTAIN. An empty proposal declines the whole commit.
    override suspend fun writeRecords(
        targets: Set<FirebaseKey>,
        operationId: String,
        dependencies: Set<FirebaseKey>,
        uncertainRevisions: Map<String, Long>?,
        importId: String?,
        compute: (Map<FirebaseKey, FirebaseRecord?>) -> Map<FirebaseKey, Map<String, JsonPrimitive>>,
    ): Map<String, Long> = writeBatch(
        targets.toSet(), dependencies, operationId, uncertainRevisions, importId, checkpoint = false, compute = compute,
    )

    private suspend fun writeBatch(
        targets: Set<FirebaseKey>,
        dependencies: Set<FirebaseKey>,
        operationId: String,
        uncertainRevisions: Map<String, Long>?,
        importId: String?,
        checkpoint: Boolean,
        compute: (Map<FirebaseKey, FirebaseRecord?>) -> Map<FirebaseKey, Map<String, JsonPrimitive>>,
    ): Map<String, Long> {
        require(targets.isNotEmpty() && operationId.isNotBlank())
        require(importId == null || importId.isNotBlank())
        fun revisionKey(key: FirebaseKey) = if (checkpoint) key.id else key.path
        require(uncertainRevisions == null || uncertainRevisions.keys == targets.map(::revisionKey).toSet())
        val keys = targets + dependencies
        val names = keys.map(gateway::name) + if (checkpoint) emptyList() else listOf(gateway.owner)
        return transact(reconcile = { expected: Map<String, Long> ->
            try {
                val observed = batchGet(targets.map(gateway::name), null)
                for (key in targets) {
                    val name = gateway.name(key)
                    val row = observed[name]?.let { gateway.decode(it, name) } ?: uncertain(expected)
                    if (row.operationId != operationId || row.revision != expected[revisionKey(key)] ||
                        row.importId != importId) uncertain(expected)
                }
            } catch (error: FirebaseException) {
                if (error.failure in ambiguous || error.failure == FirebaseFailure.CONTENTION) uncertain(expected)
                throw error
            }
        }) { transaction ->
            val documents = batchGet(names, transaction)
            val marker = namespace.decode(documents[gateway.owner])
            val claim = !checkpoint && marker == null
            if (!checkpoint) {
                when {
                    importId != null -> if (marker?.state != FirebaseNamespaceState.IMPORTING ||
                        marker.importId != importId) staleNamespace()
                    claim -> if (documents.values.any { it != null } || !namespace.inventoryEmpty(transaction)) staleNamespace()
                    marker?.state != FirebaseNamespaceState.READY -> staleNamespace()
                }
            }
            val records = keys.associateWith { key ->
                val name = gateway.name(key)
                documents[name]?.let { gateway.decode(it, name) }
            }
            if (importId != null && records.values.any { it != null && (it.importId != importId || it.revision != 1L) }) {
                staleNamespace()
            }
            if (targets.any { records[it]?.operationId == operationId }) {
                val accepted = targets.associate { key ->
                    val row = records[key] ?: uncertain(uncertainRevisions)
                    if (row.operationId != operationId || row.importId != importId) uncertain(uncertainRevisions)
                    revisionKey(key) to row.revision
                }
                if (uncertainRevisions != null && accepted != uncertainRevisions) uncertain(uncertainRevisions)
                return@transact Plan(accepted, emptyList())
            }
            val revisions = targets.associate { key ->
                val next = (records[key]?.revision ?: 0L) + 1
                if (next <= 0) malformed()
                revisionKey(key) to next
            }
            if (uncertainRevisions != null && revisions != uncertainRevisions) uncertain(uncertainRevisions)
            if (importId != null && targets.any { records[it] != null }) staleNamespace()
            val updates = compute(records)
            if (!checkpoint && updates.isEmpty()) return@transact Plan(emptyMap(), emptyList())
            require(updates.keys == targets)
            val writes = mutableListOf<JsonObject>()
            if (claim) writes += namespace.markerWrite(FirebaseNamespaceState.READY, null, null)
            for (key in targets) {
                val fields = updates.getValue(key)
                if ((key.collection == "tasks" || key.collection == "attachments") &&
                    records[key]?.fields?.get("isDeleted") == JsonPrimitive(true)
                ) throw FirebaseException(FirebaseFailure.STALE)
                if (key.collection == "task_completions") {
                    if (records[key] != null) throw FirebaseException(FirebaseFailure.STALE)
                    if (importId == null) {
                        val taskId = requireNotNull(fields["taskId"]?.takeIf { it.isString }?.content)
                        require(FirebaseKey("tasks", taskId) in targets)
                    }
                }
                writes += gateway.writeJson(
                    gateway.name(key), records[key]?.updateTime, revisions.getValue(revisionKey(key)),
                    operationId, fields, importId,
                )
            }
            Plan(revisions, writes)
        }
    }

    internal suspend fun changeMarker(importId: String, state: FirebaseNamespaceState) {
        require(importId.isNotBlank())
        transact(reconcile = { _: Unit ->
            val observed = try {
                namespace.read()
            } catch (error: FirebaseException) {
                if (error.failure in ambiguous) uncertain(null)
                throw error
            }
            if (observed == null) uncertain(null)
            if (observed.importId != importId) staleNamespace()
            if (observed.state != state) uncertain(null)
        }) { transaction ->
            val marker = namespace.decode(batchGet(listOf(gateway.owner), transaction)[gateway.owner])
            if (marker?.state == state && marker.importId == importId) return@transact Plan(Unit, emptyList())
            when (state) {
                FirebaseNamespaceState.IMPORTING -> {
                    if (marker != null || !namespace.inventoryEmpty(transaction)) staleNamespace()
                }
                FirebaseNamespaceState.READY -> {
                    if (marker?.state != FirebaseNamespaceState.IMPORTING || marker.importId != importId) staleNamespace()
                }
            }
            Plan(Unit, listOf(namespace.markerWrite(state, importId, marker?.updateTime)))
        }
    }

    private data class Plan<T>(val result: T, val writes: List<JsonObject>)

    // Only confirmed contention re-enters prepare. Never recompute a commit with a lost response.
    private suspend fun <T> transact(
        reconcile: suspend (T) -> Unit,
        prepare: suspend (String) -> Plan<T>,
    ): T {
        repeat(3) {
            var transaction: String? = null
            try {
                val id = post("beginTransaction", buildJsonObject {
                    put("options", buildJsonObject { put("readWrite", JsonObject(emptyMap())) })
                }).json().requiredString("transaction")
                transaction = id
                val plan = prepare(id)
                if (plan.writes.isEmpty()) return plan.result
                try {
                    gateway.commit(plan.writes, id)
                    transaction = null
                } catch (error: FirebaseException) {
                    if (error.failure !in ambiguous) throw error
                    rollback(id)
                    transaction = null
                    reconcile(plan.result)
                }
                return plan.result
            } catch (error: FirebaseException) {
                if (error.failure != FirebaseFailure.CONTENTION) throw error
            } finally {
                transaction?.let { rollback(it) }
            }
        }
        throw FirebaseException(FirebaseFailure.CONTENTION)
    }

    private suspend fun batchGet(names: List<String>, transaction: String?): Map<String, JsonObject?> {
        val rows = post("batchGet", buildJsonObject {
            put("documents", JsonArray(names.map { JsonPrimitive(it) }))
            if (transaction != null) put("transaction", transaction)
        }).array()
        if (rows.size != names.size) malformed()
        val records = mutableMapOf<String, JsonObject?>()
        for (item in rows) {
            val row = item as? JsonObject ?: malformed()
            if ("error" in row || ("found" in row) == ("missing" in row)) malformed()
            gateway.timestamp(row, "readTime")
            val found = if ("found" in row) row["found"] as? JsonObject ?: malformed() else null
            val name = found?.requiredString("name") ?: row.requiredString("missing")
            if (name in records || name !in names) malformed()
            records[name] = found
        }
        return records
    }

    private suspend fun post(action: String, body: JsonObject) = session.request(
        FirebaseService.FIRESTORE, "v1/${gateway.documents}:$action", body.toString().encodeToByteArray(),
        limit = 4 * 1024 * 1024,
    ).also(gateway::checkStatus)

    private suspend fun rollback(transaction: String) = withContext(NonCancellable) {
        try {
            withTimeoutOrNull(5_000L) {
                post("rollback", buildJsonObject { put("transaction", transaction) })
            }
        } catch (_: Exception) {
            // Cleanup must not replace the original failure or cancellation.
        }
    }

    private fun uncertain(revisions: Map<String, Long>?): Nothing =
        throw FirebaseException(FirebaseFailure.UNCERTAIN, uncertainRevisions = revisions)

    private fun staleNamespace(): Nothing = throw FirebaseException(FirebaseFailure.STALE)

    private companion object {
        val ambiguous = setOf(
            FirebaseFailure.CONNECTIVITY, FirebaseFailure.TEMPORARY, FirebaseFailure.MALFORMED, FirebaseFailure.TOO_LARGE,
        )
    }
}
