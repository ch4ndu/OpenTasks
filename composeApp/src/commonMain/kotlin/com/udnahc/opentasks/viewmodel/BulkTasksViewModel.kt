package com.udnahc.opentasks.viewmodel

import androidx.annotation.MainThread
import androidx.compose.runtime.mutableStateSetOf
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    internal var visibleIds: Set<String> = rows.mapTo(mutableSetOf()) { it.task.id }
        private set

    internal constructor(
        rows: List<WorkflowTaskRow>,
        categories: List<Category>,
        previousIds: Set<String>,
    ) : this(rows, categories, loading = false) {
        // Compare membership during projection so Main can check identity even after a reorder.
        if (visibleIds == previousIds) visibleIds = previousIds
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
    // Main owns both sets. Keep hidden IDs across read failures and publish O(1) immutable snapshots.
    private val selection = mutableStateSetOf<String>()
    private val visibleSelection = mutableStateSetOf<String>()
    private var visibleIds: Set<String> = emptySet()
    private val _selectedIds = MutableStateFlow<Set<String>>(emptySet())
    val selectedIds = _selectedIds.asStateFlow()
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
            var previousIds = emptySet<String>()
            val visible = combine(tasks.displayRows(), day.dates) { all, today ->
                val bounds = TaskFilterDay(today)
                all.filter { it.status != TaskStatus.DONE && (filter == null || filter.includes(it, bounds)) }
                    .sortedFor(TaskSortOption.BY_TITLE)
            }
            emitAll(combine(visible, categories(), day.formattingContexts { due.formattingContextKey }) { items, lists, context ->
                BulkTasksState(projector.workflowRows(items, lists, context), lists, previousIds)
                    .also { previousIds = it.visibleIds }
            })
        }.catch { error ->
            if (error is CancellationException) throw error
            emit(BulkTasksState(loading = false, error = true))
        }
    }.flowOn(Dispatchers.Default)
        .onEach { reconcile(it.visibleIds) }
        .onCompletion { reconcile(emptySet()) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000, 0), BulkTasksState())

    @MainThread
    fun onIntent(intent: BulkTasksIntent) {
        val current = state.value
        if (intent != BulkTasksIntent.Retry && (busy.value || current.loading || current.error)) return
        when (intent) {
            BulkTasksIntent.Retry -> readGeneration.update { it + 1 }
            BulkTasksIntent.Clear -> replaceSelection(emptySet())
            BulkTasksIntent.SelectAll -> replaceSelection(current.visibleIds)
            is BulkTasksIntent.Toggle -> {
                if (selection.remove(intent.id)) {
                    visibleSelection.remove(intent.id)
                } else if (intent.id in current.visibleIds) {
                    selection.add(intent.id)
                    visibleSelection.add(intent.id)
                }
                _selectedIds.value = visibleSelection.toSet()
            }
            is BulkTasksIntent.Apply -> apply(current, intent.change)
        }
    }

    private fun replaceSelection(ids: Set<String>) {
        selection.clear()
        selection.addAll(ids)
        visibleSelection.clear()
        visibleSelection.addAll(ids)
        _selectedIds.value = visibleSelection.toSet()
    }

    private fun reconcile(ids: Set<String>) {
        if (visibleIds === ids) return
        visibleIds = ids
        if (selection.isEmpty()) return
        visibleSelection.clear()
        if (ids.isNotEmpty()) visibleSelection.addAll(selection.filter { it in ids })
        _selectedIds.value = visibleSelection.toSet()
    }

    private fun apply(current: BulkTasksState, change: BulkTaskChange) {
        reconcile(current.visibleIds)
        val ids = visibleSelection.toSet()
        if (ids.isEmpty() || !_busy.compareAndSet(false, true)) return
        _result.value = null
        fun failed() {
            viewModelScope.launch(Dispatchers.Main.immediate) {
                _result.value = BulkTaskResult(emptySet(), ids)
                _busy.value = false
            }
        }
        launcher.launch(onBoundaryRejected = ::failed, onFailure = { failed() }) {
            try {
                val outcome = update(ids, change)
                withContext(Dispatchers.Main.immediate) {
                    selection.removeAll(outcome.succeeded)
                    visibleSelection.removeAll(outcome.succeeded)
                    _selectedIds.value = visibleSelection.toSet()
                    _result.value = outcome
                    _busy.value = false
                }
            } catch (cancelled: CancellationException) {
                _busy.value = false
                throw cancelled
            }
        }
    }
}
