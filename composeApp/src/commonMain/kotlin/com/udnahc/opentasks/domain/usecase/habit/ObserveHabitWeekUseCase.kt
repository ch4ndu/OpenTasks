package com.udnahc.opentasks.domain.usecase.habit

import com.udnahc.opentasks.data.repository.HabitRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn

class ObserveHabitWeekUseCase(private val repository: HabitRepository) {
    operator fun invoke(firstDay: Long, today: Long): Flow<List<HabitWeekRow>> {
        val days = List(DAYS_PER_WEEK) { firstDay + it }
        return combine(repository.observeHabits(), repository.observeChecks(days.first(), days.last())) { habits, checks ->
            val counts = checks.groupingBy { it.habitId to it.day }.eachCount()
            habits.map { habit ->
                HabitWeekRow(habit, days.map { day ->
                    HabitDay(day, counts[habit.id to day] ?: 0, habit.timesPerDay, day == today, day > today)
                })
            }
        }.distinctUntilChanged().flowOn(Dispatchers.Default)
    }
}
