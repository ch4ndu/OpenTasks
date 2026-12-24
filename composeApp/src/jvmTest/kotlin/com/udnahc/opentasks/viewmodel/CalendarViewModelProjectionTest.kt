package com.udnahc.opentasks.viewmodel

import androidx.lifecycle.viewModelScope
import app.cash.turbine.ReceiveTurbine
import app.cash.turbine.test
import com.udnahc.opentasks.data.database.Converters
import com.udnahc.opentasks.data.extensions.dayKey
import com.udnahc.opentasks.data.extensions.MILLIS_PER_HOUR
import com.udnahc.opentasks.data.extensions.startOfDayLocalMillis
import com.udnahc.opentasks.data.model.CalendarListDisplayModePreference
import com.udnahc.opentasks.data.model.Category
import com.udnahc.opentasks.data.model.CalendarViewPreference
import com.udnahc.opentasks.data.model.RecurrenceType
import com.udnahc.opentasks.data.notification.NotificationScheduler
import com.udnahc.opentasks.data.repository.TaskRepository
import com.udnahc.opentasks.data.repository.CategoryRepository
import com.udnahc.opentasks.domain.time.DateTimeTextFormatter
import com.udnahc.opentasks.domain.time.EnglishDateTimeFormatter
import com.udnahc.opentasks.domain.action.settings.SaveCalendarListDisplayModePreferenceAction
import com.udnahc.opentasks.domain.action.settings.SaveCalendarViewPreferenceAction
import com.udnahc.opentasks.domain.action.task.ScheduleTaskRemindersAction
import com.udnahc.opentasks.domain.action.task.ToggleTaskCompleteAction
import com.udnahc.opentasks.domain.time.LocalDaySignal
import com.udnahc.opentasks.domain.usecase.category.ObserveAllCategoriesUseCase
import com.udnahc.opentasks.domain.usecase.countdown.ObserveAllCountdownsUseCase
import com.udnahc.opentasks.domain.usecase.settings.ObserveCalendarListDisplayModePreferenceUseCase
import com.udnahc.opentasks.domain.usecase.settings.ObserveCalendarViewPreferenceUseCase
import com.udnahc.opentasks.domain.usecase.task.CalendarRenderState
import com.udnahc.opentasks.domain.usecase.task.CalendarVisibleRange
import com.udnahc.opentasks.domain.usecase.task.CountingCalendarFormatter
import com.udnahc.opentasks.domain.usecase.task.ObserveTasksByDayUseCase
import com.udnahc.opentasks.testutil.FakeAppSettingsRepository
import com.udnahc.opentasks.testutil.FakeCategoryRepository
import com.udnahc.opentasks.testutil.FakeCountdownRepository
import com.udnahc.opentasks.testutil.FakeTaskRepository
import com.udnahc.opentasks.testutil.testCountdown
import com.udnahc.opentasks.testutil.testTask
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.serialization.SerializationException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CalendarViewModelProjectionTest : MainDispatcherRule() {
    @Test
    fun classicTimelineRetryRecoversWithoutStartingUnusedCategoryReads() = runTest(dispatcher) {
        for (mode in listOf(CalendarViewPreference.DAY, CalendarViewPreference.THREE_DAY, CalendarViewPreference.WEEK)) {
            val failure = CompletableDeferred<Unit>()
            val taskSubscriptions = AtomicInteger()
            val categorySubscriptions = AtomicInteger()
            val repository = object : TaskRepository by FakeTaskRepository() {
                override fun observeCalendarTasks() = flow {
                    val subscription = taskSubscriptions.incrementAndGet()
                    val task = testTask(id = "task", deadline = startOfDayLocalMillis(2026, 5, 4))
                    emit(FakeTaskRepository(listOf(task)).observeCalendarTasks().first())
                    if (subscription == 1) {
                        failure.await()
                        error("Injected read failure")
                    }
                }
            }
            val categories = object : CategoryRepository by FakeCategoryRepository() {
                override fun getAllCategories() = flow<List<Category>> {
                    categorySubscriptions.incrementAndGet()
                    error("This mode must not observe categories")
                }
            }
            val viewModel = calendarViewModel(
                taskRepository = repository,
                categoryRepository = categories,
                settingsRepository = FakeAppSettingsRepository(mapOf("calendar_view_preference" to mode.name)),
                localDaySignal = LocalDaySignal(currentDate = { LocalDate(2026, 5, 4) }),
            )
            val renders = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.state.collect() }
            viewModel.state.map { it.loadState }.test {
                while (awaitItem() != CalendarLoadState.READY) Unit
                advanceTimeBy(6_000)
                runCurrent()
                failure.complete(Unit)
                while (awaitItem() != CalendarLoadState.ERROR) Unit
                val readsBeforeRetry = taskSubscriptions.get()
                viewModel.onIntent(CalendarIntent.Retry)
                while (awaitItem() != CalendarLoadState.READY) Unit
                assertEquals(CalendarLoadState.READY, calendarLoadStateForView(
                    viewModel.state.value.loadState, viewModel.categories.value.loadState, mode, reimagined = false,
                ))
                assertEquals(CalendarLoadState.LOADING, viewModel.categories.value.loadState)
                assertEquals(0, categorySubscriptions.get())
                // Retry must restart the read. WhileSubscribed may also restart it while
                // real Default-dispatcher cancellation overlaps virtual sharing timeouts.
                assertTrue(taskSubscriptions.get() > readsBeforeRetry, "Retry did not restart $mode task observation")
                cancelAndIgnoreRemainingEvents()
            }
            renders.cancel()
        }
    }

    @Test
    fun reopenedRecurrenceIgnoresResponsesFromThePreviousDialogForTheSameOccurrence() = runTest(dispatcher) {
        val task = testTask(deadline = startOfDayLocalMillis(2026, 5, 4), recurrenceType = RecurrenceType.DAILY)
        val tasks = FakeTaskRepository(listOf(task))
        val model = calendarViewModel(
            taskRepository = tasks,
            settingsRepository = FakeAppSettingsRepository(),
            localDaySignal = LocalDaySignal(currentDate = { LocalDate(2026, 5, 4) }),
        )
        model.onIntent(CalendarIntent.ToggleComplete(task))
        val old = requireNotNull(model.taskPendingSeriesChoice.value)
        model.onIntent(CalendarIntent.DismissChoice(old))
        model.onIntent(CalendarIntent.ToggleComplete(task))
        val current = requireNotNull(model.taskPendingSeriesChoice.value)
        assertEquals(old, current)
        assertTrue(old !== current)
        model.onIntent(CalendarIntent.DismissChoice(old))
        model.onIntent(CalendarIntent.CompleteOccurrence(old))
        model.onIntent(CalendarIntent.CompleteSeries(old))
        runCurrent()
        assertTrue(current === model.taskPendingSeriesChoice.value)
        assertEquals(0, tasks.mutateExistingCalls)
        model.onIntent(CalendarIntent.CompleteOccurrence(current))
        runCurrent()
        assertEquals(startOfDayLocalMillis(2026, 5, 5), tasks.tasks.single().deadline)
        assertEquals(null, model.taskPendingSeriesChoice.value)
    }

    @Test
    fun categoryLoadingAndErrorsGateOnlyViewsThatRenderCategoryNames() {
        for (reimagined in listOf(false, true)) {
            for (mode in CalendarViewPreference.entries) {
                val requiresCategories = if (reimagined) mode != CalendarViewPreference.YEAR else
                    mode in listOf(CalendarViewPreference.LIST, CalendarViewPreference.MONTH)
                for (categories in listOf(CalendarLoadState.LOADING, CalendarLoadState.ERROR)) {
                    assertEquals(if (requiresCategories) categories else CalendarLoadState.READY,
                        calendarLoadStateForView(CalendarLoadState.READY, categories, mode, reimagined))
                }
                assertEquals(CalendarLoadState.ERROR,
                    calendarLoadStateForView(CalendarLoadState.ERROR, CalendarLoadState.READY, mode, reimagined))
            }
        }
    }

    @Test
    fun categoryFailureStillBlocksMonthAndRetryRestartsItsRequiredRead() = runTest(dispatcher) {
        var subscriptions = 0
        val categories = object : CategoryRepository by FakeCategoryRepository() {
            override fun getAllCategories() = flow<List<Category>> {
                subscriptions += 1
                if (subscriptions == 1) error("Injected category read failure")
                emit(emptyList())
            }
        }
        val viewModel = calendarViewModel(
            categoryRepository = categories,
            settingsRepository = FakeAppSettingsRepository(),
            localDaySignal = LocalDaySignal(currentDate = { LocalDate(2026, 5, 4) }),
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.categories.collect() }
        combine(viewModel.state, viewModel.categories) { state, categories ->
            calendarLoadStateForView(state.loadState, categories.loadState, state.render.viewPreference, reimagined = false)
        }.test {
            while (awaitItem() != CalendarLoadState.ERROR) Unit
            viewModel.onIntent(CalendarIntent.Retry)
            while (awaitItem() != CalendarLoadState.READY) Unit
            assertEquals(2, subscriptions)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun roomStringListConverterRejectsBlankInputAndCalendarTimelineSkipsCategories() {
        val converters = Converters()
        assertEquals(emptyList(), converters.toStringList("[]"))
        assertFailsWith<SerializationException> { converters.toStringList("") }
        assertFailsWith<SerializationException> { converters.toStringList("   ") }

        assertFalse(calendarUsesCategoryNames(CalendarViewPreference.LIST, reimagined = false, CalendarListDisplayModePreference.TIMELINE))
        assertFalse(calendarUsesCategoryNames(CalendarViewPreference.LIST, reimagined = true, CalendarListDisplayModePreference.TIMELINE))
        assertTrue(calendarUsesCategoryNames(CalendarViewPreference.LIST, reimagined = false, CalendarListDisplayModePreference.CARD))
        assertTrue(calendarUsesCategoryNames(CalendarViewPreference.LIST, reimagined = true, CalendarListDisplayModePreference.CARD))
    }

    @Test
    fun sameDayRefreshReformatsRowsAndHourLabelsWithoutTaskChanges() = runTest(dispatcher) {
        var context = "first"
        val day = LocalDate(2026, 5, 4)
        val dayStart = startOfDayLocalMillis(2026, 5, 4)
        val signal = LocalDaySignal(currentDate = { day })
        val formatter = object : DateTimeTextFormatter by EnglishDateTimeFormatter {
            override val formattingContextKey: String get() = context
            override fun formatHour(hour: Int) = "$context-hour-$hour"
            override fun formatTime(localMillis: Long) = "$context-time"
        }
        val viewModel = calendarViewModel(
            taskRepository = FakeTaskRepository(listOf(testTask(id = "task", deadline = dayStart + 9 * MILLIS_PER_HOUR))),
            settingsRepository = FakeAppSettingsRepository(mapOf("calendar_view_preference" to CalendarViewPreference.DAY.name)),
            localDaySignal = signal,
            formatter = formatter,
        )
        viewModel.state.map { it.render }.test {
            awaitMatching { it.timelineHourLabels.firstOrNull() == "first-hour-0" }
            context = "changed"
            signal.refresh()
            val refreshed = awaitMatching { it.timelineHourLabels.firstOrNull() == "changed-hour-0" }
            assertEquals(day, refreshed.today)
            assertEquals("changed-time", refreshed.calendarDaysByDay.getValue(dayKey(dayStart)).rows.single().cardTimeText)
            signal.refresh()
            runCurrent()
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun failedCalendarReadRetainsRowsAndExplicitRetryRestartsObservation() = runTest(dispatcher) {
        val dayStart = startOfDayLocalMillis(2026, 5, 4)
        val key = dayKey(dayStart)
        val task = testTask(id = "retained", deadline = dayStart)
        val failure = CompletableDeferred<Unit>()
        var subscriptions = 0
        val repository = object : TaskRepository by FakeTaskRepository() {
            override fun observeCalendarTasks() = flow {
                subscriptions += 1
                emit(FakeTaskRepository(listOf(task)).observeCalendarTasks().first())
                if (subscriptions == 1) {
                    failure.await()
                    error("Injected read failure")
                }
            }
        }
        val viewModel = calendarViewModel(
            taskRepository = repository,
            settingsRepository = FakeAppSettingsRepository(),
            localDaySignal = LocalDaySignal(currentDate = { LocalDate(2026, 5, 4) }),
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.state.collect() }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.categories.collect() }

        viewModel.state.map { it.loadState }.test {
            while (awaitItem() != CalendarLoadState.READY) Unit
            viewModel.state.map { it.render }.first { it.calendarDaysByDay[key]?.rows?.isNotEmpty() == true }
            assertEquals("retained", viewModel.state.value.render.calendarDaysByDay.getValue(key).rows.single().task.id)
            failure.complete(Unit)
            while (awaitItem() != CalendarLoadState.ERROR) Unit
            assertEquals("retained", viewModel.state.value.render.calendarDaysByDay.getValue(key).rows.single().task.id)
            viewModel.onIntent(CalendarIntent.Retry)
            while (awaitItem() != CalendarLoadState.READY) Unit
            assertEquals(2, subscriptions)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun movingViewportReusesTheReadAndKeepsClassicStartsSeparateFromReimaginedSpans() = runTest(dispatcher) {
        val today = startOfDayLocalMillis(2026, 5, 4)
        val start = today + 22 * MILLIS_PER_HOUR
        val end = startOfDayLocalMillis(2026, 5, 7)
        val tasks = FakeTaskRepository(listOf(testTask(id = "span", deadline = start, endDeadline = end)))
        val model = calendarViewModel(
            taskRepository = tasks,
            settingsRepository = FakeAppSettingsRepository(mapOf("calendar_view_preference" to CalendarViewPreference.DAY.name)),
            localDaySignal = LocalDaySignal(currentDate = { LocalDate(2026, 5, 4) }),
        )
        val pages = CalendarPages(day = DAY_PAGER_CENTRE + 2)
        model.state.test {
            val initial = awaitMatching { it.render.taskDayKeys == setOf(dayKey(today)) }.render
            assertEquals(start, initial.calendarDaysByDay.getValue(dayKey(today)).rows.single().task.deadline)
            model.onIntent(CalendarIntent.Viewport(pages))
            assertTrue(awaitItem().render.taskDayKeys.isEmpty())
            model.onIntent(CalendarIntent.Viewport(pages.copy(reimagined = true)))
            val continued = awaitItem().render
            assertEquals(setOf(dayKey(today) + 1, dayKey(today) + 2), continued.taskDayKeys)
            assertEquals(start, continued.calendarDaysByDay.getValue(dayKey(today) + 2).rows.single().task.deadline)
            model.onIntent(CalendarIntent.DayStrip(CalendarVisibleRange(LocalDate(2026, 5, 4), LocalDate(2026, 5, 8))))
            val withStrip = awaitItem()
            assertEquals(setOf(dayKey(today), dayKey(today) + 1, dayKey(today) + 2), withStrip.stripTaskDayKeys)
            assertEquals(continued.taskDayKeys, withStrip.render.taskDayKeys)
            assertEquals(1, tasks.allTasksSubscriptionCount)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun onlyReimaginedTimelinesPositionOverlapsAndModeChangesReuseText() = runTest(dispatcher) {
        val start = startOfDayLocalMillis(2026, 5, 4) + 10 * MILLIS_PER_HOUR
        val key = dayKey(start)
        val formatter = CountingCalendarFormatter()
        val settings = FakeAppSettingsRepository(mapOf("calendar_view_preference" to CalendarViewPreference.DAY.name))
        val model = calendarViewModel(
            taskRepository = FakeTaskRepository(listOf(
                testTask(id = "first", deadline = start),
                testTask(id = "second", deadline = start),
            )),
            settingsRepository = settings,
            localDaySignal = LocalDaySignal(currentDate = { LocalDate(2026, 5, 4) }),
            formatter = formatter,
        )
        model.state.test {
            val classic = awaitMatching { it.loadState == CalendarLoadState.READY }
            assertEquals(listOf(1, 1), classic.render.calendarDaysByDay.getValue(key).timedRows.map { it.laneCount })
            model.onIntent(CalendarIntent.Viewport(CalendarPages(reimagined = true)))
            val day = awaitMatching { it.reimagined && it.loadState == CalendarLoadState.READY }
            val positioned = day.render.calendarDaysByDay.getValue(key)
            assertEquals(listOf(0, 1), positioned.timedRows.map { it.laneIndex })
            assertEquals(listOf(2, 2), positioned.timedRows.map { it.laneCount })
            formatter.clearRecordedWork()
            for (view in listOf(CalendarViewPreference.MONTH, CalendarViewPreference.THREE_DAY, CalendarViewPreference.WEEK)) {
                settings.setValue("calendar_view_preference", view.name)
                val ready = awaitMatching { it.loadState == CalendarLoadState.READY && it.render.viewPreference == view }
                val projection = ready.render.calendarDaysByDay.getValue(key)
                val expected = if (view == CalendarViewPreference.THREE_DAY) positioned.timedRows else
                    positioned.timedRows.map { it.copy(laneIndex = 0, laneCount = 1) }
                assertEquals(expected, projection.timedRows)
                assertEquals(expected, projection.rows)
                assertEquals(expected, projection.monthPreview.rows)
                assertTrue(formatter.formattedMillis.none { dayKey(it) == key })
            }
            assertEquals(24, formatter.hourFormatCalls)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun yearRetryObservesOnlyOccupancyAndPagingClipsOvernightSpansWithoutResubscribing() = runTest(dispatcher) {
        val start = startOfDayLocalMillis(2024, 12, 31) + 23 * MILLIS_PER_HOUR
        val end = startOfDayLocalMillis(2025, 1, 2)
        val tasks = FakeTaskRepository(listOf(testTask(deadline = start, endDeadline = end)))
        var subscriptions = 0
        val repository = object : TaskRepository by tasks {
            override fun observeCalendarTasks() = error("Year must not read rows")
            override fun observeCalendarSpans() = flow {
                if (++subscriptions == 1) error("Injected occupancy failure")
                emit(tasks.observeCalendarSpans().first())
            }
        }
        val model = calendarViewModel(
            taskRepository = repository,
            settingsRepository = FakeAppSettingsRepository(mapOf("calendar_view_preference" to CalendarViewPreference.YEAR.name)),
            localDaySignal = LocalDaySignal(currentDate = { LocalDate(2026, 5, 4) }),
        )
        model.state.test {
            val failed = awaitMatching { it.loadState != CalendarLoadState.LOADING }
            assertEquals(CalendarLoadState.ERROR, failed.loadState)
            assertEquals(CalendarViewPreference.YEAR, failed.render.viewPreference)
            assertTrue(failed.render.calendarDaysByDay.isEmpty())
            assertTrue(failed.render.taskDayKeys.isEmpty())
            model.onIntent(CalendarIntent.Retry)
            val recovered = awaitMatching { it.loadState != CalendarLoadState.LOADING }
            assertEquals(CalendarLoadState.READY, recovered.loadState)
            assertEquals(CalendarViewPreference.YEAR, recovered.render.viewPreference)
            assertTrue(recovered.render.taskDayKeys.isEmpty())
            model.onIntent(CalendarIntent.Viewport(CalendarPages(reimagined = true)))
            assertEquals(setOf(dayKey(start) + 1), awaitItem().render.taskDayKeys)
            model.onIntent(CalendarIntent.Viewport(CalendarPages(year = YEAR_PAGER_CENTRE - 1)))
            assertEquals(setOf(dayKey(start)), awaitItem().render.taskDayKeys)
            assertEquals(2, subscriptions)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun failedYearSwitchDropsMonthRowsAndRetryRestoresOnlyOccupancy() = runTest(dispatcher) {
        val start = startOfDayLocalMillis(2026, 5, 4)
        val tasks = FakeTaskRepository(listOf(testTask(id = "month-row", deadline = start)))
        var reads = 0
        val repository = object : TaskRepository by tasks {
            override fun observeCalendarSpans() = flow {
                if (++reads == 1) error("Injected occupancy failure")
                emit(tasks.observeCalendarSpans().first())
            }
        }
        val model = calendarViewModel(
            taskRepository = repository,
            settingsRepository = FakeAppSettingsRepository(mapOf("calendar_view_preference" to CalendarViewPreference.MONTH.name)),
            localDaySignal = LocalDaySignal(currentDate = { LocalDate(2026, 5, 4) }),
        )
        try {
            model.state.test {
                val month = awaitMatching { it.loadState == CalendarLoadState.READY }.render
                assertEquals(CalendarViewPreference.MONTH, month.viewPreference)
                assertEquals(setOf(dayKey(start)), month.taskDayKeys)
                assertEquals("month-row", month.selectedDayProjection.rows.single().task.id)

                assertTrue(model.onIntent(CalendarIntent.SaveView(CalendarViewPreference.YEAR)).await())
                val failed = awaitMatching { it.loadState != CalendarLoadState.LOADING }
                assertEquals(CalendarLoadState.ERROR, failed.loadState)
                assertEquals(CalendarViewPreference.YEAR, failed.render.viewPreference)
                assertTrue(failed.render.calendarDaysByDay.isEmpty())
                assertTrue(failed.render.selectedDayProjection.rows.isEmpty())
                assertTrue(failed.render.taskDayKeys.isEmpty())

                model.onIntent(CalendarIntent.Retry)
                val recovered = awaitMatching { it.loadState != CalendarLoadState.LOADING }
                assertEquals(CalendarLoadState.READY, recovered.loadState)
                assertEquals(CalendarViewPreference.YEAR, recovered.render.viewPreference)
                assertEquals(setOf(dayKey(start)), recovered.render.taskDayKeys)
                assertTrue(recovered.render.calendarDaysByDay.isEmpty())
                assertEquals(2, reads)
                cancelAndIgnoreRemainingEvents()
            }
        } finally {
            model.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun firstModeSwitchRenderIsCoherentAndYearDoesNoFormatting() = runTest(dispatcher) {
        val dayStart = startOfDayLocalMillis(2026, 5, 4)
        val dayKey = dayKey(dayStart)
        val formatter = CountingCalendarFormatter()
        val settings = FakeAppSettingsRepository(
            mapOf("calendar_view_preference" to CalendarViewPreference.YEAR.name),
        )
        val releaseRows = CompletableDeferred<Unit>()
        val tasks = FakeTaskRepository(listOf(testTask(id = "task", deadline = dayStart)))
        val repository = object : TaskRepository by tasks {
            override fun observeCalendarTasks() = flow {
                releaseRows.await()
                emit(tasks.observeCalendarTasks().first())
            }
        }
        val viewModel = calendarViewModel(
            taskRepository = repository,
            settingsRepository = settings,
            localDaySignal = LocalDaySignal(currentDate = { LocalDate(2026, 5, 4) }),
            formatter = formatter,
        )

        viewModel.state.test {
            val initial = awaitMatching { it.loadState != CalendarLoadState.LOADING }
            assertEquals(CalendarLoadState.READY, initial.loadState)
            val year = initial.render
            assertEquals(CalendarViewPreference.YEAR, year.viewPreference)
            assertEquals(setOf(dayKey), year.taskDayKeys)
            assertTrue(year.calendarDaysByDay.isEmpty())
            assertTrue(year.timelineHourLabels.isEmpty())
            assertEquals(0, formatter.nonHourFormatCalls)
            assertEquals(0, formatter.hourFormatCalls)

            settings.setValue("calendar_view_preference", CalendarViewPreference.DAY.name)
            runCurrent()

            val loading = awaitItem()
            assertEquals(CalendarLoadState.LOADING, loading.loadState)
            assertEquals(CalendarViewPreference.DAY, loading.render.viewPreference)
            assertTrue(loading.render.taskDayKeys.isEmpty())
            assertTrue(loading.render.calendarDaysByDay.isEmpty())
            releaseRows.complete(Unit)
            val ready = awaitItem()
            assertEquals(CalendarLoadState.READY, ready.loadState)
            val day = ready.render
            assertEquals(CalendarViewPreference.DAY, day.viewPreference)
            assertEquals(LocalDate(2026, 5, 4), day.today)
            assertEquals(setOf(dayKey), day.taskDayKeys)
            assertEquals("task", day.calendarDaysByDay.getValue(dayKey).rows.single().task.id)
            assertTrue(day.calendarDaysByDay.getValue(dayKey).isToday)
            assertEquals(24, day.timelineHourLabels.size)
            assertTrue(formatter.nonHourFormatCalls > 0)
            assertEquals(24, formatter.hourFormatCalls)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun continuedAndRapidRolloversEmitOnlyCoherentRelevantSnapshots() = runTest(dispatcher) {
        var currentDay = LocalDate(2026, 5, 4)
        val localDaySignal = LocalDaySignal(currentDate = { currentDay })
        val countdown = testCountdown(
            id = "daily",
            targetDate = startOfDayLocalMillis(2026, 5, 4),
        ).copy(recurrenceType = RecurrenceType.DAILY)
        val viewModel = calendarViewModel(
            countdownRepository = FakeCountdownRepository(listOf(countdown)),
            settingsRepository = FakeAppSettingsRepository(
                mapOf("calendar_view_preference" to CalendarViewPreference.DAY.name),
            ),
            localDaySignal = localDaySignal,
        )

        viewModel.state.map { it.render }.test {
            val initial = awaitMatching { render ->
                render.today == currentDay && render.hasOnlyCountdownOn(currentDay)
            }
            assertCoherentDailyCountdown(initial, currentDay)

            currentDay = LocalDate(2026, 5, 5)
            localDaySignal.refresh()
            runCurrent()

            val rolled = awaitItem()
            assertCoherentDailyCountdown(rolled, currentDay)

            currentDay = LocalDate(2026, 5, 6)
            localDaySignal.refresh()
            currentDay = LocalDate(2026, 5, 7)
            localDaySignal.refresh()
            runCurrent()

            val rapid = awaitItem()
            assertCoherentDailyCountdown(rapid, LocalDate(2026, 5, 7))
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun subscriptionRestartRefreshesTheFirstNewDaySnapshotCoherently() = runTest(dispatcher) {
        var currentDay = LocalDate(2026, 5, 4)
        val localDaySignal = LocalDaySignal(currentDate = { currentDay })
        val countdown = testCountdown(
            id = "daily",
            targetDate = startOfDayLocalMillis(2026, 5, 4),
        ).copy(recurrenceType = RecurrenceType.DAILY)
        val viewModel = calendarViewModel(
            countdownRepository = FakeCountdownRepository(listOf(countdown)),
            settingsRepository = FakeAppSettingsRepository(
                mapOf("calendar_view_preference" to CalendarViewPreference.DAY.name),
            ),
            localDaySignal = localDaySignal,
        )

        viewModel.state.map { it.render }.test {
            val initial = awaitMatching { render -> render.hasOnlyCountdownOn(currentDay) }
            assertCoherentDailyCountdown(initial, currentDay)
            cancelAndIgnoreRemainingEvents()
        }
        advanceTimeBy(5_001)
        runCurrent()

        currentDay = LocalDate(2026, 5, 5)
        localDaySignal.refresh()

        viewModel.state.map { it.render }.test {
            val retained = awaitItem()
            assertCoherentDailyCountdown(retained, LocalDate(2026, 5, 4))
            runCurrent()

            val refreshed = awaitItem()
            assertCoherentDailyCountdown(refreshed, currentDay)
            cancelAndIgnoreRemainingEvents()
        }
    }

    private fun calendarViewModel(
        taskRepository: TaskRepository = FakeTaskRepository(),
        categoryRepository: CategoryRepository = FakeCategoryRepository(),
        countdownRepository: FakeCountdownRepository = FakeCountdownRepository(),
        settingsRepository: FakeAppSettingsRepository,
        localDaySignal: LocalDaySignal,
        formatter: DateTimeTextFormatter = CountingCalendarFormatter(),
    ): CalendarViewModel = CalendarViewModel(
        observeTasksByDay = ObserveTasksByDayUseCase(taskRepository),
        observeAllCountdowns = ObserveAllCountdownsUseCase(countdownRepository),
        observeAllCategories = ObserveAllCategoriesUseCase(categoryRepository),
        toggleTaskCompleteAction = ToggleTaskCompleteAction(
            taskRepository,
            ScheduleTaskRemindersAction(NotificationScheduler(), taskRepository),
        ),
        observeCalendarViewPreference = ObserveCalendarViewPreferenceUseCase(settingsRepository),
        saveCalendarViewPreference = SaveCalendarViewPreferenceAction(settingsRepository),
        observeCalendarListDisplayModePreference =
            ObserveCalendarListDisplayModePreferenceUseCase(settingsRepository),
        saveCalendarListDisplayModePreference =
            SaveCalendarListDisplayModePreferenceAction(settingsRepository),
        localDaySignal = localDaySignal,
        ioDispatcher = dispatcher,
        projectionDispatcher = dispatcher,
        dateTimeFormatter = formatter,
    )

    private fun CalendarRenderState.hasOnlyCountdownOn(date: LocalDate): Boolean {
        val key = dayKey(startOfDayLocalMillis(date.year, date.monthNumber, date.dayOfMonth))
        return calendarDaysByDay[key]?.rows?.singleOrNull()?.task?.id == "countdown_daily" &&
            calendarDaysByDay.values.sumOf { it.rows.size } == 1
    }

    private fun assertCoherentDailyCountdown(render: CalendarRenderState, date: LocalDate) {
        val key = dayKey(startOfDayLocalMillis(date.year, date.monthNumber, date.dayOfMonth))
        assertEquals(CalendarViewPreference.DAY, render.viewPreference)
        assertEquals(date, render.today)
        assertEquals(setOf(key), render.taskDayKeys)
        assertEquals(setOf(key), render.calendarDaysByDay.keys)
        assertEquals("countdown_daily", render.calendarDaysByDay.getValue(key).rows.single().task.id)
        assertTrue(render.calendarDaysByDay.getValue(key).isToday)
        assertFalse(render.timelineHourLabels.isEmpty())
    }

    private suspend fun <T> ReceiveTurbine<T>.awaitMatching(predicate: (T) -> Boolean): T {
        repeat(10) {
            val item = awaitItem()
            if (predicate(item)) return item
        }
        error("No matching calendar render state emitted")
    }
}
