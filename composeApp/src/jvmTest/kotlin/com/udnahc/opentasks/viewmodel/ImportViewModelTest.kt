package com.udnahc.opentasks.viewmodel

import com.udnahc.opentasks.ui.util.FileImportResult
import com.udnahc.opentasks.ui.util.ImportedFile
import com.udnahc.opentasks.data.calendar.CalendarPermissionStatus
import com.udnahc.opentasks.data.calendar.CalendarProvider
import com.udnahc.opentasks.data.model.CalendarEvent
import com.udnahc.opentasks.data.notification.NotificationScheduler
import com.udnahc.opentasks.domain.action.tag.AddTagAction
import com.udnahc.opentasks.domain.action.task.ImportCalendarEventsAction
import com.udnahc.opentasks.domain.action.task.ImportCsvTasksAction
import com.udnahc.opentasks.domain.action.task.ScheduleTaskRemindersAction
import com.udnahc.opentasks.domain.usecase.settings.CheckCalendarPermissionUseCase
import com.udnahc.opentasks.domain.usecase.task.FetchCalendarEventsUseCase
import com.udnahc.opentasks.domain.usecase.task.ParseCsvUseCase
import com.udnahc.opentasks.domain.usecase.task.ParseIcsUseCase
import com.udnahc.opentasks.testutil.FakeCategoryRepository
import com.udnahc.opentasks.testutil.FakeTagRepository
import com.udnahc.opentasks.testutil.FakeTaskRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class ImportViewModelTest : MainDispatcherRule() {
    @Test
    fun csvImportViewModelImportsRowsAndResetsState() = runTest(dispatcher) {
        val taskRepository = FakeTaskRepository()
        val categoryRepository = FakeCategoryRepository()
        val viewModel = ImportCsvViewModel(
            parseCsv = ParseCsvUseCase(),
            importAction = ImportCsvTasksAction(
                taskRepository = taskRepository,
                categoryRepository = categoryRepository,
                scheduleTaskRemindersAction = ScheduleTaskRemindersAction(NotificationScheduler(), taskRepository),
            ),
            ioDispatcher = dispatcher,
        )

        viewModel.onIntent(ImportCsvIntent.FileResult(FileImportResult.Selected(ImportedFile("tasks.csv", csvWithSingleTask()))))
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertEquals(false, state.isLoading)
        assertEquals(1, state.importedCount)
        assertNull(state.error)
        assertEquals("tasks.csv", state.fileName)
        assertEquals("Imported task", taskRepository.inserted.single().title)
        assertEquals("Projects", categoryRepository.inserted.single().name)

        viewModel.onIntent(ImportCsvIntent.Dismiss(state.copy()))
        assertEquals(state, viewModel.uiState.value)
        viewModel.onIntent(ImportCsvIntent.Dismiss(state))
        assertEquals(ImportCsvUiState(), viewModel.uiState.value)
    }

    @Test
    fun csvImportViewModelReportsEmptyFile() = runTest(dispatcher) {
        val taskRepository = FakeTaskRepository()
        val viewModel = ImportCsvViewModel(
            parseCsv = ParseCsvUseCase(),
            importAction = ImportCsvTasksAction(
                taskRepository = taskRepository,
                categoryRepository = FakeCategoryRepository(),
                scheduleTaskRemindersAction = ScheduleTaskRemindersAction(NotificationScheduler(), taskRepository),
            ),
            ioDispatcher = dispatcher,
        )

        viewModel.onIntent(ImportCsvIntent.FileResult(FileImportResult.Selected(ImportedFile("empty.csv", "Title,Due Date\n"))))
        advanceUntilIdle()

        assertEquals(ImportErrorType.EMPTY_CSV_FILE, viewModel.uiState.value.error?.type)
        assertTrue(taskRepository.inserted.isEmpty())
    }

    @Test
    fun csvImportDoubleTapStartsOneImport() = runTest(dispatcher) {
        val taskRepository = FakeTaskRepository()
        val viewModel = ImportCsvViewModel(
            parseCsv = ParseCsvUseCase(),
            importAction = ImportCsvTasksAction(
                taskRepository = taskRepository,
                categoryRepository = FakeCategoryRepository(),
                scheduleTaskRemindersAction = ScheduleTaskRemindersAction(NotificationScheduler(), taskRepository),
            ),
            ioDispatcher = dispatcher,
        )

        viewModel.onIntent(ImportCsvIntent.FileResult(FileImportResult.Selected(ImportedFile("tasks.csv", csvWithSingleTask()))))
        viewModel.onIntent(ImportCsvIntent.FileResult(FileImportResult.Selected(ImportedFile("tasks.csv", csvWithSingleTask()))))
        advanceUntilIdle()

        assertEquals(1, taskRepository.inserted.size)
        assertEquals(1, viewModel.uiState.value.importedCount)
    }

    @Test
    fun csvImportUsesDueDateAsTheDeadlineWhenStartDateIsBlank() = runTest(dispatcher) {
        val taskRepository = FakeTaskRepository()
        val viewModel = ImportCsvViewModel(
            parseCsv = ParseCsvUseCase(),
            importAction = ImportCsvTasksAction(
                taskRepository = taskRepository,
                categoryRepository = FakeCategoryRepository(),
                scheduleTaskRemindersAction = ScheduleTaskRemindersAction(NotificationScheduler(), taskRepository),
            ),
            ioDispatcher = dispatcher,
        )

        val file = ImportedFile(
            "due-only.csv",
            """
            Title,Content,List Name,Start Date,Due Date,Is All Day,Priority,Status,Reminder,Repeat,Created Time
            "Due only","","Inbox","","2026-05-04T11:00:00+0000","false","0","0","","","2026-05-01T09:00:00+0000"
            """.trimIndent(),
        )
        viewModel.onIntent(ImportCsvIntent.FileResult(FileImportResult.Selected(file)))
        advanceUntilIdle()

        assertTrue(taskRepository.inserted.single().deadline != null)
        assertNull(taskRepository.inserted.single().endDeadline)
    }

    @Test
    fun icsImportViewModelReportsEmptyFile() = runTest(dispatcher) {
        val taskRepository = FakeTaskRepository()
        val viewModel = ImportIcsViewModel(
            parseIcs = ParseIcsUseCase(),
            importAction = importCalendarEventsAction(taskRepository),
            ioDispatcher = dispatcher,
        )

        viewModel.onIntent(ImportIcsIntent.FileResult(FileImportResult.Selected(ImportedFile("empty.ics", "BEGIN:VCALENDAR\nEND:VCALENDAR"))))
        advanceUntilIdle()

        assertEquals(ImportErrorType.EMPTY_ICS_FILE, viewModel.uiState.value.error?.type)
        assertTrue(taskRepository.inserted.isEmpty())
    }

    @Test
    fun icsImportIgnoresCancelledDuplicateAndStaleResults() = runTest(dispatcher) {
        val tasks = FakeTaskRepository()
        val model = ImportIcsViewModel(
            parseIcs = ParseIcsUseCase(),
            importAction = importCalendarEventsAction(tasks),
            ioDispatcher = dispatcher,
        )
        model.onIntent(ImportIcsIntent.FileResult(FileImportResult.Cancelled))
        assertEquals(ImportIcsUiState(), model.uiState.value)
        val calendar = """
            BEGIN:VCALENDAR
            VERSION:2.0
            BEGIN:VEVENT
            UID:planning
            SUMMARY:Planning
            DTSTART;VALUE=DATE:20260504
            END:VEVENT
            END:VCALENDAR
        """.trimIndent()
        val selection = ImportIcsIntent.FileResult(FileImportResult.Selected(ImportedFile("planning.ics", calendar)))
        model.onIntent(selection)
        model.onIntent(selection)
        val result = model.uiState.first { !it.isLoading }
        assertEquals(1, result.importedCount)
        assertEquals("Planning", tasks.inserted.single().title)
        model.onIntent(ImportIcsIntent.Dismiss(result.copy()))
        assertEquals(result, model.uiState.value)
        model.onIntent(ImportIcsIntent.Dismiss(result))
        assertEquals(ImportIcsUiState(), model.uiState.value)
    }

    @Test
    fun calendarImportViewModelUsesCalendarMonthBoundsAndPermissionState() = runTest(dispatcher) {
        val timeZone = TimeZone.currentSystemDefault()
        val nowUtc = LocalDateTime(2026, 3, 31, 10, 30)
            .toInstant(timeZone)
            .toEpochMilliseconds()
        val provider = FakeCalendarProvider(
            events = listOf(
                CalendarEvent(
                    externalId = "event",
                    title = "Planning",
                    description = "",
                    startTimeUtcMillis = nowUtc,
                    endTimeUtcMillis = null,
                    calendarName = "Work",
                    isAllDay = false,
                )
            )
        )
        val taskRepository = FakeTaskRepository()
        val viewModel = ImportCalendarViewModel(
            fetchCalendarEvents = FetchCalendarEventsUseCase(provider),
            checkCalendarPermission = CheckCalendarPermissionUseCase(provider),
            importAction = importCalendarEventsAction(taskRepository),
            ioDispatcher = dispatcher,
            nowUtcMillisProvider = { nowUtc },
        )

        viewModel.onIntent(ImportCalendarIntent.CheckPermission)
        viewModel.onIntent(ImportCalendarIntent.PermissionResult(false))
        advanceUntilIdle()
        assertEquals(CalendarPermissionStatus.DENIED, viewModel.uiState.value.permissionStatus)
        viewModel.onIntent(ImportCalendarIntent.CheckPermission)
        advanceUntilIdle()
        assertEquals(CalendarPermissionStatus.GRANTED, viewModel.uiState.value.permissionStatus)

        viewModel.onIntent(ImportCalendarIntent.RangeValue(250))
        viewModel.onIntent(ImportCalendarIntent.RangeUnit(ImportRangeUnit.MONTHS))
        assertEquals(99, viewModel.uiState.value.rangeValue)
        viewModel.onIntent(ImportCalendarIntent.RangeValue(1))
        viewModel.onIntent(ImportCalendarIntent.ImportEvents)
        viewModel.onIntent(ImportCalendarIntent.ImportEvents)
        // Resource loading can suspend outside the virtual test dispatcher.
        val result = viewModel.uiState.first { it.importedCount != null || it.error != null }

        val startLocal = Instant.fromEpochMilliseconds(provider.lastStartUtcMillis ?: 0L)
            .toLocalDateTime(timeZone)
        val endLocal = Instant.fromEpochMilliseconds(provider.lastEndUtcMillis ?: 0L)
            .toLocalDateTime(timeZone)
        assertEquals(LocalDateTime(2026, 2, 28, 10, 30), startLocal)
        assertEquals(LocalDateTime(2026, 4, 30, 10, 30), endLocal)
        assertNull(result.error)
        assertEquals(1, result.importedCount)
        assertEquals("Planning", taskRepository.inserted.single().title)
        viewModel.onIntent(ImportCalendarIntent.Dismiss(result))
        assertEquals(ImportCalendarUiState(permissionStatus = CalendarPermissionStatus.GRANTED), viewModel.uiState.value)
    }

    @Test
    fun importCalendarViewModelRejectsBlankZeroAndOverflowRangeAndImportsValidValue() = runTest(dispatcher) {
        var fetchCalls = 0
        val provider = object : CalendarProvider {
            override fun isAvailable(): Boolean = true
            override suspend fun checkPermission(): CalendarPermissionStatus = CalendarPermissionStatus.GRANTED
            override suspend fun requestPermission(): CalendarPermissionStatus = CalendarPermissionStatus.GRANTED
            override suspend fun fetchEvents(startUtcMillis: Long, endUtcMillis: Long): List<CalendarEvent> {
                fetchCalls++
                return emptyList()
            }
        }
        val vm = ImportCalendarViewModel(
            fetchCalendarEvents = FetchCalendarEventsUseCase(provider),
            checkCalendarPermission = CheckCalendarPermissionUseCase(provider),
            importAction = importCalendarEventsAction(FakeTaskRepository()),
            ioDispatcher = dispatcher,
        )

        for (invalid in listOf("", "0", "99999999999999", "100")) {
            vm.onIntent(ImportCalendarIntent.RangeText(invalid))
            assertFalse(vm.uiState.value.isRangeValid, "Expected '$invalid' to be invalid")
            vm.onIntent(ImportCalendarIntent.ImportEvents)
            runCurrent()
            assertEquals(0, fetchCalls)
        }

        vm.onIntent(ImportCalendarIntent.RangeUnit(ImportRangeUnit.WEEKS))
        vm.onIntent(ImportCalendarIntent.RangeText("3"))
        assertTrue(vm.uiState.value.isRangeValid)
        assertEquals(3, vm.uiState.value.parsedRangeValue)
        vm.onIntent(ImportCalendarIntent.ImportEvents)
        advanceUntilIdle()
        assertEquals(1, fetchCalls)
        assertEquals(0, vm.uiState.value.importedCount)
    }

    private fun importCalendarEventsAction(taskRepository: FakeTaskRepository): ImportCalendarEventsAction {
        val tagRepository = FakeTagRepository()
        return ImportCalendarEventsAction(
            taskRepository = taskRepository,
            categoryRepository = FakeCategoryRepository(),
            tagRepository = tagRepository,
            addTagAction = AddTagAction(tagRepository),
            scheduleTaskRemindersAction = ScheduleTaskRemindersAction(NotificationScheduler(), taskRepository),
        )
    }

    private fun csvWithSingleTask(): String =
        """
        Title,Content,List Name,Start Date,Due Date,Is All Day,Priority,Status,Reminder,Repeat,Created Time
        "Imported task","Body","Projects","2026-05-04T10:00:00+0000","2026-05-04T11:00:00+0000","false","5","0","-PT30M","FREQ=WEEKLY","2026-05-01T09:00:00+0000"
        """.trimIndent()
}

private class FakeCalendarProvider(
    private val events: List<CalendarEvent> = emptyList(),
    private val permissionStatus: CalendarPermissionStatus = CalendarPermissionStatus.GRANTED,
) : CalendarProvider {
    var lastStartUtcMillis: Long? = null
    var lastEndUtcMillis: Long? = null

    override fun isAvailable(): Boolean = true
    override suspend fun checkPermission(): CalendarPermissionStatus = permissionStatus
    override suspend fun requestPermission(): CalendarPermissionStatus = permissionStatus

    override suspend fun fetchEvents(startUtcMillis: Long, endUtcMillis: Long): List<CalendarEvent> {
        lastStartUtcMillis = startUtcMillis
        lastEndUtcMillis = endUtcMillis
        return events
    }
}
