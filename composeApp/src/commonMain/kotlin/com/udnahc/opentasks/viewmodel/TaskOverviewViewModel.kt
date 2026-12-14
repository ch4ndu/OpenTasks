package com.udnahc.opentasks.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.udnahc.opentasks.data.auth.AccountBoundaryExecutor
import com.udnahc.opentasks.data.model.Category
import com.udnahc.opentasks.data.model.TaskListFilter
import com.udnahc.opentasks.domain.action.category.AddCategoryAction
import com.udnahc.opentasks.domain.usecase.category.ObserveAllCategoriesUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveTaskOverviewCountsUseCase
import com.udnahc.opentasks.domain.usecase.task.taskOverviewSmartFilters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.runningFold
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

sealed interface TaskOverviewIntent {
    data object Retry : TaskOverviewIntent
    data class AddCategory(val name: String) : TaskOverviewIntent
    data class AcknowledgeCreation(val revision: Long) : TaskOverviewIntent
}

data class SmartViewCount(val filter: TaskListFilter, val count: Int)

data class ListCount(val category: Category, val count: Int)

data class TaskOverviewState(
    val shortlistCount: Int = 0,
    val smartViews: List<SmartViewCount> = taskOverviewSmartFilters.map { SmartViewCount(it, 0) },
    val lists: List<ListCount> = emptyList(),
    val loadState: EditorLoadState = EditorLoadState.READY,
)

class TaskOverviewViewModel(
    observeTaskOverviewCounts: ObserveTaskOverviewCountsUseCase,
    observeAllCategories: ObserveAllCategoriesUseCase,
    addCategoryAction: AddCategoryAction,
    accountBoundaryExecutor: AccountBoundaryExecutor? = null,
) : ViewModel() {

    private val categoryPicker = CategoryPickerDelegate(
        observeAllCategories,
        addCategoryAction,
        viewModelScope,
        accountBoundaryExecutor,
    )

    val creationState = categoryPicker.creationState
    private val revision = MutableStateFlow(0L)
    val creationRevision = revision.asStateFlow()

    private data class Counts(
        val state: EditorLoadState,
        val values: Map<TaskListFilter, Int> = emptyMap(),
    )

    private val generation = MutableStateFlow(0L)
    private val loadingCounts = Counts(EditorLoadState.LOADING)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val counts = generation.flatMapLatest {
        flow {
            emit(loadingCounts)
            observeTaskOverviewCounts().collect { emit(Counts(EditorLoadState.READY, it)) }
        }.catch { error ->
            if (error is CancellationException) throw error
            emit(Counts(EditorLoadState.ERROR))
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000, 0), loadingCounts)

    private val initialState = TaskOverviewState(smartViews = emptyList(), loadState = EditorLoadState.LOADING)

    val state: StateFlow<TaskOverviewState> = combine(
        counts, categoryPicker.categories, categoryPicker.loadState,
    ) { counts, _, categoryState ->
        when {
            counts.state == EditorLoadState.ERROR || categoryState == EditorLoadState.ERROR ->
                initialState.copy(loadState = EditorLoadState.ERROR)
            counts.state == EditorLoadState.LOADING || categoryState == EditorLoadState.LOADING -> initialState
            else -> {
                // Sample on the delegate's dispatcher: combine may still hold its initial empty list.
                val categories = categoryPicker.categories.value
                withContext(Dispatchers.Default) {
                    TaskOverviewState(
                        shortlistCount = counts.values[TaskListFilter.Shortlist] ?: 0,
                        smartViews = taskOverviewSmartFilters.map { SmartViewCount(it, counts.values[it] ?: 0) },
                        lists = categories.map { category ->
                            ListCount(category, counts.values[TaskListFilter.Category(category.id)] ?: 0)
                        },
                    )
                }
            }
        }
    }.runningFold(initialState) { previous, next ->
        if (next.loadState == EditorLoadState.READY) next else previous.copy(loadState = next.loadState)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000, 0), initialState)

    fun onIntent(intent: TaskOverviewIntent) {
        when (intent) {
            TaskOverviewIntent.Retry -> {
                if (categoryPicker.loadState.value == EditorLoadState.ERROR) categoryPicker.retryLoad()
                if (counts.value.state == EditorLoadState.ERROR) generation.update { it + 1 }
            }
            is TaskOverviewIntent.AddCategory -> {
                when (creationState.value) {
                    CategoryCreationState.IDLE, CategoryCreationState.FAILED -> {
                        revision.update { it + 1 }
                        categoryPicker.addCategory(intent.name)
                    }
                    CategoryCreationState.SAVING, CategoryCreationState.CREATED -> Unit
                }
            }
            is TaskOverviewIntent.AcknowledgeCreation -> {
                if (revision.value == intent.revision) categoryPicker.acknowledgeCreation()
            }
        }
    }
}
