package com.udnahc.opentasks.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.udnahc.opentasks.data.auth.AccountBoundaryExecutor
import com.udnahc.opentasks.data.auth.AccountBoundaryRejectedException
import com.udnahc.opentasks.data.auth.isRemote
import com.udnahc.opentasks.data.attachment.AttachmentFilePolicy
import com.udnahc.opentasks.data.attachment.PickedImage
import com.udnahc.opentasks.data.model.Attachment
import com.udnahc.opentasks.data.model.NotifyBeforeUnit
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.TaskEditorSnapshot
import com.udnahc.opentasks.data.model.StoredTaskRange
import com.udnahc.opentasks.data.model.TaskFormData
import com.udnahc.opentasks.domain.action.attachment.AddTaskImageAction
import com.udnahc.opentasks.domain.action.attachment.RemoveTaskImageAction
import com.udnahc.opentasks.domain.action.category.AddCategoryAction
import com.udnahc.opentasks.domain.action.task.AddTaskAction
import com.udnahc.opentasks.domain.action.task.DeleteTaskAction
import com.udnahc.opentasks.domain.action.task.UpdateTaskAction
import com.udnahc.opentasks.domain.attachment.PendingTaskImageHandoff
import com.udnahc.opentasks.domain.action.task.FormCompletionScope
import com.udnahc.opentasks.domain.action.task.TaskReviewRequiredException
import com.udnahc.opentasks.domain.action.task.TaskWriteIntent
import com.udnahc.opentasks.domain.action.task.SetTaskShortlistedAction
import com.udnahc.opentasks.domain.action.task.TaskWriteResult
import com.udnahc.opentasks.domain.usecase.category.ObserveAllCategoriesUseCase
import com.udnahc.opentasks.domain.usecase.attachment.ObserveTaskImagesUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveTaskByIdUseCase
import com.udnahc.opentasks.data.repository.CommittedMutation
import com.udnahc.opentasks.data.repository.PostCommitWarning
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.IO
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.ensureActive
import org.lighthousegames.logging.logging

private val log = logging("TaskFormViewModel")

sealed class TaskFormSaveEvent {
    data class Saved(
        val formData: TaskFormData,
        val postCommitWarning: PostCommitWarning? = null,
        val committedTask: Task? = null,
    ) : TaskFormSaveEvent()
    data class TaskCreatedWithImageError(
        val taskId: String,
        val formData: TaskFormData,
        val failedImages: List<PickedImage>,
        val error: Throwable,
        val postCommitWarning: PostCommitWarning? = null,
        val committedTask: Task? = null,
    ) : TaskFormSaveEvent()

    data class ImagesFailed(
        val formData: TaskFormData,
        val failedImages: List<PickedImage>,
        val error: Throwable,
        val postCommitWarning: PostCommitWarning? = null,
        val committedTask: Task? = null,
    ) : TaskFormSaveEvent()

    data class Error(val error: Throwable) : TaskFormSaveEvent()
    data class DeleteError(val error: Throwable) : TaskFormSaveEvent()
    data class StaleOccurrence(val formData: TaskFormData) : TaskFormSaveEvent()
    data class ReviewRequired(val taskId: String) : TaskFormSaveEvent()
    data object DraftRetained : TaskFormSaveEvent()
    data object Missing : TaskFormSaveEvent()
    data class Deleted(val postCommitWarning: PostCommitWarning? = null) : TaskFormSaveEvent()
}

sealed interface TaskFormDestinationState {
    data object Loading : TaskFormDestinationState
    data object ReadError : TaskFormDestinationState
    data class Ready(
        val task: Task,
        val readFailed: Boolean = false,
        val storedRange: StoredTaskRange? = null,
    ) : TaskFormDestinationState
    data object Missing : TaskFormDestinationState
}

// Keep an already-mounted remote editor alive. A missing first read still means Missing.
internal fun TaskFormDestinationState.Ready.afterDeletion() =
    copy(task = task.copy(isDeleted = true), readFailed = false)

data class PendingFormCompletion(
    val taskId: String,
    val formData: TaskFormData,
    val expectedOccurrence: Long,
)

