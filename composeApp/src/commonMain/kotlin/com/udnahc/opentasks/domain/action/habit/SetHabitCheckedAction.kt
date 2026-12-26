package com.udnahc.opentasks.domain.action.habit

import com.udnahc.opentasks.data.auth.AccountBoundaryExecutor
import com.udnahc.opentasks.data.auth.withForegroundActionBoundary
import com.udnahc.opentasks.data.extensions.toDayKey
import com.udnahc.opentasks.data.repository.CommittedMutation
import com.udnahc.opentasks.data.repository.HabitRepository
import com.udnahc.opentasks.domain.time.LocalDaySignal

class SetHabitCheckedAction(
    private val repository: HabitRepository,
    private val daySignal: LocalDaySignal,
    private val accountBoundaryExecutor: AccountBoundaryExecutor? = null,
) {
    suspend operator fun invoke(habitId: String, day: Long, checked: Boolean): CommittedMutation<Unit> = accountBoundaryExecutor.withForegroundActionBoundary {
        require(day <= daySignal.snapshot().toDayKey()) { "Cannot change a future day" }
        repository.setChecked(habitId, day, checked)
    }
}
