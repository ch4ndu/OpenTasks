package com.udnahc.opentasks.domain.time

import com.udnahc.opentasks.data.extensions.todayLocal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.datetime.LocalDate
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

class LocalDaySignal(
    private val currentDate: () -> LocalDate = ::todayLocal,
    private val checkInterval: Duration = 1.minutes,
    sharingScope: CoroutineScope? = null,
) {
    private val refreshes = MutableStateFlow(0L)

    private val triggers = merge(
        flow {
            while (currentCoroutineContext().isActive) {
                delay(checkInterval)
                emit(Unit)
            }
        },
        refreshes.map { Unit },
    )

    // Replay a request to read the clock, never a date or locale from a previous subscription.
    private val checks: Flow<Unit> = sharingScope?.let { scope ->
        triggers.shareIn(scope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), replay = 1)
    } ?: triggers

    val dates: Flow<LocalDate> = checks
        .map { currentDate() }
        .distinctUntilChanged()

    /** Recheck locale/hour-format on resume even when the civil date has not changed. */
    fun formattingContexts(currentContext: () -> String): Flow<String> = checks
        .map { currentContext() }
        .distinctUntilChanged()

    /** Initial composition snapshot from the same clock source as [dates]. */
    fun snapshot(): LocalDate = currentDate()

    fun refresh() {
        refreshes.update { it + 1 }
    }
}
