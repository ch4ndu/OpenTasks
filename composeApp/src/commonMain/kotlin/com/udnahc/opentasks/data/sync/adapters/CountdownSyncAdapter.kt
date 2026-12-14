package com.udnahc.opentasks.data.sync.adapters

import com.udnahc.opentasks.data.database.AppDatabase
import com.udnahc.opentasks.data.sync.BaseSyncAdapter
import com.udnahc.opentasks.data.sync.records.CountdownRecord
import com.udnahc.opentasks.data.sync.records.toCountdown
import com.udnahc.opentasks.data.sync.records.toCountdownRecord

internal class CountdownSyncAdapter(database: AppDatabase) :
    BaseSyncAdapter<CountdownRecord>(database, "countdowns", CountdownRecord.serializer()) {
    private val dao = database.countdownDao()

    override suspend fun all() = dao.getAllCountdownsOnce().map { it.toCountdownRecord() }
    override suspend fun pending() = dao.getUnsynced().map { it.toCountdownRecord() }
    override suspend fun find(id: String) = dao.findCountdownByIdAnyState(id)?.toCountdownRecord()
    override suspend fun store(row: CountdownRecord, synced: Boolean) =
        dao.upsert(row.toCountdown().copy(isSynced = synced))
    override suspend fun markSeeded(row: CountdownRecord) =
        dao.markSyncedIfUnchanged(row.id, row.updatedAt, row.isDeleted)
}
