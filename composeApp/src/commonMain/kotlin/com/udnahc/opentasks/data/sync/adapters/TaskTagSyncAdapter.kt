package com.udnahc.opentasks.data.sync.adapters

import com.udnahc.opentasks.data.sync.isPocketBase
import com.udnahc.opentasks.data.auth.malformed
import com.udnahc.opentasks.data.database.AppDatabase
import com.udnahc.opentasks.data.model.RecordSyncState
import com.udnahc.opentasks.data.model.SyncOwner
import com.udnahc.opentasks.data.sync.BaseSyncAdapter
import com.udnahc.opentasks.data.sync.FirebaseKey
import com.udnahc.opentasks.data.sync.FirebaseRecord
import com.udnahc.opentasks.data.sync.observed
import com.udnahc.opentasks.data.sync.syncRecordJson
import com.udnahc.opentasks.data.sync.records.TaskTagRecord
import com.udnahc.opentasks.data.sync.records.toTaskTag
import com.udnahc.opentasks.data.sync.records.toTaskTagRecord

internal class TaskTagSyncAdapter(database: AppDatabase) :
    BaseSyncAdapter<TaskTagRecord>(database, "task_tags", TaskTagRecord.serializer()) {
    private val dao = database.tagDao()

    override suspend fun all() = dao.getAllTaskTagsOnce().map { it.toTaskTagRecord() }
    override suspend fun pending() = dao.getUnsyncedTaskTags().map { it.toTaskTagRecord() }
    override suspend fun find(id: String) =
        dao.findTaskTagByIdAnyState(id.substringBefore(':'), id.substringAfter(':'))?.toTaskTagRecord()
    override suspend fun store(row: TaskTagRecord, synced: Boolean) =
        dao.upsertTaskTag(row.toTaskTag().copy(isSynced = synced))
    override suspend fun markSeeded(row: TaskTagRecord) =
        dao.markTaskTagSyncedIfUnchanged(row.taskId, row.tagId, row.updatedAt, row.isDeleted)

    override fun parents(row: TaskTagRecord) = if (row.isDeleted) emptySet() else
        setOf(FirebaseKey("tasks", row.taskId), FirebaseKey("tags", row.tagId))

    override suspend fun merge(owner: SyncOwner, old: RecordSyncState?, row: TaskTagRecord, remote: FirebaseRecord) {
        if (row.isDeleted && (database.taskDao().findTaskByIdAnyState(row.taskId) == null ||
                dao.findTagByIdAnyState(row.tagId) == null)) {
            val state = old ?: RecordSyncState(owner, collectionName, row.id)
            check(states.replaceRecord(old, state.observed(remote.revision, snapshot(row, owner.isPocketBase))))
            return
        }
        super.merge(owner, old, row, remote)
    }

    override suspend fun winner(current: TaskTagRecord?, remote: TaskTagRecord, state: RecordSyncState): TaskTagRecord {
        val task = database.taskDao().findTaskByIdAnyState(remote.taskId) ?: malformed()
        val tag = dao.findTagByIdAnyState(remote.tagId) ?: malformed()
        if (task.isDeleted || tag.isDeleted) {
            if (remote.isDeleted) return remote
            return remote.copy(isDeleted = true, updatedAt = maxOf(task.updatedAt, tag.updatedAt, remote.updatedAt + 1))
        }
        val local = dao.findTaskTagByIdAnyState(remote.taskId, remote.tagId)
        if (current == null || local?.isSynced != false || current.isDeleted == remote.isDeleted) return remote
        // A pending remove wins. Only an explicit restore of an observed removal may re-add.
        val restoring = state.acknowledgedSnapshot?.let {
            syncRecordJson.decodeFromString<TaskTagRecord>(it).isDeleted
        } == true
        val newerLocalChange = state.uncertainGeneration?.let { it < state.generation } == true
        return if (current.isDeleted || restoring || newerLocalChange) current else remote
    }
}
