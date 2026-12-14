package com.udnahc.opentasks.domain.time

import app.cash.turbine.test
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class LocalDaySignalTest {
    @Test
    fun staggeredCollectorsShareTicksAndRestartWithTheCurrentDay() = runTest {
        var today = LocalDate(2026, 5, 4)
        var format = "12-hour"
        val signal = LocalDaySignal({ today }, 1.seconds, sharingScope = backgroundScope)
        val dates = mutableListOf<LocalDate>()
        val formats = mutableListOf<String>()
        val dayCollector = signal.dates.onEach { dates.add(it) }.launchIn(backgroundScope)
        runCurrent()
        assertEquals(listOf(today), dates)

        advanceTimeBy(500.milliseconds)
        val formatCollector = signal.formattingContexts { format }.onEach { formats.add(it) }.launchIn(backgroundScope)
        runCurrent()
        assertEquals(listOf(format), formats)
        today = LocalDate(2026, 5, 5)
        format = "24-hour"
        advanceTimeBy(500.milliseconds)
        runCurrent()
        assertEquals(listOf(LocalDate(2026, 5, 4), today), dates)
        assertEquals(listOf("12-hour", "24-hour"), formats)

        dayCollector.cancel()
        format = "de-DE"
        signal.refresh()
        runCurrent()
        assertEquals(listOf("12-hour", "24-hour", "de-DE"), formats)
        formatCollector.cancel()
        runCurrent()

        advanceTimeBy(500.milliseconds)
        today = LocalDate(2026, 5, 6)
        dates.clear()
        signal.dates.onEach { dates.add(it) }.launchIn(backgroundScope)
        runCurrent()
        assertEquals(listOf(today), dates)
        today = LocalDate(2026, 5, 7)
        advanceTimeBy(500.milliseconds)
        runCurrent()
        assertEquals(listOf(LocalDate(2026, 5, 6)), dates)
        advanceTimeBy(500.milliseconds)
        runCurrent()
        assertEquals(listOf(LocalDate(2026, 5, 6), today), dates)
    }

    @Test
    fun formattingContextRefreshesWithoutADateOrTaskChange() = runTest {
        var context = "en-US|12-hour"
        val signal = LocalDaySignal(currentDate = { LocalDate(2026, 5, 4) }, checkInterval = 1.seconds)

        signal.formattingContexts { context }.test {
            assertEquals("en-US|12-hour", awaitItem())
            signal.refresh()
            runCurrent()
            expectNoEvents()

            context = "en-US|24-hour"
            signal.refresh()
            assertEquals(context, awaitItem())

            context = "fr-FR|24-hour"
            advanceTimeBy(1.seconds)
            runCurrent()
            assertEquals(context, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun emitsChangedDateOnPeriodicCheck() = runTest {
        var currentDate = LocalDate(2026, 5, 4)
        val signal = LocalDaySignal(
            currentDate = { currentDate },
            checkInterval = 1.seconds,
        )

        signal.dates.test {
            assertEquals(LocalDate(2026, 5, 4), awaitItem())

            currentDate = LocalDate(2026, 5, 5)
            advanceTimeBy(1.seconds)
            runCurrent()

            assertEquals(LocalDate(2026, 5, 5), awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }
}
