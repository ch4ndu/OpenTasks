package com.udnahc.opentasks.data.sync.records

import com.udnahc.opentasks.data.model.HABIT_TIMES_PER_DAY_RANGE
import com.udnahc.opentasks.data.model.Habit
import com.udnahc.opentasks.data.model.HabitTimeOfDay
import com.udnahc.opentasks.data.sync.SyncRecord
import kotlinx.serialization.Serializable

@Serializable
internal data class HabitRecord(
    override val id: String,
    val title: String,
    val icon: String,
    val timeOfDay: HabitTimeOfDay,
    val timesPerDay: Int,
    val sortOrder: Int,
    override val isDeleted: Boolean,
    val createdAt: Long,
    override val updatedAt: Long,
) : SyncRecord {
    init {
        require(timesPerDay in HABIT_TIMES_PER_DAY_RANGE)
    }
}

internal fun HabitRecord.toHabit() = Habit(
    id, title, icon, timeOfDay, timesPerDay, sortOrder,
    isSynced = true, isDeleted = isDeleted, createdAt = createdAt, updatedAt = updatedAt,
)

internal fun Habit.toHabitRecord() = HabitRecord(
    id, title, icon, timeOfDay, timesPerDay, sortOrder, isDeleted, createdAt, updatedAt,
)
