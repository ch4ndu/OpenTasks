package com.udnahc.opentasks.data.sync.adapters

import com.udnahc.opentasks.data.attachment.AttachmentFileLeaseRecorder
import com.udnahc.opentasks.data.attachment.AttachmentFilePolicy
import com.udnahc.opentasks.data.attachment.AttachmentFileStorage
import com.udnahc.opentasks.data.attachment.AttachmentFileTooLargeException
import com.udnahc.opentasks.data.attachment.AttachmentImageDecodeException
import com.udnahc.opentasks.data.attachment.AttachmentTombstoneFileCleanup
import com.udnahc.opentasks.data.auth.FirebaseAccountFailure
import com.udnahc.opentasks.data.auth.FirebaseAccountProblem
import com.udnahc.opentasks.data.auth.FirebaseException
import com.udnahc.opentasks.data.auth.FirebaseFailure
import com.udnahc.opentasks.data.auth.malformed
import com.udnahc.opentasks.data.database.AppDatabase
import com.udnahc.opentasks.data.extensions.uuid4
import com.udnahc.opentasks.data.model.Attachment
import com.udnahc.opentasks.data.model.AttachmentSyncState
import com.udnahc.opentasks.data.model.RecordSyncState
import com.udnahc.opentasks.data.model.SyncCheckpoint
import com.udnahc.opentasks.data.model.syncStateJson
import com.udnahc.opentasks.data.model.withSyncState
import com.udnahc.opentasks.data.settings.AccountStateStore
import com.udnahc.opentasks.data.settings.RoomAccountStateStore
import com.udnahc.opentasks.data.sync.FirebaseCursor
import com.udnahc.opentasks.data.sync.FirebaseKey
import com.udnahc.opentasks.data.sync.FirebaseNamespaceState
import com.udnahc.opentasks.data.sync.FirebaseRecord
import com.udnahc.opentasks.data.sync.FirebaseSyncAdapter
import com.udnahc.opentasks.data.sync.SyncPassContext
import com.udnahc.opentasks.data.sync.ensureSyncOwner
import com.udnahc.opentasks.data.sync.matchesImageType
import com.udnahc.opentasks.data.sync.recordTransaction
import com.udnahc.opentasks.data.sync.records.AttachmentRecord
import com.udnahc.opentasks.data.sync.records.attachment
import com.udnahc.opentasks.data.sync.records.toAttachmentRecord
import com.udnahc.opentasks.data.sync.records.validateImageMetadata
import com.udnahc.opentasks.data.sync.requirePocketBaseSeedSize
import com.udnahc.opentasks.domain.action.task.sha256
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive

internal class AttachmentLocalFileMissingException : IllegalStateException("local_file_missing")

@Serializable
private data class ImageIntent(val source: String, val generation: Long? = null)

