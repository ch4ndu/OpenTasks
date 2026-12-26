package com.udnahc.opentasks.viewmodel

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.udnahc.opentasks.data.auth.AccountBoundaryExecutor
import com.udnahc.opentasks.data.extensions.startOfDayLocalMillis
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.TaskCategory
import com.udnahc.opentasks.data.model.TaskListViewMode
import com.udnahc.opentasks.data.model.TaskPriority
import com.udnahc.opentasks.data.model.TaskStatus
import com.udnahc.opentasks.domain.action.task.TaskCompletionHandler
import com.udnahc.opentasks.domain.action.task.TaskWriteResult
import com.udnahc.opentasks.domain.action.task.ToggleTaskCompleteAction
import com.udnahc.opentasks.domain.action.task.ToggleTaskStarredAction
import com.udnahc.opentasks.domain.action.task.UpdateTaskStatusAction
import com.udnahc.opentasks.domain.usecase.category.ObserveAllCategoriesUseCase
import com.udnahc.opentasks.domain.usecase.attachment.ObserveTaskImageSummariesUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveTasksByPriorityUseCase
import com.udnahc.opentasks.domain.usecase.task.PlainTaskDueTextProvider
import com.udnahc.opentasks.domain.usecase.task.TaskDueTextProvider
import com.udnahc.opentasks.domain.usecase.task.TaskDueStyle
import com.udnahc.opentasks.domain.usecase.task.TaskRowProjector
import com.udnahc.opentasks.domain.time.LocalDaySignal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus

