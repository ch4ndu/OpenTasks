package com.udnahc.opentasks.ui.preview

import androidx.compose.runtime.Composable
import com.udnahc.opentasks.data.model.Habit
import com.udnahc.opentasks.data.model.HabitTimeOfDay
import com.udnahc.opentasks.domain.usecase.habit.DAYS_PER_WEEK
import com.udnahc.opentasks.domain.usecase.habit.HabitDay
import com.udnahc.opentasks.domain.usecase.habit.HabitWeekRow
import com.udnahc.opentasks.ui.screens.habit.HabitDayCallbacks
import com.udnahc.opentasks.ui.screens.habit.HabitsContent
import com.udnahc.opentasks.ui.theme.OpenTasksTheme
import com.udnahc.opentasks.viewmodel.HabitDayHeader
import com.udnahc.opentasks.viewmodel.HabitsState

private const val TODAY = 4L

private fun previewRow(habit: Habit, vararg counts: Int) = HabitWeekRow(
    habit,
    List(DAYS_PER_WEEK) {
        HabitDay(it.toLong(), counts.getOrElse(it) { 0 }, habit.timesPerDay, it.toLong() == TODAY, it > TODAY)
    },
)

@Composable
@LightDarkPreview
private fun HabitsScreenPreview() {
    OpenTasksTheme {
        HabitsContent(
            state = HabitsState(
                weekLabel = "Dec 20 – 26",
                headers = List(DAYS_PER_WEEK) { HabitDayHeader(it.toLong(), "Dec ${20 + it}", it.toLong() == TODAY) },
                rows = listOf(
                    previewRow(Habit("water", "Drink water first", "💧", HabitTimeOfDay.MORNING), 1, 1, 0, 1),
                    previewRow(Habit("eggs", "Eat eggs", "🥚", HabitTimeOfDay.MORNING, timesPerDay = 3), 3, 1, 3, 4, 2),
                ),
                loading = false,
            ),
            dayCallbacks = HabitDayCallbacks({ _, _, _ -> }, { _, _ -> }, { _, _ -> }),
            onRetry = {},
            onPreviousWeek = {},
            onNextWeek = {},
            onEdit = {},
        )
    }
}
