package com.udnahc.opentasks.viewmodel

import androidx.lifecycle.viewModelScope
import app.cash.turbine.ReceiveTurbine
import app.cash.turbine.test
import com.udnahc.opentasks.data.model.Category
import com.udnahc.opentasks.data.model.TaskListViewMode
import com.udnahc.opentasks.data.model.TaskPriority
import com.udnahc.opentasks.data.notification.NotificationScheduler
import com.udnahc.opentasks.data.repository.CategoryRepository
import com.udnahc.opentasks.data.repository.TaskRepository
import com.udnahc.opentasks.domain.action.task.ScheduleTaskRemindersAction
import com.udnahc.opentasks.domain.action.task.ToggleTaskCompleteAction
import com.udnahc.opentasks.domain.action.task.ToggleTaskStarredAction
import com.udnahc.opentasks.domain.action.task.UpdateTaskStatusAction
import com.udnahc.opentasks.domain.time.LocalDaySignal
import com.udnahc.opentasks.domain.usecase.attachment.ObserveTaskImageSummariesUseCase
import com.udnahc.opentasks.domain.usecase.category.ObserveAllCategoriesUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveTasksByPriorityUseCase
import com.udnahc.opentasks.testutil.FakeAttachmentRepository
import com.udnahc.opentasks.testutil.FakeCategoryRepository
import com.udnahc.opentasks.testutil.FakeTaskRepository
import com.udnahc.opentasks.testutil.testCategory
import com.udnahc.opentasks.testutil.testTask
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class QuadrantReadStateTest : MainDispatcherRule() {
    @Test
    fun classicListTaskFailureRecoversWhileDetailRemainsSubscribed() = runTest(dispatcher) {
        assertTaskFailureRecovers(DetailMode.CLASSIC_LIST)
    }

    @Test
    fun classicBoardTaskRetryDoesNotStartCategoryReads() = runTest(dispatcher) {
        assertTaskFailureRecovers(DetailMode.CLASSIC_BOARD)
    }

    @Test
    fun reimaginedTaskRetryDoesNotStartCategoryReads() = runTest(dispatcher) {
        assertTaskFailureRecovers(DetailMode.REIMAGINED)
    }

    @Test
    fun classicListCategoryFailureRetainsRowsAndNamesUntilRequiredRetryCompletes() = runTest(dispatcher) {
        val task = testTask(priority = TaskPriority.HIGH)
        val category = testCategory(id = task.categoryId, name = "Original")
        val categoryFailure = CompletableDeferred<Unit>()
        val finishRetry = CompletableDeferred<Unit>()
        val subscriptions = AtomicInteger()
        val categories = object : CategoryRepository by FakeCategoryRepository() {
            override fun getAllCategories() = flow {
                if (subscriptions.incrementAndGet() == 1) {
                    emit(listOf(category))
                    categoryFailure.await()
                    error("Injected category read failure")
                }
                finishRetry.await()
                emit(listOf(category.copy(name = "Recovered")))
                awaitCancellation()
            }
        }
        val viewModel = matrix(FakeTaskRepository(listOf(task)), categories)
        try {
            viewModel.classicDetailState.test {
                val ready = awaitState(MatrixLoadState.READY)
                assertEquals(listOf(task), ready.categorizedTasks.flatMap { it.tasks })
                assertEquals("Original", ready.categoryNames[category.id])
                categoryFailure.complete(Unit)
                assertEquals(ready.copy(loadState = MatrixLoadState.ERROR), awaitState(MatrixLoadState.ERROR))
                assertEquals(MatrixLoadState.READY, viewModel.classicState.first { it.loadState != MatrixLoadState.LOADING }.loadState)
                viewModel.onIntent(MatrixIntent.Retry)
                assertEquals(ready.copy(loadState = MatrixLoadState.LOADING), awaitState(MatrixLoadState.LOADING))
                finishRetry.complete(Unit)
                val recovered = awaitState(MatrixLoadState.READY)
                assertEquals("Recovered", recovered.categoryNames[category.id])
                assertEquals(2, subscriptions.get())
                cancelAndIgnoreRemainingEvents()
            }
        } finally {
            viewModel.viewModelScope.cancel()
        }
    }

    private suspend fun TestScope.assertTaskFailureRecovers(mode: DetailMode) {
        val task = testTask(priority = TaskPriority.HIGH)
        val recovered = task.copy(title = "Recovered", pbId = "remote", isSynced = true)
        val failure = CompletableDeferred<Unit>()
        val taskSubscriptions = AtomicInteger()
        val categorySubscriptions = AtomicInteger()
        val repository = object : TaskRepository by FakeTaskRepository() {
            override fun observeTaskListRows(includeContent: Boolean, includeSyncState: Boolean) = flow {
                if (taskSubscriptions.incrementAndGet() == 1) {
                    emit(FakeTaskRepository(listOf(task)).observeTaskListRows(includeContent, includeSyncState).first())
                    failure.await()
                    error("Injected task read failure")
                }
                emit(FakeTaskRepository(listOf(recovered)).observeTaskListRows(includeContent, includeSyncState).first())
                awaitCancellation()
            }
        }
        val categories = object : CategoryRepository by FakeCategoryRepository() {
            override fun getAllCategories() = flow<List<Category>> {
                categorySubscriptions.incrementAndGet()
                emit(listOf(testCategory(id = task.categoryId)))
                awaitCancellation()
            }
        }
        val viewModel = matrix(repository, categories)
        if (mode == DetailMode.CLASSIC_BOARD) viewModel.onIntent(MatrixIntent.SetViewMode(TaskListViewMode.BOARD))
        val list = mode == DetailMode.CLASSIC_LIST
        val detail = if (mode == DetailMode.REIMAGINED) viewModel.reimaginedDetailState else viewModel.classicDetailState
        fun QuadrantState.rows() = when (mode) {
            DetailMode.CLASSIC_LIST -> categorizedTasks.flatMap { it.tasks }
            DetailMode.CLASSIC_BOARD -> tasksByStatus.values.flatten()
            DetailMode.REIMAGINED -> tasks
        }
        try {
            detail.test {
                val ready = awaitState(MatrixLoadState.READY)
                assertEquals(listOf(if (list) task else task.copy(content = "")), ready.rows())
                failure.complete(Unit)
                assertEquals(ready.copy(loadState = MatrixLoadState.ERROR), awaitState(MatrixLoadState.ERROR))
                assertEquals(if (list) 1 else 0, categorySubscriptions.get())
                viewModel.onIntent(MatrixIntent.Retry)
                val retried = awaitState(MatrixLoadState.READY)
                assertEquals(listOf(if (list) recovered else recovered.copy(content = "")), retried.rows())
                assertEquals(2, taskSubscriptions.get())
                assertEquals(if (list) 2 else 0, categorySubscriptions.get())
                cancelAndIgnoreRemainingEvents()
            }
        } finally {
            viewModel.viewModelScope.cancel()
        }
    }

    private fun matrix(tasks: TaskRepository, categories: CategoryRepository): MatrixViewModel {
        val scheduler = ScheduleTaskRemindersAction(NotificationScheduler(), tasks)
        return MatrixViewModel(
            observeTasksByPriority = ObserveTasksByPriorityUseCase(tasks),
            observeAllCategories = ObserveAllCategoriesUseCase(categories),
            toggleTaskCompleteAction = ToggleTaskCompleteAction(tasks, scheduler),
            toggleTaskStarredAction = ToggleTaskStarredAction(tasks),
            updateTaskStatusAction = UpdateTaskStatusAction(tasks, scheduler),
            observeTaskImageSummaries = ObserveTaskImageSummariesUseCase(FakeAttachmentRepository()),
            localDaySignal = LocalDaySignal(currentDate = { LocalDate(2026, 10, 29) }),
        )
    }

    private suspend fun ReceiveTurbine<QuadrantState>.awaitState(expected: MatrixLoadState): QuadrantState {
        var state = awaitItem()
        while (state.loadState != expected) state = awaitItem()
        return state
    }

    private enum class DetailMode { CLASSIC_LIST, CLASSIC_BOARD, REIMAGINED }
}
