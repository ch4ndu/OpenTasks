package com.udnahc.opentasks.viewmodel

import androidx.lifecycle.viewModelScope
import app.cash.turbine.ReceiveTurbine
import app.cash.turbine.test
import com.udnahc.opentasks.data.auth.*
import com.udnahc.opentasks.data.extensions.computeLocalMillis
import com.udnahc.opentasks.data.model.ATTACHMENT_OWNER_TASK
import com.udnahc.opentasks.data.model.AppConstants
import com.udnahc.opentasks.data.model.AttachmentSummary
import com.udnahc.opentasks.data.model.Category
import com.udnahc.opentasks.data.model.LinkedTaskRow
import com.udnahc.opentasks.data.model.Note
import com.udnahc.opentasks.data.model.RecurrenceType
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.TaskCompletion
import com.udnahc.opentasks.data.model.TaskListFilter
import com.udnahc.opentasks.data.model.TaskListViewMode
import com.udnahc.opentasks.data.model.TaskOverviewRow
import com.udnahc.opentasks.data.model.TaskStatus
import com.udnahc.opentasks.data.repository.AppSettingsRepository
import com.udnahc.opentasks.data.repository.AttachmentRepository
import com.udnahc.opentasks.data.repository.CategoryRepository
import com.udnahc.opentasks.data.repository.CompletionRepository
import com.udnahc.opentasks.data.repository.NoteRepository
import com.udnahc.opentasks.domain.action.category.AddCategoryAction
import com.udnahc.opentasks.domain.action.settings.*
import com.udnahc.opentasks.domain.action.task.*
import com.udnahc.opentasks.domain.time.EnglishDateTimeFormatter
import com.udnahc.opentasks.domain.usecase.note.ObserveNoteByIdUseCase
import com.udnahc.opentasks.domain.usecase.settings.*
import com.udnahc.opentasks.domain.usecase.task.*
import com.udnahc.opentasks.testutil.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import java.util.concurrent.atomic.AtomicInteger
import com.udnahc.opentasks.data.model.TaskPriority
import com.udnahc.opentasks.data.notification.NotificationScheduler
import com.udnahc.opentasks.data.repository.CountdownRepository
import com.udnahc.opentasks.data.repository.TaskRepository
import com.udnahc.opentasks.domain.action.task.ScheduleTaskRemindersAction
import com.udnahc.opentasks.domain.action.task.ToggleTaskCompleteAction
import com.udnahc.opentasks.domain.action.task.ToggleTaskStarredAction
import com.udnahc.opentasks.domain.action.task.UpdateTaskStatusAction
import com.udnahc.opentasks.domain.time.LocalDaySignal
import com.udnahc.opentasks.domain.usecase.attachment.ObserveTaskImageSummariesUseCase
import com.udnahc.opentasks.domain.usecase.category.ObserveAllCategoriesUseCase
import com.udnahc.opentasks.domain.usecase.countdown.ObserveAllCountdownsUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveTasksByPriorityUseCase
import com.udnahc.opentasks.testutil.FakeAttachmentRepository
import com.udnahc.opentasks.testutil.FakeCategoryRepository
import com.udnahc.opentasks.testutil.FakeCountdownRepository
import com.udnahc.opentasks.testutil.FakeTaskRepository
import com.udnahc.opentasks.testutil.testCountdown
import com.udnahc.opentasks.testutil.testTask
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ReadStateRetryTest : MainDispatcherRule() {
    @Test
    fun overviewWaitsForListsAndRetainsCountsUntilCategoryRetrySucceeds() = runTest(dispatcher) {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val fail = CompletableDeferred<Unit>()
        val retry = CompletableDeferred<Unit>()
        val category = testCategory()
        val task = testTask(categoryId = category.id).copy(isShortlisted = true)
        val tasks = FakeTaskRepository(listOf(task))
        var attempts = 0
        val categories = object : CategoryRepository by FakeCategoryRepository() {
            override fun getAllCategories() = flow {
                if (++attempts == 1) {
                    started.complete(Unit)
                    release.await()
                    emit(listOf(category))
                    fail.await()
                    error("List read failed")
                }
                retry.await()
                emit(emptyList<Category>())
            }
        }
        val vm = TaskOverviewViewModel(
            ObserveTaskOverviewCountsUseCase(tasks, LocalDaySignal()),
            ObserveAllCategoriesUseCase(categories), AddCategoryAction(categories),
        )
        vm.state.test {
            assertEquals(EditorLoadState.LOADING, awaitItem().loadState)
            started.await()
            assertEquals(EditorLoadState.LOADING, vm.state.value.loadState)
            release.complete(Unit)
            val first = awaitItem()
            assertEquals(EditorLoadState.READY, first.loadState)
            assertEquals(1, first.shortlistCount)
            assertEquals(listOf(ListCount(category, 1)), first.lists)
            fail.complete(Unit)
            assertEquals(first.copy(loadState = EditorLoadState.ERROR), awaitItem())
            vm.onIntent(TaskOverviewIntent.Retry)
            assertEquals(first.copy(loadState = EditorLoadState.LOADING), awaitItem())
            retry.complete(Unit)
            val recovered = awaitItem()
            assertEquals(EditorLoadState.READY, recovered.loadState)
            assertTrue(recovered.lists.isEmpty())
            assertEquals(2, attempts)
            assertEquals(1, tasks.allTasksSubscriptionCount)
            assertEquals(0, tasks.fullTaskSubscriptionCount)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun overviewTaskFailureRetriesToRealZeroCounts() = runTest(dispatcher) {
        val release = CompletableDeferred<Unit>()
        val attempts = AtomicInteger()
        val tasks = object : TaskRepository by FakeTaskRepository() {
            override fun observeTaskOverviewRows() = flow<List<TaskOverviewRow>> {
                if (attempts.incrementAndGet() == 1) error("Count read failed")
                release.await()
                emit(emptyList())
            }
        }
        val categories = FakeCategoryRepository()
        val vm = TaskOverviewViewModel(
            ObserveTaskOverviewCountsUseCase(tasks, LocalDaySignal()),
            ObserveAllCategoriesUseCase(categories), AddCategoryAction(categories),
        )
        vm.state.test {
            assertTrue(awaitMatching { it.loadState == EditorLoadState.ERROR }.smartViews.isEmpty())
            vm.onIntent(TaskOverviewIntent.Retry)
            assertEquals(EditorLoadState.LOADING, awaitItem().loadState)
            release.complete(Unit)
            val empty = awaitItem()
            assertEquals(EditorLoadState.READY, empty.loadState)
            assertEquals(taskOverviewSmartFilters.map { SmartViewCount(it, 0) }, empty.smartViews)
            assertEquals(2, attempts.get())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun shortlistAndChooserWaitForRequiredReadsAndRecoverTogether() = runTest(dispatcher) {
        for (source in listOf("tasks", "categories", "sort")) {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val fail = CompletableDeferred<Unit>()
            val retry = CompletableDeferred<Unit>()
            val attempts = AtomicInteger()
            val selected = testTask(deadline = 100L, recurrenceType = RecurrenceType.DAILY).copy(isShortlisted = true)
            val candidate = testTask(id = "candidate")
            val category = testCategory(id = candidate.categoryId)

            fun <T> read(name: String, value: T) = flow {
                val attempt = if (name == source) attempts.incrementAndGet() else 0
                if (attempt == 1) {
                    started.complete(Unit)
                    release.await()
                }
                if (attempt == 2) retry.await()
                emit(value)
                if (attempt == 1) {
                    fail.await()
                    error("Failed $name")
                }
            }

            val initialRows = FakeTaskRepository(listOf(selected, candidate)).observeShortlistRows().first()
            val tasks = object : TaskRepository by FakeTaskRepository() {
                override fun observeShortlistRows() = read("tasks", if (fail.isCompleted) emptyList() else initialRows)
            }
            val categories = object : CategoryRepository by FakeCategoryRepository() {
                override fun getAllCategories() = read("categories", listOf(category))
            }
            val settings = object : AppSettingsRepository by FakeAppSettingsRepository() {
                override fun observeValue(key: String) = read<String?>("sort", null)
            }
            val day = LocalDaySignal()
            val vm = ShortlistViewModel(
                ObserveShortlistUseCase(tasks, day), ObserveAllCategoriesUseCase(categories),
                ObserveTaskSortOptionUseCase(settings),
                ToggleTaskCompleteAction(tasks, ScheduleTaskRemindersAction(NotificationScheduler(), tasks)),
                SetTaskShortlistedAction(tasks), day,
            )
            val showAll = source == "sort"
            vm.uiState.test {
                val main = this
                assertEquals(EditorLoadState.LOADING, awaitItem().loadState)
                vm.chooserState(showAll).test {
                    assertEquals(EditorLoadState.LOADING, awaitItem().loadState)
                    started.await()
                    assertEquals(EditorLoadState.LOADING, vm.uiState.value.loadState)
                    release.complete(Unit)
                    val rows = main.awaitItem()
                    assertEquals(EditorLoadState.READY, rows.loadState)
                    val displayed = rows.toTackle.single().task
                    assertEquals(selected.copy(content = ""), displayed)
                    val choices = awaitMatching { it.loadState == EditorLoadState.READY }
                    val row = if (showAll) choices.allTasks.single() else choices.suggestions.single().rows.single()
                    assertEquals(candidate.copy(content = ""), row.task)
                    assertEquals(category.name, row.metaText)
                    vm.onIntent(ShortlistIntent.ToggleComplete(displayed))
                    assertEquals(selected.id, vm.taskPendingSeriesChoice.value?.taskId)
                    assertEquals(selected.deadline, vm.taskPendingSeriesChoice.value?.expectedOccurrence)
                    fail.complete(Unit)
                    assertEquals(rows.copy(loadState = EditorLoadState.ERROR), main.awaitItem())
                    assertEquals(choices.copy(loadState = EditorLoadState.ERROR), awaitItem())
                    assertEquals(null, vm.taskPendingSeriesChoice.value)
                    vm.onIntent(ShortlistIntent.ToggleComplete(selected))
                    assertEquals(null, vm.taskPendingSeriesChoice.value)
                    vm.onIntent(ShortlistIntent.Retry)
                    assertEquals(rows.copy(loadState = EditorLoadState.LOADING), main.awaitItem())
                    assertEquals(choices.copy(loadState = EditorLoadState.LOADING), awaitItem())
                    retry.complete(Unit)
                    assertEquals(ShortlistUiState(), main.awaitItem())
                    assertEquals(ShortlistChooserState(), awaitItem())
                    assertEquals(2, attempts.get())
                    cancelAndIgnoreRemainingEvents()
                }
                cancelAndIgnoreRemainingEvents()
            }
        }
    }

    @Test
    fun countdownInitialReadFailureRecoversWithExplicitRetry() = runTest(dispatcher) {
        val countdown = testCountdown(id = "recovered").copy(smartListVisibility = com.udnahc.opentasks.data.model.SmartListVisibility.ALWAYS)
        var subscriptions = 0
        val repository = object : CountdownRepository by FakeCountdownRepository() {
            override fun getAllCountdowns() = flow {
                subscriptions += 1
                if (subscriptions == 1) error("Injected read failure")
                emit(listOf(countdown))
            }
        }
        val viewModel = CountdownViewModel(ObserveAllCountdownsUseCase(repository), LocalDaySignal())
        viewModel.state.test {
            val failed = awaitMatching { it.loadState == CountdownLoadState.ERROR }
            assertTrue(failed.items.isEmpty())
            viewModel.onIntent(CountdownIntent.Retry)
            val ready = awaitMatching { it.loadState == CountdownLoadState.READY }
            assertEquals(listOf(countdown), ready.items.map { it.countdown })
            assertEquals(2, subscriptions)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun matrixInitialReadFailureRecoversWithExplicitRetry() = runTest(dispatcher) {
        val task = testTask(id = "recovered", priority = TaskPriority.HIGH)
        var subscriptions = 0
        val repository = object : TaskRepository by FakeTaskRepository() {
            override fun observeTaskListRows(includeContent: Boolean, includeSyncState: Boolean) = flow {
                subscriptions += 1
                if (subscriptions == 1) error("Injected read failure")
                emit(FakeTaskRepository(listOf(task)).observeTaskListRows(includeContent, includeSyncState).first())
            }
        }
        val scheduler = ScheduleTaskRemindersAction(NotificationScheduler(), repository)
        val viewModel = MatrixViewModel(
            observeTasksByPriority = ObserveTasksByPriorityUseCase(repository),
            observeAllCategories = ObserveAllCategoriesUseCase(FakeCategoryRepository()),
            toggleTaskCompleteAction = ToggleTaskCompleteAction(repository, scheduler),
            toggleTaskStarredAction = ToggleTaskStarredAction(repository),
            updateTaskStatusAction = UpdateTaskStatusAction(repository, scheduler),
            observeTaskImageSummaries = ObserveTaskImageSummariesUseCase(FakeAttachmentRepository()),
            localDaySignal = LocalDaySignal(),
        )
        viewModel.classicState.test {
            val failed = awaitMatching { it.loadState == MatrixLoadState.ERROR }
            assertTrue(failed.projections.values.all { it.visibleTasks.isEmpty() })
            viewModel.onIntent(MatrixIntent.Retry)
            val ready = awaitMatching { it.loadState == MatrixLoadState.READY }
            assertEquals(2, subscriptions)
            assertEquals(listOf(task.copy(content = "")), ready.projections.getValue(TaskPriority.HIGH).visibleTasks)
            cancelAndIgnoreRemainingEvents()
        }
    }
    @Test
    fun weeklyFailureAfterReadyRetriesWithoutResettingStep() = runTest(dispatcher) {
        val fail = CompletableDeferred<Unit>()
        val subscriptions = AtomicInteger()
        val task = testTask(id = "weekly", categoryId = AppConstants.DEFAULT_INBOX_ID, priority = TaskPriority.HIGH)
        val repository = object : TaskRepository by FakeTaskRepository(listOf(task)) {
            override fun observeTaskListRows(includeContent: Boolean, includeSyncState: Boolean) = flow {
                val attempt = subscriptions.incrementAndGet()
                emit(FakeTaskRepository(listOf(task)).observeTaskListRows(includeContent, includeSyncState).first())
                if (attempt == 1) { fail.await(); error("Injected task failure") }
                awaitCancellation()
            }
        }
        val reminders = ScheduleTaskRemindersAction(NotificationScheduler(), repository)
        val vm = WeeklyReviewViewModel(ObserveAllTasksUseCase(repository), ObserveAllCategoriesUseCase(FakeCategoryRepository()), LocalDaySignal(), PlainTaskDueTextProvider, ToggleTaskCompleteAction(repository, reminders), SetTaskShortlistedAction(repository), boundary(), UpdateTaskStatusAction(repository, reminders))
        vm.state.test {
            awaitMatching { !it.loading && it.rows.isNotEmpty() }
            vm.onIntent(WeeklyReviewIntent.SelectStep(ReviewStep.IMPORTANT))
            awaitMatching { it.step == ReviewStep.IMPORTANT }
            fail.complete(Unit)
            awaitMatching { it.error }
            vm.onIntent(WeeklyReviewIntent.Complete(task))
            assertTrue(vm.pendingIds.value.isEmpty())
            vm.onIntent(WeeklyReviewIntent.Retry)
            val recovered = awaitMatching { !it.loading && !it.error }
            assertEquals(ReviewStep.IMPORTANT, recovered.step)
            assertEquals(task.copy(content = ""), recovered.rows.single().task)
            assertEquals(2, subscriptions.get())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun bulkCategoryFailureRetriesWithoutLosingSelection() = runTest(dispatcher) {
        val fail = CompletableDeferred<Unit>()
        val subscriptions = AtomicInteger()
        val task = testTask(id = "bulk")
        val repository = FakeTaskRepository(listOf(task))
        val categories = object : CategoryRepository by FakeCategoryRepository() {
            override fun getAllCategories() = flow {
                val attempt = subscriptions.incrementAndGet()
                emit(emptyList<Category>())
                if (attempt == 1) { fail.await(); error("Injected category failure") }
                awaitCancellation()
            }
        }
        val vm = BulkTasksViewModel(null, ObserveAllTasksUseCase(repository), ObserveAllCategoriesUseCase(categories), LocalDaySignal(), PlainTaskDueTextProvider, BulkUpdateTasksAction(repository, categories), boundary())
        vm.state.test {
            awaitMatching { !it.loading && it.rows.isNotEmpty() }
            vm.onIntent(BulkTasksIntent.Toggle(task.id))
            vm.selectedIds.first { task.id in it }
            fail.complete(Unit)
            awaitMatching { it.error }
            vm.onIntent(BulkTasksIntent.Apply(BulkTaskChange.Shortlist(true)))
            assertTrue(!vm.busy.value)
            vm.onIntent(BulkTasksIntent.Retry)
            val recovered = awaitMatching { !it.loading && !it.error }
            assertEquals(listOf(task.id), recovered.rows.map { it.task.id })
            assertEquals(setOf(task.id), vm.selectedIds.first { it.isNotEmpty() })
            assertEquals(2, subscriptions.get())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun noteTasksSortByDescendingLocalUpdateTimeAcrossClockRollback() = runTest(dispatcher) {
        val note = testNote()
        val afterRollback = LinkedTaskRow(
            id = "after", sourceNoteId = note.id, title = "After rollback",
            categoryId = AppConstants.DEFAULT_INBOX_ID, status = TaskStatus.TODO,
            recurrenceType = RecurrenceType.NONE, deadline = null,
            updatedAt = computeLocalMillis(2026, 11, 1, 1, 5),
        )
        val beforeRollback = afterRollback.copy(
            id = "before", title = "Before rollback", updatedAt = computeLocalMillis(2026, 11, 1, 1, 55),
        )
        val tasks = object : TaskRepository by FakeTaskRepository() {
            // Timestamp conversion preserves the DAO's descending UTC order.
            override fun observeLinkedTasks(noteId: String) = flowOf(listOf(afterRollback, beforeRollback))
        }
        val vm = NoteTasksViewModel(
            note.id, ObserveNoteByIdUseCase(FakeNoteRepository(listOf(note))), ObserveLinkedTasksUseCase(tasks),
            ObserveAllCategoriesUseCase(FakeCategoryRepository()), PlainTaskDueTextProvider, LocalDaySignal(),
        )
        try {
            vm.state.test {
                val ready = awaitMatching { !it.loading }
                assertFalse(ready.error)
                assertEquals(listOf("before", "after"), ready.rows.map { it.task.id })
                assertEquals(listOf(beforeRollback.updatedAt, afterRollback.updatedAt), ready.rows.map { it.task.updatedAt })
                cancelAndIgnoreRemainingEvents()
            }
        } finally {
            vm.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun noteReadFailureIsNotMissingAndRetryWaitsForSuccessfulNull() = runTest(dispatcher) {
        val release = CompletableDeferred<Unit>()
        val subscriptions = AtomicInteger()
        val notes = object : NoteRepository by FakeNoteRepository() {
            override fun observeNoteById(id: String) = flow<Note?> {
                if (subscriptions.incrementAndGet() == 1) error("Injected note failure")
                release.await()
                emit(null)
            }
        }
        val vm = NoteTasksViewModel("missing", ObserveNoteByIdUseCase(notes), ObserveLinkedTasksUseCase(FakeTaskRepository()), ObserveAllCategoriesUseCase(FakeCategoryRepository()), PlainTaskDueTextProvider, LocalDaySignal())
        vm.state.test {
            awaitMatching { it.error }
            vm.onIntent(NoteTasksIntent.Retry)
            awaitMatching { it.loading && !it.error }
            release.complete(Unit)
            val ready = awaitMatching { !it.loading && !it.error }
            assertEquals(null, ready.note)
            assertEquals(2, subscriptions.get())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun logbookHistoryAndTaskFailuresBothRecoverPreservingFilters() = runTest(dispatcher) {
        for (historyFails in listOf(true, false)) {
            val subscriptions = AtomicInteger()
            val taskReads = object : TaskRepository by FakeTaskRepository() {
                override fun observeActiveTaskIds() = flow<Set<String>> {
                    if (!historyFails && subscriptions.incrementAndGet() == 1) error("Injected task failure")
                    emit(emptySet())
                }
            }
            val history = object : CompletionRepository {
                override fun observeCompletions() = flow<List<TaskCompletion>> {
                    if (historyFails && subscriptions.incrementAndGet() == 1) error("Injected history failure")
                    emit(emptyList())
                }
            }
            val vm = LogbookViewModel(ObserveCompletionsUseCase(history), ObserveActiveTaskIdsUseCase(taskReads), LocalDaySignal(), EnglishDateTimeFormatter)
            vm.onIntent(LogbookIntent.SetPeriod(LogbookPeriod.ALL))
            vm.onIntent(LogbookIntent.SetCategory("retained"))
            vm.state.test {
                awaitMatching { it.error }
                vm.onIntent(LogbookIntent.Retry)
                val ready = awaitMatching { !it.loading && !it.error }
                assertEquals(LogbookPeriod.ALL, ready.period)
                assertEquals("retained", ready.categoryId)
                assertTrue(ready.rows.isEmpty())
                assertEquals(2, subscriptions.get())
                cancelAndIgnoreRemainingEvents()
            }
        }
    }

    @Test
    fun taskListWaitsForEachRequiredSourceAndRecoversAfterReadyFailure() = runTest(dispatcher) {
        for (source in listOf("tasks", "category", "sort", "mode", "images")) {
            val release = CompletableDeferred<Unit>()
            val started = CompletableDeferred<Unit>()
            val fail = CompletableDeferred<Unit>()
            val retryRelease = CompletableDeferred<Unit>()
            val subscriptions = AtomicInteger()
            val task = testTask(id = "list", categoryId = "category")
            val repository = object : TaskRepository by FakeTaskRepository(listOf(task)) {
                override fun observeFilterCandidates(filter: TaskListFilter, today: LocalDate, includeContent: Boolean) = flow {
                    val attempt = if (source == "tasks") subscriptions.incrementAndGet() else 0
                    if (attempt == 1) { started.complete(Unit); release.await() } else if (attempt > 1) retryRelease.await()
                    emit(FakeTaskRepository(listOf(task)).observeFilterCandidates(filter, today, includeContent).first())
                    if (attempt == 1) { fail.await(); error("Injected task failure") }
                    awaitCancellation()
                }
            }
            val categories = object : CategoryRepository by FakeCategoryRepository() {
                override fun getAllCategories() = flow {
                    val attempt = if (source == "category") subscriptions.incrementAndGet() else 0
                    if (attempt == 1) { started.complete(Unit); release.await() } else if (attempt > 1) retryRelease.await()
                    emit(listOf(testCategory(id = "category", name = "Retained title")))
                    if (attempt == 1) { fail.await(); error("Injected title failure") }
                    awaitCancellation()
                }
            }
            val settings = object : AppSettingsRepository by FakeAppSettingsRepository() {
                override fun observeValue(key: String) = flow<String?> {
                    val required = (source == "sort" && key == AppConstants.SettingsKeys.TASK_LIST_SORT_OPTION) ||
                        (source == "mode" && key == AppConstants.SettingsKeys.TASK_LIST_VIEW_MODE)
                    val attempt = if (required) subscriptions.incrementAndGet() else 0
                    if (attempt == 1) { started.complete(Unit); release.await() } else if (attempt > 1) retryRelease.await()
                    emit(null)
                    if (attempt == 1) { fail.await(); error("Injected preference failure") }
                    awaitCancellation()
                }
            }
            val attachments = object : AttachmentRepository by FakeAttachmentRepository() {
                override fun observeTaskImageSummaries() = flow<List<AttachmentSummary>> {
                    val attempt = if (source == "images") subscriptions.incrementAndGet() else 0
                    if (attempt == 1) { started.complete(Unit); release.await() } else if (attempt > 1) retryRelease.await()
                    emit(emptyList())
                    if (attempt == 1) { fail.await(); error("Injected image failure") }
                    awaitCancellation()
                }
            }
            val vm = taskList(repository, categories, settings, attachments)
            vm.state.test {
                awaitMatching { it.loadState == TaskListLoadState.LOADING }
                started.await()
                assertEquals(TaskListLoadState.LOADING, vm.state.value.loadState, source)
                release.complete(Unit)
                val ready = awaitMatching { it.loadState == TaskListLoadState.READY }
                assertEquals(listOf(task), ready.listProjection.groupedActiveTasks.flatMap { it.tasks })
                assertEquals(setOf(task.id), ready.previews.keys)
                assertEquals(setOf(task.id), ready.dueText.keys)
                fail.complete(Unit)
                awaitMatching { it.loadState == TaskListLoadState.ERROR }
                assertEquals("Retained title", vm.state.value.categoryName)
                vm.onIntent(TaskListIntent.Retry)
                awaitMatching { it.loadState == TaskListLoadState.LOADING }
                retryRelease.complete(Unit)
                assertEquals(ready, awaitMatching { it.loadState == TaskListLoadState.READY })
                assertEquals(2, subscriptions.get(), source)
                cancelAndIgnoreRemainingEvents()
            }
        }
    }

    @Test
    fun listReplacesAndClearsRowsWithoutWaitingForAnotherImageRead() = runTest(dispatcher) {
        val first = testTask(id = "first", categoryId = "category")
        val next = testTask(id = "next", categoryId = "category")
        val tasks = FakeTaskRepository(listOf(first))
        val firstImage = AttachmentSummary(ATTACHMENT_OWNER_TASK, first.id, 1, "first.jpg", null)
        val nextImage = firstImage.copy(ownerId = next.id, firstThumbnailPath = "next.jpg")
        val subscriptions = AtomicInteger()
        val updateImages = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val attachments = object : AttachmentRepository by FakeAttachmentRepository() {
            override fun observeTaskImageSummaries() = flow {
                if (subscriptions.incrementAndGet() > 1) awaitCancellation()
                try {
                    emit(listOf(firstImage, nextImage))
                    updateImages.await()
                    emit(listOf(firstImage.copy(imageCount = 2), nextImage))
                    emit(listOf(firstImage.copy(imageCount = 2), nextImage.copy(imageCount = 2)))
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            }
        }
        val vm = taskList(tasks, FakeCategoryRepository(), FakeAppSettingsRepository(), attachments)
        try {
            vm.state.test {
                val initial = awaitMatching { it.loadState == TaskListLoadState.READY }
                assertEquals(listOf(first), initial.listProjection.groupedActiveTasks.flatMap { it.tasks })
                assertEquals(mapOf(first.id to firstImage), initial.images)
                tasks.replaceTasks(listOf(next))
                val replaced = awaitItem()
                assertEquals(TaskListLoadState.READY, replaced.loadState)
                assertEquals(listOf(next), replaced.listProjection.groupedActiveTasks.flatMap { it.tasks })
                assertEquals(mapOf(next.id to nextImage), replaced.images)
                updateImages.complete(Unit)
                assertEquals(replaced.copy(images = mapOf(next.id to nextImage.copy(imageCount = 2))), awaitItem())

                tasks.replaceTasks(emptyList())
                val empty = awaitItem()
                assertEquals(TaskListLoadState.READY, empty.loadState)
                assertEquals(TaskListViewModel.ListProjection(), empty.listProjection)
                assertTrue(empty.images.isEmpty())
                assertTrue(empty.dueText.isEmpty())
                assertTrue(empty.previews.isEmpty())
                assertFalse(cancelled.isCompleted)

                vm.onIntent(TaskListIntent.SetViewMode(TaskListViewMode.BOARD))
                val board = awaitMatching { it.loadState == TaskListLoadState.READY }
                assertEquals(TaskListViewMode.BOARD, board.viewMode)
                assertTrue(cancelled.isCompleted)
                assertEquals(1, subscriptions.get())
                cancelAndIgnoreRemainingEvents()
            }
        } finally {
            vm.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun listOnlyFailureDoesNotBlockBoardAndBoardCancelsRetriedAttachmentRead() = runTest(dispatcher) {
        val subscriptions = AtomicInteger()
        val retryStarted = CompletableDeferred<Unit>()
        val retryCancelled = CompletableDeferred<Unit>()
        val attachments = object : AttachmentRepository by FakeAttachmentRepository() {
            override fun observeTaskImageSummaries() = flow<List<AttachmentSummary>> {
                if (subscriptions.incrementAndGet() == 1) error("Injected list-only failure")
                retryStarted.complete(Unit)
                try { awaitCancellation() } finally { retryCancelled.complete(Unit) }
            }
        }
        val categories = object : CategoryRepository by FakeCategoryRepository() {
            override fun getAllCategories() = error("Non-category filter must not read category titles")
        }
        val vm = taskList(FakeTaskRepository(), categories, FakeAppSettingsRepository(), attachments, TaskListFilter.Shortlist)
        vm.state.test {
            awaitMatching { it.loadState == TaskListLoadState.ERROR }
            vm.onIntent(TaskListIntent.SetViewMode(TaskListViewMode.BOARD))
            val board = awaitMatching { it.loadState == TaskListLoadState.READY }
            assertEquals(TaskListViewMode.BOARD, board.viewMode)
            assertEquals(com.udnahc.opentasks.data.model.TaskStatus.entries.toSet(), board.tasksByStatus.keys)
            assertTrue(board.previews.isEmpty())
            assertEquals(1, subscriptions.get())
            vm.onIntent(TaskListIntent.SetViewMode(TaskListViewMode.LIST))
            retryStarted.await()
            awaitMatching { it.loadState == TaskListLoadState.LOADING }
            vm.onIntent(TaskListIntent.SetViewMode(TaskListViewMode.BOARD))
            awaitMatching { it.loadState == TaskListLoadState.READY }
            retryCancelled.await()
            assertEquals(2, subscriptions.get())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun listWaitsForProjectedTextAndCancelsItWhenSwitchingToBoard() = runTest(dispatcher) {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val task = testTask(id = "delayed", categoryId = "category", deadline = 100L)
        val formatter = object : TaskDueTextProvider {
            override suspend fun listDueText(task: Task): String {
                started.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            }

            override suspend fun matrixDueText(task: Task) = "board"
        }
        val vm = taskList(
            FakeTaskRepository(listOf(task)), FakeCategoryRepository(), FakeAppSettingsRepository(),
            FakeAttachmentRepository(), provider = formatter,
        )
        vm.state.test {
            started.await()
            assertEquals(TaskListLoadState.LOADING, vm.state.value.loadState)
            vm.onIntent(TaskListIntent.SetViewMode(TaskListViewMode.BOARD))
            val ready = awaitMatching { it.loadState == TaskListLoadState.READY }
            assertEquals(TaskListViewMode.BOARD, ready.viewMode)
            assertEquals(listOf(task.copy(content = "")), ready.tasksByStatus.values.flatten())
            assertEquals(mapOf(task.id to "board"), ready.dueText)
            assertTrue(cancelled.isCompleted)
            cancelAndIgnoreRemainingEvents()
        }
    }

    private fun taskList(repository: TaskRepository, categories: CategoryRepository, settings: AppSettingsRepository, attachments: AttachmentRepository, filter: TaskListFilter = TaskListFilter.Category("category"), provider: TaskDueTextProvider = PlainTaskDueTextProvider): TaskListViewModel {
        val day = LocalDaySignal()
        val reminders = ScheduleTaskRemindersAction(NotificationScheduler(), repository)
        return TaskListViewModel(filter, ObserveTasksForFilterUseCase(repository, day), ObserveAllCategoriesUseCase(categories), ToggleTaskCompleteAction(repository, reminders), ToggleTaskStarredAction(repository), ObserveTaskSortOptionUseCase(settings), SaveTaskSortOptionAction(settings), ObserveTaskListViewModeUseCase(settings), SaveTaskListViewModeAction(settings), UpdateTaskStatusAction(repository, reminders), ObserveTaskImageSummariesUseCase(attachments), day, provider)
    }

    private fun boundary(): AccountBoundaryExecutor {
        val gate = MutexAccountMutationGate()
        val binding = CacheBinding("", "", LOCAL_CACHE_OWNER_ID, 0, 1L, CacheMode.LOCAL_ONLY)
        return AccountBoundaryExecutor(FakeAccountRepository(AccountSessionState.LocalOnly(binding), gate), AccountBoundaryGuard(WidgetFakeAccountStateStore(binding)), gate)
    }

    private suspend fun <T> ReceiveTurbine<T>.awaitMatching(predicate: (T) -> Boolean): T {
        repeat(30) { val item = awaitItem(); if (predicate(item)) return item }
        error("No matching read state")
    }

}
