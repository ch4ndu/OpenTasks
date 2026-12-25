package com.udnahc.opentasks.domain.action.habit

import com.udnahc.opentasks.data.auth.AccountBoundaryExecutor
import com.udnahc.opentasks.data.auth.withForegroundActionBoundary
import com.udnahc.opentasks.data.repository.CommittedMutation
import com.udnahc.opentasks.data.repository.HabitRepository

class DeleteHabitAction(
    private val repository: HabitRepository,
    private val accountBoundaryExecutor: AccountBoundaryExecutor? = null,
) {
    suspend operator fun invoke(habitId: String): CommittedMutation<Unit> = accountBoundaryExecutor.withForegroundActionBoundary {
        repository.delete(habitId)
    }
}
