package com.udnahc.opentasks.data.model

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.udnahc.opentasks.data.extensions.uuid4

enum class HabitTimeOfDay { NONE, MORNING, DAYTIME, EVENING }

val HABIT_TIMES_PER_DAY_RANGE = 1..99

@Entity(
    tableName = "habits",
    indices = [Index("isDeleted", "sortOrder"), Index("isSynced"), Index("pbId")],
)
data class Habit(
    @PrimaryKey val id: String = uuid4(),
    val title: String,
    val icon: String = "",
    val timeOfDay: HabitTimeOfDay = HabitTimeOfDay.NONE,
    val timesPerDay: Int = 1,
    val sortOrder: Int = 0,
    val pbId: String? = null,
    val isSynced: Boolean = false,
    val isDeleted: Boolean = false,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
)
