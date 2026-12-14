package com.udnahc.opentasks.data.sync.adapters

import com.udnahc.opentasks.data.database.AppDatabase
import com.udnahc.opentasks.data.model.RecordSyncState
import com.udnahc.opentasks.data.model.isPristineInboxPlaceholder
import com.udnahc.opentasks.data.sync.BaseSyncAdapter
import com.udnahc.opentasks.data.sync.records.CategoryRecord
import com.udnahc.opentasks.data.sync.records.toCategory
import com.udnahc.opentasks.data.sync.records.toCategoryRecord

internal class CategorySyncAdapter(database: AppDatabase) :
    BaseSyncAdapter<CategoryRecord>(database, "categories", CategoryRecord.serializer()) {
    private val dao = database.categoryDao()

    override suspend fun all() = dao.getAllCategoriesOnce().map { it.toCategoryRecord() }
    override suspend fun pending() = dao.getUnsynced().map { it.toCategoryRecord() }
    override suspend fun find(id: String) = dao.findCategoryByIdAnyState(id)?.toCategoryRecord()
    override suspend fun store(row: CategoryRecord, synced: Boolean) =
        dao.upsert(row.toCategory().copy(isSynced = synced))
    override suspend fun markSeeded(row: CategoryRecord) =
        dao.markSyncedIfUnchanged(row.id, row.updatedAt, row.isDeleted)

    override suspend fun winner(current: CategoryRecord?, remote: CategoryRecord, state: RecordSyncState) =
        if (dao.findCategoryByIdAnyState(remote.id)?.isPristineInboxPlaceholder() == true) remote
        else super.winner(current, remote, state)
}
