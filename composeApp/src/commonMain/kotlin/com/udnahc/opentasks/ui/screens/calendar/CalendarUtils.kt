package com.udnahc.opentasks.ui.screens.calendar

import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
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

/** Bucket scroll offsets by hour, including a final bucket for minimum-height bars past midnight. */
internal class CalendarTimedRowLookup(
    rows: List<CalendarTaskRowProjection>,
    viewportHeightPx: Int,
    hourHeight: Dp,
    classicHeight: Dp,
    density: Density,
    reimagined: Boolean,
) {
    private class Bar(val row: CalendarTaskRowProjection, val offsets: IntRange)

    private val hourPx = with(density) { hourHeight.roundToPx().coerceAtLeast(1) }
    private val buckets = List(25) { mutableListOf<Bar>() }
    private val boundaries: List<Int>

    init {
        val changes = mutableSetOf<Int>()
        if (viewportHeightPx > 0) with(density) {
            for (row in rows) {
                val top = row.timelineOffset(hourHeight, reimagined).roundToPx()
                val height = row.timelineHeight(hourHeight, classicHeight, reimagined).roundToPx()
                val offsets = (top - viewportHeightPx + 1) until (top + height)
                val bar = Bar(row, offsets)
                for (bucket in bucketAt(offsets.first)..bucketAt(offsets.last)) buckets[bucket].add(bar)
                changes.add(offsets.first)
                changes.add(offsets.last + 1)
            }
        }
        boundaries = changes.sorted()
    }

    private fun bucketAt(offset: Int) = (offset / hourPx).coerceIn(buckets.indices)

    fun boundaryAt(offset: Int): Int {
        val index = boundaries.binarySearch(offset)
        return if (index >= 0) offset else boundaries.getOrNull(-index - 2) ?: Int.MIN_VALUE
    }

    fun visibleAt(offset: Int): List<CalendarTaskRowProjection> =
        buckets[bucketAt(offset)].mapNotNull { if (offset in it.offsets) it.row else null }
}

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
    val lookup = remember(rows, viewportHeightPx, hourHeight, classicHeight, density, reimagined) {
        CalendarTimedRowLookup(rows, viewportHeightPx, hourHeight, classicHeight, density, reimagined)
    }
    // Between bar entries and exits scrolling only moves the existing layout.
    val boundary by remember(scrollState, lookup) {
        derivedStateOf(structuralEqualityPolicy()) {
            lookup.boundaryAt(scrollState.value)
        }
    }
    return remember(lookup, boundary) { lookup.visibleAt(boundary) }
}
