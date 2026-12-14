package com.udnahc.opentasks.viewmodel

import org.lighthousegames.logging.logging
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.udnahc.opentasks.data.auth.AccountBoundaryExecutor
import com.udnahc.opentasks.data.extensions.startOfDayLocalMillis
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.TaskListFilter
import com.udnahc.opentasks.data.model.TaskListViewMode
import com.udnahc.opentasks.data.model.TaskSortOption
import com.udnahc.opentasks.data.model.TaskStatus
import com.udnahc.opentasks.domain.action.settings.SaveTaskListViewModeAction
import com.udnahc.opentasks.domain.action.settings.SaveTaskSortOptionAction
import com.udnahc.opentasks.domain.action.task.TaskCompletionHandler
import com.udnahc.opentasks.domain.action.task.TaskWriteResult
import com.udnahc.opentasks.domain.action.task.ToggleTaskCompleteAction
import com.udnahc.opentasks.domain.action.task.ToggleTaskStarredAction
import com.udnahc.opentasks.domain.action.task.UpdateTaskStatusAction
import com.udnahc.opentasks.domain.usecase.category.ObserveAllCategoriesUseCase
import com.udnahc.opentasks.domain.usecase.attachment.ObserveTaskImageSummariesUseCase
import com.udnahc.opentasks.domain.usecase.settings.ObserveTaskListViewModeUseCase
import com.udnahc.opentasks.domain.usecase.settings.ObserveTaskSortOptionUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveTasksForFilterUseCase
import com.udnahc.opentasks.domain.usecase.task.PlainTaskDueTextProvider
import com.udnahc.opentasks.domain.usecase.task.TaskDueTextProvider
import com.udnahc.opentasks.domain.usecase.task.sortedFor
import com.udnahc.opentasks.domain.usecase.task.TaskDueStyle
import com.udnahc.opentasks.domain.usecase.task.TaskRowProjector
import com.udnahc.opentasks.domain.time.LocalDaySignal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate

private val log = logging("TaskListViewModel")

