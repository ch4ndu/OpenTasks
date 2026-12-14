package com.udnahc.opentasks.data.sync.records

import com.udnahc.opentasks.data.model.AppConstants
import com.udnahc.opentasks.data.model.Category
import com.udnahc.opentasks.data.sync.SyncRecord
import kotlinx.serialization.Serializable

@Serializable
internal data class CategoryRecord(
    override val id: String,
    val name: String,
    val icon: String,
    val sortOrder: Int,
    override val isDeleted: Boolean,
    val createdAt: Long,
    override val updatedAt: Long,
) : SyncRecord {
    init {
        require(id != AppConstants.DEFAULT_INBOX_ID || !isDeleted)
    }
}

internal fun Category.toCategoryRecord() = CategoryRecord(id, name, icon, sortOrder, isDeleted, createdAt, updatedAt)

internal fun CategoryRecord.toCategory() = Category(
    id, name, icon, sortOrder, isDeleted = isDeleted, isSynced = true, createdAt = createdAt, updatedAt = updatedAt,
)
