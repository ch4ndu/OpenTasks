package com.udnahc.opentasks.data.sync.records

import com.udnahc.opentasks.data.auth.firebaseSegment
import com.udnahc.opentasks.data.model.HabitCheck
import com.udnahc.opentasks.data.sync.SyncRecord
import kotlinx.serialization.Serializable

@Serializable
internal data class HabitCheckRecord(
    override val id: String,
    val habitId: String,
    val day: Long,
    override val isDeleted: Boolean,
    val createdAt: Long,
    override val updatedAt: Long,
) : SyncRecord {
    init {
        firebaseSegment(habitId)
    }
}

internal fun HabitCheckRecord.toHabitCheck() = HabitCheck(
    id, habitId, day,
    isSynced = true, isDeleted = isDeleted, createdAt = createdAt, updatedAt = updatedAt,
)

internal fun HabitCheck.toHabitCheckRecord() = HabitCheckRecord(id, habitId, day, isDeleted, createdAt, updatedAt)
