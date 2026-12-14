package com.udnahc.opentasks.viewmodel

import com.udnahc.opentasks.data.model.TaskFormData
import com.udnahc.opentasks.data.repository.PostCommitWarning
import com.udnahc.opentasks.domain.usecase.task.QuickTaskCreationContext
import com.udnahc.opentasks.domain.usecase.task.QuickTaskParseResult
import com.udnahc.opentasks.domain.usecase.task.QuickTaskToken

sealed interface QuickAddTaskIntent {
    sealed interface Action : QuickAddTaskIntent
    data class InputChanged(val input: String) : Action
    data class DismissToken(val signature: String) : Action
    data object Save : Action
    data class ErrorShown(val failure: QuickAddOperation.Failed) : Action
    data class ConsumeSaveEvent(val event: QuickAddTaskSaveEvent) : QuickAddTaskIntent
    data object OpenFullEditor : QuickAddTaskIntent
}

sealed interface QuickAddOperation {
    data object Editing : QuickAddOperation
    data object Saving : QuickAddOperation
    class Failed : QuickAddOperation
    data class Saved(val event: QuickAddTaskSaveEvent?) : QuickAddOperation
    data object Transferred : QuickAddOperation
}

data class QuickAddTaskUiState(
    val input: String,
    val parseResult: QuickTaskParseResult,
    val operation: QuickAddOperation = QuickAddOperation.Editing,
    internal val dismissedSignatures: Set<String> = emptySet(),
) {
    val activeTokens: List<QuickTaskToken> = parseResult.recognizedTokens.filter { it.isActive }
    val isSaving: Boolean get() = operation == QuickAddOperation.Saving
    val isSaved: Boolean get() = operation is QuickAddOperation.Saved
    val failure: QuickAddOperation.Failed? get() = operation as? QuickAddOperation.Failed
    val saveFailed: Boolean get() = failure != null
    val saveEvent: QuickAddTaskSaveEvent? get() = (operation as? QuickAddOperation.Saved)?.event
    val canEdit: Boolean get() = operation == QuickAddOperation.Editing || saveFailed
    val canSave: Boolean get() = canEdit && parseResult.cleanedTitle.isNotBlank()

    internal fun editorSeed(context: QuickTaskCreationContext) = TaskFormData(
        title = parseResult.cleanedTitle,
        content = "",
        priority = context.priority,
        categoryId = context.categoryId,
        deadline = parseResult.deadline,
        isAllDay = parseResult.isAllDay,
        recurrence = parseResult.recurrenceType,
    )
}

sealed interface QuickAddCategoryLookup {
    data object Loading : QuickAddCategoryLookup
    data class Ready(val name: String?) : QuickAddCategoryLookup
    data object Failed : QuickAddCategoryLookup
}

sealed interface QuickAddTaskSaveEvent {
    class Saved(
        val taskId: String,
        val postCommitWarning: PostCommitWarning? = null,
    ) : QuickAddTaskSaveEvent
}
