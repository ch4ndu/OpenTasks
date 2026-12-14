package com.udnahc.opentasks.viewmodel

import com.udnahc.opentasks.data.model.TaskFormData
import com.udnahc.opentasks.domain.action.task.ConflictChoice

internal sealed interface ConflictReviewIntent {
    sealed interface Action : ConflictReviewIntent

    data object Retry : Action
    data object DismissBanner : Action
    data object Open : Action
    data class OpenTask(val taskId: String) : Action
    data class Select(val item: ReviewItem) : Action
    data object Close : Action
    data object Back : Action
    data class Later(val item: ReviewItem, val field: ReviewField) : Action
    data class Choose(val item: ReviewItem, val field: ReviewField, val choice: ConflictChoice) : Action
    data class ConfirmDiscard(val item: ReviewItem, val show: Boolean) : Action
    data class Discard(val item: ReviewItem) : Action
    data class SaveAsNew(val item: ReviewItem) : Action
    data class CancelRecovery(val request: TaskRecovery) : Action
    data class SaveRecovery(val request: TaskRecovery, val form: TaskFormData) : Action
    data class ConsumeSavedTask(val id: String) : ConflictReviewIntent
}

internal fun ConflictReviewState.select(item: ReviewItem): ConflictReviewState {
    if (!open || busy || selected != null || items.none { it === item }) return this
    return copy(
        selected = item,
        selectionRevision = selectionRevision + 1,
        visibleFields = emptyList(),
        actionFailed = false,
    )
}

internal fun ConflictReviewState.leaveSelection(close: Boolean): ConflictReviewState {
    if (busy) return this
    val exit = close || editorTaskId != null || items.size == 1
    return copy(
        open = open && !exit,
        editorTaskId = null,
        selected = null,
        visibleFields = emptyList(),
        confirmingDiscard = false,
        actionFailed = false,
        oversizedField = null,
    )
}

internal fun ConflictReviewState.defer(item: ReviewItem, field: ReviewField): ConflictReviewState {
    if (busy || selected !== item || visibleFields.none { it === field }) return this
    val remaining = visibleFields.filterNot { it === field }
    return if (remaining.isEmpty()) leaveSelection(close = false) else copy(visibleFields = remaining)
}
