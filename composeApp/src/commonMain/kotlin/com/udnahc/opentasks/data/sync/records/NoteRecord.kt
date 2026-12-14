package com.udnahc.opentasks.data.sync.records

import com.udnahc.opentasks.data.model.Note
import com.udnahc.opentasks.data.sync.NoteIdListSerializer
import com.udnahc.opentasks.data.sync.SyncRecord
import kotlinx.serialization.Serializable

@Serializable
internal data class NoteRecord(
    override val id: String,
    val title: String,
    val content: String,
    val isPinned: Boolean,
    val isArchived: Boolean,
    @Serializable(with = NoteIdListSerializer::class) val tagIds: List<String>,
    @Serializable(with = NoteIdListSerializer::class) val linkedNoteIds: List<String>,
    override val isDeleted: Boolean,
    val createdAt: Long,
    override val updatedAt: Long,
) : SyncRecord {
    init {
        require(id !in linkedNoteIds)
    }
}

internal fun Note.toNoteRecord() = NoteRecord(
    id, title, content, isPinned, isArchived, tagIds, linkedNoteIds, isDeleted, createdAt, updatedAt,
)

internal fun NoteRecord.toNote() = Note(
    id, title, content, isPinned, isArchived, tagIds, linkedNoteIds,
    isSynced = true, isDeleted = isDeleted, createdAt = createdAt, updatedAt = updatedAt,
)
