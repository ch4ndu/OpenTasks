package com.udnahc.opentasks.viewmodel

import com.udnahc.opentasks.data.model.Habit
import com.udnahc.opentasks.domain.usecase.habit.HabitWeekRow

data class HabitDayHeader(val day: Long, val dateLabel: String, val isToday: Boolean)

data class HabitsState(
    val weekLabel: String = "",
    val headers: List<HabitDayHeader> = emptyList(),
    val rows: List<HabitWeekRow> = emptyList(),
    val isCurrentWeek: Boolean = true,
    val loading: Boolean = true,
    val error: Boolean = false,
)

data class HabitEditor(
    val requestId: Long,
    val habit: Habit,
    val isNew: Boolean,
    val isSaving: Boolean = false,
    val hasFailed: Boolean = false,
)

sealed interface HabitsIntent {
    data object Retry : HabitsIntent
    data object PreviousWeek : HabitsIntent
    data object NextWeek : HabitsIntent
    data class SetChecked(val habitId: String, val day: Long, val checked: Boolean) : HabitsIntent
    data class AddOne(val habitId: String, val day: Long) : HabitsIntent
    data class RemoveOne(val habitId: String, val day: Long) : HabitsIntent
    data object Create : HabitsIntent
    data class Edit(val habit: Habit) : HabitsIntent
    data class Save(val habit: Habit) : HabitsIntent
    data object Delete : HabitsIntent
    data object DismissEditor : HabitsIntent
    data class ConsumeFailure(val event: TaskMutationFailureEvent) : HabitsIntent
}
