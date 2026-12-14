package com.udnahc.opentasks.viewmodel

import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import app.cash.turbine.test
import app.cash.turbine.ReceiveTurbine
import app.cash.turbine.expectNoEvents
import com.udnahc.opentasks.NotificationDeepLinkEvent
import com.udnahc.opentasks.data.auth.AccountBoundaryExecutor
import com.udnahc.opentasks.data.auth.AccountBoundaryGuard
import com.udnahc.opentasks.data.auth.AccountSessionFreshness
import com.udnahc.opentasks.data.auth.AccountSessionState
import com.udnahc.opentasks.data.auth.AuthenticatedAccount
import com.udnahc.opentasks.data.auth.CacheBinding
import com.udnahc.opentasks.data.auth.CacheMode
import com.udnahc.opentasks.data.auth.FakeAccountRepository
import com.udnahc.opentasks.data.auth.MutexAccountMutationGate
import com.udnahc.opentasks.data.auth.WidgetFakeAccountStateStore
import com.udnahc.opentasks.data.extensions.MILLIS_PER_HOUR
import com.udnahc.opentasks.data.extensions.dayKey
import com.udnahc.opentasks.data.extensions.localToUtc
import com.udnahc.opentasks.data.extensions.startOfDayLocalMillis
import com.udnahc.opentasks.data.model.CalendarListDisplayModePreference
import com.udnahc.opentasks.data.model.CalendarViewPreference
import com.udnahc.opentasks.data.model.Category
import com.udnahc.opentasks.data.model.CountingMode
import com.udnahc.opentasks.data.model.CountdownType
import com.udnahc.opentasks.data.model.RecurrenceType
import com.udnahc.opentasks.data.model.SmartListVisibility
import com.udnahc.opentasks.data.model.TaskListFilter
import com.udnahc.opentasks.data.model.TaskCategory
import com.udnahc.opentasks.data.model.TaskPriority
import com.udnahc.opentasks.data.model.TaskSortOption
import com.udnahc.opentasks.data.model.TaskStatus
import com.udnahc.opentasks.data.notification.AllDayNotificationDismissalStore
import com.udnahc.opentasks.data.notification.NotificationScheduler
import com.udnahc.opentasks.data.notification.ReminderIdentity
import com.udnahc.opentasks.data.repository.CategoryRepository
import com.udnahc.opentasks.domain.action.category.AddCategoryAction
import com.udnahc.opentasks.data.notification.ReminderKind
import com.udnahc.opentasks.domain.action.countdown.AddCountdownAction
import com.udnahc.opentasks.domain.action.countdown.DeleteCountdownAction
import com.udnahc.opentasks.domain.action.countdown.ScheduleCountdownRemindersAction
import com.udnahc.opentasks.domain.action.countdown.UpdateCountdownAction
import com.udnahc.opentasks.domain.action.note.AddNoteAction
import com.udnahc.opentasks.domain.action.note.DeleteNoteAction
import com.udnahc.opentasks.domain.action.note.UpdateNoteAction
import com.udnahc.opentasks.domain.action.settings.SaveCalendarListDisplayModePreferenceAction
import com.udnahc.opentasks.domain.action.settings.SaveCalendarViewPreferenceAction
import com.udnahc.opentasks.domain.action.settings.SaveTaskListViewModeAction
import com.udnahc.opentasks.domain.action.settings.SaveTaskSortOptionAction
import com.udnahc.opentasks.domain.action.settings.TriggerSyncAction
import com.udnahc.opentasks.domain.action.tag.AddTagAction
import com.udnahc.opentasks.domain.action.task.ImportCalendarEventsAction
import com.udnahc.opentasks.domain.action.task.ScheduleTaskRemindersAction
import com.udnahc.opentasks.domain.action.task.DismissTaskNotificationAction
import com.udnahc.opentasks.domain.action.task.MarkTaskNotificationDoneAction
import com.udnahc.opentasks.domain.action.task.ToggleTaskCompleteAction
import com.udnahc.opentasks.domain.action.task.UpdateTaskAction
import com.udnahc.opentasks.domain.action.task.ToggleTaskStarredAction
import com.udnahc.opentasks.domain.action.task.UpdateTaskStatusAction
import com.udnahc.opentasks.domain.time.LocalDaySignal
import com.udnahc.opentasks.domain.usecase.category.ObserveAllCategoriesUseCase
import com.udnahc.opentasks.domain.usecase.attachment.ObserveTaskImageSummariesUseCase
import com.udnahc.opentasks.domain.usecase.countdown.ObserveAllCountdownsUseCase
import com.udnahc.opentasks.domain.usecase.countdown.ObserveCountdownByIdUseCase
import com.udnahc.opentasks.domain.usecase.note.ObserveAllNotesUseCase
import com.udnahc.opentasks.domain.usecase.note.ObserveNoteByIdUseCase
import com.udnahc.opentasks.domain.usecase.settings.ObserveCalendarListDisplayModePreferenceUseCase
import com.udnahc.opentasks.domain.usecase.settings.ObserveCalendarViewPreferenceUseCase
import com.udnahc.opentasks.domain.usecase.settings.ObserveTaskListViewModeUseCase
import com.udnahc.opentasks.domain.usecase.settings.ObserveTaskSortOptionUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveTaskByIdUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveTaskOverviewCountsUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveTasksByDayUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveTasksForFilterUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveTasksByPriorityUseCase
import com.udnahc.opentasks.domain.usecase.task.TaskDueTextProvider
import com.udnahc.opentasks.data.sync.testSyncService
import com.udnahc.opentasks.domain.usecase.task.ParseIcsUseCase
import com.udnahc.opentasks.testutil.FakeAppSettingsRepository
import com.udnahc.opentasks.testutil.FakeAttachmentRepository
import com.udnahc.opentasks.testutil.FakeCategoryRepository
import com.udnahc.opentasks.testutil.FakeCountdownRepository
import com.udnahc.opentasks.testutil.FakeNoteRepository
import com.udnahc.opentasks.testutil.FakeTaskRepository
import com.udnahc.opentasks.testutil.FakeTagRepository
import com.udnahc.opentasks.testutil.testCategory
import com.udnahc.opentasks.testutil.testCountdown
import com.udnahc.opentasks.testutil.testNote
import com.udnahc.opentasks.testutil.testTask
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.setMain
import kotlinx.datetime.LocalDate
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
open class MainDispatcherRule(
    val dispatcher: TestDispatcher = StandardTestDispatcher(),
) {
    @BeforeTest
    fun setUpMainDispatcher() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterTest
    fun resetMainDispatcher() {
        Dispatchers.resetMain()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class SharedViewModelTest : MainDispatcherRule() {
    private val dayStart = startOfDayLocalMillis(2026, 5, 4)

    @Test
    fun overviewNewListReportsRejectionAndOnlyAcknowledgesOneCommittedRetry() = runTest(dispatcher) {
        val stored = FakeCategoryRepository()
        var attempts = 0
        val categories = object : CategoryRepository by stored {
            override suspend fun insert(category: Category): Long {
                if (++attempts == 1) error("Insert rejected")
                return stored.insert(category)
            }
        }
        val vm = TaskOverviewViewModel(
            ObserveTaskOverviewCountsUseCase(FakeTaskRepository(), LocalDaySignal()),
            ObserveAllCategoriesUseCase(categories), AddCategoryAction(categories),
        )
        vm.state.test {
            awaitMatching { it.loadState == EditorLoadState.READY }
            vm.addCategory("Work")
            assertEquals(CategoryCreationState.SAVING, vm.creationState.value)
            runCurrent()
            assertEquals(CategoryCreationState.FAILED, vm.creationState.value)
            assertTrue(stored.inserted.isEmpty())
            vm.addCategory("Work")
            vm.addCategory("Work")
            assertEquals("Work", awaitMatching { it.lists.isNotEmpty() }.lists.single().category.name)
            assertEquals(CategoryCreationState.CREATED, vm.creationState.value)
            assertEquals(2, attempts)
            vm.acknowledgeCreation()
            assertEquals(CategoryCreationState.IDLE, vm.creationState.value)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun completedTodayUsesCompletionTimestampRatherThanDeadlineOrUpdatedTime() = runTest(dispatcher) {
        val yesterday = startOfDayLocalMillis(2026, 5, 3)
        val repository = FakeTaskRepository(
            listOf(
                testTask(id = "completed-now", deadline = yesterday, status = TaskStatus.DONE)
                    .copy(completedAt = dayStart + MILLIS_PER_HOUR, updatedAt = yesterday),
                testTask(id = "completed-before", deadline = dayStart, status = TaskStatus.DONE)
                    .copy(completedAt = yesterday + MILLIS_PER_HOUR, updatedAt = dayStart),
                testTask(id = "legacy-null", deadline = dayStart, status = TaskStatus.DONE)
                    .copy(completedAt = null, updatedAt = dayStart),
            ),
        )
        val useCase = ObserveTasksForFilterUseCase(
            repository,
            LocalDaySignal(currentDate = { LocalDate(2026, 5, 4) }),
        )

        useCase(TaskListFilter.Today).test {
            assertEquals(listOf("completed-now"), awaitItem().map { it.id })
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun calendarViewModelMergesCountdownsAndPersistsCalendarPreferences() = runTest(dispatcher) {
        val taskRepository = FakeTaskRepository(
            listOf(
                testTask(id = "timed", deadline = dayStart + 9 * MILLIS_PER_HOUR),
                testTask(id = "all-day", deadline = dayStart, isAllDay = true),
            )
        )
        val countdownRepository = FakeCountdownRepository(
            listOf(testCountdown(id = "birthday", title = "Birthday", targetDate = dayStart, countdownType = CountdownType.BIRTHDAY))
        )
        val settingsRepository = FakeAppSettingsRepository()
        val viewModel = CalendarViewModel(
            observeTasksByDay = ObserveTasksByDayUseCase(taskRepository),
            observeAllCountdowns = ObserveAllCountdownsUseCase(countdownRepository),
            observeAllCategories = ObserveAllCategoriesUseCase(FakeCategoryRepository(listOf(testCategory(id = "cat", name = "Personal")))),
            toggleTaskCompleteAction = ToggleTaskCompleteAction(taskRepository, ScheduleTaskRemindersAction(NotificationScheduler(), taskRepository)),
            observeCalendarViewPreference = ObserveCalendarViewPreferenceUseCase(settingsRepository),
            saveCalendarViewPreference = SaveCalendarViewPreferenceAction(settingsRepository),
            observeCalendarListDisplayModePreference = ObserveCalendarListDisplayModePreferenceUseCase(settingsRepository),
            saveCalendarListDisplayModePreference = SaveCalendarListDisplayModePreferenceAction(settingsRepository),
            localDaySignal = LocalDaySignal(),
            ioDispatcher = dispatcher,
            projectionDispatcher = dispatcher,
        )

        viewModel.calendarRenderState.test {
            val rows = awaitMatching { state ->
                state.calendarDaysByDay[dayKey(dayStart)]?.rows?.size == 3
            }.calendarDaysByDay.getValue(dayKey(dayStart)).rows
            assertEquals(listOf("all-day", "countdown_birthday", "timed"), rows.map { it.task.id })
            cancelAndIgnoreRemainingEvents()
        }

        viewModel.saveCalendarViewPreference(CalendarViewPreference.LIST).await()
        viewModel.selectListDay(dayStart)
        viewModel.calendarRenderState.map { state -> state.selectedDayProjection.rows.map { it.task } }.test {
            assertEquals(
                listOf("all-day", "countdown_birthday", "timed"),
                awaitMatching { it.isNotEmpty() }.map { it.id },
            )
            cancelAndIgnoreRemainingEvents()
        }

        viewModel.saveCalendarViewPreference(CalendarViewPreference.DAY)
        viewModel.saveCalendarListDisplayModePreference(CalendarListDisplayModePreference.CARD)
        advanceUntilIdle()

        assertEquals(CalendarViewPreference.DAY.name, settingsRepository.getValue("calendar_view_preference"))
        assertEquals(CalendarListDisplayModePreference.CARD.name, settingsRepository.getValue("calendar_list_display_mode_preference"))
    }

    @Test
    fun calendarViewModelRetainsUnchangedDayProjectionIdentity() = runTest(dispatcher) {
        val unchanged = testTask(id = "unchanged", deadline = dayStart)
        val changed = testTask(id = "changed", deadline = dayStart + 24 * MILLIS_PER_HOUR)
        val taskRepository = FakeTaskRepository(listOf(unchanged, changed))
        val countdownRepository = FakeCountdownRepository()
        val settingsRepository = FakeAppSettingsRepository()
        val viewModel = CalendarViewModel(
            observeTasksByDay = ObserveTasksByDayUseCase(taskRepository),
            observeAllCountdowns = ObserveAllCountdownsUseCase(countdownRepository),
            observeAllCategories = ObserveAllCategoriesUseCase(FakeCategoryRepository()),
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
            localDaySignal = LocalDaySignal(),
            ioDispatcher = dispatcher,
            projectionDispatcher = dispatcher,
        )
        val unchangedKey = dayKey(unchanged.deadline ?: dayStart)
        val changedKey = dayKey(changed.deadline ?: dayStart)

        viewModel.calendarRenderState.map { it.calendarDaysByDay }.test {
            val initial = awaitMatching { it.containsKey(unchangedKey) && it.containsKey(changedKey) }
            val unchangedProjection = initial.getValue(unchangedKey)

            taskRepository.replaceTasks(listOf(unchanged, changed.copy(title = "Updated again")))

            val updated = awaitMatching { it[changedKey]?.rows?.singleOrNull()?.task?.title == "Updated again" }
            assertTrue(unchangedProjection === updated.getValue(unchangedKey))
            cancelAndIgnoreRemainingEvents()
        }

    }

    @Test
    fun calendarTaskDayKeysSuppressContentEditsAndTrackMembershipChanges() = runTest(dispatcher) {
        val firstDay = startOfDayLocalMillis(2026, 5, 4)
        val secondDay = startOfDayLocalMillis(2026, 5, 5)
        val thirdDay = startOfDayLocalMillis(2026, 5, 6)
        val fourthDay = startOfDayLocalMillis(2026, 5, 7)
        val first = testTask(id = "day-keys-first", deadline = firstDay)
        val second = testTask(id = "day-keys-second", deadline = secondDay)
        val taskRepository = FakeTaskRepository(listOf(first, second))
        val settingsRepository = FakeAppSettingsRepository()
        val viewModel = CalendarViewModel(
            observeTasksByDay = ObserveTasksByDayUseCase(taskRepository),
            observeAllCountdowns = ObserveAllCountdownsUseCase(FakeCountdownRepository()),
            observeAllCategories = ObserveAllCategoriesUseCase(FakeCategoryRepository()),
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
            localDaySignal = LocalDaySignal(),
            ioDispatcher = dispatcher,
            projectionDispatcher = dispatcher,
        )
        val firstKeys = setOf(dayKey(firstDay), dayKey(secondDay))

        viewModel.saveCalendarViewPreference(CalendarViewPreference.YEAR).await()
        viewModel.calendarRenderState.filter { it.viewPreference == CalendarViewPreference.YEAR }.map { it.taskDayKeys }.test {
            assertEquals(firstKeys, awaitMatching { it == firstKeys })

            taskRepository.replaceTasks(listOf(first.copy(title = "Edited"), second))
            runCurrent()
            expectNoEvents()

            taskRepository.replaceTasks(listOf(first, second.copy(deadline = thirdDay)))
            assertEquals(
                setOf(dayKey(firstDay), dayKey(thirdDay)),
                awaitMatching { it == setOf(dayKey(firstDay), dayKey(thirdDay)) },
            )

            val added = testTask(id = "day-keys-added", deadline = fourthDay)
            taskRepository.replaceTasks(listOf(first, second.copy(deadline = thirdDay), added))
            assertEquals(
                setOf(dayKey(firstDay), dayKey(thirdDay), dayKey(fourthDay)),
                awaitMatching { it == setOf(dayKey(firstDay), dayKey(thirdDay), dayKey(fourthDay)) },
            )

            taskRepository.replaceTasks(listOf(second.copy(deadline = thirdDay), added))
            assertEquals(
                setOf(dayKey(thirdDay), dayKey(fourthDay)),
                awaitMatching { it == setOf(dayKey(thirdDay), dayKey(fourthDay)) },
            )
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun taskListViewModelProjectsSelectedFilterActiveCompletedAndBoardStatus() = runTest(dispatcher) {
        val taskRepository = FakeTaskRepository(
            listOf(
                testTask(id = "todo", title = "B", categoryId = "inbox", status = TaskStatus.TODO, updatedAt = 30),
                testTask(id = "done", title = "A", categoryId = "inbox", status = TaskStatus.DONE, updatedAt = 40),
                testTask(id = "other", categoryId = "other", status = TaskStatus.TODO, updatedAt = 50),
                testTask(id = "starred", categoryId = "inbox", status = TaskStatus.IN_PROGRESS, isStarred = true, priority = TaskPriority.HIGH, updatedAt = 60),
            )
        )
        val settingsRepository = FakeAppSettingsRepository(mapOf("task_list_sort_option" to TaskSortOption.BY_TITLE.name))
        val categoryRepository = FakeCategoryRepository(
            listOf(
                testCategory(id = "inbox", name = "Inbox"),
                testCategory(id = "work", name = "Work"),
                testCategory(id = "personal", name = "Personal"),
            )
        )
        val scheduler = ScheduleTaskRemindersAction(NotificationScheduler(), taskRepository)
        val attachmentRepository = FakeAttachmentRepository()
        val localDaySignal = LocalDaySignal()
        fun viewModelFor(filter: TaskListFilter) = TaskListViewModel(
            filter = filter,
            observeTasksForFilter = ObserveTasksForFilterUseCase(taskRepository, localDaySignal),
            observeAllCategories = ObserveAllCategoriesUseCase(categoryRepository),
            toggleTaskCompleteAction = ToggleTaskCompleteAction(taskRepository, scheduler),
            toggleTaskStarredAction = ToggleTaskStarredAction(taskRepository),
            observeTaskSortOption = ObserveTaskSortOptionUseCase(settingsRepository),
            saveTaskSortOptionAction = SaveTaskSortOptionAction(settingsRepository),
            observeTaskListViewMode = ObserveTaskListViewModeUseCase(settingsRepository),
            saveTaskListViewModeAction = SaveTaskListViewModeAction(settingsRepository),
            updateTaskStatusAction = UpdateTaskStatusAction(taskRepository, scheduler),
            observeTaskImageSummaries = ObserveTaskImageSummariesUseCase(attachmentRepository),
            localDaySignal = localDaySignal,
        )
        val viewModel = viewModelFor(TaskListFilter.Category("inbox"))

        viewModel.categoryName.test {
            assertEquals("Inbox", awaitMatching { it.isNotEmpty() })
            cancelAndIgnoreRemainingEvents()
        }

        viewModel.listProjection.map { it.groupedActiveTasks.flatMap { group -> group.tasks } }.test {
            assertEquals(
                listOf("todo", "starred"),
                awaitMatching { tasks -> tasks.map { it.id } == listOf("todo", "starred") }.map { it.id },
            )
            cancelAndIgnoreRemainingEvents()
        }

        viewModel.listProjection.map { it.completedTasks }.test {
            assertEquals(listOf("done"), awaitMatching { it.isNotEmpty() }.map { it.id })
            cancelAndIgnoreRemainingEvents()
        }

        viewModelFor(TaskListFilter.Starred).tasksForSelectedCategory.test {
            assertEquals(listOf("starred"), awaitMatching { it.map { task -> task.id } == listOf("starred") }.map { it.id })
            cancelAndIgnoreRemainingEvents()
        }

        viewModel.tasksByStatus.test {
            val byStatus = awaitMatching { byStatus ->
                byStatus[TaskStatus.TODO]?.map { it.id } == listOf("todo") &&
                    byStatus[TaskStatus.IN_PROGRESS]?.map { it.id } == listOf("starred") &&
                    byStatus[TaskStatus.DONE]?.map { it.id } == listOf("done")
            }
            assertEquals(listOf("todo"), byStatus.getValue(TaskStatus.TODO).map { it.id })
            assertEquals(listOf("starred"), byStatus.getValue(TaskStatus.IN_PROGRESS).map { it.id })
            assertEquals(listOf("done"), byStatus.getValue(TaskStatus.DONE).map { it.id })
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun taskListDateFilterUpdatesWhenLocalDayChangesWithoutTaskEmission() = runTest(dispatcher) {
        var currentDay = LocalDate(2026, 5, 4)
        val localDaySignal = LocalDaySignal(currentDate = { currentDay })
        val dueOnMayFifth = testTask(
            id = "due-may-fifth",
            categoryId = "inbox",
            deadline = startOfDayLocalMillis(2026, 5, 5),
        )
        val taskRepository = FakeTaskRepository(listOf(dueOnMayFifth))
        val settingsRepository = FakeAppSettingsRepository()
        val scheduler = ScheduleTaskRemindersAction(NotificationScheduler(), taskRepository)
        val viewModel = TaskListViewModel(
            filter = TaskListFilter.Today,
            observeTasksForFilter = ObserveTasksForFilterUseCase(taskRepository, localDaySignal),
            observeAllCategories = ObserveAllCategoriesUseCase(FakeCategoryRepository()),
            toggleTaskCompleteAction = ToggleTaskCompleteAction(taskRepository, scheduler),
            toggleTaskStarredAction = ToggleTaskStarredAction(taskRepository),
            observeTaskSortOption = ObserveTaskSortOptionUseCase(settingsRepository),
            saveTaskSortOptionAction = SaveTaskSortOptionAction(settingsRepository),
            observeTaskListViewMode = ObserveTaskListViewModeUseCase(settingsRepository),
            saveTaskListViewModeAction = SaveTaskListViewModeAction(settingsRepository),
            updateTaskStatusAction = UpdateTaskStatusAction(taskRepository, scheduler),
            observeTaskImageSummaries = ObserveTaskImageSummariesUseCase(FakeAttachmentRepository()),
            localDaySignal = localDaySignal,
        )

        viewModel.tasksForSelectedCategory.test {
            assertEquals(emptyList(), awaitItem())

            currentDay = LocalDate(2026, 5, 5)
            localDaySignal.refresh()

            assertEquals(listOf("due-may-fifth"), awaitMatching { it.isNotEmpty() }.map { it.id })
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun matrixCategoriesUpdateWhenLocalDayChangesWithoutTaskEmission() = runTest(dispatcher) {
        var currentDay = LocalDate(2026, 5, 4)
        val localDaySignal = LocalDaySignal(currentDate = { currentDay })
        val taskRepository = FakeTaskRepository(
            listOf(
                testTask(
                    id = "moves-to-overdue",
                    priority = TaskPriority.HIGH,
                    deadline = startOfDayLocalMillis(2026, 5, 4),
                )
            )
        )
        val scheduler = ScheduleTaskRemindersAction(NotificationScheduler(), taskRepository)
        val viewModel = MatrixViewModel(
            observeTasksByPriority = ObserveTasksByPriorityUseCase(taskRepository),
            observeAllCategories = ObserveAllCategoriesUseCase(FakeCategoryRepository()),
            toggleTaskCompleteAction = ToggleTaskCompleteAction(taskRepository, scheduler),
            toggleTaskStarredAction = ToggleTaskStarredAction(taskRepository),
            updateTaskStatusAction = UpdateTaskStatusAction(taskRepository, scheduler),
            observeTaskImageSummaries = ObserveTaskImageSummariesUseCase(FakeAttachmentRepository()),
            localDaySignal = localDaySignal,
        )

        viewModel.categorizedTasks.test {
            val initial = awaitMatching { groups ->
                groups.firstOrNull { it.category == TaskCategory.TODAY }
                    ?.tasks?.map { it.id } == listOf("moves-to-overdue")
            }
            assertEquals(
                listOf("moves-to-overdue"),
                initial.first { it.category == TaskCategory.TODAY }.tasks.map { it.id },
            )

            currentDay = LocalDate(2026, 5, 5)
            localDaySignal.refresh()

            val updated = awaitMatching { groups ->
                groups.firstOrNull { it.category == TaskCategory.OVERDUE }
                    ?.tasks?.map { it.id } == listOf("moves-to-overdue")
            }
            assertEquals(
                listOf("moves-to-overdue"),
                updated.first { it.category == TaskCategory.OVERDUE }.tasks.map { it.id },
            )
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun matrixUsesOneTaskSourceAndProjectsVisibleTasksDueText() = runTest(dispatcher) {
        val taskRepository = FakeTaskRepository(
            List(7) { index ->
                testTask(
                    id = "task-$index",
                    priority = TaskPriority.HIGH,
                    deadline = dayStart + index * MILLIS_PER_HOUR,
                )
            }
        )
        val dueTextProvider = object : TaskDueTextProvider {
            override suspend fun listDueText(task: com.udnahc.opentasks.data.model.Task): String = "list:${task.id}"

            override suspend fun matrixDueText(task: com.udnahc.opentasks.data.model.Task): String = "matrix:${task.id}"
        }
        val scheduler = ScheduleTaskRemindersAction(NotificationScheduler(), taskRepository)
        val viewModel = MatrixViewModel(
            observeTasksByPriority = ObserveTasksByPriorityUseCase(taskRepository),
            observeAllCategories = ObserveAllCategoriesUseCase(FakeCategoryRepository()),
            toggleTaskCompleteAction = ToggleTaskCompleteAction(taskRepository, scheduler),
            toggleTaskStarredAction = ToggleTaskStarredAction(taskRepository),
            updateTaskStatusAction = UpdateTaskStatusAction(taskRepository, scheduler),
            observeTaskImageSummaries = ObserveTaskImageSummariesUseCase(FakeAttachmentRepository()),
            localDaySignal = LocalDaySignal(),
            taskDueTextProvider = dueTextProvider,
        )

        viewModel.priorityProjections.test {
            val projection = awaitMatching { it[TaskPriority.HIGH]?.tasks?.size == 7 }
            assertEquals(6, projection.getValue(TaskPriority.HIGH).visibleTasks.size)
            assertTrue(projection.getValue(TaskPriority.HIGH).hasMore)
            cancelAndIgnoreRemainingEvents()
        }
        viewModel.taskDueTextById.test {
            assertEquals("matrix:task-0", awaitMatching { it["task-0"] != null }["task-0"])
            cancelAndIgnoreRemainingEvents()
        }
        assertEquals(1, taskRepository.allTasksSubscriptionCount)
    }

    @Test
    fun taskListProjectsLocalizedDueTextForListAndBoardConsumers() = runTest(dispatcher) {
        val task = testTask(id = "dated", categoryId = "inbox", deadline = dayStart)
        val taskRepository = FakeTaskRepository(listOf(task))
        val categoryRepository = FakeCategoryRepository()
        val scheduler = ScheduleTaskRemindersAction(NotificationScheduler(), taskRepository)
        val dueTextProvider = object : TaskDueTextProvider {
            override suspend fun listDueText(task: com.udnahc.opentasks.data.model.Task): String =
                "localized-list:${task.deadline}"

            override suspend fun matrixDueText(task: com.udnahc.opentasks.data.model.Task): String =
                "localized-matrix:${task.deadline}"
        }
        val viewModel = TaskListViewModel(
            filter = TaskListFilter.Category("inbox"),
            observeTasksForFilter = ObserveTasksForFilterUseCase(taskRepository, LocalDaySignal()),
            observeAllCategories = ObserveAllCategoriesUseCase(categoryRepository),
            toggleTaskCompleteAction = ToggleTaskCompleteAction(taskRepository, scheduler),
            toggleTaskStarredAction = ToggleTaskStarredAction(taskRepository),
            observeTaskSortOption = ObserveTaskSortOptionUseCase(FakeAppSettingsRepository()),
            saveTaskSortOptionAction = SaveTaskSortOptionAction(FakeAppSettingsRepository()),
            observeTaskListViewMode = ObserveTaskListViewModeUseCase(FakeAppSettingsRepository()),
            saveTaskListViewModeAction = SaveTaskListViewModeAction(FakeAppSettingsRepository()),
            updateTaskStatusAction = UpdateTaskStatusAction(taskRepository, scheduler),
            observeTaskImageSummaries = ObserveTaskImageSummariesUseCase(FakeAttachmentRepository()),
            localDaySignal = LocalDaySignal(),
            taskDueTextProvider = dueTextProvider,
        )

        viewModel.taskDueTextById.test {
            assertEquals(
                "localized-list:$dayStart",
                awaitMatching { it["dated"] != null }["dated"],
            )
            taskRepository.replaceTasks(listOf(task.copy(deadline = dayStart + MILLIS_PER_HOUR)))
            assertEquals(
                "localized-list:${dayStart + MILLIS_PER_HOUR}",
                awaitMatching { it["dated"] == "localized-list:${dayStart + MILLIS_PER_HOUR}" }["dated"],
            )
            cancelAndIgnoreRemainingEvents()
        }
        viewModel.boardTaskDueTextById.test {
            assertEquals(
                "localized-matrix:${dayStart + MILLIS_PER_HOUR}",
                awaitMatching { it["dated"] != null }["dated"],
            )
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun appRefreshUsesOneConcurrentSyncPass() = runTest(dispatcher) {
        val trigger = TriggerSyncAction(
            testSyncService({ null }),
        )
        val binding = CacheBinding(
            canonicalEndpoint = "test-project",
            serverInstanceId = "test-project",
            accountId = "shared-view-model-account",
            capabilityVersion = 1,
            boundaryEpoch = 1L,
            mode = CacheMode.FIREBASE,
        )
        val accountGate = MutexAccountMutationGate()
        val accountRepository = FakeAccountRepository(
            AccountSessionState.Authenticated(
                account = AuthenticatedAccount("shared-view-model-account"),
                binding = binding,
                freshness = AccountSessionFreshness.ONLINE,
            ),
            accountGate,
        )
        val accountBoundaryExecutor = AccountBoundaryExecutor(
            accountRepository = accountRepository,
            accountBoundaryGuard = AccountBoundaryGuard(WidgetFakeAccountStateStore(binding)),
            mutationGate = accountGate,
        )
        val importTaskRepository = FakeTaskRepository()
        val importTagRepository = FakeTagRepository()
        val gate = CompletableDeferred<Unit>()
        var syncCount = 0
        val viewModel = AppViewModel(
            triggerSyncAction = trigger,
            parseIcsUseCase = ParseIcsUseCase(),
            importCalendarEventsAction = ImportCalendarEventsAction(
                taskRepository = importTaskRepository,
                categoryRepository = FakeCategoryRepository(),
                tagRepository = importTagRepository,
                addTagAction = AddTagAction(importTagRepository),
                scheduleTaskRemindersAction = ScheduleTaskRemindersAction(
                    scheduler = NotificationScheduler(),
                    taskRepository = importTaskRepository,
                ),
                accountBoundaryExecutor = accountBoundaryExecutor,
            ),
            accountBoundaryExecutor = accountBoundaryExecutor,
            syncNow = {
                syncCount += 1
                gate.await()
            },
            ioDispatcher = dispatcher,
        )

        viewModel.triggerSync()
        viewModel.triggerSync()
        runCurrent()

        assertEquals(1, syncCount)
        assertTrue(viewModel.isRefreshing.value)

        gate.complete(Unit)
        advanceUntilIdle()
        assertFalse(viewModel.isRefreshing.value)
    }

    @Test
    fun noteViewModelTracksListSelectionAndRepositoryWrites() = runTest(dispatcher) {
        val noteRepository = FakeNoteRepository(listOf(testNote(id = "one", title = "One")))
        val tasks = FakeTaskRepository()
        val viewModel = NoteViewModel(
            toggleTaskCompleteAction = ToggleTaskCompleteAction(tasks, ScheduleTaskRemindersAction(NotificationScheduler(), tasks)),
            observeAllNotes = ObserveAllNotesUseCase(noteRepository),
            observeNoteById = ObserveNoteByIdUseCase(noteRepository),
            addNoteAction = AddNoteAction(noteRepository),
            updateNoteAction = UpdateNoteAction(noteRepository),
            deleteNoteAction = DeleteNoteAction(noteRepository),
        )

        viewModel.noteListItems.test {
            assertEquals(listOf("one"), awaitMatching { it.isNotEmpty() }.map { it.note.id })
            cancelAndIgnoreRemainingEvents()
        }

        viewModel.selectNote("one")
        viewModel.selectedNoteState.test {
            val ready = awaitMatching { it is NoteSelectionState.Ready } as NoteSelectionState.Ready
            assertEquals("one", ready.note.id)
            cancelAndIgnoreRemainingEvents()
        }

        viewModel.addNote("Two", "Body")
        viewModel.noteListItems.test {
            assertEquals(listOf("One", "Two"), awaitMatching { it.size == 2 }.map { it.note.title })
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun taskNotificationViewModelProjectsNotificationAndMarksDone() = runTest(dispatcher) {
        val deadline = startOfDayLocalMillis(2026, 5, 4) + 9 * MILLIS_PER_HOUR
        val taskRepository = FakeTaskRepository(
            listOf(testTask(id = "notify", title = "Notify me", deadline = deadline))
        )
        val scheduler = ScheduleTaskRemindersAction(NotificationScheduler(), taskRepository)
        val viewModel = TaskNotificationViewModel(
            observeTaskById = ObserveTaskByIdUseCase(taskRepository),
            markTaskNotificationDoneAction = MarkTaskNotificationDoneAction(
                UpdateTaskAction(taskRepository, scheduler),
            ),
            dismissTaskNotificationAction = DismissTaskNotificationAction(
                taskRepository,
                AllDayNotificationDismissalStore(FakeAppSettingsRepository()),
                NotificationScheduler(),
            ),
            ioDispatcher = dispatcher,
        )

        viewModel.setNotificationEvent(
            NotificationDeepLinkEvent(
                eventId = "notify",
                occurrenceDeadlineUtcMillis = localToUtc(deadline),
                notificationAtUtcMillis = localToUtc(deadline),
                semanticKey = ReminderIdentity(
                    eventId = "notify",
                    occurrenceUtcMillis = localToUtc(deadline),
                    kind = ReminderKind.DATE,
                    ordinal = 0,
                ).semanticKey,
                accountId = "account",
                boundaryEpoch = 1L,
            )
        )

        viewModel.uiState.test {
            val ready = awaitMatching { it.task?.id == "notify" }
            assertEquals("Notify me", ready.taskTitle)
            assertEquals(true, ready.notificationTimeText.isNotBlank())
            assertEquals(true, ready.dueText.isNotBlank())

            var completed = false
            viewModel.markDone { completed = true }
            advanceUntilIdle()

            assertEquals(true, completed)
            assertEquals(TaskStatus.DONE, taskRepository.updated.single().status)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun taskNotificationViewModelUsesTaskIdentityWhenOngoingIsNavigationContext() = runTest(dispatcher) {
        val deadline = startOfDayLocalMillis(2026, 5, 4)
        val taskRepository = FakeTaskRepository(
            listOf(testTask(id = "ongoing-notify", title = "All day", deadline = deadline, isAllDay = true))
        )
        val scheduler = ScheduleTaskRemindersAction(NotificationScheduler(), taskRepository)
        val viewModel = TaskNotificationViewModel(
            observeTaskById = ObserveTaskByIdUseCase(taskRepository),
            markTaskNotificationDoneAction = MarkTaskNotificationDoneAction(
                UpdateTaskAction(taskRepository, scheduler),
            ),
            dismissTaskNotificationAction = DismissTaskNotificationAction(
                taskRepository,
                AllDayNotificationDismissalStore(FakeAppSettingsRepository()),
                NotificationScheduler(),
            ),
            ioDispatcher = dispatcher,
        )

        val occurrenceUtc = localToUtc(deadline)
        viewModel.setNotificationEvent(
            NotificationDeepLinkEvent(
                eventId = "ongoing-notify",
                occurrenceDeadlineUtcMillis = occurrenceUtc,
                notificationAtUtcMillis = occurrenceUtc,
                semanticKey = ReminderIdentity(
                    eventId = "ongoing-notify",
                    occurrenceUtcMillis = occurrenceUtc,
                    kind = ReminderKind.ONGOING,
                    ordinal = 0,
                ).semanticKey,
                accountId = "account",
                boundaryEpoch = 1L,
            )
        )

        viewModel.uiState.test {
            awaitMatching { it.task?.id == "ongoing-notify" }
            var dismissed = false
            viewModel.gotIt { dismissed = true }
            advanceUntilIdle()
            assertTrue(dismissed)

            var completed = false
            viewModel.markDone { completed = true }
            advanceUntilIdle()

            assertEquals(true, completed)
            assertEquals(TaskStatus.DONE, taskRepository.updated.single().status)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun taskNotificationViewModelDismissesAnOrdinaryDateSheetEvent() = runTest(dispatcher) {
        val deadline = startOfDayLocalMillis(2026, 5, 4) + 9 * MILLIS_PER_HOUR
        val taskRepository = FakeTaskRepository(
            listOf(testTask(id = "ordinary-sheet", title = "Ordinary", deadline = deadline)),
        )
        val viewModel = TaskNotificationViewModel(
            observeTaskById = ObserveTaskByIdUseCase(taskRepository),
            markTaskNotificationDoneAction = MarkTaskNotificationDoneAction(
                UpdateTaskAction(taskRepository, ScheduleTaskRemindersAction(NotificationScheduler(), taskRepository)),
            ),
            dismissTaskNotificationAction = DismissTaskNotificationAction(
                taskRepository,
                AllDayNotificationDismissalStore(FakeAppSettingsRepository()),
                NotificationScheduler(),
            ),
            ioDispatcher = dispatcher,
        )
        val occurrenceUtc = localToUtc(deadline)
        viewModel.setNotificationEvent(
            NotificationDeepLinkEvent(
                eventId = taskRepository.tasks.single().id,
                occurrenceDeadlineUtcMillis = occurrenceUtc,
                notificationAtUtcMillis = occurrenceUtc,
                semanticKey = ReminderIdentity(
                    eventId = "ordinary-sheet",
                    occurrenceUtcMillis = occurrenceUtc,
                    kind = ReminderKind.DATE,
                    ordinal = 0,
                ).semanticKey,
                accountId = "account",
                boundaryEpoch = 1L,
            ),
        )

        viewModel.uiState.test {
            awaitMatching { it.task?.id == "ordinary-sheet" }
            var dismissed = false
            viewModel.gotIt { dismissed = true }
            advanceUntilIdle()
            assertTrue(dismissed)
            assertFalse(viewModel.uiState.value.hasActionError)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun countdownListVisibilityAndOccurrenceUpdateWhenLocalDayChanges() = runTest(dispatcher) {
        var currentDay = LocalDate(2026, 5, 6)
        val localDaySignal = LocalDaySignal(currentDate = { currentDay })
        val countdown = testCountdown(
            id = "annual",
            targetDate = startOfDayLocalMillis(2025, 5, 10),
        ).copy(
            recurrenceType = RecurrenceType.YEARLY,
            smartListVisibility = SmartListVisibility.THREE_DAYS_EARLY,
        )
        val repository = FakeCountdownRepository(listOf(countdown))
        val viewModel = CountdownViewModel(
            observeAllCountdowns = ObserveAllCountdownsUseCase(repository),
            localDaySignal = localDaySignal,
        )

        viewModel.visibleCountdownItems.test {
            assertEquals(emptyList(), awaitItem())

            currentDay = LocalDate(2026, 5, 7)
            localDaySignal.refresh()

            val visible = awaitMatching { it.singleOrNull()?.countdown?.id == "annual" }
            assertEquals(LocalDate(2026, 5, 10), visible.single().effectiveDate)
            assertEquals(3, visible.single().daysUntil)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun countdownDetailOccurrenceUpdatesWhenLocalDayChanges() = runTest(dispatcher) {
        var currentDay = LocalDate(2026, 5, 15)
        val localDaySignal = LocalDaySignal(currentDate = { currentDay })
        val countdown = testCountdown(
            id = "monthly",
            targetDate = startOfDayLocalMillis(2026, 5, 1),
        ).copy(
            recurrenceType = RecurrenceType.MONTHLY,
            countingMode = CountingMode.COUNT_UP,
        )
        val repository = FakeCountdownRepository(listOf(countdown))
        val scheduler = ScheduleCountdownRemindersAction(NotificationScheduler(), repository)
        val viewModel = CountdownFormViewModel(
            addCountdownAction = AddCountdownAction(repository, scheduler),
            updateCountdownAction = UpdateCountdownAction(repository, scheduler),
            deleteCountdownAction = DeleteCountdownAction(repository, scheduler),
            observeCountdownByIdUseCase = ObserveCountdownByIdUseCase(repository),
            localDaySignal = localDaySignal,
            ioDispatcher = dispatcher,
        )
        viewModel.setCountdownId("monthly")

        viewModel.destinationState.map { (it as? CountdownDestinationState.Ready)?.occurrence }.test {
            val initial = awaitMatching { it?.effectiveDate == LocalDate(2026, 5, 1) }
            assertEquals(-14, initial?.daysUntil)

            currentDay = LocalDate(2026, 6, 2)
            localDaySignal.refresh()

            val updated = awaitMatching { it?.effectiveDate == LocalDate(2026, 6, 1) }
            assertEquals(-1, updated?.daysUntil)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun calendarMovesItsSingleCountdownOccurrenceWhenLocalDayChanges() = runTest(dispatcher) {
        var currentDay = LocalDate(2026, 5, 4)
        val localDaySignal = LocalDaySignal(currentDate = { currentDay })
        val countdown = testCountdown(
            id = "daily",
            targetDate = startOfDayLocalMillis(2026, 5, 4),
        ).copy(recurrenceType = RecurrenceType.DAILY)
        val countdownRepository = FakeCountdownRepository(listOf(countdown))
        val taskRepository = FakeTaskRepository()
        val settingsRepository = FakeAppSettingsRepository()
        val viewModel = CalendarViewModel(
            observeTasksByDay = ObserveTasksByDayUseCase(taskRepository),
            observeAllCountdowns = ObserveAllCountdownsUseCase(countdownRepository),
            observeAllCategories = ObserveAllCategoriesUseCase(FakeCategoryRepository()),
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
        )
        val mayFourth = dayKey(startOfDayLocalMillis(2026, 5, 4))
        val mayFifth = dayKey(startOfDayLocalMillis(2026, 5, 5))

        viewModel.calendarRenderState.test {
            val initial = awaitMatching { it.taskDayKeys == setOf(mayFourth) }
            val firstDay = initial.calendarDaysByDay.getValue(mayFourth)
            assertTrue(firstDay.isToday)
            assertEquals("countdown_daily", firstDay.rows.single().task.id)

            currentDay = LocalDate(2026, 5, 5)
            localDaySignal.refresh()
            val updated = awaitMatching { it.taskDayKeys == setOf(mayFifth) }
            val nextDay = updated.calendarDaysByDay.getValue(mayFifth)
            assertTrue(nextDay.isToday)
            assertEquals("countdown_daily", nextDay.rows.single().task.id)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun countdownViewModelFiltersByCountdownType() = runTest(dispatcher) {
        val countdownRepository = FakeCountdownRepository(
            listOf(
                testCountdown(id = "birthday", countdownType = CountdownType.BIRTHDAY)
                    .copy(smartListVisibility = SmartListVisibility.ALWAYS),
                testCountdown(id = "holiday", countdownType = CountdownType.HOLIDAY)
                    .copy(smartListVisibility = SmartListVisibility.ALWAYS),
            )
        )
        val viewModel = CountdownViewModel(
            observeAllCountdowns = ObserveAllCountdownsUseCase(countdownRepository),
            localDaySignal = LocalDaySignal(),
        )

        viewModel.hasStoredCountdowns.test {
            assertEquals(true, awaitMatching { it })
            cancelAndIgnoreRemainingEvents()
        }
        viewModel.visibleCountdownItems.test {
            assertEquals(
                listOf("birthday", "holiday"),
                awaitMatching { it.size == 2 }.map { it.countdown.id },
            )
            viewModel.selectFilter(CountdownType.BIRTHDAY)
            assertEquals(
                listOf("birthday"),
                awaitMatching { items ->
                    items.map { it.countdown.id } == listOf("birthday")
                }.map { it.countdown.id },
            )
            viewModel.selectFilter(null)
            assertEquals(
                listOf("birthday", "holiday"),
                awaitMatching { it.size == 2 }.map { it.countdown.id },
            )
            cancelAndIgnoreRemainingEvents()
        }
    }

    private suspend fun <T> ReceiveTurbine<T>.awaitMatching(predicate: (T) -> Boolean): T {
        repeat(20) {
            val item = awaitItem()
            if (predicate(item)) return item
        }
        error("No matching item emitted")
    }
}
