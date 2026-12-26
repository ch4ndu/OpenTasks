package com.udnahc.opentasks.domain.usecase.habit

import com.udnahc.opentasks.data.model.Habit

const val DAYS_PER_WEEK = 7

data class HabitDay(val day: Long, val count: Int, val target: Int, val isToday: Boolean, val isFuture: Boolean) {
    val isMet: Boolean get() = count >= target
}

data class HabitWeekRow(val habit: Habit, val days: List<HabitDay>) {
    val daysMet: Int get() = days.count { it.isMet }
}
