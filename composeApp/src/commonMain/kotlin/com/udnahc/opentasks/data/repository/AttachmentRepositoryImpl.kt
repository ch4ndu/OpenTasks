package com.udnahc.opentasks.data.repository

import com.udnahc.opentasks.data.dao.AttachmentDao
import com.udnahc.opentasks.data.extensions.localNow
import com.udnahc.opentasks.data.extensions.localToUtc
import com.udnahc.opentasks.data.extensions.utcNow
import com.udnahc.opentasks.data.extensions.utcToLocal
import com.udnahc.opentasks.data.model.ATTACHMENT_OWNER_TASK
import com.udnahc.opentasks.data.model.Attachment
import com.udnahc.opentasks.data.model.AttachmentSummary
import com.udnahc.opentasks.data.model.AttachmentSyncState
import com.udnahc.opentasks.data.model.TaskImageSummaryRow
import com.udnahc.opentasks.data.model.withSyncState
import com.udnahc.opentasks.data.auth.AccountMutationGate
import com.udnahc.opentasks.data.sync.SyncTrigger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

class AttachmentRepositoryImpl(
    private val dao: AttachmentDao,
    private val syncTrigger: SyncTrigger,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mutationGate: AccountMutationGate,
) : AttachmentRepository {

    override fun observeForOwner(ownerType: String, ownerId: String, kind: String): Flow<List<Attachment>> =
        dao.observeForOwner(ownerType, ownerId, kind)
            .map { attachments -> attachments.map { it.withLocalTimestamps() } }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    override fun observeTaskImageSummaries(): Flow<List<AttachmentSummary>> =
        dao.observeTaskImageSummaryRows()
            .distinctUntilChanged()
            .map { attachments ->
                attachments
                    .groupBy { it.ownerId }
                    .map { (owner, ownerAttachments) ->
                        AttachmentSummary(
                            ownerType = ATTACHMENT_OWNER_TASK,
                            ownerId = owner,
                            imageCount = ownerAttachments.size,
                            firstThumbnailPath = ownerAttachments.firstOrNull()?.thumbnailPath,
                            worstSyncState = ownerAttachments.worstSyncState(),
                        )
                    }
            }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    override suspend fun getByIdAnyState(id: String): Attachment? =
        withContext(ioDispatcher) { dao.findByIdAnyState(id)?.withLocalTimestamps() }

    override suspend fun nextSortOrder(ownerType: String, ownerId: String, kind: String): Int =
        withContext(ioDispatcher) { dao.maxSortOrder(ownerType, ownerId, kind) + 1 }

    override suspend fun insert(attachment: Attachment): Long = mutationGate.withExclusive {
        val result = withContext(ioDispatcher) {
            check(attachment.isDeleted || attachment.ownerType != ATTACHMENT_OWNER_TASK || dao.hasActiveTask(attachment.ownerId))
            dao.insert(attachment.withDefaultTimestamps().enforceSyncInvariant().withUtcTimestamps())
        }
        syncTrigger.triggerSync()
        result
    }

    override suspend fun update(attachment: Attachment) = mutationGate.withExclusive {
        withContext(ioDispatcher) {
            val stored = dao.findByIdAnyState(attachment.id) ?: return@withContext
            if (stored.isDeleted) return@withContext
            require(stored.ownerId == attachment.ownerId && stored.ownerType == attachment.ownerType && stored.kind == attachment.kind)
            check(attachment.isDeleted || attachment.ownerType != ATTACHMENT_OWNER_TASK || dao.hasActiveTask(attachment.ownerId))
            dao.update(attachment.enforceSyncInvariant().withUtcTimestamps().copy(createdAt = stored.createdAt))
        }
        syncTrigger.triggerSync()
    }

    override suspend fun tombstone(id: String): Attachment? = mutationGate.withExclusive {
        withContext(ioDispatcher) {
            val stored = dao.findByIdAnyState(id) ?: return@withContext null
            if (stored.isDeleted) return@withContext stored.withLocalTimestamps()
            val deleted = stored.copy(
                isDeleted = true,
                updatedAt = maxOf(utcNow(), stored.updatedAt + 1),
            ).withSyncState(AttachmentSyncState.LOCAL_ONLY)
            dao.update(deleted)
            syncTrigger.triggerSync()
            deleted.withLocalTimestamps()
        }
    }

    private fun Attachment.withDefaultTimestamps(): Attachment {
        val now = localNow()
        return copy(
            createdAt = if (createdAt == 0L) now else createdAt,
            updatedAt = if (updatedAt == 0L) now else updatedAt,
        )
    }

    private fun Attachment.withLocalTimestamps(): Attachment = copy(
        createdAt = utcToLocal(createdAt),
        updatedAt = utcToLocal(updatedAt),
    )

    private fun Attachment.withUtcTimestamps(): Attachment = copy(
        createdAt = localToUtc(createdAt),
        updatedAt = localToUtc(updatedAt),
    )

    private fun Attachment.enforceSyncInvariant(): Attachment =
        if (syncState == AttachmentSyncState.SYNCED) copy(isSynced = true) else copy(isSynced = false)

    private fun List<TaskImageSummaryRow>.worstSyncState(): AttachmentSyncState? {
        val states = map { it.syncState }.toSet()
        return when {
            AttachmentSyncState.BLOCKED in states -> AttachmentSyncState.BLOCKED
            AttachmentSyncState.FAILED in states -> AttachmentSyncState.FAILED
            AttachmentSyncState.NEEDS_DOWNLOAD in states -> AttachmentSyncState.NEEDS_DOWNLOAD
            AttachmentSyncState.LOCAL_ONLY in states -> AttachmentSyncState.LOCAL_ONLY
            AttachmentSyncState.SYNCED in states -> AttachmentSyncState.SYNCED
            else -> null
        }
    }
}
