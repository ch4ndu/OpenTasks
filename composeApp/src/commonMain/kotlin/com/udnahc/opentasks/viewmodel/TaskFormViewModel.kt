package com.udnahc.opentasks.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.udnahc.opentasks.data.attachment.PickedImage
import com.udnahc.opentasks.data.auth.AccountBoundaryExecutor
import com.udnahc.opentasks.data.auth.AccountBoundaryRejectedException
import com.udnahc.opentasks.data.auth.isRemote
import com.udnahc.opentasks.data.auth.withForegroundActionBoundary
import com.udnahc.opentasks.data.model.Attachment
import com.udnahc.opentasks.data.model.NotifyBeforeUnit
import com.udnahc.opentasks.data.model.StoredTaskRange
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.TaskEditorSnapshot
import com.udnahc.opentasks.data.model.TaskFormData
import com.udnahc.opentasks.data.repository.CommittedMutation
import com.udnahc.opentasks.data.repository.PostCommitWarning
import com.udnahc.opentasks.domain.action.attachment.AddTaskImageAction
import com.udnahc.opentasks.domain.action.attachment.RemoveTaskImageAction
import com.udnahc.opentasks.domain.action.category.AddCategoryAction
import com.udnahc.opentasks.domain.action.task.AddTaskAction
import com.udnahc.opentasks.domain.action.task.DeleteTaskAction
import com.udnahc.opentasks.domain.action.task.SetTaskShortlistedAction
import com.udnahc.opentasks.domain.action.task.TaskReviewRequiredException
import com.udnahc.opentasks.domain.action.task.TaskWriteIntent
import com.udnahc.opentasks.domain.action.task.TaskWriteResult
import com.udnahc.opentasks.domain.action.task.UpdateTaskAction
import com.udnahc.opentasks.domain.attachment.PendingTaskImageHandoff
import com.udnahc.opentasks.domain.usecase.attachment.ObserveTaskImagesUseCase
import com.udnahc.opentasks.domain.usecase.category.ObserveAllCategoriesUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveTaskByIdUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.IO
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.lighthousegames.logging.logging

private val log = logging("TaskFormViewModel")

// Outcomes use instance identity, including repeated missing and retained-draft results.
sealed interface TaskFormSaveEvent {
    class Saved(
        val formData: TaskFormData,
        val postCommitWarning: PostCommitWarning? = null,
        val committedTask: Task? = null,
    ) : TaskFormSaveEvent

    class TaskCreatedWithImageError(
        val taskId: String,
        val formData: TaskFormData,
        val failedImages: List<PickedImage>,
        val error: Throwable,
        val postCommitWarning: PostCommitWarning? = null,
        val committedTask: Task,
    ) : TaskFormSaveEvent

    class ImagesFailed(
        val formData: TaskFormData,
        val failedImages: List<PickedImage>,
        val error: Throwable,
        val postCommitWarning: PostCommitWarning? = null,
        val committedTask: Task,
    ) : TaskFormSaveEvent

    class Error(val error: Throwable) : TaskFormSaveEvent
    class DeleteError(val error: Throwable) : TaskFormSaveEvent
    class StaleOccurrence(val formData: TaskFormData) : TaskFormSaveEvent
    class ReviewRequired(val taskId: String) : TaskFormSaveEvent
    class DraftRetained : TaskFormSaveEvent
    class Missing : TaskFormSaveEvent
    class Deleted(val postCommitWarning: PostCommitWarning? = null) : TaskFormSaveEvent
}

sealed interface TaskFormDestinationState {
    data object Loading : TaskFormDestinationState
    data object ReadError : TaskFormDestinationState
    data class Ready(
        val task: Task,
        val readFailed: Boolean = false,
        val storedRange: StoredTaskRange? = null,
        val completedAtUtc: Long? = null,
    ) : TaskFormDestinationState
    data object Missing : TaskFormDestinationState
}

