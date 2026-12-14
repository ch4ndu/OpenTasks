package com.udnahc.opentasks.data.sync.records

import com.udnahc.opentasks.data.auth.firebaseSegment
import com.udnahc.opentasks.data.model.TaskCompletion
import com.udnahc.opentasks.data.sync.SyncRecord
import kotlinx.serialization.Serializable

@Serializable
internal data class TaskCompletionRecord(
    override val id: String,
    val taskId: String,
    val title: String,
    val categoryId: String,
    val categoryName: String,
    val completedAt: Long,
    val occurrenceAt: Long?,
    override val isDeleted: Boolean,
    val createdAt: Long,
    override val updatedAt: Long,
) : SyncRecord {
    init {
        firebaseSegment(taskId)
        firebaseSegment(categoryId)
        require(occurrenceAt == null || id == "$taskId:$occurrenceAt")
    }
}

internal fun TaskCompletion.toTaskCompletionRecord() = TaskCompletionRecord(
    id, taskId, title, categoryId, categoryName, completedAt, occurrenceAt, isDeleted, createdAt, updatedAt,
)

internal fun TaskCompletionRecord.toTaskCompletion() = TaskCompletion(
    id, taskId, title, categoryId, categoryName, completedAt, occurrenceAt,
    isSynced = true, isDeleted = isDeleted, createdAt = createdAt, updatedAt = updatedAt,
)
