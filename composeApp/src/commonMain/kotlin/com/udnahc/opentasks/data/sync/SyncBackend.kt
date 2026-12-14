package com.udnahc.opentasks.data.sync

import com.udnahc.opentasks.data.sync.records.AttachmentRecord
import kotlinx.serialization.json.JsonPrimitive

internal class SyncBackend(
    val gateway: SyncRecordGateway,
    val transaction: SyncTransaction,
    val images: SyncImageStore,
)

internal interface SyncRecordGateway {
    suspend fun read(collection: String, id: String): FirebaseRecord?
    suspend fun task(id: String): FirebaseRecord? = read("tasks", id)

    // changedAt is opaque. Restart inclusively, then advance strictly by (changedAt, ID) within a pass.
    suspend fun page(
        collection: String,
        cursor: FirebaseCursor? = null,
        limit: Int = 50,
        knownRevision: (String) -> Long? = { null },
    ): FirebasePage
}

internal interface SyncTransaction {
    /**
     * Read all targets and dependencies, including absence. Atomically condition every write on
     * that snapshot and the namespace. An empty proposal declines the whole batch. Recompute only
     * on confirmed contention. A lost result requires matching operation and revisions by key.path.
     */
    suspend fun writeRecords(
        targets: Set<FirebaseKey>,
        operationId: String,
        dependencies: Set<FirebaseKey> = emptySet(),
        uncertainRevisions: Map<String, Long>? = null,
        importId: String? = null,
        compute: (Map<FirebaseKey, FirebaseRecord?>) -> Map<FirebaseKey, Map<String, JsonPrimitive>>,
    ): Map<String, Long>
}

internal interface SyncNamespace {
    suspend fun read(): FirebaseMarker?
    suspend fun isEmpty(): Boolean
    suspend fun reserve(importId: String)
    suspend fun finish(importId: String)
}

internal interface SyncImageStore {
    suspend fun metadata(id: String, version: String): FirebaseImageVersion?

    suspend fun upload(
        id: String, version: String, type: String, bytes: ByteArray, taskId: String, importId: String? = null,
    ): FirebaseImageVersion

    suspend fun download(record: AttachmentRecord, importId: String?): ByteArray
    suspend fun delete(tombstone: AttachmentRecord, revision: Long, version: String, generation: Long?)
}
