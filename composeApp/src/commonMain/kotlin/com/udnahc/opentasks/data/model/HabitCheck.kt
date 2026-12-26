package com.udnahc.opentasks.data.model

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.udnahc.opentasks.data.extensions.uuid4

/** One completion. [day] is a civil day key and must never be converted between time zones. */
@Entity(
    tableName = "habit_checks",
    indices = [Index("isDeleted", "day"), Index("habitId", "day"), Index("isSynced"), Index("pbId")],
)
data class HabitCheck(
    @PrimaryKey val id: String = uuid4(),
    val habitId: String,
    val day: Long,
    val pbId: String? = null,
    val isSynced: Boolean = false,
    val isDeleted: Boolean = false,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
)