internal class AttachmentSyncAdapter(
    private val database: AppDatabase,
    private val fileStorage: AttachmentFileStorage,
    private val leaseRecorder: AttachmentFileLeaseRecorder =
        AttachmentFileLeaseRecorder(database.attachmentDao(), database.syncStateDao()),
    private val cleanup: AttachmentTombstoneFileCleanup =
        AttachmentTombstoneFileCleanup(database.attachmentDao(), fileStorage, leaseRecorder),
    private val account: AccountStateStore = RoomAccountStateStore(database),
) : FirebaseSyncAdapter {
    override val collectionName = "attachments"
    private val dao = database.attachmentDao()
    private val tasks = database.taskDao()
    private val states = database.syncStateDao()

    private suspend fun <T> writer(pass: SyncPassContext, block: suspend () -> T): T =
        database.recordTransaction {
            // A reserved import still has the local source binding until promotion.
            if (pass.importId == null) account.ensureSyncOwner(pass)
            block()
        }

    private suspend fun state(pass: SyncPassContext, id: String) = states.record(pass.owner, collectionName, id)

    private fun stale(): Nothing = throw FirebaseException(FirebaseFailure.STALE)

    private fun RecordSyncState.pointer() = acknowledgedSnapshot?.let {
        syncStateJson.decodeFromString<AttachmentRecord>(it)
    }

    private fun RecordSyncState.intent() = original?.let { syncStateJson.decodeFromString<ImageIntent>(it) }

    private suspend fun replace(old: RecordSyncState?, next: RecordSyncState) {
        if (!states.replaceRecord(old, next)) stale()
    }

    private suspend fun checkLocal(row: Attachment, expected: RecordSyncState?) {
        if (dao.findByIdAnyState(row.id) != row ||
            expected != null && states.record(expected.owner, collectionName, row.id) != expected ||
            !row.isDeleted && tasks.getTaskById(row.ownerId) == null) stale()
    }

    private fun checkParent(parent: FirebaseRecord?, taskId: String, importId: String?) {
        if (parent == null || parent.id != taskId || parent.fields["isDeleted"] != JsonPrimitive(false) ||
            importId != null && (parent.importId != importId || parent.revision != 1L)) stale()
    }

    private suspend fun checkMarker(pass: SyncPassContext) {
        val marker = pass.namespace.read() ?: stale()
        if (pass.importId == null) {
            if (marker.state != FirebaseNamespaceState.READY) stale()
        } else if (marker.importId != pass.importId || marker.state != FirebaseNamespaceState.IMPORTING) stale()
    }

    private suspend fun sourceBytes(row: Attachment): ByteArray {
        if (row.fileSizeBytes > AttachmentFilePolicy.MAX_UPLOAD_BYTES) {
            throw AttachmentFileTooLargeException(AttachmentFilePolicy.MAX_UPLOAD_BYTES)
        }
        row.validateImageMetadata()
        if (row.isDeleted) return byteArrayOf()
        require(tasks.getTaskById(row.ownerId) != null && !row.awaitingDownload())
        val bytes = fileStorage.readBytes(row.localPath, AttachmentFilePolicy.MAX_UPLOAD_BYTES)
            ?: throw AttachmentLocalFileMissingException()
        require(bytes.size.toLong() == row.fileSizeBytes && matchesImageType(row.mimeType, bytes))
        return bytes
    }

    private fun Attachment.awaitingDownload() = syncState == AttachmentSyncState.NEEDS_DOWNLOAD ||
        syncState == AttachmentSyncState.BLOCKED || lastSyncError?.startsWith("download_") == true

    private fun source(row: Attachment, bytes: ByteArray): String {
        val canonical = row.copy(
            localPath = "", thumbnailPath = "", remoteFileName = null, pbId = null,
            syncState = AttachmentSyncState.LOCAL_ONLY, isSynced = false, lastSyncError = null,
        )
        return Json.encodeToString(canonical) + sha256(bytes).toHexString()
    }

    override suspend fun localInventory() = localInventory(checkPocketBasePayload = false)

    suspend fun localInventory(checkPocketBasePayload: Boolean): Map<String, String> =
        dao.getAllOnce().sortedBy { it.id }.associate { row ->
            val fingerprint = try {
                source(row, sourceBytes(row))
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                throw FirebaseAccountProblem(FirebaseAccountFailure.INVALID_FILE)
            }
            if (checkPocketBasePayload) {
                // Only the pointer is sent. Reserve a UUID and the widest possible generation before upload.
                val pointer = if (row.isDeleted) {
                    row.toAttachmentRecord("", null)
                } else {
                    row.toAttachmentRecord("0".repeat(36), Long.MAX_VALUE.toString())
                }
                requirePocketBaseSeedSize(Json.encodeToString(pointer))
            }
            row.id to fingerprint
        }

    override suspend fun pull(pass: SyncPassContext) {
        account.ensureSyncOwner(pass)
        var checkedMarker = false
        suspend fun ensureReady() {
            if (!checkedMarker) {
                checkMarker(pass)
                checkedMarker = true
            }
        }
        var cursor = states.checkpoint(pass.owner, collectionName)?.let { FirebaseCursor(it.changedAt) }
        do {
            val page = pass.gateway.page(collectionName, cursor)
            val rows = page.records.map { it to it.attachment() }
            if (rows.isNotEmpty()) ensureReady()
            if (rows.isNotEmpty()) writer(pass) {
                for ((remote, record) in rows) merge(pass, remote, record)
                states.putCheckpoint(SyncCheckpoint(pass.owner, collectionName, requireNotNull(page.last).changedAt))
            }
            cursor = page.last
        } while (page.hasMore)

        cleanup.retryAllRetainingRows()
        val byId = states.records(pass.owner, collectionName).associateBy { it.id }
        for (row in dao.getAllOnce()) {
            val saved = byId[row.id] ?: continue
            if (row.isDeleted) continue
            if (saved.downloadVersion != null) {
                if (!row.awaitingDownload()) stale()
                ensureReady()
                download(pass, row, saved)
            } else if (row.isSynced && saved.uploadVersion == null &&
                (row.localPath.isBlank() || row.thumbnailPath.isBlank() ||
                    !fileStorage.exists(row.localPath) || !fileStorage.exists(row.thumbnailPath))) {
                ensureReady()
                val pointer = saved.pointer() ?: malformed()
                if (pointer.isDeleted || row.remoteFileName != pointer.version) malformed()
                val retry = saved.copy(downloadVersion = pointer.version)
                val pending = row.withSyncState(AttachmentSyncState.NEEDS_DOWNLOAD)
                writer(pass) {
                    checkLocal(row, saved)
                    replace(saved, retry)
                    dao.update(pending)
                }
                download(pass, pending, retry)
            }
        }
    }

    // A locally deleted graph wins even when a delayed child page arrives after the task page.
    private suspend fun merge(pass: SyncPassContext, remote: FirebaseRecord, record: AttachmentRecord) {
        val old = state(pass, record.id)
        if (old != null && old.acknowledgedRevision >= remote.revision) {
            if (old.acknowledgedRevision == remote.revision && old.pointer() != record) malformed()
            return
        }
        val local = dao.findByIdAnyState(record.id)
        if (local != null && (local.ownerId != record.ownerId || local.ownerType != record.ownerType ||
                local.kind != record.kind)) malformed()
        val current = old ?: RecordSyncState(pass.owner, collectionName, record.id)
        if (record.isDeleted) {
            dao.upsert(record.toAttachment(local))
            replace(old, acknowledged(current, remote, record))
            return
        }
        val parent = tasks.findTaskByIdAnyState(record.ownerId) ?: stale()
        if (local?.isDeleted == true || parent.isDeleted) {
            val deleted = (local ?: record.toAttachment()).copy(
                isDeleted = true, lastSyncError = null,
                updatedAt = maxOf(local?.updatedAt ?: record.updatedAt, parent.updatedAt),
            ).withSyncState(AttachmentSyncState.LOCAL_ONLY)
            dao.upsert(deleted)
            replace(old, current.copy(
                acknowledgedRevision = remote.revision, acknowledgedSnapshot = syncStateJson.encodeToString(record),
                downloadVersion = null,
            ))
            return
        }
        if (local != null && !local.isSynced && (current.downloadVersion == null || !local.awaitingDownload())) {
            // A lost pointer acknowledgement is verified against local bytes by push.
            if (current.uploadVersion != record.version || current.pendingOperationId != remote.operationId ||
                current.pendingRevision != remote.revision || local.toAttachmentRecord(record.version, record.generation) != record
            ) stale()
            return
        }
        val previous = current.pointer()
        val sameFile = previous != null && previous.version == record.version && previous.generation == record.generation
        if (previous != null && previous.version == record.version &&
            (!sameFile || previous.mimeType != record.mimeType || previous.fileSizeBytes != record.fileSizeBytes)) malformed()
        val keep = sameFile && local?.isSynced == true && local.remoteFileName == record.version
        val next = record.toAttachment(local)
        dao.upsert(if (keep) next.withSyncState(AttachmentSyncState.SYNCED) else next)
        replace(old, acknowledged(current, remote, record).copy(downloadVersion = if (keep) null else record.version))
    }

    private suspend fun download(pass: SyncPassContext, row: Attachment, saved: RecordSyncState) {
        val pointer = saved.pointer() ?: malformed()
        if (pointer.isDeleted || pointer.version != saved.downloadVersion || pointer.ownerId != row.ownerId) malformed()
        try {
            val remote = pass.gateway.read(collectionName, row.id) ?: stale()
            if (remote.revision != saved.acknowledgedRevision || remote.attachment() != pointer) stale()
            checkLocal(row, saved)
            val bytes = pass.images.download(pointer, remote.importId)
            val stored = fileStorage.storeRemoteImage(pointer.fileName, bytes)
            val paths = listOf(stored.localPath, stored.thumbnailPath)
            try {
                leaseRecorder.lease(paths)
                if (stored.fileSizeBytes > AttachmentFilePolicy.MAX_UPLOAD_BYTES) {
                    throw AttachmentFileTooLargeException(AttachmentFilePolicy.MAX_UPLOAD_BYTES)
                }
                if (paths.any(String::isBlank) || stored.localPath == stored.thumbnailPath ||
                    !fileStorage.exists(stored.localPath) || !fileStorage.exists(stored.thumbnailPath)
                ) throw AttachmentImageDecodeException()
                val latest = pass.gateway.read(collectionName, row.id) ?: stale()
                if (latest.revision != remote.revision || latest.importId != remote.importId ||
                    latest.operationId != remote.operationId || latest.attachment() != pointer) stale()
                checkParent(pass.gateway.task(row.ownerId), row.ownerId, null)
                val replacement = pointer.toAttachment().copy(
                    localPath = stored.localPath, thumbnailPath = stored.thumbnailPath,
                    fileName = stored.fileName, fileSizeBytes = stored.fileSizeBytes, mimeType = stored.mimeType,
                    width = stored.width, height = stored.height,
                ).withSyncState(AttachmentSyncState.SYNCED)
                writer(pass) {
                    checkLocal(row, saved)
                    leaseRecorder.lease(listOf(row.localPath, row.thumbnailPath).filterNot(paths::contains))
                    dao.update(replacement)
                    check(dao.findByIdAnyState(row.id) == replacement)
                    replace(saved, saved.copy(downloadVersion = null))
                }
            } finally {
                withContext(NonCancellable) { cleanup.retryLeasedPaths(paths) }
            }
            cleanup.retryRecordedFileCleanup()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            fail(pass, row, error, downloading = true)
            throw error
        }
    }

    private suspend fun fail(pass: SyncPassContext, row: Attachment, error: Exception, downloading: Boolean) {
        if (error is FirebaseException && error.failure in setOf(FirebaseFailure.REJECTED, FirebaseFailure.STALE)) return
        val code = when {
            error is AttachmentImageDecodeException -> "blocked_decode_failed"
            error is AttachmentLocalFileMissingException -> "local_file_missing"
            error is AttachmentFileTooLargeException ||
                error is FirebaseException && error.failure == FirebaseFailure.TOO_LARGE -> "blocked_policy"
            downloading -> "download_failed"
            else -> "upload_failed"
        }
        val status = if (code.startsWith("blocked_")) AttachmentSyncState.BLOCKED else AttachmentSyncState.FAILED
        writer(pass) {
            if (dao.findByIdAnyState(row.id) == row && (!downloading || state(pass, row.id)?.downloadVersion != null)) {
                dao.markSyncFailed(row.id, status.name, code)
            }
        }
    }

    override suspend fun push(pass: SyncPassContext) {
        account.ensureSyncOwner(pass)
        val (deleted, active) = dao.getUnsynced().partition { it.isDeleted }
        for (row in deleted) publish(pass, row, sourceBytes(row))
        retryCleanup(pass)
        for (row in active) {
            if (row.awaitingDownload() || state(pass, row.id)?.downloadVersion != null) continue
            try {
                publish(pass, row, sourceBytes(row))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                fail(pass, row, error, downloading = false)
                throw error
            }
        }
    }

    private suspend fun publish(pass: SyncPassContext, row: Attachment, bytes: ByteArray) {
        val key = FirebaseKey(collectionName, row.id)
        val parent = FirebaseKey("tasks", row.ownerId)
        val old = state(pass, row.id)
        val current = old ?: RecordSyncState(pass.owner, collectionName, row.id)
        val remote = pass.gateway.read(collectionName, row.id)
        val existing = remote?.attachment()
        if (existing != null && existing.ownerId != row.ownerId) malformed()
        if (current.acknowledgedRevision > (remote?.revision ?: 0L)) stale()
        if (remote != null && remote.revision == current.acknowledgedRevision && existing != current.pointer()) malformed()
        if (remote != null && existing != null && (pass.importId != null || existing.isDeleted || !row.isDeleted)) {
            if (pass.importId != null) {
                verifyImported(pass, row, bytes, remote)
                return
            }
            checkMarker(pass)
            if (!existing.isDeleted) {
                val intent = current.intent() ?: stale()
                if (current.uploadVersion != existing.version || current.pendingOperationId != remote.operationId ||
                    current.pendingRevision != remote.revision || remote.importId != null ||
                    intent.generation?.toString() != existing.generation || intent.source != source(row, bytes) ||
                    row.toAttachmentRecord(existing.version, existing.generation) != existing ||
                    !pass.images.download(existing, null).contentEquals(bytes)) stale()
                checkParent(pass.gateway.task(row.ownerId), row.ownerId, null)
            }
            writer(pass) {
                checkLocal(row, old)
                if (existing.isDeleted) merge(pass, remote, existing)
                else acknowledgeRow(row, old, current, remote, existing)
            }
            return
        }

        val fingerprint = source(row, bytes)
        val revision = (remote?.revision ?: 0L) + 1
        val resume = current.pendingRevision == revision && current.intent()?.source == fingerprint
        if (!resume && !row.isDeleted && current.uploadVersion != null) stale()
        val operation = if (resume) requireNotNull(current.pendingOperationId) else uuid4()
        val attempt = if (resume) current else current.copy(
            generation = current.generation + 1, original = syncStateJson.encodeToString(ImageIntent(fingerprint)),
            pendingOperationId = operation, pendingRevision = revision,
            uncertainOperationId = null, uncertainGeneration = null, uncertainRevision = null,
            uploadVersion = if (row.isDeleted) null else uuid4(), downloadVersion = null,
            cleanupVersions = if (row.isDeleted) current.obsolete() else current.cleanupVersions,
        )
        writer(pass) {
            checkLocal(row, old)
            replace(old, attempt)
        }
        val proposed = if (row.isDeleted) {
            existing?.copy(isDeleted = true, updatedAt = row.updatedAt) ?: row.toAttachmentRecord("", null)
        } else {
            checkMarker(pass)
            checkParent(pass.gateway.task(row.ownerId), row.ownerId, pass.importId)
            val version = requireNotNull(attempt.uploadVersion)
            val uploaded = pass.images.upload(
                row.id, version, row.mimeType, bytes, row.ownerId, pass.importId,
            )
            val known = attempt.intent()?.generation
            if (known != null && known != uploaded.generation) stale()
            row.toAttachmentRecord(version, uploaded.generation.toString())
        }
        // Journal the exact attempt before a commit whose reply may never reach this process.
        val sent = attempt.copy(
            original = syncStateJson.encodeToString(ImageIntent(fingerprint, proposed.generation?.toLong())),
            uncertainOperationId = operation, uncertainGeneration = attempt.generation, uncertainRevision = revision,
        )
        writer(pass) {
            checkLocal(row, attempt)
            replace(attempt, sent)
        }
        val committed = pass.transaction.writeRecords(
            targets = setOf(key), operationId = operation,
            dependencies = if (row.isDeleted) emptySet() else setOf(parent),
            uncertainRevisions = mapOf(key.path to revision), importId = pass.importId,
        ) { records ->
            val before = records[key]
            if (before?.revision != remote?.revision || before?.attachment() != existing) stale()
            if (!row.isDeleted) checkParent(records[parent], row.ownerId, pass.importId)
            mapOf(key to proposed.fields())
        }
        val confirmed = pass.gateway.read(collectionName, row.id) ?: stale()
        if (committed[key.path] != revision || confirmed.revision != revision || confirmed.operationId != operation ||
            confirmed.importId != pass.importId || confirmed.attachment() != proposed) stale()
        if (pass.importId == null) writer(pass) {
            checkLocal(row, sent)
            acknowledgeRow(row, sent, sent, confirmed, proposed)
        }
    }

    private suspend fun acknowledgeRow(
        row: Attachment, old: RecordSyncState?, current: RecordSyncState,
        remote: FirebaseRecord, record: AttachmentRecord,
    ) {
        replace(old, acknowledged(current, remote, record))
        dao.update(row.copy(
            remoteFileName = record.version.takeUnless { record.isDeleted }, lastSyncError = null,
        ).withSyncState(AttachmentSyncState.SYNCED))
    }

    private fun acknowledged(
        current: RecordSyncState, remote: FirebaseRecord, record: AttachmentRecord,
    ) = RecordSyncState(
        current.owner, collectionName, record.id,
        acknowledgedRevision = remote.revision, acknowledgedSnapshot = syncStateJson.encodeToString(record),
        generation = current.generation,
        cleanupVersions = if (record.isDeleted) current.obsolete(record) else current.cleanupVersions,
    )

    // A slash cannot occur in a version. Missing generation means the upload reply was interrupted.
    private fun RecordSyncState.obsolete(tombstone: AttachmentRecord? = null): List<String> {
        val obsolete = cleanupVersions.associate { it.substringBefore('/') to it.substringAfter('/') }.toMutableMap()
        uploadVersion?.let { obsolete[it] = intent()?.generation?.toString().orEmpty() }
        for (record in listOfNotNull(pointer(), tombstone)) {
            if (record.version.isEmpty()) continue
            val known = obsolete[record.version]
            if (!known.isNullOrEmpty() && known != record.generation) malformed()
            obsolete[record.version] = requireNotNull(record.generation)
        }
        return obsolete.map { (version, generation) -> "$version/$generation" }
    }

    private suspend fun retryCleanup(pass: SyncPassContext) {
        val store = pass.images
        val pending = states.records(pass.owner, collectionName).filter { it.cleanupVersions.isNotEmpty() }
        if (pending.isEmpty()) return
        checkMarker(pass)
        for (saved in pending) {
            val tombstone = saved.pointer()?.takeIf { it.isDeleted } ?: continue
            var current = saved
            for (entry in saved.cleanupVersions) {
                val row = dao.findByIdAnyState(saved.id) ?: stale()
                if (!row.isDeleted || !row.isSynced || row.ownerId != tombstone.ownerId) stale()
                val version = entry.substringBefore('/')
                var generation = entry.substringAfter('/').takeIf(String::isNotEmpty)?.toLong()
                var target = entry
                if (generation == null) {
                    val found = store.metadata(saved.id, version)
                    if (found != null) {
                        if (found.taskId != tombstone.ownerId) stale()
                        generation = found.generation
                        target = "$version/$generation"
                        val pinned = current.copy(cleanupVersions = current.cleanupVersions - entry + target)
                        writer(pass) {
                            checkLocal(row, current)
                            replace(current, pinned)
                        }
                        current = pinned
                    }
                }
                store.delete(tombstone, saved.acknowledgedRevision, version, generation)
                val next = current.copy(cleanupVersions = current.cleanupVersions - target)
                writer(pass) {
                    checkLocal(row, current)
                    replace(current, next)
                }
                current = next
            }
        }
    }

    override suspend fun seed(pass: SyncPassContext) {
        requireNotNull(pass.importId)
        checkMarker(pass)
        for (row in dao.getAllOnce().sortedBy { it.id }) {
            publish(pass, row, sourceBytes(row))
        }
    }

    private suspend fun verifyImported(
        pass: SyncPassContext, row: Attachment, bytes: ByteArray, remote: FirebaseRecord,
    ): AttachmentRecord {
        val record = remote.attachment()
        if (remote.importId != pass.importId || remote.revision != 1L ||
            row.toAttachmentRecord(record.version, record.generation) != record ||
            row.isDeleted && record.version.isNotEmpty()) stale()
        val saved = state(pass, row.id)
        if (saved?.pendingOperationId != null) {
            val intent = saved.intent() ?: stale()
            if (saved.pendingOperationId != remote.operationId || saved.pendingRevision != remote.revision ||
                saved.uploadVersion.orEmpty() != record.version || intent.source != source(row, bytes) ||
                intent.generation?.toString() != record.generation) stale()
        }
        if (saved?.acknowledgedRevision == 1L && saved.pointer() != record) stale()
        if (!row.isDeleted) {
            checkParent(pass.gateway.task(row.ownerId), row.ownerId, pass.importId)
            if (!pass.images.download(record, pass.importId).contentEquals(bytes)) stale()
        }
        return record
    }

    override suspend fun verifySeed(pass: SyncPassContext) {
        requireNotNull(pass.importId)
        // ServerSeedExecutor pins the namespace sequence for the entire verification pass.
        val local = dao.getAllOnce().associateBy { it.id }
        val remote = mutableMapOf<String, FirebaseRecord>()
        var cursor: FirebaseCursor? = null
        do {
            val page = pass.gateway.page(collectionName, cursor)
            for (row in page.records) if (remote.put(row.id, row) != null) malformed()
            cursor = page.last
        } while (page.hasMore)
        if (remote.keys != local.keys) stale()
        val expected = states.records(pass.owner, collectionName).associateBy { it.id }
        val records = local.mapValues { (id, row) -> verifyImported(pass, row, sourceBytes(row), remote.getValue(id)) }
        writer(pass) {
            if (dao.getAllOnce().associateBy { it.id } != local) stale()
            for ((id, row) in local) {
                val old = expected[id]
                val current = old ?: RecordSyncState(pass.owner, collectionName, id)
                acknowledgeRow(row, old, current, remote.getValue(id), records.getValue(id))
            }
        }
    }
}