// Keep an already-mounted remote editor alive. A missing first read still means Missing.
internal fun TaskFormDestinationState.Ready.afterDeletion() =
    copy(task = task.copy(isDeleted = true), readFailed = false)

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
    private val state = MutableStateFlow(TaskFormUiState())
    val uiState = state.asStateFlow()
    val saveEvent = uiState.map { it.saveEvent }.distinctUntilChanged()
    val completionDialog = uiState.map { current ->
        current.pendingFormCompletion?.let { TaskFormCompletionState(it, current.canSubmit) }
    }.distinctUntilChanged()
    internal val imageRetry = uiState.map { it.imageRetry }.distinctUntilChanged()
    val pendingImageLimitReached = uiState.map { it.pendingImageLimitReached }.distinctUntilChanged()
    private val taskId = uiState.map { it.taskId }.distinctUntilChanged()
    private val taskMutationFailureEvents = TaskMutationFailureEventStore()
    val taskMutationFailureEvent = taskMutationFailureEvents.event
    private val categoryPicker = CategoryPickerDelegate(
        observeAllCategories,
        addCategoryAction,
        viewModelScope,
        accountBoundaryExecutor,
    )
    val categories = categoryPicker.categories
    val categoryLoadState = categoryPicker.loadState
    val categoryPickerState = categoryPicker.pickerState
    val categorySearchQuery = categoryPicker.categorySearchQuery
    val categoryCreationState = categoryPicker.creationState
    private val creationRevision = MutableStateFlow(0L)
    val categoryCreation = combine(categoryCreationState, creationRevision) { creation, rev ->
        TaskFormCategoryCreation(creation, rev)
    }

    private val readGeneration = MutableStateFlow(0L)
    private val openingBoundary = accountBoundaryExecutor?.captureForegroundBoundary()
    private val keepDeletedDraft = openingBoundary?.mode?.isRemote == true
    private var openingTaskId: String? = null
    private var openingReady: TaskFormDestinationState.Ready? = null
    private var retainedReady: TaskFormDestinationState.Ready? = null

    private fun isOpeningBoundaryCurrent() = accountBoundaryExecutor == null ||
        openingBoundary != null && accountBoundaryExecutor.captureForegroundBoundary() == openingBoundary

    @OptIn(ExperimentalCoroutinesApi::class)
    val destinationState: StateFlow<TaskFormDestinationState> = taskId.flatMapLatest { id ->
        if (id == null) return@flatMapLatest flowOf(TaskFormDestinationState.Loading)
        if (openingTaskId != id) {
            openingTaskId = id
            openingReady = null
            retainedReady = null
        }
        readGeneration.flatMapLatest {
            flow { emitAll(observeTaskByIdUseCase.forEditor(id)) }
                .map<TaskEditorSnapshot?, TaskFormDestinationState> { snapshot ->
                    if (!isOpeningBoundaryCurrent()) return@map TaskFormDestinationState.Missing
                    val ready = snapshot?.let {
                        TaskFormDestinationState.Ready(
                            it.task,
                            storedRange = it.storedRange,
                            completedAtUtc = it.completedAtUtc,
                        )
                    } ?: openingReady?.afterDeletion()
                    if (keepDeletedDraft && openingReady == null) openingReady = ready
                    retainedReady = ready
                    ready ?: TaskFormDestinationState.Missing
                }
                .onStart {
                    emit(retainedReady ?: TaskFormDestinationState.Loading)
                }
                .catch { error ->
                    if (error is CancellationException) throw error
                    emit(retainedReady?.copy(readFailed = true)
                        ?: TaskFormDestinationState.ReadError)
                }
        }.buffer(0)
    }.buffer(0).stateIn(
        viewModelScope,
        // The remote collector protects the opening graph until this editor entry is cleared.
        if (keepDeletedDraft) SharingStarted.Lazily else SharingStarted.WhileSubscribed(5000),
        TaskFormDestinationState.Loading,
    )

    private val imageGeneration = MutableStateFlow(0L)
    @OptIn(ExperimentalCoroutinesApi::class)
    val images = taskId.filterNotNull().flatMapLatest { id ->
        var retained = TaskFormImages(taskId = id)
        imageGeneration.flatMapLatest {
            flow {
                emit(retained.copy(loadState = EditorLoadState.LOADING))
                observeTaskImagesUseCase(id).collect { rows ->
                    retained = TaskFormImages(id, EditorLoadState.READY, rows)
                    emit(retained)
                }
            }.catch { error ->
                if (error is CancellationException) throw error
                emit(retained.copy(loadState = EditorLoadState.ERROR))
            }
        }.buffer(0)
    }.buffer(0).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), TaskFormImages())

    fun onIntent(intent: TaskFormIntent.Action) {
        when (intent) {
            is TaskFormIntent.OpenTask -> openTask(intent.taskId)
            TaskFormIntent.RetryLoad -> readGeneration.update { it + 1 }
            TaskFormIntent.RetryImages -> imageGeneration.update { it + 1 }
            is TaskFormIntent.AddPendingImage -> if (isOpeningBoundaryCurrent()) {
                state.update { it.addImage(intent.image) }
            }
            is TaskFormIntent.RemovePendingImage -> state.update {
                if (it.canChangeImages) it.removeImage(intent.image) else it
            }
            TaskFormIntent.DiscardPendingImages -> state.update {
                if (it.canChangeImages) it.discardImages() else it
            }
            TaskFormIntent.DismissPendingImageLimit -> state.update { it.copy(pendingImageLimitReached = false) }
            is TaskFormIntent.RemoveTaskImage -> removeTaskImage(intent.attachment)
            is TaskFormIntent.SetShortlisted -> setShortlisted(intent.taskId, intent.shortlisted)
            TaskFormIntent.RetryCategories -> categoryPicker.retryLoad()
            is TaskFormIntent.CategorySearchChanged -> categoryPicker.setCategorySearchQuery(intent.query)
            is TaskFormIntent.AddCategory -> addCategory(intent.name)
            is TaskFormIntent.AcknowledgeCategoryCreation -> {
                if (intent.revision == creationRevision.value) categoryPicker.acknowledgeCreation()
            }
            is TaskFormIntent.Write -> submit(intent)
            is TaskFormIntent.DismissCompletion -> state.update {
                if (it.canSubmit && it.pendingFormCompletion === intent.choice) it.copy(pendingFormCompletion = null) else it
            }
        }
    }

    fun onIntent(intent: TaskFormIntent.Acknowledgement): Boolean = when (intent) {
        is TaskFormIntent.ConsumeTaskMutationFailure -> taskMutationFailureEvents.consume(intent.event)
        is TaskFormIntent.ConsumeSaveEvent -> consumeSaveEvent(intent.event)
    }

    private fun consumeSaveEvent(event: TaskFormSaveEvent): Boolean {
        while (true) {
            val current = state.value
            if (current.saveEvent !== event) return false
            if (state.compareAndSet(current, current.copy(saveEvent = null))) return true
        }
    }

    private fun openTask(id: String) {
        val current = state.value
        if (current.taskId == id || !current.canSubmit || current.isShortlistPending) return
        val images = if (isOpeningBoundaryCurrent()) pendingTaskImageHandoff.take(id, openingBoundary) else emptyList()
        state.value = TaskFormUiState(taskId = id, pendingImages = images)
    }

    private fun addCategory(name: String) {
        when (categoryCreationState.value) {
            CategoryCreationState.IDLE, CategoryCreationState.FAILED -> {
                creationRevision.update { it + 1 }
                categoryPicker.addCategory(name)
            }
            CategoryCreationState.SAVING, CategoryCreationState.CREATED -> Unit
        }
    }

    private fun submit(write: TaskFormIntent.Write) {
        val current = state.value
        val started = current.begin(write) ?: return
        if (!state.compareAndSet(current, started)) return
        val captured = accountBoundaryExecutor?.captureForegroundBoundary()
        viewModelScope.launch(ioDispatcher) {
            try {
                if (captured != openingBoundary) throw AccountBoundaryRejectedException()
                accountBoundaryExecutor.withForegroundActionBoundary(captured) {
                    when (write) {
                        is TaskFormIntent.SaveNewTask -> saveNewTask(write.formData, write.sourceNoteId)
                        is TaskFormIntent.SaveExistingTask -> saveExistingTask(write.taskId, write.formData)
                        is TaskFormIntent.DeleteTask -> deleteTask(write.taskId)
                        is TaskFormIntent.ConfirmCompletion -> {
                            val choice = write.choice
                            val committed = updateTaskAction(
                                choice.taskId,
                                TaskWriteIntent.ApplyFormAndComplete(
                                    choice.formData, choice.expectedOccurrence, write.scope,
                                ),
                            )
                            handleFormWrite(choice.taskId, choice.formData, committed)
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                state.update { if (it.operation === write) it.copy(operation = null) else it }
                throw cancelled
            } catch (error: Exception) {
                log.e { "Task form mutation failed" }
                val event = when {
                    write is TaskFormIntent.DeleteTask -> TaskFormSaveEvent.DeleteError(error)
                    error is TaskReviewRequiredException -> TaskFormSaveEvent.ReviewRequired(error.taskId)
                    else -> TaskFormSaveEvent.Error(error)
                }
                finish(event)
            }
        }
    }

    private suspend fun saveNewTask(formData: TaskFormData, sourceNoteId: String?) {
        // An image operation may have been cancelled after a confirmed insert.
        val retry = state.value.imageRetry
        if (retry != null) {
            saveExistingTask(retry.committedTask.id, formData)
            return
        }
        val committed = addTaskAction(
            title = formData.title,
            content = formData.content,
            subtasks = formData.subtasks,
            priority = formData.priority,
            deadline = formData.deadline,
            endDeadline = formData.endDeadline,
            isAllDay = formData.isAllDay,
            notifyBeforeValue = formData.reminderDays,
            notifyBeforeUnit = if (formData.reminderDays > 0) NotifyBeforeUnit.DAYS else NotifyBeforeUnit.NONE,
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
        finishImages(committed.value, formData, committed.postCommitWarning)
    }

    private suspend fun saveExistingTask(id: String, form: TaskFormData) {
        val retry = state.value.imageRetry?.takeIf { it.committedTask.id == id }
        var update = form
        if (retry != null) {
            val current = observeTaskByIdUseCase(id).first()
            if (current != null && !current.isDeleted && retry.matches(form)) {
                finishImages(retry.committedTask, form, retry.warning, retry.committedSnapshot)
                return
            }
            update = retry.updateAfterCommit(form)
        }
        val committed = updateTaskAction(id, TaskWriteIntent.FormUpdate(update))
        handleFormWrite(id, form, committed, update)
    }

    private suspend fun handleFormWrite(
        taskId: String,
        formData: TaskFormData,
        committed: CommittedMutation<TaskWriteResult>,
        proposed: TaskFormData = formData,
    ) {
        when (val result = committed.value) {
            is TaskWriteResult.CompletionChoiceRequired -> state.update {
                it.copy(
                    operation = null,
                    pendingFormCompletion = PendingFormCompletion(taskId, proposed, result.expectedOccurrence),
                )
            }
            is TaskWriteResult.Updated -> finishImages(
                result.task, formData, committed.postCommitWarning, result.committedSnapshot,
            )
            TaskWriteResult.DraftRetained -> finish(TaskFormSaveEvent.DraftRetained())
            TaskWriteResult.StaleOccurrence -> finish(TaskFormSaveEvent.StaleOccurrence(formData))
            TaskWriteResult.Missing -> finish(TaskFormSaveEvent.Missing())
            TaskWriteResult.NoOp -> {
                val current = (destinationState.value as? TaskFormDestinationState.Ready)?.task
                val event = when {
                    // A duplicate credit cannot confirm a pending series or discard its draft.
                    state.value.pendingFormCompletion != null -> TaskFormSaveEvent.StaleOccurrence(formData)
                    current?.id == taskId && current.isDeleted -> TaskFormSaveEvent.Missing()
                    else -> TaskFormSaveEvent.Saved(formData, committed.postCommitWarning)
                }
                finish(event)
            }
        }
    }

    private suspend fun deleteTask(id: String) {
        val committed = deleteTaskAction(id)
        when (committed.value) {
            is TaskWriteResult.Updated, TaskWriteResult.Missing ->
                finish(TaskFormSaveEvent.Deleted(committed.postCommitWarning))
            is TaskWriteResult.CompletionChoiceRequired,
            TaskWriteResult.DraftRetained,
            TaskWriteResult.NoOp,
            TaskWriteResult.StaleOccurrence -> finish(TaskFormSaveEvent.DeleteError(
                IllegalStateException("Task could not be deleted"),
            ))
        }
    }

    private suspend fun finishImages(
        task: Task,
        form: TaskFormData,
        warning: PostCommitWarning?,
        committedSnapshot: TaskEditorSnapshot? = null,
    ) {
        if (task.isDeleted && form.pendingImages.isEmpty()) state.update { it.discardImages() }
        if (state.value.pendingImages.isEmpty()) {
            finish(TaskFormSaveEvent.Saved(form, warning, task))
            return
        }
        state.update {
            it.copy(
                pendingFormCompletion = null,
                imageRetry = TaskFormImageRetry(
                    form.copy(pendingImages = emptyList()), task, warning, committedSnapshot,
                ),
            )
        }
        var firstError: Throwable? = null
        for (image in state.value.pendingImages) {
            currentCoroutineContext().ensureActive()
            try {
                addTaskImageAction(task.id, image)
                state.update { it.removeImage(image) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (firstError == null) firstError = error
            }
        }
        val failed = state.value.pendingImages
        if (firstError == null) {
            finish(TaskFormSaveEvent.Saved(form, warning, task))
        } else if (state.value.operation is TaskFormIntent.SaveNewTask) {
            pendingTaskImageHandoff.put(task.id, failed, openingBoundary)
            finish(TaskFormSaveEvent.TaskCreatedWithImageError(task.id, form, failed, firstError, warning, task))
        } else {
            finish(TaskFormSaveEvent.ImagesFailed(form, failed, firstError, warning, task))
        }
    }

    private fun finish(event: TaskFormSaveEvent) {
        state.update { it.finish(event) }
    }

    private val mutationLauncher = ForegroundMutationLauncher(accountBoundaryExecutor, viewModelScope, ioDispatcher)

    private fun setShortlisted(id: String, shortlisted: Boolean) {
        val current = state.value
        if (!current.canSubmit || current.isShortlistPending || (current.taskId != null && current.taskId != id)) return
        if (!state.compareAndSet(current, current.copy(isShortlistPending = true))) return
        mutationLauncher.launch(
            onBoundaryRejected = {
                state.update { it.copy(isShortlistPending = false) }
                taskMutationFailureEvents.publish(TaskMutationFailureReason.BOUNDARY_CHANGED)
            },
            onFailure = { taskMutationFailureEvents.publish(TaskMutationFailureReason.OPERATION_FAILED) },
        ) {
            try {
                if (!isOpeningBoundaryCurrent()) throw AccountBoundaryRejectedException()
                when (setTaskShortlistedAction(id, shortlisted)) {
                    is TaskWriteResult.Updated, TaskWriteResult.NoOp -> Unit
                    is TaskWriteResult.CompletionChoiceRequired,
                    TaskWriteResult.DraftRetained,
                    TaskWriteResult.Missing,
                    TaskWriteResult.StaleOccurrence -> taskMutationFailureEvents.publish(TaskMutationFailureReason.OPERATION_FAILED)
                }
            } finally {
                state.update { it.copy(isShortlistPending = false) }
            }
        }
    }

    private fun removeTaskImage(attachment: Attachment) {
        val current = state.value
        if (!current.canChangeImages) return
        if (!isOpeningBoundaryCurrent()) {
            taskMutationFailureEvents.publish(TaskMutationFailureReason.BOUNDARY_CHANGED)
            return
        }
        if (current.taskId != null) {
            val loaded = images.value
            if (loaded.taskId != current.taskId || loaded.loadState != EditorLoadState.READY ||
                loaded.rows.none { it == attachment }
            ) return
        }
        mutationLauncher.launch(
            onBoundaryRejected = { taskMutationFailureEvents.publish(TaskMutationFailureReason.BOUNDARY_CHANGED) },
            onFailure = { taskMutationFailureEvents.publish(TaskMutationFailureReason.OPERATION_FAILED) },
        ) {
            if (!isOpeningBoundaryCurrent()) throw AccountBoundaryRejectedException()
            removeTaskImageAction(attachment)
        }
    }
}
