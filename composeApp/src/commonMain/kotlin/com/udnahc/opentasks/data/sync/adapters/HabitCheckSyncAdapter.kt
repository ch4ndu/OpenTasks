package com.udnahc.opentasks.data.sync.adapters

import com.udnahc.opentasks.data.database.AppDatabase
import com.udnahc.opentasks.data.model.RecordSyncState
import com.udnahc.opentasks.data.sync.BaseSyncAdapter
import com.udnahc.opentasks.data.sync.records.HabitCheckRecord
import com.udnahc.opentasks.data.sync.records.toHabitCheck
import com.udnahc.opentasks.data.sync.records.toHabitCheckRecord

// No parents: a stale parent aborts the whole pass, and checks of a deleted habit are simply hidden.
internal class HabitCheckSyncAdapter(database: AppDatabase) :
    BaseSyncAdapter<HabitCheckRecord>(database, "habit_checks", HabitCheckRecord.serializer()) {
    private val dao = database.habitDao()

    override suspend fun all() = dao.getAllChecksOnce().map { it.toHabitCheckRecord() }
    override suspend fun pending() = dao.getUnsyncedChecks().map { it.toHabitCheckRecord() }
    override suspend fun find(id: String) = dao.findCheckByIdAnyState(id)?.toHabitCheckRecord()
    override suspend fun store(row: HabitCheckRecord, synced: Boolean) =
        dao.upsertCheck(row.toHabitCheck().copy(isSynced = synced))
    override suspend fun markSeeded(row: HabitCheckRecord) =
        dao.markCheckSyncedIfUnchanged(row.id, row.updatedAt, row.isDeleted)
    override suspend fun winner(current: HabitCheckRecord?, remote: HabitCheckRecord, state: RecordSyncState) =
        deletedVersion(current, remote) ?: remote
}
