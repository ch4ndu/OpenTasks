package com.udnahc.opentasks.ui.screens.calendar

import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import com.udnahc.opentasks.domain.usecase.task.CalendarTaskRowProjection
import com.udnahc.opentasks.data.extensions.MILLIS_PER_DAY
import com.udnahc.opentasks.data.extensions.dayKey as dayKeyFromMillis
import com.udnahc.opentasks.data.extensions.dayOfWeekIndex
import com.udnahc.opentasks.data.extensions.daysInMonth
import com.udnahc.opentasks.data.extensions.extractDay
import com.udnahc.opentasks.data.extensions.startOfDayLocalMillis

// ── Calendar day model ──────────────────────────────────────────────────────

internal data class CalendarDay(
    val year: Int,
    val month: Int,   // 1-12
    val day: Int,      // 1-31
    val isCurrentMonth: Boolean,
) {
    /** Cached when the remembered month-grid cell is constructed. */
    val localMillis: Long = startOfDayLocalMillis(year, month, day)
    val dayKey: Long = dayKeyFromMillis(localMillis)
}

internal data class WeekStripDay(
    val millis: Long,
    val dayNumber: Int,
    val dayKey: Long,
)

internal fun buildWeekStripDays(weekSundayMillis: Long): List<WeekStripDay> =
    List(7) { index ->
        val millis = weekSundayMillis + index * MILLIS_PER_DAY
        WeekStripDay(
            millis = millis,
            dayNumber = extractDay(millis),
            dayKey = dayKeyFromMillis(millis),
        )
    }

// ── Month grid builder ──────────────────────────────────────────────────────

/** Build a list of weeks for a given month. Each week is a list of 7 CalendarDays. */
internal fun buildMonthWeeks(
    year: Int,
    month: Int
): List<List<CalendarDay>> {
    val firstDow = dayOfWeekIndex(year, month, 1)
    val totalDays = daysInMonth(year, month)
    val prevMonth = if (month == 1) 12 else month - 1
    val prevYear = if (month == 1) year - 1 else year
    val prevDays = daysInMonth(prevYear, prevMonth)

    val cells = mutableListOf<CalendarDay>()
    for (i in firstDow - 1 downTo 0) {
        cells.add(CalendarDay(prevYear, prevMonth, prevDays - i, false))
    }
    for (d in 1..totalDays) {
        cells.add(CalendarDay(year, month, d, true))
    }
    val nextMonth = if (month == 12) 1 else month + 1
    val nextYear = if (month == 12) year + 1 else year
    var nextDay = 1
    while (cells.size % 7 != 0) {
        cells.add(CalendarDay(nextYear, nextMonth, nextDay++, false))
    }
    return cells.chunked(7)
}

// ── Constants ───────────────────────────────────────────────────────────────

internal const val PAGER_MONTH_RANGE = 240  // ±10 years

internal fun CalendarTaskRowProjection.timelineOffset(hourHeight: Dp, reimagined: Boolean): Dp =
    hourHeight * (if (reimagined) layoutStartMinutes else startMinutes) / 60f

internal fun CalendarTaskRowProjection.timelineHeight(hourHeight: Dp, classicHeight: Dp, reimagined: Boolean): Dp =
    if (reimagined) hourHeight * (displayEndMinutes - layoutStartMinutes) / 60f else classicHeight

@Composable
internal fun rememberVisibleTimedRows(
    rows: List<CalendarTaskRowProjection>,
    scrollState: ScrollState,
    viewportHeightPx: Int,
    hourHeight: Dp,
    classicHeight: Dp,
    reimagined: Boolean,
): List<CalendarTaskRowProjection> {
    if (rows.isEmpty() || viewportHeightPx == 0) return emptyList()
    val density = LocalDensity.current
    // Each range contains the scroll offsets where at least one painted pixel is visible.
    val ranges = remember(rows, viewportHeightPx, hourHeight, classicHeight, density, reimagined) {
        rows.map { row ->
            with(density) {
                val top = row.timelineOffset(hourHeight, reimagined).roundToPx()
                val height = row.timelineHeight(hourHeight, classicHeight, reimagined).roundToPx()
                (top - viewportHeightPx + 1) until (top + height)
            }
        }
    }
    val boundaries = remember(ranges) {
        ranges.flatMap { listOf(it.first, it.last + 1) }.distinct().sorted()
    }
    // Between bar entries and exits scrolling only moves the existing layout.
    val boundaryIndex by remember(scrollState, boundaries) {
        derivedStateOf(structuralEqualityPolicy()) {
            val index = boundaries.binarySearch(scrollState.value)
            if (index >= 0) index else -index - 2
        }
    }
    return remember(rows, ranges, boundaries, boundaryIndex) {
        val offset = boundaries.getOrNull(boundaryIndex) ?: return@remember emptyList()
        rows.filterIndexed { index, _ -> offset in ranges[index] }
    }
}
