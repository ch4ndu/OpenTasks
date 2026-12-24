package com.udnahc.opentasks.viewmodel

import com.udnahc.opentasks.data.attachment.AttachmentFilePolicy
import com.udnahc.opentasks.data.attachment.PickedImage
import com.udnahc.opentasks.data.model.Attachment
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.TaskEditorSnapshot
import com.udnahc.opentasks.data.model.TaskFormData
import com.udnahc.opentasks.data.repository.PostCommitWarning
import com.udnahc.opentasks.domain.action.task.FormCompletionScope
import com.udnahc.opentasks.domain.action.task.TaskWriteNormalizer

sealed interface TaskFormIntent {
    sealed interface Action : TaskFormIntent
    data class OpenTask(val taskId: String) : Action
    data object RetryLoad : Action
    data object RetryImages : Action
    data class AddPendingImage(val image: PickedImage) : Action
    data class RemovePendingImage(val image: PickedImage) : Action
    data object DiscardPendingImages : Action
    data object DismissPendingImageLimit : Action
    data class RemoveTaskImage(val attachment: Attachment) : Action
    data class SetShortlisted(val taskId: String, val shortlisted: Boolean) : Action

    data object RetryCategories : Action
    data class CategorySearchChanged(val query: String) : Action
    data class AddCategory(val name: String) : Action
    data class AcknowledgeCategoryCreation(val revision: Long) : Action

    sealed interface Write : Action
    data class SaveNewTask(val formData: TaskFormData, val sourceNoteId: String? = null) : Write
    data class SaveExistingTask(val taskId: String, val formData: TaskFormData) : Write
    data class DeleteTask(val taskId: String) : Write
    data class ConfirmCompletion(val choice: PendingFormCompletion, val scope: FormCompletionScope) : Write
    data class DismissCompletion(val choice: PendingFormCompletion) : Action

    sealed interface Acknowledgement : TaskFormIntent
    data class ConsumeSaveEvent(val event: TaskFormSaveEvent) : Acknowledgement
    data class ConsumeTaskMutationFailure(val event: TaskMutationFailureEvent) : Acknowledgement
}

// A dismissed dialog may be reopened with an identical draft and occurrence.
class PendingFormCompletion(
    val taskId: String,
    val formData: TaskFormData,
    val expectedOccurrence: Long,
)

data class TaskFormCompletionState(val choice: PendingFormCompletion, val enabled: Boolean)

data class TaskFormCategoryCreation(val state: CategoryCreationState, val revision: Long)

data class TaskFormImages(
    val taskId: String? = null,
    val loadState: EditorLoadState = EditorLoadState.LOADING,
    val rows: List<Attachment> = emptyList(),
)