class TaskFormViewModel(
    private val observeTaskByIdUseCase: ObserveTaskByIdUseCase,
    observeAllCategories: ObserveAllCategoriesUseCase,
    private val addTaskAction: AddTaskAction,
    private val updateTaskAction: UpdateTaskAction,
    private val deleteTaskAction: DeleteTaskAction,
    private val observeTaskImagesUseCase: ObserveTaskImagesUseCase,
    private val addTaskImageAction: AddTaskImageAction,
    private val removeTaskImageAction: RemoveTaskImageAction,
    addCategoryAction: AddCategoryAction,
    private val pendingTaskImageHandoff: PendingTaskImageHandoff = PendingTaskImageHandoff(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val accountBoundaryExecutor: AccountBoundaryExecutor? = null,
    private val setTaskShortlistedAction: SetTaskShortlistedAction,
) : ViewModel() {

    private val _taskId = MutableStateFlow<String?>(null)
    private val _pendingImages = MutableStateFlow<List<PickedImage>>(emptyList())
    private val _saveEvent = MutableStateFlow<TaskFormSaveEvent?>(null)
    val saveEvent: StateFlow<TaskFormSaveEvent?> = _saveEvent
    val pendingImages: StateFlow<List<PickedImage>> = _pendingImages
    private val _isSaving = MutableStateFlow(false)
    val isSaving: StateFlow<Boolean> = _isSaving
    private val _pendingFormCompletion = MutableStateFlow<PendingFormCompletion?>(null)
    val pendingFormCompletion: StateFlow<PendingFormCompletion?> = _pendingFormCompletion
    private val _retainedFormDraft = MutableStateFlow<TaskFormData?>(null)
    val retainedFormDraft: StateFlow<TaskFormData?> = _retainedFormDraft
    private val mutationLauncher = ForegroundMutationLauncher(
        accountBoundaryExecutor,
        viewModelScope,
        ioDispatcher,
    )
    private val taskMutationFailureEvents = TaskMutationFailureEventStore()
    val taskMutationFailureEvent = taskMutationFailureEvents.event
    private val _isShortlistPending = MutableStateFlow(false)
    val isShortlistPending: StateFlow<Boolean> = _isShortlistPending
    private val categoryPicker = CategoryPickerDelegate(
        observeAllCategories,
        addCategoryAction,
        viewModelScope,
        accountBoundaryExecutor,
    )

    private val readGeneration = MutableStateFlow(0L)
    private val openingBoundary = accountBoundaryExecutor?.captureForegroundBoundary()
    private val keepDeletedDraft = openingBoundary?.mode?.isRemote == true

    private fun isOpeningBoundaryCurrent() = accountBoundaryExecutor == null ||
        openingBoundary != null && accountBoundaryExecutor.captureForegroundBoundary() == openingBoundary

    private fun launchEditorMutation(
        onBoundaryRejected: () -> Unit = {},
        onFailure: (Throwable) -> Unit = {},
        action: suspend () -> Unit,
    ) = mutationLauncher.launch(onBoundaryRejected, onFailure) {
        // A delayed editor callback may arrive after a different account has already mounted.
        if (!isOpeningBoundaryCurrent()) throw AccountBoundaryRejectedException()
        action()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    val destinationState: StateFlow<TaskFormDestinationState> = _taskId.flatMapLatest { id ->
        if (id == null) return@flatMapLatest flowOf(TaskFormDestinationState.Loading)
        var opening: TaskFormDestinationState.Ready? = null
        var retained: TaskFormDestinationState.Ready? = null
        readGeneration.flatMapLatest {
            flow { emitAll(observeTaskByIdUseCase.forEditor(id)) }
                .map<TaskEditorSnapshot?, TaskFormDestinationState> { snapshot ->
                    if (!isOpeningBoundaryCurrent()) return@map TaskFormDestinationState.Missing
                    val ready = snapshot?.let {
                        TaskFormDestinationState.Ready(it.task, storedRange = it.storedRange)
                    } ?: opening?.afterDeletion()
                    if (keepDeletedDraft && opening == null) opening = ready
                    retained = ready
                    ready ?: TaskFormDestinationState.Missing
                }
                .onStart {
                    emit(retained ?: TaskFormDestinationState.Loading)
                }
                .catch { error ->
                    if (error is CancellationException) throw error
                    emit(retained?.copy(readFailed = true)
                        ?: TaskFormDestinationState.ReadError)
                }
        }
    }.stateIn(
        viewModelScope,
        // The remote collector protects the opening graph until this editor entry is cleared.
        if (keepDeletedDraft) SharingStarted.Lazily else SharingStarted.WhileSubscribed(5000),
        TaskFormDestinationState.Loading,
    )

    fun retryLoad() {
        readGeneration.update { it + 1 }
    }

    private val imageGeneration = MutableStateFlow(0L)
    private val imageLoad = MutableStateFlow(EditorLoadState.LOADING)
    val imageLoadState: StateFlow<EditorLoadState> = imageLoad
    private val pendingLimit = MutableStateFlow(false)
    val pendingImageLimitReached: StateFlow<Boolean> = pendingLimit

    val editTaskImages: StateFlow<List<Attachment>> =
        combine(_taskId.filterNotNull(), imageGeneration) { id, _ -> id }
            .editorRows(viewModelScope, imageLoad) { id -> observeTaskImagesUseCase(id) }

    fun retryImages() {
        imageGeneration.update { it + 1 }
    }

    fun dismissPendingImageLimit() {
        pendingLimit.value = false
    }

    val categoryLoadState = categoryPicker.loadState
    val categoryCreationState = categoryPicker.creationState
    fun retryCategories() = categoryPicker.retryLoad()
    fun acknowledgeCategoryCreation() = categoryPicker.acknowledgeCreation()
    val categories = categoryPicker.categories
    val categorySearchQuery = categoryPicker.categorySearchQuery
    val filteredCategories = categoryPicker.filteredCategories

    fun setTaskId(taskId: String) {
        if (_taskId.value == taskId) return
        imageLoad.value = EditorLoadState.LOADING
        _taskId.value = taskId
        _pendingImages.value = if (isOpeningBoundaryCurrent()) {
            pendingTaskImageHandoff.take(taskId, openingBoundary)
        } else emptyList()
    }

    /** Claims and clears the current event so only one collector performs its effect. */
    fun consumeSaveEvent(event: TaskFormSaveEvent): Boolean =
        _saveEvent.compareAndSet(expect = event, update = null)

    fun setCategorySearchQuery(query: String) {
        categoryPicker.setCategorySearchQuery(query)
    }

    fun addPendingImage(image: PickedImage) = addPendingImage(image, AttachmentFilePolicy.MAX_PENDING_BYTES)

    internal fun addPendingImage(image: PickedImage, limit: Long) {
        if (!isOpeningBoundaryCurrent()) return
        while (true) {
            val images = _pendingImages.value
            if (images.any { it.id == image.id }) return
            if (!AttachmentFilePolicy.fitsPendingBudget(images, image, limit)) {
                pendingLimit.value = true
                return
            }
            if (_pendingImages.compareAndSet(images, images + image)) return
        }
    }

    fun removePendingImage(image: PickedImage) {
        _pendingImages.update { images -> images.filterNot { it.id == image.id } }
        _retainedFormDraft.update { draft ->
            draft?.copy(pendingImages = draft.pendingImages.filterNot { it.id == image.id })
        }
    }

    fun discardPendingImages() {
        _pendingImages.value = emptyList()
        _retainedFormDraft.update { it?.copy(pendingImages = emptyList()) }
    }

    fun saveNewTask(formData: TaskFormData, sourceNoteId: String? = null) {
        if (!_isSaving.compareAndSet(expect = false, update = true)) return
        launchEditorMutation(
            onBoundaryRejected = { handleMutationFailure(AccountBoundaryRejectedException()) },
            onFailure = ::handleMutationFailure,
        ) {
            try {
                val committed = addTaskAction(
                    title = formData.title,
                    content = formData.content,
                    subtasks = formData.subtasks,
                    priority = formData.priority,
                    deadline = formData.deadline,
                    endDeadline = formData.endDeadline,
                    isAllDay = formData.isAllDay,
                    notifyBeforeValue = formData.reminderDays,
                    notifyBeforeUnit = formData.notifyBeforeUnit(),
                    recurrenceType = formData.recurrence,
                    categoryId = formData.categoryId,
                    section = formData.section,
                    location = formData.location,
                    url = formData.url,
                    organizer = formData.organizer,
                    eventStatus = formData.eventStatus,
                    attendees = formData.attendees,
                    durationReminders = formData.durationReminders,
                    dateReminders = formData.dateReminders,
                    status = formData.status,
                    sourceNoteId = sourceNoteId,
                )
                val task = committed.value
                val imageResult = savePendingImages(task.id)
                if (imageResult.failedImages.isEmpty()) {
                    publishSaveEvent(TaskFormSaveEvent.Saved(formData, committed.postCommitWarning, task))
                } else {
                    pendingTaskImageHandoff.put(task.id, imageResult.failedImages, openingBoundary)
                    publishSaveEvent(
                        TaskFormSaveEvent.TaskCreatedWithImageError(
                            taskId = task.id,
                            committedTask = task,
                            formData = formData,
                            failedImages = imageResult.failedImages,
                            error = imageResult.error,
                            postCommitWarning = committed.postCommitWarning,
                        )
                    )
                }
            } finally {
                _isSaving.value = false
            }
        }
    }

    fun saveExistingTask(taskId: String, formData: TaskFormData) {
        if (formData.openingTask?.id?.let { it != taskId } == true || _pendingFormCompletion.value != null) return
        if (!_isSaving.compareAndSet(expect = false, update = true)) return
        _retainedFormDraft.value = formData
        launchEditorMutation(
            onBoundaryRejected = { handleMutationFailure(AccountBoundaryRejectedException()) },
            onFailure = ::handleMutationFailure,
        ) {
            try {
                val committed = updateTaskAction(taskId, TaskWriteIntent.FormUpdate(formData))
                handleFormWrite(taskId, formData, committed)
            } finally {
                _isSaving.value = false
            }
        }
    }

    fun confirmPendingFormOccurrence() = confirmPendingFormCompletion(FormCompletionScope.OCCURRENCE)

    fun confirmPendingFormSeries() = confirmPendingFormCompletion(FormCompletionScope.SERIES)

    fun dismissPendingFormCompletion() {
        _pendingFormCompletion.value = null
    }

    private fun confirmPendingFormCompletion(scope: FormCompletionScope) {
        if (!_isSaving.compareAndSet(expect = false, update = true)) return
        val pending = _pendingFormCompletion.value
        if (pending == null) {
            _isSaving.value = false
            return
        }
        launchEditorMutation(
            onBoundaryRejected = { handleMutationFailure(AccountBoundaryRejectedException()) },
            onFailure = ::handleMutationFailure,
        ) {
            try {
                val committed = updateTaskAction(
                    pending.taskId,
                    TaskWriteIntent.ApplyFormAndComplete(
                        pending.formData,
                        pending.expectedOccurrence,
                        scope,
                    ),
                )
                handleFormWrite(pending.taskId, pending.formData, committed)
            } finally {
                _isSaving.value = false
            }
        }
    }

    internal suspend fun handleFormWrite(
        taskId: String,
        formData: TaskFormData,
        committed: CommittedMutation<TaskWriteResult>,
    ) {
        // A duplicate credit cannot confirm a pending series or discard its draft.
        val result = if (committed.value == TaskWriteResult.NoOp && _pendingFormCompletion.value != null) {
            TaskWriteResult.StaleOccurrence
        } else committed.value
        _pendingFormCompletion.value = null
        when (result) {
            is TaskWriteResult.CompletionChoiceRequired -> {
                _pendingFormCompletion.value = PendingFormCompletion(taskId, formData, result.expectedOccurrence)
            }
            is TaskWriteResult.Updated -> finishExistingTaskSave(result.task, formData, committed.postCommitWarning)
            TaskWriteResult.DraftRetained -> {
                // A deletion racing Save can precede the editor's prompt to omit new images.
                if (formData.pendingImages.isEmpty()) discardPendingImages()
                _retainedFormDraft.value = null
                publishSaveEvent(TaskFormSaveEvent.DraftRetained)
            }
            TaskWriteResult.StaleOccurrence -> publishSaveEvent(TaskFormSaveEvent.StaleOccurrence(formData))
            TaskWriteResult.Missing -> publishSaveEvent(TaskFormSaveEvent.Missing)
            TaskWriteResult.NoOp -> {
                val current = (destinationState.value as? TaskFormDestinationState.Ready)?.task
                if (current?.id == taskId && current.isDeleted) publishSaveEvent(TaskFormSaveEvent.Missing)
                else publishSaveEvent(TaskFormSaveEvent.Saved(formData, committed.postCommitWarning))
            }
        }
    }

    fun consumeTaskMutationFailureEvent(event: TaskMutationFailureEvent): Boolean =
        taskMutationFailureEvents.consume(event)

    fun setShortlisted(taskId: String, shortlisted: Boolean) {
        if (!_isShortlistPending.compareAndSet(expect = false, update = true)) return
        launchEditorMutation(
            onBoundaryRejected = {
                _isShortlistPending.value = false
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
                _isShortlistPending.value = false
            }
        }
    }

    fun deleteTask(taskId: String) {
        if (!_isSaving.compareAndSet(expect = false, update = true)) return
        launchEditorMutation(
            onBoundaryRejected = { handleDeleteMutationFailure(AccountBoundaryRejectedException()) },
            onFailure = ::handleDeleteMutationFailure,
        ) {
            try {
                val committed = deleteTaskAction(taskId)
                when (committed.value) {
                    is TaskWriteResult.Updated,
                    TaskWriteResult.Missing,
                    -> {
                        discardPendingImages()
                        _pendingFormCompletion.value = null
                        _retainedFormDraft.value = null
                        publishSaveEvent(TaskFormSaveEvent.Deleted(committed.postCommitWarning))
                    }
                    is TaskWriteResult.CompletionChoiceRequired,
                    TaskWriteResult.DraftRetained,
                    TaskWriteResult.NoOp,
                    TaskWriteResult.StaleOccurrence,
                    -> handleDeleteMutationFailure(
                        IllegalStateException("Task could not be deleted"),
                    )
                }
            } finally {
                _isSaving.value = false
            }
        }
    }

    fun removeTaskImage(attachment: Attachment) {
        launchEditorMutation(
            onBoundaryRejected = { taskMutationFailureEvents.publish(TaskMutationFailureReason.BOUNDARY_CHANGED) },
            onFailure = { taskMutationFailureEvents.publish(TaskMutationFailureReason.OPERATION_FAILED) },
        ) { removeTaskImageAction(attachment) }
    }

    fun addCategory(name: String) {
        categoryPicker.addCategory(name)
    }

    private fun TaskFormData.notifyBeforeUnit(): NotifyBeforeUnit =
        if (reminderDays > 0) NotifyBeforeUnit.DAYS else NotifyBeforeUnit.NONE

    private suspend fun savePendingImages(taskId: String): ImageSaveResult {
        val pending = _pendingImages.value
        if (pending.isEmpty()) return ImageSaveResult(emptyList(), IllegalStateException("No pending images"))

        val failed = mutableListOf<PickedImage>()
        var firstError: Throwable? = null
        for (image in pending) {
            currentCoroutineContext().ensureActive()
            try {
                addTaskImageAction(taskId, image)
                removePendingImage(image)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (firstError == null) firstError = error
                failed += image
            }
        }
        return ImageSaveResult(
            failedImages = failed,
            error = firstError ?: IllegalStateException("No image save failure"),
        )
    }

    private suspend fun finishExistingTaskSave(
        task: Task,
        formData: TaskFormData,
        postCommitWarning: PostCommitWarning?,
    ) {
        if (task.isDeleted && formData.pendingImages.isEmpty()) discardPendingImages()
        val imageResult = savePendingImages(task.id)
        if (imageResult.failedImages.isEmpty()) {
            _retainedFormDraft.value = null
            publishSaveEvent(TaskFormSaveEvent.Saved(formData, postCommitWarning, task))
        } else {
            publishSaveEvent(
                TaskFormSaveEvent.ImagesFailed(
                    committedTask = task,
                    formData = formData,
                    failedImages = imageResult.failedImages,
                    error = imageResult.error,
                    postCommitWarning = postCommitWarning,
                )
            )
        }
    }

    private data class ImageSaveResult(
        val failedImages: List<PickedImage>,
        val error: Throwable,
    )

    private fun publishSaveEvent(event: TaskFormSaveEvent) {
        _saveEvent.value = event
    }

    private fun handleMutationFailure(error: Throwable) {
        _isSaving.value = false
        if (error is TaskReviewRequiredException) {
            _pendingFormCompletion.value = null
            publishSaveEvent(TaskFormSaveEvent.ReviewRequired(error.taskId))
            return
        }
        log.e { "Task form mutation failed" }
        publishSaveEvent(TaskFormSaveEvent.Error(error))
    }

    private fun handleDeleteMutationFailure(error: Throwable) {
        log.e { "Task form delete failed" }
        _isSaving.value = false
        publishSaveEvent(TaskFormSaveEvent.DeleteError(error))
    }
}
