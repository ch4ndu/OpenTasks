package com.udnahc.opentasks.ui.screens

import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import com.udnahc.opentasks.ui.theme.isReimagined
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.mohamedrejeb.richeditor.model.RichTextState
import com.mohamedrejeb.richeditor.ui.BasicRichTextEditor
import com.udnahc.opentasks.ExternalLaunchResult
import com.udnahc.opentasks.data.extensions.dayOfWeekIndex
import com.udnahc.opentasks.data.attachment.PickedImage
import com.udnahc.opentasks.data.model.Attachment
import com.udnahc.opentasks.data.model.AppConstants
import com.udnahc.opentasks.data.model.Category
import com.udnahc.opentasks.data.model.StoredTaskRange
import com.udnahc.opentasks.data.model.RecurrenceType
import com.udnahc.opentasks.data.model.SubtaskDecodeResult
import com.udnahc.opentasks.data.model.SubtaskItem
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.TaskFormData
import com.udnahc.opentasks.data.model.TaskPriority
import com.udnahc.opentasks.data.model.TaskStatus
import com.udnahc.opentasks.data.model.checklistText
import com.udnahc.opentasks.data.model.decodeSubtaskItems
import com.udnahc.opentasks.data.model.reconcileChecklist
import com.udnahc.opentasks.data.model.toSubtasksJson
import com.udnahc.opentasks.domain.action.task.FormCompletionScope
import com.udnahc.opentasks.domain.action.task.RecoveredTask
import com.udnahc.opentasks.viewmodel.ConflictReviewIntent
import com.udnahc.opentasks.viewmodel.ConflictReviewViewModel
import com.udnahc.opentasks.viewmodel.TaskFormIntent
import com.udnahc.opentasks.viewmodel.TaskFormViewModel
import com.udnahc.opentasks.ui.theme.OpenTasksTheme
import kotlinx.serialization.json.Json
import com.udnahc.opentasks.ui.theme.PrimaryBlue
import com.udnahc.opentasks.ui.theme.PriorityHigh
import com.udnahc.opentasks.ui.theme.minimumInteractiveTargetSize
import com.udnahc.opentasks.ui.theme.priorityColor
import com.udnahc.opentasks.ui.util.PlatformBackHandler
import com.udnahc.opentasks.ui.util.TaskImagePickerActions
import com.udnahc.opentasks.ui.util.rememberTaskImagePickerActions
import com.udnahc.opentasks.viewmodel.EditorLoadState
import com.udnahc.opentasks.ui.util.rememberOpenInMapsAction
import opentasks.composeapp.generated.resources.source_note
import opentasks.composeapp.generated.resources.*
import opentasks.composeapp.generated.resources.Res
import opentasks.composeapp.generated.resources.all_day
import opentasks.composeapp.generated.resources.cancel
import opentasks.composeapp.generated.resources.clear_date
import opentasks.composeapp.generated.resources.date_and_reminder
import opentasks.composeapp.generated.resources.delete
import opentasks.composeapp.generated.resources.discard_pending_images_message
import opentasks.composeapp.generated.resources.discard_pending_images_title
import opentasks.composeapp.generated.resources.discard
import opentasks.composeapp.generated.resources.delete_task_message
import opentasks.composeapp.generated.resources.delete_task_title
import opentasks.composeapp.generated.resources.description_hint
import opentasks.composeapp.generated.resources.done
import opentasks.composeapp.generated.resources.ic_alarm
import opentasks.composeapp.generated.resources.ic_check
import opentasks.composeapp.generated.resources.ic_checklist
import opentasks.composeapp.generated.resources.ic_close
import opentasks.composeapp.generated.resources.ic_delete
import opentasks.composeapp.generated.resources.ic_flag
import opentasks.composeapp.generated.resources.ic_list
import opentasks.composeapp.generated.resources.ic_repeat
import opentasks.composeapp.generated.resources.ic_unfold
import opentasks.composeapp.generated.resources.image_add_failed
import opentasks.composeapp.generated.resources.inbox
import opentasks.composeapp.generated.resources.loading
import opentasks.composeapp.generated.resources.priority
import opentasks.composeapp.generated.resources.ok
import opentasks.composeapp.generated.resources.select
import opentasks.composeapp.generated.resources.shortlist_add_to
import opentasks.composeapp.generated.resources.shortlist_remove_from
import opentasks.composeapp.generated.resources.subtasks
import opentasks.composeapp.generated.resources.task_date_range_invalid
import opentasks.composeapp.generated.resources.title_hint
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import opentasks.composeapp.generated.resources.weekly_with_day

internal data class ResolvedTaskEditorText(
    val content: String,
    val subtasks: String,
)

internal fun resolveTaskEditorTextForSave(
    preserveMalformedSubtasks: Boolean,
    isSubtaskMode: Boolean,
    subtasks: List<SubtaskItem>,
    openingSubtasks: List<SubtaskItem> = emptyList(),
    openedInSubtaskMode: Boolean = false,
    seededSubtasks: String?,
    initialContent: String,
    initialHtml: String?,
    currentHtml: String,
): ResolvedTaskEditorText {
    if (preserveMalformedSubtasks) {
        val contentToSave = if (currentHtml == initialHtml) initialContent else currentHtml
        return ResolvedTaskEditorText(
            content = contentToSave,
            subtasks = seededSubtasks.orEmpty(),
        )
    }
    val nonBlankSubtasks = subtasks.filter { it.text.isNotBlank() }
    val checklistUnchanged = isSubtaskMode && openedInSubtaskMode &&
        openingSubtasks.isNotEmpty() && nonBlankSubtasks == openingSubtasks
    if (checklistUnchanged) {
        return ResolvedTaskEditorText(
            content = initialContent,
            subtasks = seededSubtasks.orEmpty(),
        )
    }
    val subtasksToSave = if (isSubtaskMode) subtasks.toSubtasksJson() else ""
    val contentToSave = when {
        isSubtaskMode && subtasksToSave.isNotEmpty() && subtasksToSave == seededSubtasks -> initialContent
        isSubtaskMode -> subtasks.checklistText()
        else -> currentHtml.let { if (it == initialHtml) initialContent else it }
    }
    return ResolvedTaskEditorText(content = contentToSave, subtasks = subtasksToSave)
}

private fun <T : Enum<T>> enumStateSaver(
    entries: List<T>,
    fallback: T,
): Saver<MutableState<T>, String> = Saver(
    save = { state -> state.value.name },
    restore = { name ->
        mutableStateOf(entries.firstOrNull { it.name == name } ?: fallback)
    },
)

private val taskEditorDateStateSaver = listSaver<MutableState<TaskEditorDateState>, Long>(
    save = { state -> state.value.toSaveableValues() },
    restore = { values -> taskEditorDateStateFromSaveableValues(values)?.let(::mutableStateOf) },
)

private val subtaskListSaver = listSaver<SnapshotStateList<SubtaskItem>, Any>(
    save = { items ->
        buildList(items.size * SUBTASK_SAVED_FIELD_COUNT) {
            items.forEach { item ->
                add(item.id)
                add(item.text)
                add(item.isChecked)
            }
        }
    },
    restore = { values ->
        if (values.size % SUBTASK_SAVED_FIELD_COUNT != 0) {
            return@listSaver mutableStateListOf()
        }
        val restored = mutableStateListOf<SubtaskItem>()
        for (index in values.indices step SUBTASK_SAVED_FIELD_COUNT) {
            val id = values[index] as? String ?: return@listSaver mutableStateListOf()
            val text = values[index + 1] as? String ?: return@listSaver mutableStateListOf()
            val isChecked = values[index + 2] as? Boolean
                ?: return@listSaver mutableStateListOf()
            restored.add(SubtaskItem(id = id, text = text, isChecked = isChecked))
        }
        restored
    },
)