@OptIn(ExperimentalCoroutinesApi::class)
class MatrixViewModel(
    private val observeTasksByPriority: ObserveTasksByPriorityUseCase,
    private val observeAllCategories: ObserveAllCategoriesUseCase,
    toggleTaskCompleteAction: ToggleTaskCompleteAction,
    private val toggleTaskStarredAction: ToggleTaskStarredAction,
    private val updateTaskStatusAction: UpdateTaskStatusAction,
    private val observeTaskImageSummaries: ObserveTaskImageSummariesUseCase,
    private val localDaySignal: LocalDaySignal,
    private val taskDueTextProvider: TaskDueTextProvider = PlainTaskDueTextProvider,
    accountBoundaryExecutor: AccountBoundaryExecutor? = null,
) : ViewModel() {

    data class TaskCategoryGroup(
        val category: TaskCategory,
        val tasks: List<Task>
    )

    data class PriorityProjection(
        val visibleTasks: List<Task> = emptyList(),
        val totalCount: Int = visibleTasks.size,
    ) {
        val hasMore: Boolean get() = totalCount > visibleTasks.size
    }

    private val readGeneration = MutableStateFlow(0L)
    private val selectedPriority = MutableStateFlow(TaskPriority.HIGH)
    private val viewMode = MutableStateFlow(TaskListViewMode.LIST)
    private val taskMutationFailureEvents = TaskMutationFailureEventStore()
    val taskMutationFailureEvent = taskMutationFailureEvents.event
    private val mutationLauncher = ForegroundMutationLauncher(
        accountBoundaryExecutor,
        viewModelScope,
    )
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

    private val formattingContexts = localDaySignal.formattingContexts { taskDueTextProvider.formattingContextKey }

    val classicState = overview(MATRIX_VISIBLE_TASK_LIMIT)
    val reimaginedState = overview(7)
    val classicDetailState = detail(reimagined = false)
    val reimaginedDetailState = detail(reimagined = true)

    private fun overview(limit: Int): StateFlow<MatrixState> = readGeneration.flatMapLatest {
        flow {
            emit(MatrixState())
            val projector = TaskRowProjector(taskDueTextProvider)
            val groups = observeTasksByPriority.displayRows(includeContent = false)
            val rows = combine(groups, formattingContexts) { tasks, context ->
                val projections = TaskPriority.entries.associateWith { priority ->
                    val items = tasks[priority].orEmpty()
                    PriorityProjection(items.take(limit), items.size)
                }
                val visible = projections.values.flatMap { it.visibleTasks }
                val labels = projector.project(visible, TaskDueStyle.MATRIX, context, includePreviews = false)
                MatrixState(
                    loadState = MatrixLoadState.READY,
                    projections = projections,
                    dueText = labels.dueTexts,
                    totalCount = projections.values.sumOf { it.totalCount },
                )
            }
            emitAll(rows.withTaskImages(observeTaskImageSummaries, { it.dueText.keys }) { state, summaries ->
                state.copy(images = summaries)
            })
        }.catch { error ->
            if (error is CancellationException) throw error
            emit(MatrixState(loadState = MatrixLoadState.ERROR))
        }
    }.flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000, 0), MatrixState())

    private fun detail(reimagined: Boolean): StateFlow<QuadrantState> {
        val modes = if (reimagined) flowOf(TaskListViewMode.LIST) else viewMode
        return combine(selectedPriority, modes, readGeneration) { priority, mode, _ ->
            QuadrantState(priority, mode)
        }.flatMapLatest { loading ->
            flow {
                emit(loading)
                emitAll(projectDetail(loading, reimagined))
            }.catch { error ->
                if (error is CancellationException) throw error
                emit(loading.copy(loadState = MatrixLoadState.ERROR))
            }
        }.buffer(0)
            .runningFold(QuadrantState()) { previous, next -> previous.retainDuringRetry(next) }
            .flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000, 0), QuadrantState())
    }

    private fun projectDetail(selection: QuadrantState, reimagined: Boolean): Flow<QuadrantState> {
        val classicList = !reimagined && selection.viewMode == TaskListViewMode.LIST
        val tasks = observeTasksByPriority.quadrantRows(selection.priority, includeContent = classicList)
        val projector = TaskRowProjector(taskDueTextProvider)
        val rows = combine(tasks, formattingContexts) { items, context ->
            val texts = projector.project(items, TaskDueStyle.MATRIX, context, includePreviews = classicList)
            selection.copy(
                loadState = MatrixLoadState.READY,
                tasks = items,
                dueText = texts.dueTexts,
                previews = texts.previews,
            )
        }
        return when {
            reimagined -> rows.withTaskImages(observeTaskImageSummaries, { it.dueText.keys }) { state, summaries ->
                state.copy(images = summaries)
            }
            classicList -> {
                val names = observeAllCategories().map { categories -> categories.associate { it.id to it.name } }
                val grouped = combine(rows, localDaySignal.dates) { state, today ->
                    state.copy(categorizedTasks = categorize(state.tasks, today))
                }
                combine(grouped, names) { state, categories -> state.copy(categoryNames = categories) }
            }
            else -> rows.map { it.copy(tasksByStatus = boardColumns(it.tasks)) }
        }
    }

    private var activeSurface: MatrixSurface? = null

    private fun isSurfaceReadReady(surface: MatrixSurface?, priority: TaskPriority?, taskId: String): Boolean {
        // Inactive projections retain their last ready value during the subscription timeout.
        if (surface != activeSurface) return false
        return when (surface) {
            MatrixSurface.CLASSIC_OVERVIEW, MatrixSurface.REIMAGINED_OVERVIEW -> {
                val state = if (surface == MatrixSurface.CLASSIC_OVERVIEW) classicState.value else reimaginedState.value
                state.loadState == MatrixLoadState.READY &&
                    state.projections.values.any { group -> group.visibleTasks.any { it.id == taskId } }
            }
            MatrixSurface.CLASSIC_DETAIL, MatrixSurface.REIMAGINED_DETAIL -> {
                val classic = surface == MatrixSurface.CLASSIC_DETAIL
                val state = if (classic) classicDetailState.value else reimaginedDetailState.value
                state.loadState == MatrixLoadState.READY && priority == selectedPriority.value &&
                    state.priority == priority && (!classic || state.viewMode == viewMode.value) &&
                    state.tasks.any { it.id == taskId }
            }
            null -> false
        }
    }

    fun onIntent(intent: MatrixIntent): Boolean {
        when (intent) {
            is MatrixIntent.SetActiveSurface -> activeSurface = intent.surface
            MatrixIntent.Retry -> readGeneration.update { it + 1 }
            is MatrixIntent.SelectPriority -> selectedPriority.value = intent.priority
            is MatrixIntent.SetViewMode -> viewMode.value = intent.mode
            is MatrixIntent.ToggleComplete -> {
                if (isSurfaceReadReady(intent.surface, intent.priority, intent.task.id)) toggleComplete(intent.task)
            }
            is MatrixIntent.ToggleStar -> {
                if (isSurfaceReadReady(intent.surface, intent.priority, intent.task.id)) toggleStar(intent.task)
            }
            is MatrixIntent.MoveToStatus -> {
                if (isSurfaceReadReady(intent.surface, intent.priority, intent.task.id)) moveTaskToStatus(intent.task, intent.status)
            }
            is MatrixIntent.ResolveSeries -> {
                if (intent.response.decision == TaskSeriesResponse.Decision.DISMISS ||
                    isSurfaceReadReady(intent.surface, intent.priority, intent.response.choice.taskId)
                ) {
                    completionHandler.resolve(intent.response)
                }
            }
            is MatrixIntent.ConsumeFailure -> return taskMutationFailureEvents.consume(intent.event)
        }
        return true
    }

    private fun toggleComplete(task: Task) = completionHandler.toggleComplete(
        task.id, task.status, task.recurrenceType, task.deadline,
    )

    private fun moveTaskToStatus(
        task: Task,
        targetStatus: TaskStatus
    ) {
        if (targetStatus == task.status) return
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

    private fun toggleStar(task: Task) {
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

    private fun categorize(
        tasks: List<Task>,
        today: LocalDate,
    ): List<TaskCategoryGroup> {
        val tomorrow = today.plus(1, DateTimeUnit.DAY)
        val next7 = today.plus(7, DateTimeUnit.DAY)
        val startOfToday = startOfDayLocalMillis(today.year, today.monthNumber, today.dayOfMonth)
        val startOfTomorrow =
            startOfDayLocalMillis(tomorrow.year, tomorrow.monthNumber, tomorrow.dayOfMonth)
        val endOfNext7Days = startOfDayLocalMillis(next7.year, next7.monthNumber, next7.dayOfMonth)

        val incomplete = tasks.filter { it.status != TaskStatus.DONE }
        val completed = tasks.filter { it.status == TaskStatus.DONE }

        return listOf(
            TaskCategoryGroup(
                TaskCategory.OVERDUE,
                incomplete.filter { it.deadline != null && it.deadline < startOfToday }
                    .sortedBy { it.deadline },
            ),
            TaskCategoryGroup(
                TaskCategory.TODAY,
                incomplete.filter { it.deadline != null && it.deadline >= startOfToday && it.deadline < startOfTomorrow }
                    .sortedBy { it.deadline },
            ),
            TaskCategoryGroup(
                TaskCategory.NEXT_7_DAYS,
                incomplete.filter { it.deadline != null && it.deadline >= startOfTomorrow && it.deadline < endOfNext7Days }
                    .sortedBy { it.deadline },
            ),
            TaskCategoryGroup(
                TaskCategory.LATER,
                incomplete.filter { it.deadline != null && it.deadline >= endOfNext7Days }
                    .sortedBy { it.deadline },
            ),
            TaskCategoryGroup(
                TaskCategory.NO_DATE,
                incomplete.filter { it.deadline == null }.sortedBy { it.createdAt },
            ),
            TaskCategoryGroup(
                TaskCategory.COMPLETED,
                completed.sortedByDescending { it.updatedAt },
            ),
        )
    }
}

private const val MATRIX_VISIBLE_TASK_LIMIT = 6
