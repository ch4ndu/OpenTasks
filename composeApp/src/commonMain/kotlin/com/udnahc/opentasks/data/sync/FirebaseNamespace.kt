package com.udnahc.opentasks.data.sync

import com.udnahc.opentasks.data.auth.FirebaseService
import com.udnahc.opentasks.data.auth.FirebaseSession
import com.udnahc.opentasks.data.auth.malformed
import com.udnahc.opentasks.data.auth.requiredString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

internal enum class FirebaseNamespaceState { IMPORTING, READY }

internal data class FirebaseMarker(
    val state: FirebaseNamespaceState,
    val importId: String?,
    val updateTime: String,
)

internal class FirebaseNamespace(private val session: FirebaseSession) : SyncNamespace {
    private val gateway = FirebaseRecordGateway(session)

    companion object {
        const val SCHEMA_VERSION = 1
    }

    override suspend fun read(): FirebaseMarker? = decode(gateway.getMarker())

    override suspend fun isEmpty(): Boolean = read() == null && inventoryEmpty(null) && read() == null

    override suspend fun reserve(importId: String) {
        FirebaseTransaction(session).changeMarker(importId, FirebaseNamespaceState.IMPORTING)
    }

    // Keep the import ID on ready so a lost final response can be reconciled after restart.
    override suspend fun finish(importId: String) {
        FirebaseTransaction(session).changeMarker(importId, FirebaseNamespaceState.READY)
    }

    internal fun decode(document: JsonObject?): FirebaseMarker? {
        if (document == null) return null
        if (document.requiredString("name") != gateway.owner) malformed()
        val fields = document["fields"] as? JsonObject ?: malformed()
        if (fields.keys.any { it !in setOf("schemaVersion", "state", "importId") } ||
            fields.values.any { (it as? JsonObject)?.size != 1 } ||
            (fields["schemaVersion"] as? JsonObject)?.requiredString("integerValue") != SCHEMA_VERSION.toString()
        ) malformed()
        val state = when ((fields["state"] as? JsonObject)?.requiredString("stringValue")) {
            "importing" -> FirebaseNamespaceState.IMPORTING
            "ready" -> FirebaseNamespaceState.READY
            else -> malformed()
        }
        val importId = fields["importId"]?.let { (it as? JsonObject)?.requiredString("stringValue") ?: malformed() }
        if (state == FirebaseNamespaceState.IMPORTING && importId == null) malformed()
        return FirebaseMarker(state, importId, gateway.timestamp(document, "updateTime"))
    }

    internal fun markerWrite(
        state: FirebaseNamespaceState, importId: String?, updateTime: String?,
    ): JsonObject = buildJsonObject {
        putJsonObject("update") {
            put("name", gateway.owner)
            putJsonObject("fields") {
                putJsonObject("schemaVersion") { put("integerValue", SCHEMA_VERSION.toString()) }
                putJsonObject("state") { put("stringValue", state.name.lowercase()) }
                if (importId != null) putJsonObject("importId") { put("stringValue", importId) }
            }
        }
        putJsonObject("currentDocument") {
            if (updateTime == null) put("exists", false) else put("updateTime", updateTime)
        }
    }

    // No changedAt ordering here. A malformed document or tombstone also blocks a claim.
    internal suspend fun inventoryEmpty(transaction: String?): Boolean {
        for (collection in firebaseCollections) {
            val query = buildJsonObject {
                if (transaction != null) put("transaction", transaction)
                putJsonObject("structuredQuery") {
                    putJsonObject("select") {
                        putJsonArray("fields") { add(buildJsonObject { put("fieldPath", "__name__") }) }
                    }
                    putJsonArray("from") { add(buildJsonObject { put("collectionId", collection) }) }
                    put("limit", 1)
                }
            }
            val reply = session.request(
                FirebaseService.FIRESTORE, "v1/${gateway.owner}:runQuery", query.toString().encodeToByteArray(),
                retryRead = transaction == null,
            )
            gateway.checkStatus(reply)
            val row = reply.array().singleOrNull() as? JsonObject ?: malformed()
            gateway.timestamp(row, "readTime")
            if ("document" in row) return false
            if (row.keys.any { it != "readTime" && it != "done" } ||
                "done" in row && row["done"] != JsonPrimitive(true)) malformed()
        }
        return true
    }
}
