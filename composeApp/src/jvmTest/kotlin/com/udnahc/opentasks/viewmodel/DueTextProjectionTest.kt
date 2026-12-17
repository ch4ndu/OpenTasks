package com.udnahc.opentasks.viewmodel

import androidx.lifecycle.viewModelScope
import com.udnahc.opentasks.data.model.TaskListViewMode
import com.udnahc.opentasks.domain.usecase.task.ObserveLinkedTasksUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveActiveTaskIdsUseCase
import com.udnahc.opentasks.testutil.FakeCountdownRepository
import com.udnahc.opentasks.domain.usecase.countdown.ObserveAllCountdownsUseCase
import com.udnahc.opentasks.data.model.SmartListVisibility
import com.udnahc.opentasks.testutil.testCountdown
import com.udnahc.opentasks.domain.usecase.task.ObserveShortlistUseCase
import app.cash.turbine.ReceiveTurbine
import app.cash.turbine.test
import com.udnahc.opentasks.data.auth.*
import com.udnahc.opentasks.data.model.AppConstants
import com.udnahc.opentasks.data.model.TaskCompletion
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.repository.CompletionRepository
import com.udnahc.opentasks.domain.action.task.BulkUpdateTasksAction
import com.udnahc.opentasks.domain.action.task.SetTaskShortlistedAction
import com.udnahc.opentasks.domain.time.DateTimeTextFormatter
import com.udnahc.opentasks.domain.time.EnglishDateTimeFormatter
import com.udnahc.opentasks.domain.usecase.note.ObserveNoteByIdUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveAllTasksUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveCompletionsUseCase
import com.udnahc.opentasks.testutil.FakeNoteRepository
import com.udnahc.opentasks.testutil.testNote
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import com.udnahc.opentasks.data.model.TaskListFilter
import com.udnahc.opentasks.data.model.TaskPriority
import com.udnahc.opentasks.data.model.TaskStatus
import com.udnahc.opentasks.data.notification.NotificationScheduler
import com.udnahc.opentasks.domain.action.settings.SaveTaskListViewModeAction
import com.udnahc.opentasks.domain.action.settings.SaveTaskSortOptionAction
import com.udnahc.opentasks.domain.action.task.ScheduleTaskRemindersAction
import com.udnahc.opentasks.domain.action.task.ToggleTaskCompleteAction
import com.udnahc.opentasks.domain.action.task.ToggleTaskStarredAction
import com.udnahc.opentasks.domain.action.task.UpdateTaskStatusAction
import com.udnahc.opentasks.domain.time.LocalDaySignal
import com.udnahc.opentasks.domain.usecase.attachment.ObserveTaskImageSummariesUseCase
import com.udnahc.opentasks.domain.usecase.category.ObserveAllCategoriesUseCase
import com.udnahc.opentasks.domain.usecase.settings.ObserveTaskListViewModeUseCase
import com.udnahc.opentasks.domain.usecase.settings.ObserveTaskSortOptionUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveTasksByPriorityUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveTasksForFilterUseCase
import com.udnahc.opentasks.domain.usecase.task.TaskDueTextProvider
import com.udnahc.opentasks.domain.usecase.task.TaskDueStyle
import com.udnahc.opentasks.domain.usecase.task.TaskRowProjector
import com.udnahc.opentasks.domain.usecase.task.taskPreviewText
import com.udnahc.opentasks.testutil.FakeAppSettingsRepository
import com.udnahc.opentasks.testutil.FakeAttachmentRepository
import com.udnahc.opentasks.testutil.FakeCategoryRepository
import com.udnahc.opentasks.testutil.FakeTaskRepository
import com.udnahc.opentasks.testutil.testTask
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class DueTextProjectionTest : MainDispatcherRule() {
    private val task = testTask(id = "dated", priority = TaskPriority.HIGH, categoryId = "inbox", deadline = 100L)

    @Test
    fun rowProjectorInvalidatesOnlyChangedInputsAndEvictsRemovedRows() = runTest(dispatcher) {
        val provider = CountingDueTextProvider()
        val parsed = mutableListOf<String>()
        val projector = TaskRowProjector(provider) { html ->
            parsed.add(html)
            taskPreviewText(html)
        }
        val other = testTask(id = "other", deadline = 200L)
        suspend fun project(rows: List<Task>, style: TaskDueStyle = TaskDueStyle.LIST, previews: Boolean = true) =
            projector.project(rows, style, provider.formattingContextKey, previews)

        val initial = project(listOf(task, other))
        assertEquals(initial, project(listOf(other, task.copy(title = "Changed", isSynced = true))))
        assertEquals(listOf(task.content, other.content), parsed)
        assertEquals(2, provider.listCalls.get())

        val edited = task.copy(content = "<p>New</p>")
        assertEquals("New", project(listOf(edited, other)).previews[task.id])
        assertEquals(listOf(task.content, other.content, edited.content), parsed)
        assertEquals(2, provider.listCalls.get())
        val rows = listOf(edited, other.copy(deadline = null))
        assertEquals("list:first:null", project(rows).dueTexts[other.id])
        assertEquals(3, provider.listCalls.get())

        provider.context.set("second")
        assertEquals("list:second:100", project(rows).dueTexts[task.id])
        assertEquals(5, provider.listCalls.get())
        assertEquals("second:100", project(rows, TaskDueStyle.MATRIX).dueTexts[task.id])
        assertEquals(2, provider.matrixCalls.get())
        assertEquals(3, parsed.size)

        val retained = project(listOf(edited), TaskDueStyle.MATRIX)
        assertEquals(setOf(task.id), retained.dueTexts.keys)
        assertEquals(setOf(task.id), retained.previews.keys)
        project(rows, TaskDueStyle.MATRIX)
        assertEquals(3, provider.matrixCalls.get())
        assertEquals(listOf(task.content, other.content, edited.content, other.content), parsed)
        assertEquals(emptyMap(), project(listOf(testTask(id = "board")), previews = false).previews)
        assertEquals(4, parsed.size)
    }

    @Test
    fun reimaginedOverviewReusesLabelsButPublishesCurrentTasksAndReformatsForContextOrDeadline() = runTest(dispatcher) {
        val repository = FakeTaskRepository(listOf(task))
        val signal = daySignal()
        val provider = CountingDueTextProvider()
        val viewModel = matrix(repository, signal, provider)
        try {
            viewModel.reimaginedState.test {
                awaitMatching { it.dueText[task.id] == "first:100" }
                assertEquals(1, provider.matrixCalls.get())

                val acknowledged = task.copy(pbId = "remote", isSynced = true)
                repository.replaceTasks(listOf(acknowledged))
                val current = awaitMatching { it.projections[TaskPriority.HIGH]?.visibleTasks?.singleOrNull()?.isSynced == true }
                assertEquals(acknowledged.copy(content = ""), current.projections.getValue(TaskPriority.HIGH).visibleTasks.single())
                assertEquals(1, provider.matrixCalls.get())

                provider.context.set("second")
                signal.refresh()
                awaitMatching { it.dueText[task.id] == "second:100" }
                assertEquals(2, provider.matrixCalls.get())

                repository.replaceTasks(listOf(acknowledged.copy(deadline = 200L)))
                awaitMatching { it.dueText[task.id] == "second:200" }
                assertEquals(3, provider.matrixCalls.get())

                repository.replaceTasks(emptyList())
                assertEquals(emptyMap(), awaitMatching { it.totalCount == 0 }.dueText)
                cancelAndIgnoreRemainingEvents()
            }
        } finally {
            viewModel.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun classicOverviewAndSelectedQuadrantRefreshOnSameDayFormattingChange() = runTest(dispatcher) {
        val repository = FakeTaskRepository(listOf(task))
        val signal = daySignal()
        val provider = CountingDueTextProvider()
        val viewModel = matrix(repository, signal, provider)
        try {
            viewModel.classicState.test {
                val overview = this
                awaitMatching { it.dueText[task.id] == "first:100" }
                viewModel.classicDetailState.test {
                    awaitMatching { it.dueText[task.id] == "first:100" }
                    provider.context.set("second")
                    signal.refresh()
                    overview.awaitMatching { it.dueText[task.id] == "second:100" }
                    awaitMatching { it.dueText[task.id] == "second:100" }
                    cancelAndIgnoreRemainingEvents()
                }
                cancelAndIgnoreRemainingEvents()
            }
        } finally {
            viewModel.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun listAndBoardRefreshContextWithoutTaskOrDayEmission() = runTest(dispatcher) {
        val repository = FakeTaskRepository(listOf(task))
        val signal = daySignal()
        val provider = CountingDueTextProvider()
        val scheduler = ScheduleTaskRemindersAction(NotificationScheduler(), repository)
        val settings = FakeAppSettingsRepository()
        val viewModel = TaskListViewModel(
            TaskListFilter.Category("inbox"), ObserveTasksForFilterUseCase(repository, signal),
            ObserveAllCategoriesUseCase(FakeCategoryRepository()), ToggleTaskCompleteAction(repository, scheduler),
            ToggleTaskStarredAction(repository), ObserveTaskSortOptionUseCase(settings), SaveTaskSortOptionAction(settings),
            ObserveTaskListViewModeUseCase(settings), SaveTaskListViewModeAction(settings),
            UpdateTaskStatusAction(repository, scheduler), ObserveTaskImageSummariesUseCase(FakeAttachmentRepository()),
            signal, provider,
        )
        try {
            viewModel.state.test {
                awaitMatching { it.dueText[task.id] == "list:first:100" }
                provider.context.set("second")
                signal.refresh()
                awaitMatching { it.dueText[task.id] == "list:second:100" }
                provider.context.set("first")
                viewModel.onIntent(TaskListIntent.SetViewMode(TaskListViewMode.BOARD))
                awaitMatching { it.viewMode == TaskListViewMode.BOARD && it.dueText[task.id] == "first:100" }
                provider.context.set("second")
                signal.refresh()
                awaitMatching { it.dueText[task.id] == "second:100" }
                cancelAndIgnoreRemainingEvents()
            }
        } finally {
            viewModel.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun workflowLabelsRefreshOnSameDayAndBulkSelectionReusesProjection() = runTest(dispatcher) {
        val linked = task.copy(categoryId = AppConstants.DEFAULT_INBOX_ID, sourceNoteId = "note")
        val repository = FakeTaskRepository(listOf(linked))
        val categories = FakeCategoryRepository()
        val signal = daySignal()
        val weeklyDue = CountingDueTextProvider()
        val bulkDue = CountingDueTextProvider()
        val noteDue = CountingDueTextProvider()
        val reminders = ScheduleTaskRemindersAction(NotificationScheduler(), repository)
        val gate = MutexAccountMutationGate()
        val binding = CacheBinding("", "", LOCAL_CACHE_OWNER_ID, 0, 1L, CacheMode.LOCAL_ONLY)
        val boundary = AccountBoundaryExecutor(FakeAccountRepository(AccountSessionState.LocalOnly(binding), gate), AccountBoundaryGuard(WidgetFakeAccountStateStore(binding)), gate)
        val weekly = WeeklyReviewViewModel(ObserveAllTasksUseCase(repository), ObserveAllCategoriesUseCase(categories), signal, weeklyDue, ToggleTaskCompleteAction(repository, reminders), SetTaskShortlistedAction(repository), boundary, UpdateTaskStatusAction(repository, reminders))
        val bulk = BulkTasksViewModel(null, ObserveAllTasksUseCase(repository), ObserveAllCategoriesUseCase(categories), signal, bulkDue, BulkUpdateTasksAction(repository, categories), boundary)
        val notes = NoteTasksViewModel("note", ObserveNoteByIdUseCase(FakeNoteRepository(listOf(testNote(id = "note")))), ObserveLinkedTasksUseCase(repository), ObserveAllCategoriesUseCase(categories), noteDue, signal)
        try {
            weekly.state.test {
                val weeklyStates = this
                awaitMatching { it.rows.singleOrNull()?.detail == "list:first:100" }
                bulk.state.test {
                    val bulkStates = this
                    val projected = awaitMatching { it.rows.singleOrNull()?.detail == "list:first:100" }
                    val calls = bulkDue.listCalls.get()
                    bulk.onIntent(BulkTasksIntent.Toggle(linked.id))
                    bulk.selectedIds.first { linked.id in it }
                    assertEquals(calls, bulkDue.listCalls.get())
                    kotlin.test.assertSame(projected.rows, bulk.state.value.rows)
                    notes.state.test {
                        awaitMatching { it.rows.singleOrNull()?.detail == "list:first:100" }
                        weeklyDue.context.set("second")
                        bulkDue.context.set("second")
                        noteDue.context.set("second")
                        signal.refresh()
                        weeklyStates.awaitMatching { it.rows.singleOrNull()?.detail == "list:second:100" }
                        bulkStates.awaitMatching { it.rows.singleOrNull()?.detail == "list:second:100" }
                        awaitMatching { it.rows.singleOrNull()?.detail == "list:second:100" }
                        cancelAndIgnoreRemainingEvents()
                    }
                    cancelAndIgnoreRemainingEvents()
                }
                cancelAndIgnoreRemainingEvents()
            }
        } finally {
            weekly.viewModelScope.coroutineContext.job.cancelAndJoin()
            bulk.viewModelScope.coroutineContext.job.cancelAndJoin()
            notes.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun logbookRefreshesSuppliedFormatterWithoutTaskHistoryOrDayChange() = runTest(dispatcher) {
        val calls = AtomicInteger()
        val context = AtomicReference("first")
        val formatter = object : DateTimeTextFormatter by EnglishDateTimeFormatter {
            override val formattingContextKey: String get() = context.get()
            override fun formatDateWithYear(localMillis: Long) = context.get()
            override fun formatTime(localMillis: Long) = context.get().also { calls.incrementAndGet() }
        }
        val entry = TaskCompletion("entry", task.id, task.title, task.categoryId, completedAt = 100L, createdAt = 100L, updatedAt = 100L)
        val history = object : CompletionRepository {
            override fun observeCompletions() = flowOf(listOf(entry))
        }
        val signal = daySignal()
        val tasks = FakeTaskRepository(listOf(task))
        val viewModel = LogbookViewModel(ObserveCompletionsUseCase(history), ObserveActiveTaskIdsUseCase(tasks), signal, formatter)
        try {
            viewModel.onIntent(LogbookIntent.SetPeriod(LogbookPeriod.ALL))
            viewModel.state.test {
                val initial = awaitMatching { it.rows.singleOrNull()?.dateText == "first · first" }
                assertEquals(setOf(task.id), initial.activeTaskIds)
                tasks.replaceTasks(listOf(task.copy(title = "Renamed"), testTask(id = "new")))
                val changed = awaitMatching { "new" in it.activeTaskIds }
                kotlin.test.assertSame(initial.rows, changed.rows)
                tasks.replaceTasks(emptyList())
                awaitMatching { it.activeTaskIds.isEmpty() }
                assertEquals(1, calls.get())
                context.set("second")
                signal.refresh()
                awaitMatching { it.rows.singleOrNull()?.dateText == "second · second" }
                assertEquals(2, calls.get())
                cancelAndIgnoreRemainingEvents()
            }
        } finally {
            viewModel.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun shortlistSharesReadsAndFormattedLabelsAcrossBothProjections() = runTest(dispatcher) {
        val shortlisted = task.copy(isShortlisted = true, status = TaskStatus.IN_PROGRESS, updatedAt = 150L)
        val candidate = task.copy(id = "candidate", priority = TaskPriority.MEDIUM)
        val tasks = FakeTaskRepository(listOf(
            shortlisted, candidate, task.copy(id = "done", status = TaskStatus.DONE),
            candidate.copy(id = "deleted", isDeleted = true),
        ))
        val signal = daySignal()
        val formatter = CountingDueTextProvider()
        val viewModel = ShortlistViewModel(
            ObserveShortlistUseCase(tasks, signal),
            ObserveAllCategoriesUseCase(FakeCategoryRepository()),
            ObserveTaskSortOptionUseCase(FakeAppSettingsRepository()),
            ToggleTaskCompleteAction(tasks, ScheduleTaskRemindersAction(NotificationScheduler(), tasks)),
            SetTaskShortlistedAction(tasks),
            signal,
            formatter,
        )
        try {
            viewModel.uiState.test {
                val selected = this
                val ready = awaitMatching { it.loadState == EditorLoadState.READY }
                assertEquals("first:100", ready.toTackle.single().metaText)
                assertEquals(shortlisted.copy(content = ""), ready.toTackle.single().task)
                assertEquals(true, ready.toTackle.single().isOverdue)
                assertEquals(1, ready.dueOutsideCount)
                assertEquals(1, formatter.matrixCalls.get())
                viewModel.chooserState(showAllTasks = false).test {
                    val groups = awaitMatching { it.loadState == EditorLoadState.READY }
                    assertEquals(listOf(candidate.copy(content = "")), groups.suggestions.single().rows.map { it.task })
                    assertEquals(emptyList(), groups.allTasks)
                    cancelAndIgnoreRemainingEvents()
                }
                viewModel.chooserState(showAllTasks = true).test {
                    val all = awaitMatching { it.loadState == EditorLoadState.READY }
                    assertEquals("first:100", all.allTasks.single().metaText)
                    assertEquals(candidate.copy(content = ""), all.allTasks.single().task)
                    assertEquals(emptyList(), all.suggestions)
                    assertEquals(1, tasks.shortlistSubscriptionCount)
                    assertEquals(0, tasks.fullTaskSubscriptionCount)
                    assertEquals(2, formatter.matrixCalls.get())

                    tasks.replaceTasks(listOf(shortlisted, candidate.copy(title = "renamed")))
                    awaitMatching { it.allTasks.singleOrNull()?.task?.title == "renamed" }
                    assertEquals(2, formatter.matrixCalls.get())
                    formatter.context.set("second")
                    signal.refresh()
                    selected.awaitMatching { it.toTackle.singleOrNull()?.metaText == "second:100" }
                    awaitMatching { it.allTasks.singleOrNull()?.metaText == "second:100" }
                    assertEquals(4, formatter.matrixCalls.get())

                    tasks.replaceTasks(listOf(shortlisted, candidate.copy(deadline = 200L)))
                    awaitMatching { it.allTasks.singleOrNull()?.metaText == "second:200" }
                    assertEquals(5, formatter.matrixCalls.get())
                    tasks.replaceTasks(listOf(shortlisted))
                    awaitMatching { it.allTasks.isEmpty() }
                    tasks.replaceTasks(listOf(shortlisted, candidate.copy(deadline = 200L)))
                    awaitMatching { it.allTasks.singleOrNull()?.metaText == "second:200" }
                    assertEquals(6, formatter.matrixCalls.get())
                    viewModel.onIntent(ShortlistIntent.SetShortlisted(candidate.id, true))
                    val added = selected.awaitMatching { it.toTackle.size == 2 }
                    assertEquals(setOf(shortlisted.id, candidate.id), added.toTackle.map { it.task.id }.toSet())
                    assertEquals(0, added.dueOutsideCount)
                    awaitMatching { it.allTasks.isEmpty() }
                    assertEquals(6, formatter.matrixCalls.get())
                    cancelAndIgnoreRemainingEvents()
                }
                val addedTask = viewModel.uiState.value.toTackle.single { it.task.id == candidate.id }.task
                viewModel.onIntent(ShortlistIntent.ToggleComplete(addedTask))
                assertEquals(shortlisted.id, awaitMatching { it.toTackle.size == 1 }.toTackle.single().task.id)
                val stored = tasks.tasks.single { it.id == candidate.id }
                assertEquals(TaskStatus.DONE, stored.status)
                assertEquals(candidate.content, stored.content)
                tasks.replaceTasks(tasks.tasks + candidate.copy(id = "hidden", deadline = 300L))
                awaitMatching { it.dueOutsideCount == 1 }
                assertEquals(6, formatter.matrixCalls.get())
                assertEquals(1, tasks.shortlistSubscriptionCount)
                assertEquals(0, tasks.fullTaskSubscriptionCount)
                cancelAndIgnoreRemainingEvents()
            }
        } finally {
            viewModel.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun countdownDateTextRefreshesWithoutCountdownOrDayChange() = runTest(dispatcher) {
        val context = AtomicReference("first")
        val formatter = object : DateTimeTextFormatter by EnglishDateTimeFormatter {
            override val formattingContextKey: String get() = context.get()
            override fun formatDateWithYear(localMillis: Long) = context.get()
        }
        val countdown = testCountdown().copy(smartListVisibility = SmartListVisibility.ALWAYS)
        val signal = daySignal()
        val viewModel = CountdownViewModel(
            ObserveAllCountdownsUseCase(FakeCountdownRepository(listOf(countdown))), signal, formatter,
        )
        try {
            viewModel.reimaginedState.test {
                awaitMatching { it.items.singleOrNull()?.dateText == "first" }
                context.set("second")
                signal.refresh()
                awaitMatching { it.items.singleOrNull()?.dateText == "second" }
                cancelAndIgnoreRemainingEvents()
            }
        } finally {
            viewModel.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    private fun daySignal() = LocalDaySignal(currentDate = { LocalDate(2026, 10, 29) })

    private fun matrix(repository: FakeTaskRepository, signal: LocalDaySignal, provider: TaskDueTextProvider): MatrixViewModel {
        val scheduler = ScheduleTaskRemindersAction(NotificationScheduler(), repository)
        return MatrixViewModel(
            ObserveTasksByPriorityUseCase(repository), ObserveAllCategoriesUseCase(FakeCategoryRepository()),
            ToggleTaskCompleteAction(repository, scheduler), ToggleTaskStarredAction(repository),
            UpdateTaskStatusAction(repository, scheduler), ObserveTaskImageSummariesUseCase(FakeAttachmentRepository()),
            signal, provider,
        )
    }

    private class CountingDueTextProvider : TaskDueTextProvider {
        val context = AtomicReference("first")
        val matrixCalls = AtomicInteger()
        val listCalls = AtomicInteger()
        override val formattingContextKey: String get() = context.get()
        override suspend fun listDueText(task: Task): String {
            listCalls.incrementAndGet()
            return "list:${context.get()}:${task.deadline}"
        }
        override suspend fun matrixDueText(task: Task): String {
            matrixCalls.incrementAndGet()
            return "${context.get()}:${task.deadline}"
        }
    }

    private suspend fun <T> ReceiveTurbine<T>.awaitMatching(predicate: (T) -> Boolean): T {
        repeat(20) {
            val item = awaitItem()
            if (predicate(item)) return item
        }
        error("No matching projection emitted")
    }
}
