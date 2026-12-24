package com.udnahc.opentasks.viewmodel

import com.udnahc.opentasks.data.auth.AccountBoundaryExecutor
import com.udnahc.opentasks.data.auth.withForegroundActionBoundary
import com.udnahc.opentasks.data.model.Category
import com.udnahc.opentasks.domain.action.category.AddCategoryAction
import com.udnahc.opentasks.domain.usecase.category.ObserveAllCategoriesUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class EditorLoadState { LOADING, READY, ERROR }

enum class CategoryCreationState { IDLE, SAVING, FAILED, CREATED }

data class CategoryPickerState(
    val query: String = "",
    val categories: List<Category> = emptyList(),
    val loadState: EditorLoadState = EditorLoadState.LOADING,
)

@OptIn(ExperimentalCoroutinesApi::class)
internal fun <K, T> Flow<K>.editorRows(
    scope: CoroutineScope,
    load: MutableStateFlow<EditorLoadState>,
    observe: (K) -> Flow<List<T>>,
): StateFlow<List<T>> = flatMapLatest { key ->
    flow<Pair<EditorLoadState, List<T>?>> {
        emit(EditorLoadState.LOADING to null)
        observe(key).collect { emit(EditorLoadState.READY to it) }
    }.catch { error ->
        if (error is CancellationException) throw error
        emit(EditorLoadState.ERROR to null)
    }
}.transform { (state, rows) ->
    // Publish after the flatMapLatest buffer so READY observers can sample the new rows.
    if (rows != null) emit(rows)
    load.value = state
}.stateIn(scope, SharingStarted.WhileSubscribed(5000), emptyList())

/**
 * Shared category-picker state for the owning screen ViewModel.
 *
 * Each delegate is scoped to its caller so search state cannot leak between
 * task-list and task-form picker instances.
 */
class CategoryPickerDelegate(
    observeAllCategories: ObserveAllCategoriesUseCase,
    private val addCategoryAction: AddCategoryAction,
    private val scope: CoroutineScope,
    private val accountBoundaryExecutor: AccountBoundaryExecutor? = addCategoryAction.accountBoundaryExecutor,
    filterDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val openingBoundary = accountBoundaryExecutor?.captureForegroundBoundary()
    private val generation = MutableStateFlow(0L)
    private val load = MutableStateFlow(EditorLoadState.LOADING)
    val loadState: StateFlow<EditorLoadState> = load.asStateFlow()
    private val creation = MutableStateFlow(CategoryCreationState.IDLE)
    val creationState: StateFlow<CategoryCreationState> = creation.asStateFlow()

    val categories: StateFlow<List<Category>> = generation.editorRows(scope, load) { observeAllCategories() }

    fun retryLoad() {
        generation.update { it + 1 }
    }

    private val searchQuery = MutableStateFlow("")
    val categorySearchQuery: StateFlow<String> = searchQuery.asStateFlow()

    internal val pickerState = combine(categories, searchQuery, loadState) { rows, query, status ->
        CategoryPickerState(
            query = query,
            categories = if (query.isBlank()) rows else rows.filter { it.name.contains(query, ignoreCase = true) },
            loadState = status,
        )
    }.flowOn(filterDispatcher)
        .stateIn(scope, SharingStarted.WhileSubscribed(0, 0), CategoryPickerState())

    val filteredCategories: StateFlow<List<Category>> = pickerState.map { it.categories }
        .stateIn(scope, SharingStarted.WhileSubscribed(0, 0), emptyList())

    fun setCategorySearchQuery(query: String) {
        searchQuery.value = query
    }

    fun addCategory(name: String) {
        val previous = creation.value
        if (previous == CategoryCreationState.SAVING || previous == CategoryCreationState.CREATED) return
        if (!creation.compareAndSet(previous, CategoryCreationState.SAVING)) return
        scope.launch {
            try {
                accountBoundaryExecutor.withForegroundActionBoundary(openingBoundary) {
                    addCategoryAction(name)
                }
                creation.value = CategoryCreationState.CREATED
            } catch (cancelled: CancellationException) {
                creation.value = CategoryCreationState.IDLE
                throw cancelled
            } catch (_: Exception) {
                creation.value = CategoryCreationState.FAILED
            }
        }
    }

    fun acknowledgeCreation() {
        creation.update { if (it == CategoryCreationState.SAVING) it else CategoryCreationState.IDLE }
    }
}
