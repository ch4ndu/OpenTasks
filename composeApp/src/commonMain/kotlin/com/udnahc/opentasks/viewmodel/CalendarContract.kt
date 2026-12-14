package com.udnahc.opentasks.viewmodel

import com.udnahc.opentasks.data.extensions.MILLIS_PER_DAY
import com.udnahc.opentasks.data.extensions.dayKey
import com.udnahc.opentasks.data.extensions.dayOfWeekIndex
import com.udnahc.opentasks.data.extensions.daysInMonth
import com.udnahc.opentasks.data.extensions.localMillisToLocalDate
import com.udnahc.opentasks.data.extensions.startOfDayLocalMillis
import com.udnahc.opentasks.data.extensions.startOfWeekLocalMillis
import com.udnahc.opentasks.data.model.CalendarListDisplayModePreference
import com.udnahc.opentasks.data.model.CalendarViewPreference
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.domain.action.task.TaskCompletionChoice
import com.udnahc.opentasks.domain.usecase.task.CalendarRenderState
import com.udnahc.opentasks.domain.usecase.task.CalendarVisibleRange
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import kotlinx.datetime.plus

sealed interface CalendarIntent {
    data class SaveView(val view: CalendarViewPreference) : CalendarIntent
    data class ConsumeFailure(val event: TaskMutationFailureEvent) : CalendarIntent

    sealed interface Change : CalendarIntent
    data object Retry : Change
    data class Viewport(val pages: CalendarPages) : Change
    data class DayStrip(val range: CalendarVisibleRange?) : Change
    data class MonthDisplayed(val year: Int, val month: Int, val defaultDay: Int?) : Change
    data class SelectMonthDay(val date: LocalDate?) : Change
    data class TapMonthDay(val date: LocalDate, val reimagined: Boolean) : Change
    data class SelectListDay(val millis: Long) : Change
    data class SelectWeekDay(val millis: Long) : Change
    data class SelectYearMonth(val month: Int) : Change
    data class SaveListMode(val mode: CalendarListDisplayModePreference) : Change
    data class ToggleComplete(val task: Task) : Change
    data class CompleteOccurrence(val choice: TaskCompletionChoice) : Change
    data class CompleteSeries(val choice: TaskCompletionChoice) : Change
    data class DismissChoice(val choice: TaskCompletionChoice) : Change
}

data class CalendarSelection(
    val monthDay: LocalDate? = null,
    val listDayMillis: Long? = null,
    val weekDayMillis: Long? = null,
    val yearMonth: Int? = null,
) {
    internal fun monthDisplayed(intent: CalendarIntent.MonthDisplayed): CalendarSelection {
        if (monthDay != null && monthDay.year == intent.year && monthDay.monthNumber == intent.month) return this
        return copy(monthDay = intent.defaultDay?.let { LocalDate(intent.year, intent.month, it) })
    }

    internal fun tapMonthDay(intent: CalendarIntent.TapMonthDay): CalendarSelection =
        copy(monthDay = if (!intent.reimagined && monthDay == intent.date) null else intent.date)
}

data class CalendarState(
    val render: CalendarRenderState,
    val selection: CalendarSelection = CalendarSelection(),
    val loadState: CalendarLoadState = CalendarLoadState.LOADING,
    val stripTaskDayKeys: Set<Long> = emptySet(),
    val reimagined: Boolean = false,
)

data class CalendarCategories(
    val names: Map<String, String> = emptyMap(),
    val loadState: CalendarLoadState = CalendarLoadState.LOADING,
)

// ── Pager constants ─────────────────────────────────────────────────────────

internal const val DAY_PAGER_RANGE = 7300
internal const val DAY_PAGER_CENTRE = DAY_PAGER_RANGE / 2
internal const val WEEK_PAGER_RANGE = 1040
internal const val WEEK_PAGER_CENTRE = WEEK_PAGER_RANGE / 2
internal const val YEAR_PAGER_RANGE = 20
internal const val YEAR_PAGER_CENTRE = YEAR_PAGER_RANGE / 2
internal const val MONTH_PAGER_MIN_OFFSET = -(YEAR_PAGER_CENTRE * 12 + 11)
internal const val MONTH_PAGER_MAX_OFFSET =
    ((YEAR_PAGER_RANGE - YEAR_PAGER_CENTRE - 1) * 12) + 11
internal const val MONTH_PAGER_RANGE = MONTH_PAGER_MAX_OFFSET - MONTH_PAGER_MIN_OFFSET + 1
internal const val MONTH_PAGER_CENTRE = -MONTH_PAGER_MIN_OFFSET

