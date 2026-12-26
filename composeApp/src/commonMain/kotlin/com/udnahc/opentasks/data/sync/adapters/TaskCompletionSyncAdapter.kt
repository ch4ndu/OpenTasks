package com.udnahc.opentasks.data.sync.adapters

import com.udnahc.opentasks.data.sync.isPocketBase
import com.udnahc.opentasks.data.auth.malformed
import com.udnahc.opentasks.data.database.AppDatabase
import com.udnahc.opentasks.data.model.RecordSyncState
import com.udnahc.opentasks.data.model.SyncOwner
import com.udnahc.opentasks.data.sync.BaseSyncAdapter
import com.udnahc.opentasks.data.sync.FirebaseRecord
import com.udnahc.opentasks.data.sync.SyncPassContext
import com.udnahc.opentasks.data.sync.TaskSyncJournal
import com.udnahc.opentasks.data.sync.records.TaskCompletionRecord
import com.udnahc.opentasks.data.sync.records.toTaskCompletion
import com.udnahc.opentasks.data.sync.records.toTaskCompletionRecord

internal class TaskCompletionSyncAdapter(database: AppDatabase) :
    BaseSyncAdapter<TaskCompletionRecord>(database, "task_completions", TaskCompletionRecord.serializer()) {
    private val dao = database.taskCompletionDao()

    override suspend fun all() = dao.getAllTaskCompletionsOnce().map { it.toTaskCompletionRecord() }
    override suspend fun pending() = dao.getUnsynced().map { it.toTaskCompletionRecord() }
    override suspend fun find(id: String) = dao.findTaskCompletionByIdAnyState(id)?.toTaskCompletionRecord()
    override suspend fun store(row: TaskCompletionRecord, synced: Boolean) =
        dao.upsert(row.toTaskCompletion().copy(isSynced = synced))
    override suspend fun markSeeded(row: TaskCompletionRecord) =
        dao.markSyncedIfUnchanged(row.id, row.updatedAt, row.isDeleted)

    override suspend fun merge(owner: SyncOwner, old: RecordSyncState?, row: TaskCompletionRecord, remote: FirebaseRecord) {
        if (remote.revision != 1L || old != null || row.isDeleted && remote.importId == null) malformed()
        val local = dao.findTaskCompletionByIdAnyState(row.id)
        if (local != null) {
            if (local.taskId != row.taskId || local.occurrenceAt != row.occurrenceAt ||
                local.isDeleted != row.isDeleted || local.isSynced && local.toTaskCompletionRecord() != row) malformed()
        }
        if (local?.isSynced != true) store(row, true)
        check(states.replaceRecord(null, RecordSyncState(owner, collectionName, row.id, 1, snapshot(row, owner.isPocketBase))))
        TaskSyncJournal(database).refreshLinkedReviewOnConfirmedCredit(owner, row.taskId, row)
    }

    // Unconfirmed history belongs exclusively to the corresponding task transaction.
    override suspend fun push(pass: SyncPassContext) {
        ensureOwner(pass)
        for (event in pending()) {
            val edit = states.record(pass.owner, "tasks", event.taskId)?.taskEdit()
            check(edit != null && (edit.completion?.id == event.id || edit.following.any { it.completion?.id == event.id }))
        }
    }
}
