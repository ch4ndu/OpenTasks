package com.udnahc.opentasks.viewmodel

import com.udnahc.opentasks.domain.time.LocalDaySignal
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.udnahc.opentasks.data.auth.AccountBoundaryExecutor
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.TaskSortOption
import com.udnahc.opentasks.domain.action.task.SetTaskShortlistedAction
import com.udnahc.opentasks.domain.action.task.TaskCompletionHandler
import com.udnahc.opentasks.domain.action.task.TaskWriteResult
import com.udnahc.opentasks.domain.action.task.ToggleTaskCompleteAction
import com.udnahc.opentasks.domain.usecase.category.ObserveAllCategoriesUseCase
import com.udnahc.opentasks.domain.usecase.settings.ObserveTaskSortOptionUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveShortlistUseCase
import com.udnahc.opentasks.domain.usecase.task.PlainTaskDueTextProvider
import com.udnahc.opentasks.domain.usecase.task.ShortlistSnapshot
import com.udnahc.opentasks.domain.usecase.task.ShortlistSuggestion
import com.udnahc.opentasks.domain.usecase.task.TaskDueTextProvider
import com.udnahc.opentasks.domain.usecase.task.sortedFor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.runningFold
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update

sealed interface ShortlistIntent {
    data object Retry : ShortlistIntent
    data class ToggleComplete(val task: Task) : ShortlistIntent
    data class SetShortlisted(val taskId: String, val shortlisted: Boolean) : ShortlistIntent
    data class ResolveSeries(val response: TaskSeriesResponse) : ShortlistIntent
    data class ConsumeFailure(val event: TaskMutationFailureEvent) : ShortlistIntent
}

data class ShortlistRow(
    val task: Task,
    val metaText: String,
    val isOverdue: Boolean,
)

data class ShortlistSuggestionGroup(
    val suggestion: ShortlistSuggestion,
    val rows: List<ShortlistRow>,
)

data class ShortlistUiState(
    val toTackle: List<ShortlistRow> = emptyList(),
    val dueOutsideCount: Int = 0,
    val loadState: EditorLoadState = EditorLoadState.READY,
)

data class ShortlistChooserState(
    val suggestions: List<ShortlistSuggestionGroup> = emptyList(),
    val allTasks: List<ShortlistRow> = emptyList(),
    val loadState: EditorLoadState = EditorLoadState.READY,
)

