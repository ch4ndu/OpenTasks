package com.udnahc.opentasks.domain.action.habit

import com.udnahc.opentasks.data.auth.AccountBoundaryExecutor
import com.udnahc.opentasks.data.auth.withForegroundActionBoundary
import com.udnahc.opentasks.data.extensions.localNow
import com.udnahc.opentasks.data.model.Habit
import com.udnahc.opentasks.data.repository.CommittedMutation
import com.udnahc.opentasks.data.repository.HabitRepository

class AddHabitAction(
    private val repository: HabitRepository,
    private val accountBoundaryExecutor: AccountBoundaryExecutor? = null,
) {
    suspend operator fun invoke(habit: Habit): CommittedMutation<Habit> = accountBoundaryExecutor.withForegroundActionBoundary {
        val now = localNow()
        repository.insert(habit.copy(createdAt = now, updatedAt = now))
    }
}
