package com.udnahc.opentasks.data.sync.adapters

import com.udnahc.opentasks.data.database.AppDatabase
import com.udnahc.opentasks.data.model.RecordSyncState
import com.udnahc.opentasks.data.model.SyncOwner
import com.udnahc.opentasks.data.sync.BaseSyncAdapter
import com.udnahc.opentasks.data.sync.FirebaseRecord
import com.udnahc.opentasks.data.sync.changed
import com.udnahc.opentasks.data.sync.records.TagRecord
import com.udnahc.opentasks.data.sync.records.taskTagLocalId
import com.udnahc.opentasks.data.sync.records.toTag
import com.udnahc.opentasks.data.sync.records.toTagRecord

internal class TagSyncAdapter(database: AppDatabase) :
    BaseSyncAdapter<TagRecord>(database, "tags", TagRecord.serializer()) {
    private val dao = database.tagDao()

    override suspend fun all() = dao.getAllTagsOnce().map { it.toTagRecord() }
    override suspend fun pending() = dao.getUnsynced().map { it.toTagRecord() }
    override suspend fun find(id: String) = dao.findTagByIdAnyState(id)?.toTagRecord()
    override suspend fun store(row: TagRecord, synced: Boolean) = dao.upsert(row.toTag().copy(isSynced = synced))
    override suspend fun markSeeded(row: TagRecord) = dao.markSyncedIfUnchanged(row.id, row.updatedAt, row.isDeleted)

    override suspend fun merge(owner: SyncOwner, old: RecordSyncState?, row: TagRecord, remote: FirebaseRecord) {
        super.merge(owner, old, row, remote)
        if (dao.getTagById(row.id) != null) return
        for (link in dao.activeLinksForTag(row.id)) {
            dao.tombstoneTaskTagPreservingCreatedAt(link.copy(updatedAt = row.updatedAt))
            database.changed(owner, "task_tags", taskTagLocalId(link.taskId, link.tagId))
        }
    }
}