class ShortlistViewModel(
    private val observeShortlist: ObserveShortlistUseCase,
    observeAllCategories: ObserveAllCategoriesUseCase,
    observeTaskSortOption: ObserveTaskSortOptionUseCase,
    toggleTaskCompleteAction: ToggleTaskCompleteAction,
    private val setTaskShortlistedAction: SetTaskShortlistedAction,
    localDaySignal: LocalDaySignal,
    private val taskDueTextProvider: TaskDueTextProvider = PlainTaskDueTextProvider,
    accountBoundaryExecutor: AccountBoundaryExecutor? = null,
) : ViewModel() {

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

    private val _pendingTaskIds = MutableStateFlow<Set<String>>(emptySet())
    val pendingTaskIds = _pendingTaskIds.asStateFlow()

    private data class CachedDueText(val deadline: Long?, val text: String)

    private val cacheMutex = Mutex()
    private val dueTexts = mutableMapOf<String, CachedDueText>()
    private var currentSource: RowSources? = null

    private data class Read(val state: EditorLoadState, val source: RowSources? = null)
    private val generation = MutableStateFlow(0L)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val sources = generation.flatMapLatest {
        flow {
            emit(Read(EditorLoadState.LOADING))
            emitAll(combine(
                observeShortlist(),
                observeAllCategories(),
                observeTaskSortOption(),
                localDaySignal.formattingContexts { taskDueTextProvider.formattingContextKey },
            ) { snapshot, categories, sort, context ->
                val source = RowSources(snapshot, categories.associate { it.id to it.name }, sort, context)
                updateCache(source)
                Read(EditorLoadState.READY, source)
            })
        }.catch { error ->
            if (error is CancellationException) throw error
            completionHandler.dismissSeriesChoice()
            emit(Read(EditorLoadState.ERROR))
        }
    }.flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000, 0), Read(EditorLoadState.LOADING))

    fun onIntent(intent: ShortlistIntent): Boolean {
        when (intent) {
            ShortlistIntent.Retry -> generation.update { it + 1 }
            is ShortlistIntent.ConsumeFailure -> return taskMutationFailureEvents.consume(intent.event)
            is ShortlistIntent.ToggleComplete -> {
                if (sources.value.state != EditorLoadState.READY) return false
                val task = intent.task
                completionHandler.toggleComplete(task.id, task.status, task.recurrenceType, task.deadline)
            }
            is ShortlistIntent.ResolveSeries -> {
                if (sources.value.state != EditorLoadState.READY) return false
                completionHandler.resolve(intent.response)
            }
            is ShortlistIntent.SetShortlisted -> setShortlisted(intent.taskId, intent.shortlisted)
        }
        return true
    }

    private suspend fun updateCache(source: RowSources) {
        cacheMutex.withLock {
            if (currentSource?.formattingContext != source.formattingContext) {
                dueTexts.clear()
            } else if (dueTexts.isNotEmpty() && currentSource?.snapshot !== source.snapshot) {
                val liveTasks = source.snapshot.shortlisted.asSequence() + source.snapshot.candidates.asSequence()
                dueTexts.keys.retainAll(liveTasks.map { it.id }.toSet())
            }
            currentSource = source
        }
    }

    private val initialState = ShortlistUiState(loadState = EditorLoadState.LOADING)
    val uiState: StateFlow<ShortlistUiState> = sources
        .runningFold(initialState) { previous, read ->
            val source = read.source ?: return@runningFold previous.copy(loadState = read.state)
            ShortlistUiState(
                toTackle = source.rows(source.snapshot.shortlisted),
                dueOutsideCount = source.snapshot.dueOutsideCount,
            )
        }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000, 0), initialState)

    fun chooserState(showAllTasks: Boolean): Flow<ShortlistChooserState> = sources
        .runningFold(ShortlistChooserState(loadState = EditorLoadState.LOADING)) { previous, read ->
            val source = read.source ?: return@runningFold previous.copy(loadState = read.state)
            if (showAllTasks) {
                ShortlistChooserState(allTasks = source.rows(source.snapshot.candidates))
            } else {
                val groups = observeShortlist.suggestions(source.snapshot).map { (suggestion, tasks) ->
                    ShortlistSuggestionGroup(suggestion, source.rows(tasks))
                }
                ShortlistChooserState(suggestions = groups)
            }
        }
        .flowOn(Dispatchers.Default)

    private class RowSources(
        val snapshot: ShortlistSnapshot,
        val categoryNames: Map<String, String>,
        val sort: TaskSortOption,
        val formattingContext: String,
    )

    private suspend fun RowSources.rows(tasks: List<Task>): List<ShortlistRow> =
        tasks.sortedBy { it.id }.sortedFor(sort).map { task ->
            ShortlistRow(
                task = task,
                metaText = listOf(categoryNames[task.categoryId].orEmpty(), dueText(task))
                    .filter { it.isNotEmpty() }.joinToString(" · "),
                isOverdue = task.id in snapshot.overdueIds,
            )
        }

    private suspend fun RowSources.dueText(task: Task): String = cacheMutex.withLock {
        // A projection can finish after sources has published a newer snapshot.
        if (this != currentSource) return@withLock taskDueTextProvider.matrixDueText(task)
        val cached = dueTexts[task.id]
        if (cached != null && cached.deadline == task.deadline) return@withLock cached.text
        taskDueTextProvider.matrixDueText(task).also { dueTexts[task.id] = CachedDueText(task.deadline, it) }
    }

    private fun setShortlisted(taskId: String, shortlisted: Boolean) {
        if (sources.value.state != EditorLoadState.READY) return
        if (taskId in _pendingTaskIds.getAndUpdate { it + taskId }) return
        val release = { _pendingTaskIds.update { it - taskId } }
        mutationLauncher.launch(
            onBoundaryRejected = {
                release()
                taskMutationFailureEvents.publish(TaskMutationFailureReason.BOUNDARY_CHANGED)
            },
            onFailure = {
                taskMutationFailureEvents.publish(TaskMutationFailureReason.OPERATION_FAILED)
            },
        ) {
            try {
                when (setTaskShortlistedAction(taskId, shortlisted)) {
                    is TaskWriteResult.Updated,
                    TaskWriteResult.NoOp,
                    -> Unit
                    is TaskWriteResult.CompletionChoiceRequired,
                    TaskWriteResult.DraftRetained,
                    TaskWriteResult.Missing,
                    TaskWriteResult.StaleOccurrence,
                    -> taskMutationFailureEvents.publish(TaskMutationFailureReason.OPERATION_FAILED)
                }
            } finally {
                release()
            }
        }
    }
}