data class TaskFormUiState(
    val taskId: String? = null,
    val operation: TaskFormIntent.Write? = null,
    val saveEvent: TaskFormSaveEvent? = null,
    val pendingFormCompletion: PendingFormCompletion? = null,
    val retainedFormDraft: TaskFormData? = null,
    val pendingImages: List<PickedImage> = emptyList(),
    val pendingImageLimitReached: Boolean = false,
    val isShortlistPending: Boolean = false,
    val createdTaskId: String? = null,
    val imageRetry: TaskFormImageRetry? = null,
) {
    val isSaving: Boolean get() = operation != null
    internal val canSubmit: Boolean get() = !isSaving && saveEvent == null && createdTaskId == null
    internal val canChangeImages: Boolean get() = canSubmit && pendingFormCompletion == null

    internal fun begin(write: TaskFormIntent.Write): TaskFormUiState? {
        if (!canSubmit) return null
        return when (write) {
            is TaskFormIntent.SaveNewTask -> {
                if (taskId != null || pendingFormCompletion != null || write.formData.openingTask != null) return null
                copy(operation = write, retainedFormDraft = write.formData)
            }
            is TaskFormIntent.SaveExistingTask -> {
                if ((taskId != null && taskId != write.taskId) || pendingFormCompletion != null) return null
                val opening = write.formData.openingTask
                if (opening != null && opening.id != write.taskId) return null
                copy(taskId = write.taskId, operation = write, retainedFormDraft = write.formData)
            }
            is TaskFormIntent.DeleteTask -> {
                if (taskId != null && taskId != write.taskId) return null
                if (pendingFormCompletion != null && pendingFormCompletion.taskId != write.taskId) return null
                copy(operation = write)
            }
            is TaskFormIntent.ConfirmCompletion ->
                if (pendingFormCompletion === write.choice) copy(operation = write) else null
        }
    }

    internal fun addImage(image: PickedImage, limit: Long = AttachmentFilePolicy.MAX_PENDING_BYTES): TaskFormUiState {
        if (!canChangeImages || pendingImages.any { it.id == image.id }) return this
        if (!AttachmentFilePolicy.fitsPendingBudget(pendingImages, image, limit)) {
            return copy(pendingImageLimitReached = true)
        }
        return copy(pendingImages = pendingImages + image)
    }

    internal fun removeImage(image: PickedImage) = copy(
        pendingImages = pendingImages.filterNot { it.id == image.id },
        retainedFormDraft = retainedFormDraft?.let { draft ->
            draft.copy(pendingImages = draft.pendingImages.filterNot { it.id == image.id })
        },
    )

    internal fun discardImages() = copy(
        pendingImages = emptyList(),
        retainedFormDraft = retainedFormDraft?.copy(pendingImages = emptyList()),
    )

    internal fun finish(event: TaskFormSaveEvent): TaskFormUiState {
        val next = copy(operation = null, saveEvent = event)
        return when (event) {
            is TaskFormSaveEvent.Error, is TaskFormSaveEvent.DeleteError -> next
            is TaskFormSaveEvent.ReviewRequired,
            is TaskFormSaveEvent.StaleOccurrence,
            is TaskFormSaveEvent.Missing -> next.copy(pendingFormCompletion = null)
            is TaskFormSaveEvent.DraftRetained -> {
                // Deletion may race the first Save, before the user agrees to omit images.
                val confirmed = retainedFormDraft?.pendingImages?.isEmpty() == true
                next.copy(
                    pendingFormCompletion = null,
                    pendingImages = if (confirmed) emptyList() else pendingImages,
                    retainedFormDraft = null,
                    imageRetry = null,
                )
            }
            is TaskFormSaveEvent.Deleted -> next.copy(
                pendingFormCompletion = null, retainedFormDraft = null, pendingImages = emptyList(), imageRetry = null,
            )
            is TaskFormSaveEvent.Saved -> next.copy(
                pendingFormCompletion = null,
                retainedFormDraft = null,
                imageRetry = null,
                createdTaskId = if (operation is TaskFormIntent.SaveNewTask) event.committedTask?.id else null,
            )
            is TaskFormSaveEvent.TaskCreatedWithImageError -> next.copy(
                retainedFormDraft = null, imageRetry = null, createdTaskId = event.taskId,
            )
            is TaskFormSaveEvent.ImagesFailed -> next.copy(
                pendingFormCompletion = null,
                imageRetry = imageRetry?.copy(warning = null),
            )
        }
    }
}

data class TaskFormImageRetry(
    val submitted: TaskFormData,
    val committedTask: Task,
    val warning: PostCommitWarning?,
    val committedSnapshot: TaskEditorSnapshot? = null,
) {
    // The picker must start from one committed occurrence before either time can be edited.
    internal val editorForm = submitted.copy(
        deadline = committedTask.deadline,
        endDeadline = committedTask.endDeadline,
        openingTask = committedTask,
        openingRange = committedSnapshot?.storedRange,
        openingCompletedAtUtc = committedSnapshot?.completedAtUtc,
    )

    internal fun matches(form: TaskFormData): Boolean {
        val draft = form.copy(pendingImages = emptyList())
        return draft == editorForm || draft == submitted
    }

    // Compare new edits against the submitted fields still visible in the live editor.
    // Completion may have advanced the occurrence or cleared recurrence for the entire series.
    internal fun updateAfterCommit(form: TaskFormData): TaskFormData {
        val baseline = editorForm.copy(
            status = committedTask.status,
            recurrence = committedTask.recurrenceType,
            openingTask = null,
        )
        return form.copy(
            status = if (form.status == submitted.status) baseline.status else form.status,
            recurrence = if (form.recurrence == submitted.recurrence) baseline.recurrence else form.recurrence,
            openingTask = TaskWriteNormalizer().overlayForm(committedTask, baseline),
            openingRange = committedSnapshot?.storedRange,
            openingCompletedAtUtc = committedSnapshot?.completedAtUtc,
        )
    }
}
