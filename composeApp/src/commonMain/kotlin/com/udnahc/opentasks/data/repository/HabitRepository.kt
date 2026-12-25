package com.udnahc.opentasks.data.repository

import com.udnahc.opentasks.data.model.Habit
import com.udnahc.opentasks.data.model.HabitCheck
import kotlinx.coroutines.flow.Flow

interface HabitRepository {
    fun observeHabits(): Flow<List<Habit>>
    fun observeChecks(firstDay: Long, lastDay: Long): Flow<List<HabitCheck>>
    suspend fun insert(habit: Habit): CommittedMutation<Habit>
    suspend fun update(habit: Habit): CommittedMutation<Habit>
    suspend fun delete(habitId: String): CommittedMutation<Unit>

    /** For once-a-day habits. Does nothing when the stored habit now has a higher target. */
    suspend fun setChecked(habitId: String, day: Long, checked: Boolean): CommittedMutation<Unit>

    /** For habits with several completions a day. Never exceeds the stored target. */
    suspend fun addOne(habitId: String, day: Long): CommittedMutation<Unit>
    suspend fun removeOne(habitId: String, day: Long): CommittedMutation<Unit>
}
