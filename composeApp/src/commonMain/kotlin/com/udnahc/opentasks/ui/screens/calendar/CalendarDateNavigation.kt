package com.udnahc.opentasks.ui.screens.calendar

import com.udnahc.opentasks.WidgetNavigationEvent
import com.udnahc.opentasks.data.extensions.daysInMonth
import com.udnahc.opentasks.viewmodel.CalendarPagerAnchor
import com.udnahc.opentasks.viewmodel.MONTH_PAGER_RANGE
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.datetime.LocalDate

internal sealed interface CalendarNavigationDateResult {
    data class Valid(val date: LocalDate) : CalendarNavigationDateResult
    data object Invalid : CalendarNavigationDateResult
    data object OutOfRange : CalendarNavigationDateResult
}

/** A navigation event parser; it never normalizes or clamps invalid input. */
internal fun parseCalendarNavigationDate(text: String, minDate: LocalDate, maxDate: LocalDate): CalendarNavigationDateResult {
    if (!Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}").matches(text)) return CalendarNavigationDateResult.Invalid
    val date = try { LocalDate.parse(text) } catch (_: IllegalArgumentException) { return CalendarNavigationDateResult.Invalid }
    return if (date < minDate || date > maxDate) CalendarNavigationDateResult.OutOfRange else CalendarNavigationDateResult.Valid(date)
}

internal data class CalendarWidgetStatus(
    val eventId: Long?,
    val monthReady: Boolean,
    val settledPage: Int?,
    val selectedDate: LocalDate?,
)

internal suspend fun deliverCalendarWidget(
    event: WidgetNavigationEvent,
    anchor: CalendarPagerAnchor,
    status: Flow<CalendarWidgetStatus>,
    saveMonth: () -> Deferred<Boolean>,
    showDate: (Int, LocalDate) -> Unit,
    onSaveFailure: () -> Unit,
    consume: (Long) -> Unit,
) {
    suspend fun stillCurrent(confirmed: (CalendarWidgetStatus) -> Boolean = { true }): Boolean {
        val snapshot = status.first { it.eventId != event.id || confirmed(it) }
        currentCoroutineContext().ensureActive()
        return snapshot.eventId == event.id
    }

    if (!stillCurrent()) return
    val target = event.calendarDate?.takeIf {
        it.isValid && it.year in anchor.monthAt(0).year..anchor.monthAt(MONTH_PAGER_RANGE - 1).year &&
            it.day <= daysInMonth(it.year, it.month)
    }
    val page = target?.let { anchor.monthPageFor(it.year, it.month) }
    if (target == null || page == null) {
        consume(event.id)
        return
    }

    // The ViewModel owns the write. Cancelling delivery must leave the parent's event pending.
    if (!saveMonth().await()) {
        if (stillCurrent()) onSaveFailure()
        return
    }
    if (!stillCurrent { it.monthReady }) return
    val date = LocalDate(target.year, target.month, target.day)
    showDate(page, date)
    val confirmed = stillCurrent {
        it.monthReady && it.settledPage == page && it.selectedDate == date
    }
    if (confirmed) consume(event.id)
}
