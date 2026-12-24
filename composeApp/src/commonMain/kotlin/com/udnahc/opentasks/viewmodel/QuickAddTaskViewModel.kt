package com.udnahc.opentasks.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.udnahc.opentasks.data.auth.AccountBoundaryExecutor
import com.udnahc.opentasks.data.auth.AccountBoundaryRejectedException
import com.udnahc.opentasks.data.extensions.localMillisToLocalDateTime
import com.udnahc.opentasks.data.extensions.localNow
import com.udnahc.opentasks.data.model.Category
import com.udnahc.opentasks.data.model.TaskFormData
import com.udnahc.opentasks.domain.action.task.AddTaskAction
import com.udnahc.opentasks.domain.usecase.category.ObserveAllCategoriesUseCase
import com.udnahc.opentasks.domain.usecase.task.ParseQuickTaskInputUseCase
import com.udnahc.opentasks.domain.usecase.task.QuickTaskCreationContext
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDateTime
import org.lighthousegames.logging.logging

private val log = logging("QuickAddTaskViewModel")

class QuickAddTaskViewModel(
    private val context: QuickTaskCreationContext,
    observeAllCategories: ObserveAllCategoriesUseCase,
    private val parser: ParseQuickTaskInputUseCase,
    private val addTaskAction: AddTaskAction,
    private val accountBoundaryExecutor: AccountBoundaryExecutor,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    referenceTimeProvider: () -> LocalDateTime = { localMillisToLocalDateTime(localNow()) },
) : ViewModel() {
    val categoryLookup: StateFlow<QuickAddCategoryLookup> = observeAllCategories()
        .map<List<Category>, QuickAddCategoryLookup> { categories ->
            QuickAddCategoryLookup.Ready(categories.firstOrNull { it.id == context.categoryId }?.name)
        }
        .onStart { emit(QuickAddCategoryLookup.Loading) }
        .catch { error ->
            if (error is CancellationException) throw error
            emit(QuickAddCategoryLookup.Failed)
        }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), QuickAddCategoryLookup.Loading)

    private val reference = referenceTimeProvider()
    private val openingBoundary = accountBoundaryExecutor.captureForegroundBoundary()
    private val state = MutableStateFlow(stateFor("", emptySet()))
    val uiState = state.asStateFlow()
    val saveEvent: StateFlow<QuickAddTaskSaveEvent?> = uiState.map { it.saveEvent }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    fun onIntent(intent: QuickAddTaskIntent.Action) {
        when (intent) {
            is QuickAddTaskIntent.InputChanged -> state.update {
                if (it.canEdit) stateFor(intent.input, it.dismissedSignatures) else it
            }
            is QuickAddTaskIntent.DismissToken -> state.update { current ->
                if (current.canEdit && current.activeTokens.any { it.signature == intent.signature }) {
                    stateFor(current.input, current.dismissedSignatures + intent.signature)
                } else current
            }
            is QuickAddTaskIntent.ErrorShown -> state.update {
                if (it.failure === intent.failure) it.copy(operation = QuickAddOperation.Editing) else it
            }
            QuickAddTaskIntent.Save -> save()
        }
    }

    fun onIntent(intent: QuickAddTaskIntent.ConsumeSaveEvent): Boolean {
        val current = state.value
        return current.saveEvent === intent.event &&
            state.compareAndSet(current, current.copy(operation = QuickAddOperation.Saved(null)))
    }

    // Claim synchronously in the navigation callback so a second tap cannot also save the task.
    fun onIntent(intent: QuickAddTaskIntent.OpenFullEditor): TaskFormData? {
        val current = state.value
        if (!current.canEdit || openingBoundary == null ||
            accountBoundaryExecutor.captureForegroundBoundary() != openingBoundary
        ) return null
        if (!state.compareAndSet(current, current.copy(operation = QuickAddOperation.Transferred))) return null
        return current.editorSeed(context)
    }

    private fun save() {
        val current = state.value
        if (!current.canSave || !state.compareAndSet(current, current.copy(operation = QuickAddOperation.Saving))) return
        val boundary = accountBoundaryExecutor.captureForegroundBoundary()
        viewModelScope.launch(ioDispatcher) {
            val outcome = try {
                if (boundary == null || boundary != openingBoundary) throw AccountBoundaryRejectedException()
                val result = current.parseResult
                val committed = accountBoundaryExecutor.withForegroundBoundary(boundary) {
                    addTaskAction(
                        title = result.cleanedTitle,
                        content = "",
                        subtasks = "",
                        priority = context.priority,
                        deadline = result.deadline,
                        isAllDay = result.isAllDay,
                        recurrenceType = result.recurrenceType,
                        categoryId = context.categoryId,
                    )
                }
                QuickAddOperation.Saved(QuickAddTaskSaveEvent.Saved(committed.value.id, committed.postCommitWarning))
            } catch (error: CancellationException) {
                state.update { it.copy(operation = QuickAddOperation.Editing) }
                throw error
            } catch (error: Exception) {
                log.e(error) { "Failed to save a quick task" }
                QuickAddOperation.Failed()
            }
            state.update { it.copy(operation = outcome) }
        }
    }

    private fun stateFor(input: String, dismissed: Set<String>) = QuickAddTaskUiState(
        input = input,
        parseResult = parser(
            rawInput = input,
            reference = reference,
            context = context,
            suppressedTokenSignatures = dismissed,
        ),
        dismissedSignatures = dismissed,
    )
}
