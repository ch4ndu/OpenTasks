package com.udnahc.opentasks.data.calendar

import com.udnahc.opentasks.data.extensions.MILLIS_PER_DAY
import com.udnahc.opentasks.data.model.CalendarEvent
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlin.coroutines.CoroutineContext

enum class CalendarPermissionStatus {
    GRANTED,
    DENIED,
    NOT_DETERMINED,
    NOT_AVAILABLE,
}

enum class CalendarProviderFailure {
    ACCESS_DENIED,
    TRANSPORT,
    INVALID_RESPONSE,
    TOO_MANY_EVENTS,
}

class CalendarProviderException(
    val failure: CalendarProviderFailure,
) : Exception(
    when (failure) {
        CalendarProviderFailure.ACCESS_DENIED -> "Calendar access denied"
        CalendarProviderFailure.TRANSPORT -> "Calendar transport failed"
        CalendarProviderFailure.INVALID_RESPONSE -> "Calendar response invalid"
        CalendarProviderFailure.TOO_MANY_EVENTS -> "Calendar event limit exceeded"
    }
)

const val MAX_CALENDAR_PROVIDER_EVENTS = 10_000

internal val CALENDAR_PROVIDER_EVENT_ORDER = compareBy<CalendarEvent>(
    { it.startTimeUtcMillis },
    { it.rawUid.orEmpty() },
    { it.occurrenceToken ?: Long.MIN_VALUE },
    { it.endTimeUtcMillis ?: Long.MIN_VALUE },
    { it.title },
    { it.description },
    { it.calendarName },
    { it.isAllDay },
    { it.location },
    { it.url },
    { it.organizer },
    { it.status },
    { it.attendees.joinToString("\u0000") },
    { it.externalId },
)

// EventKit truncates predicates longer than four years.
internal const val EVENTKIT_WINDOW_MILLIS = 3 * 365 * MILLIS_PER_DAY

internal fun collectEventKitWindows(
    startUtcMillis: Long,
    endUtcMillis: Long,
    context: CoroutineContext,
    enumerate: (start: Long, endExclusive: Long, visit: (String, CalendarEvent) -> Boolean) -> Unit,
): List<CalendarEvent> {
    // The local item identifier distinguishes source records. The token distinguishes
    // instances of one series, including civil dates for all-day occurrences.
    val events = mutableMapOf<Pair<String, Long>, CalendarEvent>()
    // The public range includes its final millisecond, even if it starts a new window.
    val rangeEndExclusive = endUtcMillis.coerceAtMost(Long.MAX_VALUE - 1) + 1
    var start = startUtcMillis
    while (start < rangeEndExclusive) {
        context.ensureActive()
        val endExclusive = if (start > Long.MAX_VALUE - EVENTKIT_WINDOW_MILLIS) {
            rangeEndExclusive
        } else {
            minOf(start + EVENTKIT_WINDOW_MILLIS, rangeEndExclusive)
        }
        var overflow = false
        enumerate(start, endExclusive) { itemId, event ->
            if (!context.isActive) return@enumerate false
            val key = itemId to (event.occurrenceToken ?: event.startTimeUtcMillis)
            if (key !in events) {
                if (events.size == MAX_CALENDAR_PROVIDER_EVENTS) {
                    overflow = true
                    return@enumerate false
                }
                events[key] = event
            }
            true
        }
        context.ensureActive()
        if (overflow) throw CalendarProviderException(CalendarProviderFailure.TOO_MANY_EVENTS)
        start = endExclusive
    }
    val sorted = events.values.sortedWith(CALENDAR_PROVIDER_EVENT_ORDER)
    context.ensureActive()
    return sorted
}

interface CalendarProvider {
    fun isAvailable(): Boolean
    fun supportsExplicitImportWithoutPermissionRequest(): Boolean = false
    suspend fun checkPermission(): CalendarPermissionStatus
    suspend fun requestPermission(): CalendarPermissionStatus
    suspend fun fetchEvents(
        startUtcMillis: Long,
        endUtcMillis: Long
    ): List<CalendarEvent>
}
