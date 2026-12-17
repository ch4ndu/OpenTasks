package com.udnahc.opentasks.viewmodel

import app.cash.turbine.ReceiveTurbine
import app.cash.turbine.test
import com.udnahc.opentasks.data.auth.*
import com.udnahc.opentasks.data.model.*
import com.udnahc.opentasks.data.notification.NotificationScheduler
import com.udnahc.opentasks.data.repository.TaskRepository
import com.udnahc.opentasks.data.repository.CommittedMutation
import com.udnahc.opentasks.data.repository.TaskMutationResult
import com.udnahc.opentasks.domain.action.task.*
import com.udnahc.opentasks.domain.time.LocalDaySignal
import com.udnahc.opentasks.domain.usecase.category.ObserveAllCategoriesUseCase
import com.udnahc.opentasks.domain.usecase.task.*
import com.udnahc.opentasks.testutil.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class TaskWorkflowViewModelTest : MainDispatcherRule() {
    @Test
    fun doneRejectsDuplicateWhileSuspendedAndRepeatedDoneKeepsHistoryIdempotent() = runTest(dispatcher) {
        val task = testTask(id = "done", categoryId = AppConstants.DEFAULT_INBOX_ID)
        val stored = FakeTaskRepository(listOf(task))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val history = mutableListOf<TaskCompletion>()
        val repository = object : TaskRepository by stored {
            override suspend fun mutateExisting(id: String, completion: ((Task, Task) -> TaskCompletion?)?, transform: (Task) -> Task?): CommittedMutation<TaskMutationResult> {
                entered.complete(Unit)
                release.await()
                return stored.mutateExisting(id, null) { previous ->
                    transform(previous)?.also { next -> completion?.invoke(previous, next)?.let(history::add) }
                }
            }
        }
        val viewModel = weekly(repository)
        viewModel.state.test {
            awaitMatching { !it.loading && it.rows.isNotEmpty() }
            viewModel.pendingIds.test {
                assertTrue(awaitItem().isEmpty())
                viewModel.onIntent(WeeklyReviewIntent.Complete(task))
                awaitMatching { task.id in it }
                entered.await()
                viewModel.onIntent(WeeklyReviewIntent.Complete(task))
                assertEquals(0, stored.mutateExistingCalls)
                release.complete(Unit)
                awaitMatching { it.isEmpty() }
                assertEquals(TaskStatus.DONE, stored.tasks.single().status)
                assertEquals(1, history.size)
                viewModel.onIntent(WeeklyReviewIntent.Complete(task))
                awaitMatching { task.id in it }
                awaitMatching { it.isEmpty() }
                assertEquals(TaskStatus.DONE, stored.tasks.single().status)
                assertEquals(1, stored.updated.size)
                assertEquals(1, history.size)
                cancelAndIgnoreRemainingEvents()
            }
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun doneClearsPendingAfterFailureAndBoundaryRejectionAndUsesPersistedRecurringOccurrence() = runTest(dispatcher) {
        val stale = testTask(id = "recurring", categoryId = AppConstants.DEFAULT_INBOX_ID)
        val persisted = stale.copy(recurrenceType = RecurrenceType.DAILY, deadline = 5_000L)
        val repository = FakeTaskRepository(listOf(persisted))
        val (executor, account) = boundary()
        val viewModel = weekly(repository, executor)
        viewModel.state.test {
            awaitMatching { !it.loading && it.rows.isNotEmpty() }
            repository.mutationError = IllegalStateException("Injected write failure")
            viewModel.onIntent(WeeklyReviewIntent.Complete(stale))
            viewModel.failure.test {
                val failure = requireNotNull(awaitMatching { it != null })
                assertTrue(viewModel.onIntent(WeeklyReviewIntent.ConsumeFailure(failure)))
                assertFalse(viewModel.onIntent(WeeklyReviewIntent.ConsumeFailure(failure)))
                cancelAndIgnoreRemainingEvents()
            }
            assertTrue(viewModel.pendingIds.value.isEmpty())
            repository.mutationError = null
            viewModel.taskPendingSeriesChoice.test {
                viewModel.onIntent(WeeklyReviewIntent.Complete(stale))
                val staleChoice = requireNotNull(awaitMatching { it?.expectedOccurrence == 5_000L })
                viewModel.pendingIds.first { it.isEmpty() }
                viewModel.onIntent(WeeklyReviewIntent.ResolveSeries(TaskSeriesResponse(staleChoice, TaskSeriesResponse.Decision.DISMISS)))
                awaitMatching { it == null }
                viewModel.onIntent(WeeklyReviewIntent.Complete(stale))
                val current = requireNotNull(awaitMatching { it?.expectedOccurrence == 5_000L })
                viewModel.onIntent(WeeklyReviewIntent.ResolveSeries(TaskSeriesResponse(staleChoice, TaskSeriesResponse.Decision.SERIES)))
                assertTrue(current === viewModel.taskPendingSeriesChoice.value)
                viewModel.onIntent(WeeklyReviewIntent.ResolveSeries(TaskSeriesResponse(current, TaskSeriesResponse.Decision.DISMISS)))
                viewModel.pendingIds.test {
                    awaitMatching { it.isEmpty() }
                    cancelAndIgnoreRemainingEvents()
                }
                cancelAndIgnoreRemainingEvents()
            }
            account.publishState(AccountSessionState.SignedOut)
            viewModel.onIntent(WeeklyReviewIntent.Complete(stale))
            assertTrue(viewModel.pendingIds.value.isEmpty())
            assertEquals(TaskStatus.TODO, repository.tasks.single().status)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun bulkApplySkipsRemovedRowsAndClearAlsoForgetsHiddenIds() = runTest(dispatcher) {
        val hidden = testTask(id = "hidden")
        val visible = testTask(id = "visible")
        val repository = FakeTaskRepository(listOf(hidden, visible))
        val categories = FakeCategoryRepository()
        val viewModel = BulkTasksViewModel(
            null, ObserveAllTasksUseCase(repository), ObserveAllCategoriesUseCase(categories),
            LocalDaySignal(), PlainTaskDueTextProvider, BulkUpdateTasksAction(repository, categories), boundary().first,
        )
        viewModel.state.test {
            val initial = awaitMatching { it.rows.size == 2 }
            viewModel.onIntent(BulkTasksIntent.SelectAll)
            val renamed = hidden.copy(title = "Zebra")
            repository.replaceTasks(listOf(renamed, visible))
            val reordered = awaitMatching { it.rows.lastOrNull()?.task?.title == renamed.title }
            assertSame(initial.visibleIds, reordered.visibleIds)
            assertEquals(setOf(hidden.id, visible.id), viewModel.selectedIds.value)

            repository.replaceTasks(listOf(visible))
            awaitMatching { it.rows.singleOrNull()?.task?.id == visible.id }
            assertEquals(setOf(visible.id), viewModel.selectedIds.value)
            viewModel.onIntent(BulkTasksIntent.Apply(BulkTaskChange.Shortlist(true)))
            val result = viewModel.result.first { it != null }
            assertEquals(BulkTaskResult(setOf(visible.id), emptySet()), result)
            assertEquals(1, repository.mutateExistingCalls)
            assertTrue(viewModel.selectedIds.value.isEmpty())

            val updated = repository.tasks.single()
            repository.replaceTasks(listOf(hidden, updated))
            awaitMatching { it.rows.size == 2 }
            assertEquals(setOf(hidden.id), viewModel.selectedIds.value)
            repository.replaceTasks(listOf(updated))
            awaitMatching { it.rows.size == 1 }
            viewModel.onIntent(BulkTasksIntent.Clear)
            repository.replaceTasks(listOf(hidden, updated))
            awaitMatching { it.rows.size == 2 }
            assertTrue(viewModel.selectedIds.value.isEmpty())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun bulkBusySurvivesSuspendedMutationAndPublishesPartialResult() = runTest(dispatcher) {
        val first = testTask(id = "first")
        val second = testTask(id = "second")
        val stored = FakeTaskRepository(listOf(first, second))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val repository = object : TaskRepository by stored {
            override suspend fun mutateExisting(id: String, completion: ((Task, Task) -> TaskCompletion?)?, transform: (Task) -> Task?): CommittedMutation<TaskMutationResult> {
                entered.complete(Unit)
                release.await()
                if (id == second.id) error("Injected row failure")
                return stored.mutateExisting(id, completion, transform)
            }
        }
        val categories = FakeCategoryRepository()
        val viewModel = BulkTasksViewModel(null, ObserveAllTasksUseCase(repository), ObserveAllCategoriesUseCase(categories), LocalDaySignal(), PlainTaskDueTextProvider, BulkUpdateTasksAction(repository, categories), boundary().first)
        viewModel.state.test {
            awaitMatching { !it.loading && it.rows.size == 2 }
            viewModel.onIntent(BulkTasksIntent.SelectAll)
            val all = viewModel.selectedIds.value
            assertEquals(setOf(first.id, second.id), all)
            viewModel.onIntent(BulkTasksIntent.Toggle(first.id))
            assertEquals(setOf(second.id), viewModel.selectedIds.value)
            assertEquals(setOf(first.id, second.id), all)
            viewModel.onIntent(BulkTasksIntent.Toggle(first.id))
            viewModel.onIntent(BulkTasksIntent.Apply(BulkTaskChange.Shortlist(true)))
            entered.await()
            assertTrue(viewModel.busy.value)
            viewModel.onIntent(BulkTasksIntent.Clear)
            viewModel.onIntent(BulkTasksIntent.Apply(BulkTaskChange.Shortlist(false)))
            assertEquals(setOf(first.id, second.id), viewModel.selectedIds.first { it.isNotEmpty() })
            release.complete(Unit)
            viewModel.result.test {
                val result = checkNotNull(awaitMatching { it != null })
                assertEquals(setOf(first.id), result.succeeded)
                assertEquals(setOf(second.id), result.failed)
                cancelAndIgnoreRemainingEvents()
            }
            viewModel.busy.test {
                awaitMatching { !it }
                cancelAndIgnoreRemainingEvents()
            }
            assertTrue(stored.tasks.single { it.id == first.id }.isShortlisted)
            viewModel.selectedIds.first { it == setOf(second.id) }
            cancelAndIgnoreRemainingEvents()
        }
    }

    private fun weekly(repository: TaskRepository, executor: AccountBoundaryExecutor = boundary().first): WeeklyReviewViewModel {
        val reminders = ScheduleTaskRemindersAction(NotificationScheduler(), repository)
        return WeeklyReviewViewModel(ObserveAllTasksUseCase(repository), ObserveAllCategoriesUseCase(FakeCategoryRepository()), LocalDaySignal(), PlainTaskDueTextProvider, ToggleTaskCompleteAction(repository, reminders), SetTaskShortlistedAction(repository), executor, UpdateTaskStatusAction(repository, reminders))
    }

    private fun boundary(): Pair<AccountBoundaryExecutor, FakeAccountRepository> {
        val gate = MutexAccountMutationGate()
        val binding = CacheBinding("", "", LOCAL_CACHE_OWNER_ID, 0, 1L, CacheMode.LOCAL_ONLY)
        val account = FakeAccountRepository(AccountSessionState.LocalOnly(binding), gate)
        return AccountBoundaryExecutor(account, AccountBoundaryGuard(WidgetFakeAccountStateStore(binding)), gate) to account
    }

    private suspend fun <T> ReceiveTurbine<T>.awaitMatching(predicate: (T) -> Boolean): T {
        repeat(20) { val item = awaitItem(); if (predicate(item)) return item }
        error("No matching workflow state")
    }
}
