package com.udnahc.opentasks.data.sync.adapters

import com.udnahc.opentasks.data.database.AppDatabase
import com.udnahc.opentasks.data.model.RecordSyncState
import com.udnahc.opentasks.data.sync.BaseSyncAdapter
import com.udnahc.opentasks.data.sync.SyncRecord
import com.udnahc.opentasks.data.sync.records.HabitRecord
import com.udnahc.opentasks.data.sync.records.toHabit
import com.udnahc.opentasks.data.sync.records.toHabitRecord

internal class HabitSyncAdapter(database: AppDatabase) :
    BaseSyncAdapter<HabitRecord>(database, "habits", HabitRecord.serializer()) {
    private val dao = database.habitDao()

    override suspend fun all() = dao.getAllHabitsOnce().map { it.toHabitRecord() }
    override suspend fun pending() = dao.getUnsyncedHabits().map { it.toHabitRecord() }
    override suspend fun find(id: String) = dao.findHabitByIdAnyState(id)?.toHabitRecord()
    override suspend fun store(row: HabitRecord, synced: Boolean) =
        dao.upsertHabit(row.toHabit().copy(isSynced = synced))
    override suspend fun markSeeded(row: HabitRecord) =
        dao.markHabitSyncedIfUnchanged(row.id, row.updatedAt, row.isDeleted)
    override suspend fun winner(current: HabitRecord?, remote: HabitRecord, state: RecordSyncState) =
        deletedVersion(current, remote) ?: super.winner(current, remote, state)
}

/** Servers reject every write to these tombstones, so an existing remote one must be adopted as is. */
internal fun <R : SyncRecord> deletedVersion(current: R?, remote: R): R? =
    remote.takeIf { it.isDeleted } ?: current?.takeIf { it.isDeleted }
