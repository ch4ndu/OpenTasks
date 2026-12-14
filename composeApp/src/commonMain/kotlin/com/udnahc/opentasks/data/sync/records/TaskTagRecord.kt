package com.udnahc.opentasks.data.sync.records

import com.udnahc.opentasks.data.auth.firebaseSegment
import com.udnahc.opentasks.data.model.TaskTag
import com.udnahc.opentasks.data.sync.SyncRecord
import kotlinx.serialization.Serializable

@Serializable
internal data class TaskTagRecord(
    override val id: String,
    val taskId: String,
    val tagId: String,
    override val isDeleted: Boolean,
    val createdAt: Long,
    override val updatedAt: Long,
) : SyncRecord {
    init {
        require(':' !in taskId && ':' !in tagId && id == taskTagLocalId(firebaseSegment(taskId), firebaseSegment(tagId)))
    }
}

internal fun TaskTag.toTaskTagRecord() = TaskTagRecord(
    taskTagLocalId(taskId, tagId), taskId, tagId, isDeleted, createdAt, updatedAt,
)

internal fun TaskTagRecord.toTaskTag() = TaskTag(
    taskId, tagId, isSynced = true, isDeleted = isDeleted, createdAt = createdAt, updatedAt = updatedAt,
)

fun taskTagLocalId(taskId: String, tagId: String): String = "$taskId:$tagId"
