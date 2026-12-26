package com.udnahc.opentasks.data.sync.adapters

import com.udnahc.opentasks.data.database.AppDatabase
import com.udnahc.opentasks.data.model.SyncOwner
import com.udnahc.opentasks.data.sync.BaseSyncAdapter
import com.udnahc.opentasks.data.sync.fields
import com.udnahc.opentasks.data.sync.isPocketBase
import com.udnahc.opentasks.data.sync.records.NoteRecord
import com.udnahc.opentasks.data.sync.records.toNote
import com.udnahc.opentasks.data.sync.records.toNoteRecord

internal class NoteSyncAdapter(database: AppDatabase) :
    BaseSyncAdapter<NoteRecord>(database, "notes", NoteRecord.serializer()) {
    private val dao = database.noteDao()

    override suspend fun all() = dao.getAllNotesOnce().map { it.toNoteRecord() }
    override suspend fun pending() = dao.getUnsynced().map { it.toNoteRecord() }
    override suspend fun find(id: String) = dao.findNoteByIdAnyState(id)?.toNoteRecord()
    override suspend fun store(row: NoteRecord, synced: Boolean) {
        dao.upsert(row.toNote().copy(isSynced = synced))
    }
    override suspend fun store(owner: SyncOwner, row: NoteRecord, synced: Boolean) {
        // A lost acknowledgement can come back through pull as a compacted tombstone.
        if (synced && row.isDeleted) {
            val local = find(row.id)
            if (local?.isDeleted == true) {
                val pocketBase = owner.isPocketBase
                if (local == row ||
                    local.fields(serializer, pocketBase = pocketBase) == row.fields(serializer, pocketBase = pocketBase)
                ) {
                    check(markSeeded(row) == 1)
                    return
                }
            }
        }
        dao.upsert(row.toNote().copy(isSynced = synced))
    }
    override suspend fun markSeeded(row: NoteRecord) = dao.markSyncedIfUnchanged(row.id, row.updatedAt, row.isDeleted)
}