internal data class CalendarPagerAnchor(
    val year: Int,
    val month: Int,
    val day: Int,
) {
    val todayMillis: Long = startOfDayLocalMillis(year, month, day)

    fun monthAt(page: Int): CalendarNavigationDate {
        val offset = page - MONTH_PAGER_CENTRE
        var targetYear = year
        var targetMonth = month + offset
        while (targetMonth > 12) {
            targetMonth -= 12
            targetYear += 1
        }
        while (targetMonth < 1) {
            targetMonth += 12
            targetYear -= 1
        }
        return CalendarNavigationDate(targetYear, targetMonth)
    }

    fun monthPageFor(targetYear: Int, targetMonth: Int): Int? {
        val offset = (targetYear - year) * 12 + (targetMonth - month)
        return (MONTH_PAGER_CENTRE + offset).takeIf { it in 0 until MONTH_PAGER_RANGE }
    }

    fun yearAt(page: Int): Int = year + (page - YEAR_PAGER_CENTRE)

    fun yearPageFor(targetYear: Int): Int =
        (YEAR_PAGER_CENTRE + (targetYear - year)).coerceIn(0, YEAR_PAGER_RANGE - 1)

    fun weekStartAt(page: Int): Long =
        startOfWeekLocalMillis(todayMillis) +
            (page - WEEK_PAGER_CENTRE) * 7L * MILLIS_PER_DAY

    fun weekSelectionAt(page: Int): Long =
        if (page == WEEK_PAGER_CENTRE) todayMillis else weekStartAt(page)

    fun dayAt(page: Int): Long =
        todayMillis + (page - DAY_PAGER_CENTRE) * MILLIS_PER_DAY
}

internal data class CalendarNavigationDate(
    val year: Int,
    val month: Int,
)

/** Page indices stay relative to the live civil day, including the first render after rollover. */
data class CalendarPages(
    val reimagined: Boolean = false,
    val month: Int = MONTH_PAGER_CENTRE,
    val year: Int = YEAR_PAGER_CENTRE,
    val list: Int = WEEK_PAGER_CENTRE,
    val week: Int = WEEK_PAGER_CENTRE,
    val threeDay: Int = DAY_PAGER_CENTRE,
    val day: Int = DAY_PAGER_CENTRE,
) {
    internal fun window(view: CalendarViewPreference, anchor: CalendarPagerAnchor): CalendarVisibleRange {
        fun dayWindow(page: Int, visibleDays: Int): CalendarVisibleRange {
            val first = (page - 1).coerceAtLeast(0)
            val last = (page + visibleDays).coerceAtMost(DAY_PAGER_RANGE - 1)
            return CalendarVisibleRange(
                localMillisToLocalDate(anchor.dayAt(first)),
                localMillisToLocalDate(anchor.dayAt(last)).plus(1, DateTimeUnit.DAY),
            )
        }
        fun weekWindow(page: Int): CalendarVisibleRange {
            val first = (page - 1).coerceAtLeast(0)
            val last = (page + 1).coerceAtMost(WEEK_PAGER_RANGE - 1)
            return CalendarVisibleRange(
                localMillisToLocalDate(anchor.weekStartAt(first)),
                localMillisToLocalDate(anchor.weekStartAt(last)).plus(7, DateTimeUnit.DAY),
            )
        }
        return when (view) {
            CalendarViewPreference.DAY -> dayWindow(day, 1)
            CalendarViewPreference.THREE_DAY -> dayWindow(threeDay, 3)
            CalendarViewPreference.LIST -> weekWindow(list)
            CalendarViewPreference.WEEK -> {
                val visible = weekWindow(week)
                val date = localMillisToLocalDate(anchor.weekStartAt(week))
                val start = LocalDate(date.year, date.monthNumber, 1)
                CalendarVisibleRange(
                    minOf(visible.first, start),
                    maxOf(visible.endExclusive, start.plus(1, DateTimeUnit.MONTH)),
                )
            }
            CalendarViewPreference.MONTH -> {
                val first = anchor.monthAt((month - 1).coerceAtLeast(0))
                val last = anchor.monthAt((month + 1).coerceAtMost(MONTH_PAGER_RANGE - 1))
                val lastDay = daysInMonth(last.year, last.month)
                CalendarVisibleRange(
                    LocalDate(first.year, first.month, 1)
                        .minus(dayOfWeekIndex(first.year, first.month, 1), DateTimeUnit.DAY),
                    LocalDate(last.year, last.month, lastDay)
                        .plus(7 - dayOfWeekIndex(last.year, last.month, lastDay), DateTimeUnit.DAY),
                )
            }
            CalendarViewPreference.YEAR -> CalendarVisibleRange(
                LocalDate(anchor.yearAt((year - 1).coerceAtLeast(0)), 1, 1),
                LocalDate(anchor.yearAt((year + 1).coerceAtMost(YEAR_PAGER_RANGE - 1)) + 1, 1, 1),
            )
        }
    }

    internal fun agenda(view: CalendarViewPreference, anchor: CalendarPagerAnchor): List<Long> {
        if (!reimagined) return emptyList()
        return when (view) {
            CalendarViewPreference.LIST -> List(7) { dayKey(anchor.weekStartAt(list)) + it }
            CalendarViewPreference.THREE_DAY -> List(3) { dayKey(anchor.dayAt(threeDay)) + it }
            else -> emptyList()
        }
    }
}
