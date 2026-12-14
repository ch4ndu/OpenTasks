package com.udnahc.opentasks.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.udnahc.opentasks.data.auth.AccountBoundaryExecutor
import com.udnahc.opentasks.data.model.*
import com.udnahc.opentasks.domain.action.task.*
import com.udnahc.opentasks.domain.time.LocalDaySignal
import com.udnahc.opentasks.domain.usecase.task.*
import com.udnahc.opentasks.domain.usecase.category.ObserveAllCategoriesUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.*

sealed interface BulkTasksIntent {
    data object Retry : BulkTasksIntent
    data class Toggle(val id: String) : BulkTasksIntent
    data object SelectAll : BulkTasksIntent
    data object Clear : BulkTasksIntent
    data class Apply(val change: BulkTaskChange) : BulkTasksIntent
}

data class BulkTasksState(
    val rows: List<WorkflowTaskRow> = emptyList(),
    val categories: List<Category> = emptyList(),
    val loading: Boolean = true,
    val error: Boolean = false,
) {
    internal val visibleIds: Set<String> = rows.mapTo(mutableSetOf()) { it.task.id }

    internal fun select(previous: Set<String>, intent: BulkTasksIntent): Set<String> = when (intent) {
        is BulkTasksIntent.Toggle -> when (intent.id) {
            in previous -> previous - intent.id
            in visibleIds -> previous + intent.id
            else -> previous
        }
        BulkTasksIntent.SelectAll -> visibleIds
        BulkTasksIntent.Clear -> emptySet()
        is BulkTasksIntent.Apply, BulkTasksIntent.Retry -> previous
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class BulkTasksViewModel(
    filter: TaskListFilter?,
    tasks: ObserveAllTasksUseCase,
    categories: ObserveAllCategoriesUseCase,
    day: LocalDaySignal,
    due: TaskDueTextProvider,
    private val update: BulkUpdateTasksAction,
    boundary: AccountBoundaryExecutor,
) : ViewModel() {
    private val selection = MutableStateFlow<Set<String>>(emptySet())
    private val launcher = ForegroundMutationLauncher(boundary, viewModelScope)
    private val _busy = MutableStateFlow(false)
    val busy = _busy.asStateFlow()
    private val _result = MutableStateFlow<BulkTaskResult?>(null)
    val result = _result.asStateFlow()
    private val readGeneration = MutableStateFlow(0L)

    val state = readGeneration.flatMapLatest {
        flow {
            emit(BulkTasksState())
            val projector = TaskRowProjector(due)
            val visible = combine(tasks.displayRows(), day.dates) { all, today ->
                val bounds = TaskFilterDay(today)
                all.filter { it.status != TaskStatus.DONE && (filter == null || filter.includes(it, bounds)) }
                    .sortedFor(TaskSortOption.BY_TITLE)
            }
            emitAll(combine(visible, categories(), day.formattingContexts { due.formattingContextKey }) { items, lists, context ->
                BulkTasksState(projector.workflowRows(items, lists, context), lists, loading = false)
            })
        }.catch { error ->
            if (error is CancellationException) throw error
            emit(BulkTasksState(loading = false, error = true))
        }
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000, 0), BulkTasksState())

    val selectedIds = combine(state, selection) { rows, selected -> selected.intersect(rows.visibleIds) }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(0, 0), emptySet())

    fun onIntent(intent: BulkTasksIntent) {
        val current = state.value
        when (intent) {
            BulkTasksIntent.Retry -> readGeneration.update { it + 1 }
            BulkTasksIntent.Clear, BulkTasksIntent.SelectAll, is BulkTasksIntent.Toggle -> {
                if (!busy.value && !current.loading && !current.error) selection.update { current.select(it, intent) }
            }
            is BulkTasksIntent.Apply -> {
                if (!busy.value && !current.loading && !current.error) apply(current, intent.change)
            }
        }
    }

    private fun apply(current: BulkTasksState, change: BulkTaskChange) {
        // Read the synchronous selection even if the UI has not collected its latest count.
        val ids = selection.value.intersect(current.visibleIds)
        if (ids.isEmpty() || !_busy.compareAndSet(false, true)) return
        _result.value = null
        fun failed() {
            _result.value = BulkTaskResult(emptySet(), ids)
            _busy.value = false
        }
        launcher.launch(onBoundaryRejected = ::failed, onFailure = { failed() }) {
            try {
                val outcome = update(ids, change)
                selection.update { it - outcome.succeeded }
                _result.value = outcome
                _busy.value = false
            } catch (cancelled: CancellationException) {
                _busy.value = false
                throw cancelled
            }
        }
    }
}