private const val SUBTASK_SAVED_FIELD_COUNT = 3

private val openingTaskSaver = Saver<Task, String>(
    save = { Json.encodeToString(it) },
    restore = { Json.decodeFromString(it) },
)

@Composable
internal fun TaskFormCompletionDialog(form: TaskFormViewModel) {
    val dialog by form.completionDialog.collectAsState(initial = null)
    val current = dialog ?: return
    CompleteSeriesDialog(
        onCompleteOccurrence = {
            form.onIntent(TaskFormIntent.ConfirmCompletion(current.choice, FormCompletionScope.OCCURRENCE))
        },
        onCompleteSeries = {
            form.onIntent(TaskFormIntent.ConfirmCompletion(current.choice, FormCompletionScope.SERIES))
        },
        onDismiss = { form.onIntent(TaskFormIntent.DismissCompletion(current.choice)) },
        enabled = current.enabled,
    )
}

@Composable
internal fun RecoveryTaskEditor(
    review: ConflictReviewViewModel,
    form: TaskFormViewModel,
    currentDate: LocalDate,
    onExternalLaunchFailure: () -> Unit,
) {
    val state by review.state.collectAsState()
    val request = state.recovery ?: return
    key(request.copy.task.id) {
        val categories by form.categories.collectAsState()
        val cancel = { review.onIntent(ConflictReviewIntent.CancelRecovery(request)) }
        DisposableEffect(form) { onDispose { form.onIntent(TaskFormIntent.CategorySearchChanged("")) } }
        Dialog(
            onDismissRequest = cancel,
            properties = DialogProperties(
                usePlatformDefaultWidth = false,
                dismissOnBackPress = !state.busy,
                dismissOnClickOutside = false,
            ),
        ) {
            CreateTaskContent(
                currentDate = currentDate,
                recovery = request.copy,
                storedRange = request.copy.draft.deadlineUtc?.let {
                    StoredTaskRange(it, request.copy.draft.endDeadlineUtc)
                },
                recoveryFailed = state.actionFailed,
                categories = categories,
                formModel = form,
                onCategorySearchQueryChange = { form.onIntent(TaskFormIntent.CategorySearchChanged(it)) },
                onAddCategory = { form.onIntent(TaskFormIntent.AddCategory(it)) },
                onBack = cancel,
                onSave = { review.onIntent(ConflictReviewIntent.SaveRecovery(request, it)) },
                isSaving = state.busy,
                onExternalLaunchFailure = onExternalLaunchFailure,
            )
        }
    }
}

