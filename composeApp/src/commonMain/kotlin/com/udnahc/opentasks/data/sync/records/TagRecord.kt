package com.udnahc.opentasks.data.sync.records

import com.udnahc.opentasks.data.model.Tag
import com.udnahc.opentasks.data.sync.SyncRecord
import kotlinx.serialization.Serializable

@Serializable
internal data class TagRecord(
    override val id: String,
    val name: String,
    val color: String?,
    override val isDeleted: Boolean,
    val createdAt: Long,
    override val updatedAt: Long,
) : SyncRecord

internal fun Tag.toTagRecord() = TagRecord(id, name, color, isDeleted, createdAt, updatedAt)

internal fun TagRecord.toTag() = Tag(
    id, name, color, isDeleted = isDeleted, isSynced = true, createdAt = createdAt, updatedAt = updatedAt,
)