@OptIn(ExperimentalCoroutinesApi::class)
class TaskListViewModel(
    val filter: TaskListFilter,
    private val observeTasksForFilter: ObserveTasksForFilterUseCase,
    private val observeAllCategories: ObserveAllCategoriesUseCase,
    toggleTaskCompleteAction: ToggleTaskCompleteAction,
    private val toggleTaskStarredAction: ToggleTaskStarredAction,
    private val observeTaskSortOption: ObserveTaskSortOptionUseCase,
    private val saveTaskSortOptionAction: SaveTaskSortOptionAction,
    private val observeTaskListViewMode: ObserveTaskListViewModeUseCase,
    private val saveTaskListViewModeAction: SaveTaskListViewModeAction,
    private val updateTaskStatusAction: UpdateTaskStatusAction,
    private val observeTaskImageSummaries: ObserveTaskImageSummariesUseCase,
    private val localDaySignal: LocalDaySignal,
    private val taskDueTextProvider: TaskDueTextProvider = PlainTaskDueTextProvider,
    accountBoundaryExecutor: AccountBoundaryExecutor? = null,
) : ViewModel() {

    data class SectionGroup(
        val category: ActiveTaskListSection,
        val tasks: List<Task>
    )

    data class ListProjection(
        val completedTasks: List<Task> = emptyList(),
        val groupedActiveTasks: List<SectionGroup> = emptyList(),
    )

    enum class ActiveTaskListSection {
        OVERDUE,
        UPCOMING
    }

    private val mutationLauncher = ForegroundMutationLauncher(
        accountBoundaryExecutor,
        viewModelScope,
    )
    private val taskMutationFailureEvents = TaskMutationFailureEventStore()
    val taskMutationFailureEvent = taskMutationFailureEvents.event
    private val completionHandler = TaskCompletionHandler(
        toggleTaskCompleteAction,
        viewModelScope,
        accountBoundaryExecutor,
        mutationLauncher::launch,
        onMutationBoundaryRejected = {
            taskMutationFailureEvents.publish(TaskMutationFailureReason.BOUNDARY_CHANGED)
        },
        onMutationFailure = {
            taskMutationFailureEvents.publish(TaskMutationFailureReason.OPERATION_FAILED)
        },
        onMutationRejected = {
            taskMutationFailureEvents.publish(TaskMutationFailureReason.OPERATION_FAILED)
        },
    )
    val taskPendingSeriesChoice = completionHandler.taskPendingSeriesChoice

    private val readGeneration = MutableStateFlow(0L)
    private val formattingContexts = localDaySignal.formattingContexts { taskDueTextProvider.formattingContextKey }

    private data class Read(
        val generation: Long,
        val mode: TaskListViewMode?,
        val status: TaskListLoadState,
        val content: TaskListState? = null,
    ) {
        fun render(previous: TaskListState): TaskListState = content ?: TaskListState(
            loadState = status,
            viewMode = mode ?: previous.viewMode,
            categoryName = previous.categoryName,
            sortOption = previous.sortOption,
        )
    }

    val state: StateFlow<TaskListState> = readGeneration.flatMapLatest { generation ->
        flow {
            emit(Read(generation, null, TaskListLoadState.LOADING))
            emitAll(observeTaskListViewMode().distinctUntilChanged().flatMapLatest { mode ->
                // A list-only failure must leave the mode preference subscribed.
                flow {
                    emit(Read(generation, mode, TaskListLoadState.LOADING))
                    projectMode(mode).collect { emit(Read(generation, mode, TaskListLoadState.READY, it)) }
                }.catch { error ->
                    if (error is CancellationException) throw error
                    emit(Read(generation, mode, TaskListLoadState.ERROR))
                }
            }.buffer(0))
        }.catch { error ->
            if (error is CancellationException) throw error
            emit(Read(generation, null, TaskListLoadState.ERROR))
        }
    }.buffer(0)
        .flowOn(Dispatchers.Default)
        .filter { it.generation == readGeneration.value }
        .runningFold(TaskListState()) { previous, read -> read.render(previous) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000, 0), TaskListState())

    private fun projectMode(mode: TaskListViewMode): Flow<TaskListState> {
        val list = mode == TaskListViewMode.LIST
        val categoryName = if (filter is TaskListFilter.Category) {
            observeAllCategories().map { categories -> categories.find { it.id == filter.id }?.name.orEmpty() }
                .distinctUntilChanged()
        } else flowOf("")
        val projector = TaskRowProjector(taskDueTextProvider)
        val tasks = observeTasksForFilter.displayRows(filter, includeContent = list)
        val rows = combine(tasks, formattingContexts) { items, context ->
            val style = if (list) TaskDueStyle.LIST else TaskDueStyle.MATRIX
            items to projector.project(items, style, context, includePreviews = list)
        }
        val content = if (list) {
            combine(rows, observeTaskSortOption(), localDaySignal.dates) { (items, texts), sort, today ->
                val (completed, active) = items.partition { it.status == TaskStatus.DONE }
                TaskListState(
                    loadState = TaskListLoadState.READY,
                    viewMode = mode,
                    sortOption = sort,
                    listProjection = ListProjection(completed, groupActiveTasks(active.sortedFor(sort), today)),
                    previews = texts.previews,
                    dueText = texts.dueTexts,
                )
            }.withTaskImages(observeTaskImageSummaries, { it.dueText.keys }) { state, summaries ->
                state.copy(images = summaries)
            }
        } else {
            combine(rows, observeTaskSortOption()) { (items, texts), sort ->
                TaskListState(
                    loadState = TaskListLoadState.READY,
                    viewMode = mode,
                    sortOption = sort,
                    tasksByStatus = boardColumns(items, sort),
                    dueText = texts.dueTexts,
                )
            }
        }
        return combine(content, categoryName) { state, name -> state.copy(categoryName = name) }
    }

    fun onIntent(intent: TaskListIntent): Boolean {
        when (intent) {
            TaskListIntent.Retry -> readGeneration.update { it + 1 }
            is TaskListIntent.SetSortOption -> setSortOption(intent.option)
            is TaskListIntent.SetViewMode -> setViewMode(intent.mode)
            is TaskListIntent.ToggleComplete -> toggleComplete(intent.task)
            is TaskListIntent.ToggleStar -> toggleStar(intent.task)
            is TaskListIntent.MoveToStatus -> moveTaskToStatus(intent.task, intent.status)
            is TaskListIntent.ResolveSeries -> if (state.value.loadState == TaskListLoadState.READY) {
                completionHandler.resolve(intent.response)
            }
            is TaskListIntent.ConsumeFailure -> return taskMutationFailureEvents.consume(intent.event)
        }
        return true
    }

    private fun toggleComplete(task: Task) {
        if (state.value.loadState != TaskListLoadState.READY) return
        completionHandler.toggleComplete(task.id, task.status, task.recurrenceType, task.deadline)
    }

    private fun toggleStar(task: Task) {
        if (state.value.loadState != TaskListLoadState.READY) return
        val starred = !task.isStarred
        mutationLauncher.launch(
            onBoundaryRejected = {
                taskMutationFailureEvents.publish(TaskMutationFailureReason.BOUNDARY_CHANGED)
            },
            onFailure = {
                taskMutationFailureEvents.publish(TaskMutationFailureReason.OPERATION_FAILED)
            },
        ) {
            when (toggleTaskStarredAction(task.id, starred = starred)) {
                is TaskWriteResult.Updated, TaskWriteResult.NoOp -> Unit
                is TaskWriteResult.CompletionChoiceRequired,
                TaskWriteResult.DraftRetained,
                TaskWriteResult.Missing,
                TaskWriteResult.StaleOccurrence,
                -> taskMutationFailureEvents.publish(TaskMutationFailureReason.OPERATION_FAILED)
            }
        }
    }

    private fun setSortOption(option: TaskSortOption) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                saveTaskSortOptionAction(option)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                log.e(error) { "Saving task sort option failed" }
            }
        }
    }

    private fun setViewMode(mode: TaskListViewMode) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                saveTaskListViewModeAction(mode)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                log.e(error) { "Saving task list view mode failed" }
            }
        }
    }

    private fun moveTaskToStatus(
        task: Task,
        targetStatus: TaskStatus
    ) {
        if (state.value.loadState != TaskListLoadState.READY || targetStatus == task.status) return
        if (targetStatus == TaskStatus.DONE && task.status != TaskStatus.DONE) {
            toggleComplete(task)
        } else {
            mutationLauncher.launch(
                onBoundaryRejected = {
                    taskMutationFailureEvents.publish(TaskMutationFailureReason.BOUNDARY_CHANGED)
                },
                onFailure = {
                    taskMutationFailureEvents.publish(TaskMutationFailureReason.OPERATION_FAILED)
                },
            ) {
                when (updateTaskStatusAction(task.id, targetStatus).value) {
                    is TaskWriteResult.Updated, TaskWriteResult.NoOp -> Unit
                    is TaskWriteResult.CompletionChoiceRequired,
                    TaskWriteResult.DraftRetained,
                    TaskWriteResult.Missing,
                    TaskWriteResult.StaleOccurrence,
                    -> taskMutationFailureEvents.publish(TaskMutationFailureReason.OPERATION_FAILED)
                }
            }
        }
    }

    private fun groupActiveTasks(
        tasks: List<Task>,
        today: LocalDate,
    ): List<SectionGroup> {
        val startOfToday =
            startOfDayLocalMillis(today.year, today.monthNumber, today.dayOfMonth)
        val (overdueTasks, upcomingTasks) = tasks.partition { it.deadline != null && it.deadline < startOfToday }

        return buildList {
            if (overdueTasks.isNotEmpty()) {
                add(SectionGroup(ActiveTaskListSection.OVERDUE, overdueTasks))
            }
            if (upcomingTasks.isNotEmpty()) {
                add(SectionGroup(ActiveTaskListSection.UPCOMING, upcomingTasks))
            }
        }
    }

}
