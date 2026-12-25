package com.udnahc.opentasks.domain.action.habit

import com.udnahc.opentasks.data.auth.AccountBoundaryExecutor
import com.udnahc.opentasks.data.auth.withForegroundActionBoundary
import com.udnahc.opentasks.data.extensions.localNow
import com.udnahc.opentasks.data.model.Habit
import com.udnahc.opentasks.data.repository.CommittedMutation
import com.udnahc.opentasks.data.repository.HabitRepository

class UpdateHabitAction(
    private val repository: HabitRepository,
    private val accountBoundaryExecutor: AccountBoundaryExecutor? = null,
) {
    suspend operator fun invoke(habit: Habit): CommittedMutation<Habit> = accountBoundaryExecutor.withForegroundActionBoundary {
        repository.update(habit.copy(updatedAt = localNow()))
    }
}