@Composable
fun CreateTaskScreen(
    onBack: () -> Unit,
    currentDate: LocalDate,
    initialPriority: TaskPriority = TaskPriority.HIGH,
    initialCategoryId: String = AppConstants.DEFAULT_INBOX_ID,
    initialTitle: String = "",
    initialDescription: String = "",
    initialUrl: String = "",
    initialDay: Int = 0,
    initialMonth: Int = 0,
    initialYear: Int = 0,
    editTask: Task? = null,
    retainedFormData: TaskFormData? = null,
    categories: List<Category> = emptyList(),
    filteredCategories: List<Category> = categories,
    categorySearchQuery: String = "",
    onCategorySearchQueryChange: (String) -> Unit = {},
    onAddCategory: (String) -> Unit = {},
    onSave: (TaskFormData) -> Unit = {},
    isSaving: Boolean = false,
    existingImages: List<Attachment> = emptyList(),
    pendingImages: List<PickedImage> = emptyList(),
    onAddPendingImage: (PickedImage) -> Unit = {},
    onRemovePendingImage: (PickedImage) -> Unit = {},
    onDiscardPendingImages: () -> Unit = {},
    confirmDiscardPendingImagesOnBack: Boolean = false,
    onBackRequestChanged: (owner: Any, onBack: (() -> Unit)?) -> Unit = { _, _ -> },
    onRemoveTaskImage: (Attachment) -> Unit = {},
    onDelete: (() -> Unit)? = null,
    isShortlisted: Boolean = false,
    isShortlistPending: Boolean = false,
    onShortlistChange: ((Boolean) -> Unit)? = null,
    onOpenSourceNote: (() -> Unit)? = null,
    onExternalLaunchFailure: () -> Unit = {},
    storedRange: StoredTaskRange? = null,
    openingCompletedAtUtc: Long? = null,
    formModel: TaskFormViewModel? = null,
    onImageGuardChanged: (Any, (() -> Boolean)?) -> Unit = { _, _ -> },
) {
    CreateTaskContent(
        formModel = formModel,
        onImageGuardChanged = onImageGuardChanged,
        onBack = onBack,
        currentDate = currentDate,
        initialPriority = initialPriority,
        initialCategoryId = initialCategoryId,
        initialTitle = initialTitle,
        initialDescription = initialDescription,
        initialUrl = initialUrl,
        initialDay = initialDay,
        initialMonth = initialMonth,
        initialYear = initialYear,
        editTask = editTask,
        storedRange = storedRange,
        openingCompletedAtUtc = openingCompletedAtUtc,
        retainedFormData = retainedFormData,
        categories = categories,
        filteredCategories = filteredCategories,
        categorySearchQuery = categorySearchQuery,
        onCategorySearchQueryChange = onCategorySearchQueryChange,
        onAddCategory = onAddCategory,
        onSave = onSave,
        isSaving = isSaving,
        existingImages = existingImages,
        pendingImages = pendingImages,
        onAddPendingImage = onAddPendingImage,
        onRemovePendingImage = onRemovePendingImage,
        onDiscardPendingImages = onDiscardPendingImages,
        confirmDiscardPendingImagesOnBack = confirmDiscardPendingImagesOnBack,
        onBackRequestChanged = onBackRequestChanged,
        onRemoveTaskImage = onRemoveTaskImage,
        onDelete = onDelete,
        isShortlisted = isShortlisted,
        isShortlistPending = isShortlistPending,
        onShortlistChange = onShortlistChange,
        onOpenSourceNote = onOpenSourceNote,
        onExternalLaunchFailure = onExternalLaunchFailure,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CreateTaskContent(
    onBack: () -> Unit,
    currentDate: LocalDate,
    initialPriority: TaskPriority = TaskPriority.HIGH,
    initialCategoryId: String = AppConstants.DEFAULT_INBOX_ID,
    initialTitle: String = "",
    initialDescription: String = "",
    initialUrl: String = "",
    initialDay: Int = 0,
    initialMonth: Int = 0,
    initialYear: Int = 0,
    editTask: Task? = null,
    retainedFormData: TaskFormData? = null,
    categories: List<Category> = emptyList(),
    filteredCategories: List<Category> = categories,
    categorySearchQuery: String = "",
    onCategorySearchQueryChange: (String) -> Unit = {},
    onAddCategory: (String) -> Unit = {},
    onSave: (TaskFormData) -> Unit = {},
    isSaving: Boolean = false,
    existingImages: List<Attachment> = emptyList(),
    pendingImages: List<PickedImage> = emptyList(),
    onAddPendingImage: (PickedImage) -> Unit = {},
    onRemovePendingImage: (PickedImage) -> Unit = {},
    onDiscardPendingImages: () -> Unit = {},
    confirmDiscardPendingImagesOnBack: Boolean = false,
    onBackRequestChanged: (owner: Any, onBack: (() -> Unit)?) -> Unit = { _, _ -> },
    onRemoveTaskImage: (Attachment) -> Unit = {},
    onDelete: (() -> Unit)? = null,
    isShortlisted: Boolean = false,
    isShortlistPending: Boolean = false,
    onShortlistChange: ((Boolean) -> Unit)? = null,
    onOpenSourceNote: (() -> Unit)? = null,
    onExternalLaunchFailure: () -> Unit = {},
    storedRange: StoredTaskRange? = null,
    openingCompletedAtUtc: Long? = null,
    recovery: RecoveredTask? = null,
    recoveryFailed: Boolean = false,
    formModel: TaskFormViewModel? = null,
    picker: TaskImagePickerActions? = null,
    onImageGuardChanged: (Any, (() -> Boolean)?) -> Unit = { _, _ -> },
) {
    val stateKey = editTask?.id ?: recovery?.task?.id ?: listOf(
        initialPriority.name,
        initialCategoryId,
        initialTitle,
        initialDescription,
        initialUrl,
        initialDay.toString(),
        initialMonth.toString(),
        initialYear.toString(),
    ).joinToString("|")
    // Re-emissions may change the displayed row while the draft still belongs to its opening snapshot.
    val openingTask = if (editTask == null) null else rememberSaveable(stateKey, saver = openingTaskSaver) {
        retainedFormData?.openingTask ?: if (editTask.isDeleted) editTask.copy(isDeleted = false) else editTask
    }
    val seededFormData = remember(stateKey) {
        retainedFormData?.copy(pendingImages = emptyList()) ?: (openingTask ?: recovery?.task)?.toTaskFormData()
    }
    val isNewTask = editTask == null && recovery == null
    val deletedWhileOpen = editTask?.isDeleted == true
    val openingStart by rememberSaveable(stateKey) {
        mutableStateOf(storedRange?.startUtc ?: retainedFormData?.openingRange?.startUtc)
    }
    val openingEnd by rememberSaveable(stateKey) {
        mutableStateOf(storedRange?.endUtc ?: retainedFormData?.openingRange?.endUtc)
    }
    val retry = formModel?.let { model ->
        model.imageRetry.collectAsState(initial = model.uiState.value.imageRetry).value
    }?.takeIf { it.committedTask.id == openingTask?.id }
    val retryForm = retry?.editorForm
    val openingRange = if (retryForm != null) retryForm.openingRange else remember(stateKey) {
        openingStart?.let { StoredTaskRange(it, openingEnd) }
    }
    val dateOpening = retryForm?.openingTask ?: openingTask ?: recovery?.task
    val recoveryZone = remember(recovery?.projectedTimeZoneId) {
        recovery?.projectedTimeZoneId?.let { TimeZone.of(it) }
    }
    val dateZone = recoveryZone ?: TimeZone.currentSystemDefault()
    val openingCompletedAt by rememberSaveable(stateKey) {
        mutableStateOf(openingCompletedAtUtc ?: retainedFormData?.openingCompletedAtUtc)
    }
    val initialPriorityValue = seededFormData?.priority ?: initialPriority
    val initialRecurrenceValue = seededFormData?.recurrence ?: RecurrenceType.NONE
    val initialStatusValue = seededFormData?.status ?: TaskStatus.TODO
    val completionRestoreStatus by rememberSaveable(
        stateKey,
        saver = enumStateSaver(TaskStatus.entries, TaskStatus.TODO),
    ) {
        mutableStateOf(taskEditorCompletionRestoreStatus(initialStatusValue))
    }
    val initialContent = seededFormData?.content ?: initialDescription
    var title by rememberSaveable(stateKey) { mutableStateOf(seededFormData?.title ?: initialTitle) }
    var lastChecklist by rememberSaveable(stateKey) { mutableStateOf<String?>(null) }
    var lastDescription by rememberSaveable(stateKey) { mutableStateOf<String?>(null) }
    var priority by rememberSaveable(
        stateKey,
        saver = enumStateSaver(TaskPriority.entries, initialPriorityValue),
    ) {
        mutableStateOf(initialPriorityValue)
    }
    var status by rememberSaveable(
        stateKey,
        saver = enumStateSaver(TaskStatus.entries, initialStatusValue),
    ) {
        mutableStateOf(initialStatusValue)
    }
    var selectedCategoryId by rememberSaveable(stateKey) {
        mutableStateOf(
            seededFormData?.categoryId ?: initialCategoryId
        )
    }
    var section by rememberSaveable(stateKey) { mutableStateOf(seededFormData?.section ?: "") }
    var showCategoryPicker by rememberSaveable(stateKey) { mutableStateOf(false) }
    var showPriorityMenu by remember { mutableStateOf(false) }
    val openingSubtaskDecode = remember(stateKey) {
        (seededFormData?.subtasks ?: "").decodeSubtaskItems()
    }
    val preserveMalformedSubtasks = openingSubtaskDecode is SubtaskDecodeResult.Malformed
    val openingSubtasks = remember(stateKey) {
        (openingSubtaskDecode as? SubtaskDecodeResult.Valid)?.items.orEmpty()
    }
    val openedInSubtaskMode = openingSubtasks.isNotEmpty()
    var isSubtaskMode by rememberSaveable(stateKey) {
        mutableStateOf(openedInSubtaskMode)
    }
    var subtaskToggleCount by remember { mutableIntStateOf(0) }
    val subtasks = rememberSaveable(stateKey, saver = subtaskListSaver) {
        mutableStateListOf<SubtaskItem>().apply {
            addAll(openingSubtasks)
            if (isSubtaskMode && isEmpty()) add(SubtaskItem())
        }
    }
    var location by rememberSaveable(stateKey) { mutableStateOf(seededFormData?.location ?: "") }
    var taskUrl by rememberSaveable(stateKey) {
        mutableStateOf(seededFormData?.url ?: initialUrl)
    }
    var organizer by rememberSaveable(stateKey) { mutableStateOf(seededFormData?.organizer ?: "") }
    var eventStatus by rememberSaveable(stateKey) { mutableStateOf(seededFormData?.eventStatus ?: "") }
    var attendees by rememberSaveable(stateKey) { mutableStateOf(seededFormData?.attendees ?: "") }
    var showDiscardPendingImagesConfirm by remember { mutableStateOf(false) }
    var confirmSaveWithoutImages by remember(stateKey) { mutableStateOf(false) }
    val descriptionFocusRequester = remember { FocusRequester() }
    val subtaskFocusRequester = remember { FocusRequester() }
    val richTextState = rememberSaveable(stateKey, saver = RichTextState.Saver) {
        RichTextState().apply {
            if (initialContent.isNotEmpty()) {
                setHtml(if (seededFormData == null) plainTaskHtml(initialContent) else initialContent)
            }
        }
    }
    val initialHtml = if (isNewTask) null else rememberSaveable(stateKey) { richTextState.toHtml() }
    val backHandlerOwner = remember(stateKey) { Any() }
    val categoryLoad = formModel?.categoryLoadState?.collectAsState()?.value ?: EditorLoadState.READY
    val selectedCategoryName = remember(categories, selectedCategoryId) {
        categories.find { it.id == selectedCategoryId }?.name
    } ?: stringResource(when {
        selectedCategoryId == AppConstants.DEFAULT_INBOX_ID -> Res.string.inbox
        categoryLoad == EditorLoadState.LOADING -> Res.string.loading
        categoryLoad == EditorLoadState.ERROR -> Res.string.lists
        else -> Res.string.inbox
    })
    var imageError by remember { mutableStateOf(false) }
    val imagePickerActions = if (recovery != null) null else picker ?: rememberTaskImagePickerActions(
        onImagePicked = onAddPendingImage,
        onError = { code ->
            if (!code.endsWith("_unavailable")) imageError = true
        },
    )
    fun saving() = isSaving || formModel?.uiState?.value?.canSubmit == false
    fun busy() = saving() || imagePickerActions?.isBusy == true
    fun currentImages() = formModel?.uiState?.value?.pendingImages ?: pendingImages
    val picking = imagePickerActions?.isBusy == true
    var showDateSheet by rememberSaveable(stateKey) { mutableStateOf(false) }
    val dismissDateSheet = { showDateSheet = false }
    val guardPendingImages = confirmDiscardPendingImagesOnBack || deletedWhileOpen
    fun requestBack() {
        if (saving()) return
        if (imagePickerActions?.isBusy == true) {
            showDiscardPendingImagesConfirm = true
        } else if (showDateSheet) {
            dismissDateSheet()
        } else if (guardPendingImages && currentImages().isNotEmpty()) {
            showDiscardPendingImagesConfirm = true
        } else {
            onBack()
        }
    }
    // The picker can finish delivery before Compose collects the pending image from the model.
    val currentImageGuard by rememberUpdatedState {
        busy() || pendingImages.isNotEmpty() || currentImages().isNotEmpty()
    }
    DisposableEffect(backHandlerOwner, onImageGuardChanged) {
        onImageGuardChanged(backHandlerOwner) { currentImageGuard() }
        onDispose { onImageGuardChanged(backHandlerOwner, null) }
    }

    val currentBackRequest by rememberUpdatedState { requestBack() }
    DisposableEffect(backHandlerOwner, guardPendingImages, onBackRequestChanged) {
        if (guardPendingImages) {
            onBackRequestChanged(backHandlerOwner) { currentBackRequest() }
        }
        onDispose {
            onBackRequestChanged(backHandlerOwner, null)
        }
    }

    PlatformBackHandler(
        enabled = isSaving || picking || showDateSheet || (guardPendingImages && currentImages().isNotEmpty()),
        onBack = { requestBack() },
    )

    // Date & Reminder state
    var dateState by key(stateKey, retryForm?.deadline, retryForm?.endDeadline) {
        rememberSaveable(saver = taskEditorDateStateSaver) {
            mutableStateOf(
                initialTaskEditorDateState(
                    formData = retryForm ?: seededFormData,
                    initialDay = initialDay,
                    initialMonth = initialMonth,
                    initialYear = initialYear,
                ),
            )
        }
    }
    var dateReminders by rememberSaveable(stateKey) {
        val initial = seededFormData?.dateReminders.orEmpty()
        val defaultOnTime = isNewTask && initial.isEmpty() && seededFormData?.durationReminders.isNullOrEmpty()
        mutableStateOf(if (defaultOnTime) "0" else initial)
    }
    var remindersEdited by rememberSaveable(stateKey) {
        mutableStateOf(seededFormData?.remindersEdited ?: true)
    }
    var selectedRecurrence by rememberSaveable(
        stateKey,
        saver = enumStateSaver(RecurrenceType.entries, initialRecurrenceValue),
    ) {
        mutableStateOf(initialRecurrenceValue)
    }
    var reminderDays by rememberSaveable(stateKey) { mutableIntStateOf(seededFormData?.reminderDays ?: 0) }
    var durationReminders by rememberSaveable(stateKey) {
        mutableStateOf(
            seededFormData?.durationReminders ?: ""
        )
    }
    var durationTab by rememberSaveable(stateKey) {
        mutableStateOf(dateState.endDeadline != null || durationReminders.isNotBlank())
    }
    val selectedReminders = remember(dateReminders, durationReminders, durationTab) {
        (if (durationTab) durationReminders else dateReminders).toReminderSet()
    }
    var isAllDay by rememberSaveable(stateKey) {
        mutableStateOf(seededFormData?.isAllDay ?: false)
    }

    fun toggleSubtaskMode() {
        if (preserveMalformedSubtasks) return
        if (isSubtaskMode) {
            val text = subtasks.checklistText()
            // Leave the rich draft untouched when the projected lines did not change.
            if (text != lastChecklist) richTextState.setHtml(plainTaskHtml(text))
            lastDescription = richTextState.toText()
        } else {
            val text = richTextState.toText()
            if (text != lastDescription) {
                val updated = subtasks.reconcileChecklist(text)
                subtasks.clear()
                subtasks.addAll(updated)
            }
            lastChecklist = subtasks.checklistText()
        }
        isSubtaskMode = !isSubtaskMode
        subtaskToggleCount++
    }

    fun saveTask(withoutPendingImages: Boolean = false) {
        if (!busy() && title.isNotBlank()) {
            if (deletedWhileOpen && currentImages().isNotEmpty() && !withoutPendingImages) {
                confirmSaveWithoutImages = true
                return
            }
            val resolvedText = resolveTaskEditorTextForSave(
                preserveMalformedSubtasks = preserveMalformedSubtasks,
                isSubtaskMode = isSubtaskMode,
                subtasks = subtasks,
                openingSubtasks = openingSubtasks,
                openedInSubtaskMode = openedInSubtaskMode,
                seededSubtasks = seededFormData?.subtasks,
                initialContent = initialContent,
                initialHtml = initialHtml,
                currentHtml = richTextState.toHtml(),
            )
            val result = buildTaskFormDataForSave(
                draft = TaskFormData(
                    title = title,
                    content = resolvedText.content,
                    subtasks = resolvedText.subtasks,
                    priority = priority,
                    isAllDay = isAllDay,
                    reminderDays = reminderDays,
                    recurrence = selectedRecurrence,
                    categoryId = selectedCategoryId,
                    section = section.takeIf { it.isNotBlank() },
                    location = location,
                    url = taskUrl,
                    organizer = organizer,
                    eventStatus = eventStatus,
                    attendees = attendees,
                    durationReminders = durationReminders,
                    dateReminders = dateReminders,
                    remindersEdited = remindersEdited,
                    pendingImages = if (withoutPendingImages) emptyList() else currentImages(),
                    openingTask = retryForm?.openingTask ?: openingTask,
                    openingCompletedAtUtc = if (retryForm != null) retryForm.openingCompletedAtUtc else openingCompletedAt,
                ),
                dateState = dateState,
                status = status,
                storedRange = openingRange,
                opening = dateOpening,
                zone = dateZone,
            )
            if (result is TaskFormBuildResult.Ready) onSave(result.formData)
        }
    }

    val dimens = OpenTasksTheme.dimens
    val openInMaps = rememberOpenInMapsAction()
    var showDetails by remember {
        mutableStateOf(
            location.isNotBlank() || taskUrl.isNotBlank() || organizer.isNotBlank() ||
                    eventStatus.isNotBlank() || attendees.isNotBlank()
        )
    }

    val detailFields: @Composable () -> Unit = {
        TaskDetailFields(
            showDetails = showDetails,
            onToggleDetails = { showDetails = !showDetails },
            section = section,
            onSectionChange = { section = it },
            location = location,
            onLocationChange = { location = it },
            onOpenInMaps = {
                if (!busy()) openInMaps(location) { result ->
                    if (result == ExternalLaunchResult.FAILURE) onExternalLaunchFailure()
                }
            },
            taskUrl = taskUrl,
            onUrlChange = { taskUrl = it },
            organizer = organizer,
            onOrganizerChange = { organizer = it },
            eventStatus = eventStatus,
            onStatusChange = { eventStatus = it },
            attendees = attendees,
            onAttendeesChange = { attendees = it },
            modifier = Modifier.padding(horizontal = if (isReimagined) 0.dp else dimens.paddingXLarge),
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .imePadding()
            .then(if (isReimagined) Modifier.navigationBarsPadding() else Modifier),
    ) {
        CreateTaskTopBar(
            listName = selectedCategoryName,
            priority = priority,
            showPriorityMenu = showPriorityMenu,
            onShowPriorityMenu = { showPriorityMenu = it },
            onPrioritySelected = {
                priority = it
                showPriorityMenu = false
            },
            onBack = { requestBack() },
            onListClick = { if (!busy()) showCategoryPicker = true },
            onDelete = if (deletedWhileOpen || onDelete == null) null else {
                { if (!busy()) onDelete() }
            },
            isShortlisted = isShortlisted,
            isShortlistPending = isShortlistPending,
            onShortlistChange = if (deletedWhileOpen || onShortlistChange == null) null else {
                { selected -> if (!busy()) onShortlistChange(selected) }
            },
            isSubtaskMode = isSubtaskMode,
            subtaskToggleEnabled = !preserveMalformedSubtasks,
            onToggleSubtaskMode = { toggleSubtaskMode() },
            onDone = { saveTask() },
            isSaving = isSaving,
            picking = picking,
        )

        Column(
            modifier = Modifier
                .weight(1f)
                .then(if (isReimagined) Modifier.align(Alignment.CenterHorizontally).widthIn(max = dimens.writingMaxWidth).fillMaxWidth() else Modifier.fillMaxWidth())
                .verticalScroll(rememberScrollState())
                .padding(horizontal = dimens.paddingXLarge)
        ) {
            if (formModel != null) {
                EditorReadStatus(categoryLoad) { formModel.onIntent(TaskFormIntent.RetryCategories) }
            }
            if (picking) Text(stringResource(Res.string.image_processing))
            if (deletedWhileOpen) {
                Text(stringResource(Res.string.conflict_open_deleted), style = MaterialTheme.typography.bodySmall)
            }
            if (recovery != null) {
                if (recoveryFailed) {
                    Text(stringResource(Res.string.task_save_failed), color = MaterialTheme.colorScheme.error)
                }
                if (recovery.task.categoryId != recovery.draft.mine.categoryId && selectedCategoryId == AppConstants.DEFAULT_INBOX_ID) {
                    Text(stringResource(Res.string.conflict_inbox_fallback), style = MaterialTheme.typography.bodySmall)
                }
                Text(
                    stringResource(Res.string.conflict_recovery_help, recovery.tagIds.size, recovery.attachments.size),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (!deletedWhileOpen && onOpenSourceNote != null) {
                TextButton(onClick = { if (!busy()) onOpenSourceNote() }, enabled = !isSaving && !picking) { Text(stringResource(Res.string.source_note)) }
            }
            // Date and Reminder row
            DateReminderRow(
                selectedDay = dateState.selectedDay,
                selectedMonth = dateState.selectedMonth,
                selectedYear = dateState.selectedYear,
                selectedHour = dateState.selectedHour,
                selectedMinute = dateState.selectedMinute,
                endDay = dateState.endDay,
                endMonth = dateState.endMonth,
                endYear = dateState.endYear,
                endHour = dateState.endHour,
                endMinute = dateState.endMinute,
                isAllDay = isAllDay,
                durationReminders = durationReminders,
                selectedReminders = selectedReminders,
                selectedRecurrence = selectedRecurrence,
                isCompleted = status == TaskStatus.DONE,
                onToggleComplete = {
                    status = toggleTaskEditorCompletionStatus(status, completionRestoreStatus)
                },
                onClearDate = {
                    dateState = dateState.clearDate()
                    durationTab = false
                },
                onClick = { if (!busy()) showDateSheet = true },
            )
            if (!dateState.isValidRange(openingRange, dateOpening, dateZone)) {
                Text(
                    text = stringResource(Res.string.task_date_range_invalid),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            Spacer(Modifier.height(dimens.spacerLarge))

            TaskTitleField(
                title = title,
                onTitleChange = { title = it },
                onFocused = { },
            )

            Spacer(Modifier.height(dimens.spacerXLarge))

            if (imagePickerActions != null && !deletedWhileOpen) {
                if (isReimagined) ReimaginedSectionLabel(stringResource(Res.string.attach))
                TaskEditorImages(
                    taskId = editTask?.id,
                    formModel = formModel,
                    enabled = !isSaving && !picking,
                    existingImages = existingImages,
                    pendingImages = pendingImages,
                    onAddFromGallery = { if (!busy()) imagePickerActions.pickFromGallery() },
                    onAddFromCamera = { if (!busy()) imagePickerActions.captureFromCamera() },
                    onRemoveExisting = { if (!busy()) onRemoveTaskImage(it) },
                    onRemovePending = { if (!busy()) onRemovePendingImage(it) },
                )

                Spacer(Modifier.height(dimens.spacerLarge))
            }

            if (isSubtaskMode) {
                Box(modifier = Modifier.height(dimens.minPagerHeight)) {
                    SubtaskList(
                        subtasks = subtasks,
                        onSubtaskTextChange = { id, text ->
                            val index = subtasks.indexOfFirst { it.id == id }
                            if (index >= 0) subtasks[index] = subtasks[index].copy(text = text)
                        },
                        onSubtaskCheckedChange = { id, checked ->
                            val index = subtasks.indexOfFirst { it.id == id }
                            if (index >= 0) subtasks[index] =
                                subtasks[index].copy(isChecked = checked)
                        },
                        onDeleteSubtask = { id ->
                            val index = subtasks.indexOfFirst { it.id == id }
                            if (index >= 0) subtasks.removeAt(index)
                        },
                        onAddSubtask = {
                            subtasks.add(SubtaskItem())
                        },
                        firstItemFocusRequester = subtaskFocusRequester,
                    )
                }
                if (subtaskToggleCount > 0) {
                    LaunchedEffect(subtaskToggleCount) {
                        if (subtasks.isNotEmpty()) {
                            subtaskFocusRequester.requestFocus()
                        }
                    }
                }
            } else {
                if (subtaskToggleCount > 0) {
                    LaunchedEffect(subtaskToggleCount) {
                        descriptionFocusRequester.requestFocus()
                    }
                }
                TaskRichDescriptionField(
                    richTextState = richTextState,
                    focusRequester = descriptionFocusRequester,
                    onFocused = { },
                    modifier = Modifier.defaultMinSize(minHeight = dimens.minPagerHeight),
                )
            }
            detailFields()
        }

        // Formatting toolbar -- only visible when NOT in subtask mode
        if (!isSubtaskMode) {
            FormattingToolbar(
                richTextState = richTextState,
                modifier = Modifier.fillMaxWidth(),
            )
        }

    }

    if (isSaving) {
        Dialog(
            onDismissRequest = {},
            properties = DialogProperties(
                dismissOnBackPress = false,
                dismissOnClickOutside = false,
            ),
        ) {
            Surface(
                shape = RoundedCornerShape(OpenTasksTheme.dimens.cornerMedium),
                color = MaterialTheme.colorScheme.surface,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(OpenTasksTheme.dimens.paddingLarge),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(OpenTasksTheme.dimens.iconDefault))
                    Spacer(Modifier.width(OpenTasksTheme.dimens.spacerLarge))
                    Text(
                        text = stringResource(Res.string.loading),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
    }

    if (showDateSheet) {
        DateReminderSheetShell(rememberModalBottomSheetState(skipPartiallyExpanded = true), dismissDateSheet) {
            DateReminderEditor(
                currentDate = currentDate,
                initialDate = dateState,
                storedRange = openingRange,
                opening = dateOpening,
                zone = dateZone,
                initialIsAllDay = isAllDay,
                initialRecurrence = selectedRecurrence,
                dateReminders = if (isNewTask && durationTab && dateReminders.isEmpty()) "0" else dateReminders,
                durationReminders = if (isNewTask && !durationTab && durationReminders.isEmpty()) "0" else durationReminders,
                initialDuration = durationTab,
                onDismiss = dismissDateSheet,
                onConfirm = { selection, isDuration ->
                    dateState = selection.date
                    isAllDay = selection.isAllDay
                    selectedRecurrence = selection.recurrence
                    if (selection.remindersEdited || (isNewTask && durationTab != isDuration)) {
                        val offsets = selection.reminders.toRemindersString()
                        dateReminders = if (isDuration) "" else offsets
                        durationReminders = if (isDuration) offsets else ""
                        reminderDays = 0
                        remindersEdited = true
                    }
                    durationTab = isDuration
                    dismissDateSheet()
                },
            )
        }
    }

    if (showCategoryPicker) {
        val listPickerState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        CategoryPickerBottomSheet(
            sheetState = listPickerState,
            formModel = formModel,
            categories = filteredCategories,
            selectedCategoryId = selectedCategoryId,
            onCategorySelected = { category ->
                selectedCategoryId = category.id
                onCategorySearchQueryChange("")
                showCategoryPicker = false
            },
            onAddCategory = onAddCategory,
            onDismiss = {
                onCategorySearchQueryChange("")
                showCategoryPicker = false
            },
            searchQuery = categorySearchQuery,
            onSearchQueryChange = onCategorySearchQueryChange,
        )
    }

    val overLimit = formModel?.pendingImageLimitReached?.collectAsState(initial = false)?.value == true
    if (imageError || overLimit) {
        fun dismissError() {
            imageError = false
            formModel?.onIntent(TaskFormIntent.DismissPendingImageLimit)
        }
        AlertDialog(
            onDismissRequest = ::dismissError,
            title = { Text(stringResource(if (overLimit) Res.string.image_pending_limit else Res.string.image_add_failed)) },
            confirmButton = {
                TextButton(onClick = ::dismissError) {
                    Text(stringResource(Res.string.ok))
                }
            },
        )
    }

    if (confirmSaveWithoutImages && deletedWhileOpen) {
        AlertDialog(
            onDismissRequest = { confirmSaveWithoutImages = false },
            title = { Text(stringResource(Res.string.discard_pending_images_title)) },
            text = { Text(stringResource(Res.string.conflict_unsaved_images)) },
            dismissButton = { DialogCancelTextButton(onClick = { confirmSaveWithoutImages = false }) },
            confirmButton = {
                TextButton(onClick = {
                    confirmSaveWithoutImages = false
                    saveTask(withoutPendingImages = true)
                }) { Text(stringResource(Res.string.conflict_save_without_images)) }
            },
        )
    }

    if (showDiscardPendingImagesConfirm) {
        AlertDialog(
            onDismissRequest = { showDiscardPendingImagesConfirm = false },
            title = { Text(stringResource(Res.string.discard_pending_images_title)) },
            text = {
                Text(stringResource(when {
                    deletedWhileOpen -> Res.string.conflict_leave_draft
                    picking -> Res.string.image_processing
                    else -> Res.string.discard_pending_images_message
                }))
            },
            confirmButton = {
                TextButton(onClick = {
                    showDiscardPendingImagesConfirm = false
                    imagePickerActions?.cancel?.invoke()
                    onDiscardPendingImages()
                    onBack()
                }) {
                    Text(stringResource(Res.string.discard), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDiscardPendingImagesConfirm = false }) {
                    Text(stringResource(Res.string.cancel))
                }
            },
        )
    }
}

@Composable
private fun TaskEditorImages(
    taskId: String?,
    formModel: TaskFormViewModel?,
    enabled: Boolean,
    existingImages: List<Attachment>,
    pendingImages: List<PickedImage>,
    onAddFromGallery: () -> Unit,
    onAddFromCamera: () -> Unit,
    onRemoveExisting: (Attachment) -> Unit,
    onRemovePending: (PickedImage) -> Unit,
) {
    val images = if (taskId != null && formModel != null) {
        formModel.images.collectAsState().value.takeIf { it.taskId == taskId }
    } else null
    val load = if (taskId == null || formModel == null) {
        EditorLoadState.READY
    } else images?.loadState ?: EditorLoadState.LOADING
    EditorReadStatus(load) { formModel?.onIntent(TaskFormIntent.RetryImages) }
    TaskImageEditorStrip(
        enabled = enabled,
        existingEnabled = load == EditorLoadState.READY,
        existingImages = images?.rows ?: existingImages,
        pendingImages = pendingImages,
        onAddFromGallery = onAddFromGallery,
        onAddFromCamera = onAddFromCamera,
        onRemoveExisting = onRemoveExisting,
        onRemovePending = onRemovePending,
    )
}

internal fun plainTaskHtml(text: String): String = text.lineSequence().joinToString("") { line ->
    val escaped = line.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    "<p>$escaped</p>"
}

internal fun Task.toTaskFormData(): TaskFormData = TaskFormData(
    openingTask = this,
    title = title,
    content = content,
    subtasks = subtasks,
    priority = priority,
    deadline = deadline,
    endDeadline = endDeadline,
    isAllDay = isAllDay,
    reminderDays = notifyBeforeValue,
    remindersEdited = false,
    recurrence = recurrenceType,
    categoryId = categoryId,
    section = section,
    status = status,
    location = location,
    url = url,
    organizer = organizer,
    eventStatus = eventStatus,
    attendees = attendees,
    durationReminders = durationReminders,
    dateReminders = dateReminders,
)

@Composable
private fun TaskTitleField(
    title: String,
    onTitleChange: (String) -> Unit,
    onFocused: () -> Unit,
) {
    val dimens = OpenTasksTheme.dimens
    BasicTextField(
        value = title,
        onValueChange = onTitleChange,
        textStyle = (if (isReimagined) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.titleLarge).copy(
            color = MaterialTheme.colorScheme.onBackground,
            fontWeight = FontWeight.Normal,
        ),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        decorationBox = { innerTextField ->
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (isReimagined) Modifier else Modifier.border(
                        width = 1.dp,
                        color = MaterialTheme.colorScheme.outlineVariant,
                        shape = RoundedCornerShape(dimens.cornerMedium),
                    ))
                    .padding(horizontal = dimens.paddingLarge, vertical = dimens.paddingMedium),
            ) {
                if (title.isEmpty()) {
                    Text(
                        text = stringResource(Res.string.title_hint),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.titleLarge,
                    )
                }
                innerTextField()
            }
        },
        modifier = Modifier
            .fillMaxWidth()
            .onFocusChanged { focusState ->
                if (focusState.isFocused) onFocused()
            },
    )
}

@Composable
private fun TaskRichDescriptionField(
    richTextState: RichTextState,
    focusRequester: FocusRequester,
    onFocused: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val dimens = OpenTasksTheme.dimens
    Box(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = dimens.minPagerHeight)
            .border(
                width = 1.dp,
                color = MaterialTheme.colorScheme.outlineVariant,
                shape = RoundedCornerShape(if (isReimagined) dimens.cornerXLarge else dimens.cornerMedium),
            )
            .padding(dimens.paddingLarge),
    ) {
        val isEmpty by remember(richTextState) {
            derivedStateOf { richTextState.annotatedString.text.isEmpty() }
        }
        if (isEmpty) {
            Text(
                text = stringResource(Res.string.description_hint),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        BasicRichTextEditor(
            state = richTextState,
            textStyle = (if (isReimagined) MaterialTheme.typography.bodyLarge else MaterialTheme.typography.bodySmall).copy(
                color = MaterialTheme.colorScheme.onBackground,
            ),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            modifier = Modifier
                .fillMaxSize()
                .focusRequester(focusRequester)
                .onFocusChanged { focusState ->
                    if (focusState.isFocused) onFocused()
                },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CreateTaskTopBar(
    listName: String,
    priority: TaskPriority,
    showPriorityMenu: Boolean,
    onShowPriorityMenu: (Boolean) -> Unit,
    onPrioritySelected: (TaskPriority) -> Unit,
    onBack: () -> Unit,
    onListClick: () -> Unit = {},
    onDelete: (() -> Unit)? = null,
    isShortlisted: Boolean = false,
    isShortlistPending: Boolean = false,
    onShortlistChange: ((Boolean) -> Unit)? = null,
    isSubtaskMode: Boolean,
    subtaskToggleEnabled: Boolean = true,
    onToggleSubtaskMode: () -> Unit,
    onDone: () -> Unit,
    isSaving: Boolean = false,
    picking: Boolean = false,
) {
    val enabled = !isSaving && !picking
    var showDeleteConfirm by remember { mutableStateOf(false) }
    if (isReimagined) {
        val d = OpenTasksTheme.dimens
        Column {
            ReimaginedScreenHeader(stringResource(if (onDelete == null) Res.string.task_creation_choice_title else Res.string.reimagined_edit_task), onBack) {
                androidx.compose.material3.FilledTonalButton(onClick = onDone, enabled = enabled, modifier = Modifier.minimumInteractiveTargetSize()) {
                    if (isSaving) CircularProgressIndicator(Modifier.size(d.iconSmall)) else Text(stringResource(Res.string.save))
                }
            }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = d.paddingLarge), verticalAlignment = Alignment.CenterVertically) {
                androidx.compose.material3.AssistChip(onClick = onListClick, enabled = enabled, modifier = Modifier.heightIn(min = d.minimumInteractiveTargetSize), label = { Text(listName) }, trailingIcon = { Icon(painterResource(Res.drawable.ic_dropdown), null) })
                Spacer(Modifier.width(d.paddingSmall))
                Box {
                    androidx.compose.material3.AssistChip(onClick = { onShowPriorityMenu(true) }, enabled = enabled, modifier = Modifier.heightIn(min = d.minimumInteractiveTargetSize), label = { Text(stringResource(when (priority) { TaskPriority.HIGH -> Res.string.high_priority; TaskPriority.MEDIUM -> Res.string.medium_priority; TaskPriority.LOW -> Res.string.low_priority; TaskPriority.NONE -> Res.string.no_priority })) })
                    PriorityDropdown(showPriorityMenu, priority, { onShowPriorityMenu(false) }, onPrioritySelected)
                }
                Spacer(Modifier.width(d.paddingSmall))
                androidx.compose.material3.FilterChip(selected = !isSubtaskMode, onClick = { if (isSubtaskMode) onToggleSubtaskMode() }, enabled = enabled && subtaskToggleEnabled, modifier = Modifier.heightIn(min = d.minimumInteractiveTargetSize), label = { Text(stringResource(Res.string.description_hint)) })
                Spacer(Modifier.width(d.paddingSmall))
                androidx.compose.material3.FilterChip(selected = isSubtaskMode, onClick = { if (!isSubtaskMode) onToggleSubtaskMode() }, enabled = enabled && subtaskToggleEnabled, modifier = Modifier.heightIn(min = d.minimumInteractiveTargetSize), label = { Text(stringResource(Res.string.subtasks)) })
                if (onShortlistChange != null) {
                    Spacer(Modifier.width(d.paddingSmall))
                    androidx.compose.material3.FilterChip(selected = isShortlisted, onClick = { onShortlistChange(!isShortlisted) }, enabled = enabled && !isShortlistPending, modifier = Modifier.heightIn(min = d.minimumInteractiveTargetSize), label = { Text(stringResource(Res.string.shortlist)) })
                }
                if (onDelete != null) TextButton(onClick = { showDeleteConfirm = true }, enabled = enabled) { Text(stringResource(Res.string.delete), color = MaterialTheme.colorScheme.error) }
            }
        }
    } else     OpenTasksTopBar(
        containerStyle = OpenTasksTopBarContainerStyle.Transparent,
        navigationIcon = {
            OpenTasksBackButton(onClick = onBack)
        },
        titleContent = {
            val dimens = OpenTasksTheme.dimens
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .clickable(enabled = enabled, onClick = onListClick)
                    .minimumInteractiveTargetSize(),
            ) {
                Text(
                    text = listName,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Spacer(Modifier.width(dimens.spacerMedium))
                Icon(
                    painter = painterResource(Res.drawable.ic_unfold),
                    contentDescription = stringResource(Res.string.select),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(dimens.iconDefault),
                )
            }
        },
        actions = {
            Box {
                IconButton(onClick = { onShowPriorityMenu(true) }, enabled = enabled) {
                    Icon(
                        painter = painterResource(Res.drawable.ic_flag),
                        contentDescription = stringResource(Res.string.priority),
                        tint = priorityColor(priority),
                    )
                }
                PriorityDropdown(
                    expanded = showPriorityMenu,
                    currentPriority = priority,
                    onDismiss = { onShowPriorityMenu(false) },
                    onSelected = onPrioritySelected,
                )
            }
            if (onShortlistChange != null) {
                IconButton(
                    onClick = { onShortlistChange(!isShortlisted) },
                    enabled = enabled && !isShortlistPending,
                ) {
                    Icon(
                        painter = painterResource(Res.drawable.ic_checklist),
                        contentDescription = stringResource(
                            if (isShortlisted) Res.string.shortlist_remove_from else Res.string.shortlist_add_to
                        ),
                        tint = if (isShortlisted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (onDelete != null) {
                IconButton(onClick = { showDeleteConfirm = true }, enabled = enabled) {
                    Icon(
                        painter = painterResource(Res.drawable.ic_delete),
                        contentDescription = stringResource(Res.string.delete),
                        tint = MaterialTheme.colorScheme.error,
                    )
                }
            }
            IconButton(onClick = onToggleSubtaskMode, enabled = enabled && subtaskToggleEnabled) {
                Icon(
                    painter = painterResource(Res.drawable.ic_list),
                    contentDescription = stringResource(Res.string.subtasks),
                    tint = if (isSubtaskMode) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = onDone, enabled = enabled) {
                Icon(
                    painter = painterResource(Res.drawable.ic_check),
                    contentDescription = stringResource(Res.string.done),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
    )

    if (showDeleteConfirm && onDelete != null) {
        ConfirmDestructiveDialog(
            title = stringResource(Res.string.delete_task_title),
            message = stringResource(Res.string.delete_task_message),
            confirmLabel = stringResource(Res.string.delete),
            enabled = enabled,
            onConfirm = {
                showDeleteConfirm = false
                onDelete()
            },
            onDismiss = { showDeleteConfirm = false },
        )
    }
}

@Composable
internal fun DateReminderRow(
    selectedDay: Int,
    selectedMonth: Int,
    selectedYear: Int,
    selectedHour: Int,
    selectedMinute: Int,
    endDay: Int = 0,
    endMonth: Int = 0,
    endYear: Int = 0,
    endHour: Int = -1,
    endMinute: Int = 0,
    isAllDay: Boolean = false,
    durationReminders: String = "",
    selectedReminders: Set<ReminderOption>,
    selectedRecurrence: RecurrenceType,
    isCompleted: Boolean,
    onToggleComplete: () -> Unit,
    onClearDate: () -> Unit = {},
    onClick: () -> Unit,
) {
    val hasDate = selectedDay > 0 && selectedMonth > 0 && selectedYear > 0
    val hasTime = selectedHour >= 0
    val hasReminder = selectedReminders.isNotEmpty()
    val hasRecurrence = selectedRecurrence != RecurrenceType.NONE

    val dimens = OpenTasksTheme.dimens
    if (!hasDate) {
        // No date selected -- show placeholder row
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .minimumInteractiveTargetSize()
                .padding(vertical = dimens.paddingMedium),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DateReminderCompletionButton(isCompleted, onToggleComplete)
            Spacer(Modifier.width(dimens.spacerXLarge))
            Text(
                text = stringResource(Res.string.date_and_reminder),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    } else {
        // Date selected -- show formatted date/time/reminder/repeat
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .minimumInteractiveTargetSize()
                .padding(vertical = dimens.paddingMedium),
        ) {
            // Line 1: Date + Time + reminder icon
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DateReminderCompletionButton(isCompleted, onToggleComplete)
                Spacer(Modifier.width(dimens.spacerXLarge))
                // Build date string: e.g., "Next Fri, Mar 20, 1:00AM"
                val fdow = remember(selectedYear, selectedMonth) { dayOfWeekIndex(selectedYear, selectedMonth, 1) }
                val dowName = dayOfWeekName(fdow, selectedDay)
                val monthShort = monthNameShort(selectedMonth)
                val hasEndDate = endDay > 0 && endMonth > 0 && endYear > 0
                val isMultiDay = hasEndDate &&
                    (endDay != selectedDay || endMonth != selectedMonth || endYear != selectedYear)
                val endFdow = remember(endYear, endMonth, isMultiDay) {
                    if (isMultiDay) dayOfWeekIndex(endYear, endMonth, 1) else 0
                }
                val hasDuration = endHour >= 0 && (hasEndDate || durationReminders.isNotBlank())
                val dateText = buildString {
                    append("$dowName, $monthShort $selectedDay")
                    if (isMultiDay && endYear != selectedYear) append(", $selectedYear")
                    if (isMultiDay) {
                        val endDow = dayOfWeekName(endFdow, endDay)
                        append(" – $endDow, ${monthNameShort(endMonth)} $endDay")
                        if (endYear != selectedYear) append(", $endYear")
                    }
                    if (isAllDay) {
                        append(" · ")
                        append(stringResource(Res.string.all_day))
                    } else if (hasDuration && endHour >= 0) {
                        append(", ")
                        append(formatTime(selectedHour, selectedMinute).replace(" ", ""))
                        append(" - ")
                        append(formatTime(endHour, endMinute).replace(" ", ""))
                    } else if (hasTime) {
                        append(", ")
                        append(formatTime(selectedHour, selectedMinute).replace(" ", ""))
                    }
                }
                Text(
                    text = dateText,
                    modifier = Modifier.weight(1f),
                    color = MaterialTheme.colorScheme.onBackground,
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (hasReminder) {
                    Spacer(Modifier.width(dimens.spacerSmall))
                    Icon(
                        painter = painterResource(Res.drawable.ic_alarm),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(dimens.iconMedium),
                    )
                }
                IconButton(
                    onClick = onClearDate,
                    modifier = Modifier.minimumInteractiveTargetSize(),
                ) {
                    Icon(
                        painter = painterResource(Res.drawable.ic_close),
                        contentDescription = stringResource(Res.string.clear_date),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(dimens.iconSmall),
                    )
                }
            }

            // Line 2: Recurrence
            if (hasRecurrence) {
                Spacer(Modifier.height(dimens.spacerTiny))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val recLabel = recurrenceLabel(selectedRecurrence)
                    // Localized weekly labels include the selected day.
                    val fdow = dayOfWeekIndex(selectedYear, selectedMonth, 1)
                    val dowName = dayOfWeekName(fdow, selectedDay)
                    val recText = if (selectedRecurrence == RecurrenceType.WEEKLY) {
                        stringResource(Res.string.weekly_with_day, dowName)
                    } else {
                        recLabel
                    }
                    Text(
                        text = recText,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelMedium,
                    )
                    Spacer(Modifier.width(dimens.spacerSmall))
                    Icon(
                        painter = painterResource(Res.drawable.ic_repeat),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(dimens.iconSmall),
                    )
                }
            }
        }
    }
}

@Composable
private fun DateReminderCompletionButton(isCompleted: Boolean, onToggleComplete: () -> Unit) {
    val dimens = OpenTasksTheme.dimens
    TaskSquareCompletionButton(
        isChecked = isCompleted,
        onClick = onToggleComplete,
    ) {
        Box(
            modifier = Modifier
                .size(dimens.priorityIndicatorSize)
                .then(
                    if (isCompleted) {
                        Modifier.background(
                            PriorityHigh,
                            RoundedCornerShape(dimens.cornerMedium)
                        )
                    } else {
                        Modifier.border(
                            dimens.priorityIndicatorBorder,
                            PriorityHigh,
                            RoundedCornerShape(dimens.cornerMedium)
                        )
                    }
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (isCompleted) {
                Icon(
                    painter = painterResource(Res.drawable.ic_check),
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(dimens.iconSmall),
                )
            }
        }
    }
}
