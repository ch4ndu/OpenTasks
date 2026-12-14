package com.udnahc.opentasks.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.udnahc.opentasks.data.auth.BackendException
import com.udnahc.opentasks.data.auth.BackendFailure
import com.udnahc.opentasks.data.model.AppConstants
import com.udnahc.opentasks.data.model.NotifyBeforeUnit
import com.udnahc.opentasks.data.model.RecurrenceType
import com.udnahc.opentasks.data.model.SyncOwner
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.TaskFormData
import com.udnahc.opentasks.data.model.TaskReview
import com.udnahc.opentasks.data.model.TaskPriority
import com.udnahc.opentasks.data.model.TaskStatus
import com.udnahc.opentasks.data.model.toSubtaskItems
import com.udnahc.opentasks.domain.action.account.RecoverTaskAction
import com.udnahc.opentasks.domain.action.account.ResolveSyncConflictAction
import com.udnahc.opentasks.domain.action.task.RecoveredTask
import com.udnahc.opentasks.domain.action.task.ConflictChoice
import com.udnahc.opentasks.domain.action.task.ConflictDecision
import com.udnahc.opentasks.domain.action.task.ConflictField
import com.udnahc.opentasks.domain.action.task.TaskConflict
import com.udnahc.opentasks.domain.time.DateTimeTextFormatter
import com.udnahc.opentasks.domain.time.LocalDaySignal
import com.udnahc.opentasks.domain.usecase.account.ObserveSyncConflictsUseCase
import com.udnahc.opentasks.domain.usecase.account.ReviewNames
import com.udnahc.opentasks.domain.usecase.task.taskPreviewText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import opentasks.composeapp.generated.resources.*
import org.jetbrains.compose.resources.StringResource

internal data class ReviewValue(
    val text: String = "",
    val resource: StringResource? = null,
    val label: StringResource? = null,
    val source: String? = null,
)

internal data class ReviewField(
    val field: ConflictField,
    val original: List<ReviewValue>,
    val synced: List<ReviewValue>,
    val mine: List<ReviewValue>,
) {
    val hasDescriptionSource = field == ConflictField.CONTENT &&
        (original.firstOrNull()?.source != null || synced.firstOrNull()?.source != null || mine.firstOrNull()?.source != null)
}

internal data class ReviewItem(val review: TaskReview, val awaiting: ConflictDecision? = null) {
    val conflict = review.conflict
    val key = with(conflict) { "$ownerId/${review.owner.epoch}/${mine.id}/$generation" }
    val title = if (conflict.deleted) conflict.mine.title else conflict.synced.title
    val pending = if (awaiting == null) review.choices else review.choices + (awaiting.field to awaiting.choice)
}

internal data class TaskRecovery(val review: TaskReview, val copy: RecoveredTask)

internal data class ConflictReviewState(
    val items: List<ReviewItem> = emptyList(),
    val bannerDismissed: Boolean = false,
    val open: Boolean = false,
    val editorTaskId: String? = null,
    val selected: ReviewItem? = null,
    val selectionRevision: Long = 0,
    val visibleFields: List<ReviewField> = emptyList(),
    val confirmingDiscard: Boolean = false,
    val busy: Boolean = false,
    val readFailed: Boolean = false,
    val actionFailed: Boolean = false,
    val oversizedField: ConflictField? = null,
    val recovery: TaskRecovery? = null,
    val savedTaskId: String? = null,
    val reminderWarning: Boolean = false,
) {
    val modalBusy get() = open || busy || recovery != null
}

internal class ConflictReviewViewModel(
    private val owner: SyncOwner,
    private val formatter: DateTimeTextFormatter,
    private val observeConflicts: ObserveSyncConflictsUseCase,
    private val resolve: ResolveSyncConflictAction,
    private val recover: RecoverTaskAction,
    private val daySignal: LocalDaySignal,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val projectionDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {
    private val mutableState = MutableStateFlow(ConflictReviewState())
    val state = mutableState.asStateFlow()
    private var current: ConflictReviewState
        get() = mutableState.value
        set(value) { mutableState.value = value }
    private val retries = MutableStateFlow(0)

    fun onIntent(intent: ConflictReviewIntent.Action) {
        when (intent) {
            ConflictReviewIntent.Retry -> retry()
            ConflictReviewIntent.DismissBanner -> current = current.copy(bannerDismissed = true)
            ConflictReviewIntent.Open -> open()
            is ConflictReviewIntent.OpenTask -> openTask(intent.taskId)
            is ConflictReviewIntent.Select -> current = current.select(intent.item)
            ConflictReviewIntent.Close -> current = current.leaveSelection(close = true)
            ConflictReviewIntent.Back -> current = current.leaveSelection(close = false)
            is ConflictReviewIntent.Later -> current = current.defer(intent.item, intent.field)
            is ConflictReviewIntent.Choose -> choose(intent.item, intent.field, intent.choice)
            is ConflictReviewIntent.ConfirmDiscard -> confirmDiscard(intent.item, intent.show)
            is ConflictReviewIntent.Discard -> discard(intent.item)
            is ConflictReviewIntent.SaveAsNew -> saveAsNew(intent.item)
            is ConflictReviewIntent.CancelRecovery -> cancelRecovery(intent.request)
            is ConflictReviewIntent.SaveRecovery -> saveRecovery(intent.request, intent.form)
        }
    }

    fun onIntent(intent: ConflictReviewIntent.ConsumeSavedTask): Boolean {
        if (current.savedTaskId != intent.id) return false
        current = current.copy(savedTaskId = null, reminderWarning = false)
        return true
    }

    // Collected by the single sheet host for the lifetime of this active cache.
    suspend fun observe() = coroutineScope {
        launch {
            retries.collectLatest {
                try {
                    observeConflicts(owner).flowOn(ioDispatcher).collect(::replaceReviews)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    current = current.copy(readFailed = true, bannerDismissed = false)
                }
            }
        }
        state.map { it.selectionRevision to it.selected?.conflict }.distinctUntilChanged().collectLatest { (revision, conflict) ->
            if (conflict == null) return@collectLatest
            // A reopened comparison can refer to the same conflict after deferring some fields.
            if (current.visibleFields.isEmpty()) {
                val projected = withContext(projectionDispatcher) { fields(conflict) }
                if (current.selectionRevision != revision || current.selected?.conflict != conflict) return@collectLatest
                current = current.copy(visibleFields = projected)
            }
            coroutineScope {
                if (conflict.deleted || ConflictField.SCHEDULE in conflict.fields) {
                    launch {
                        daySignal.formattingContexts { formatter.formattingContextKey }.collect {
                            reproject(revision, conflict, setOf(ConflictField.SCHEDULE))
                        }
                    }
                }
                try {
                    observeConflicts.names(conflict).flowOn(ioDispatcher).collect { updated ->
                        reproject(revision, conflict, setOf(ConflictField.CATEGORY, ConflictField.SOURCE), updated)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Keep the comparison available with unavailable-link labels.
                }
            }
        }
    }

    private fun retry() { retries.value++ }

    private suspend fun reproject(
        revision: Long,
        conflict: TaskConflict,
        changed: Set<ConflictField>,
        names: ReviewNames = ReviewNames(),
    ) {
        val fields = current.visibleFields
        val updated = withContext(projectionDispatcher) {
            fields.filter { it.field in changed }.associate { it.field to project(conflict, it.field, names) }
        }
        if (current.selectionRevision != revision || current.selected?.conflict != conflict) return
        current = current.copy(visibleFields = current.visibleFields.map { updated[it.field] ?: it })
    }

    private fun replaceReviews(rows: List<TaskReview>) {
        val previous = current.items.associateBy { it.review }
        val items = rows.map { previous[it] ?: ReviewItem(it) }
        val old = current.selected
        val target = current.editorTaskId
        val selected = if (target != null) items.comparisonFor(target) else items.firstOrNull { it.key == old?.key }
        // A save may request review before Room emits the disputed row. Never substitute another task.
        val keepOpen = if (target != null) old == null || selected != null else current.open && items.isNotEmpty()
        val changed = old?.conflict != selected?.conflict
        current = current.copy(
            items = items,
            readFailed = false,
            open = keepOpen,
            editorTaskId = target.takeIf { keepOpen },
            selected = selected,
            selectionRevision = if (changed) current.selectionRevision + 1 else current.selectionRevision,
            visibleFields = if (changed) emptyList() else current.visibleFields,
            confirmingDiscard = current.confirmingDiscard && selected === old,
            actionFailed = current.actionFailed && (current.recovery != null || selected === old),
            oversizedField = current.oversizedField.takeIf { selected === old },
            bannerDismissed = current.bannerDismissed && items.all { it.review in previous },
        )
    }

    private fun open() {
        if (current.modalBusy || current.items.isEmpty()) return
        val opened = current.copy(open = true)
        current = opened.items.singleOrNull()?.let { opened.select(it) } ?: opened
    }

    private fun List<ReviewItem>.comparisonFor(taskId: String) = asSequence()
        .filter { it.conflict.mine.id == taskId && !it.conflict.deleted }
        .maxByOrNull { it.conflict.generation }

    private fun openTask(taskId: String) {
        if (current.modalBusy) return
        val opened = current.copy(open = true, editorTaskId = taskId)
        current = opened.items.comparisonFor(taskId)?.let { opened.select(it) } ?: opened
        if (current.readFailed) retry()
    }

    private fun fields(conflict: TaskConflict) = ConflictField.entries.mapNotNull { field ->
        if (!conflict.deleted && field !in conflict.fields) return@mapNotNull null
        project(conflict, field).takeUnless { conflict.deleted && it.mine.isEmpty() }
    }

    private fun choose(item: ReviewItem, field: ReviewField, choice: ConflictChoice) {
        if (current.selected !== item || item.conflict.deleted || item.awaiting != null || field.field in item.pending ||
            current.visibleFields.none { it === field } || current.readFailed
        ) return
        val decision = ConflictDecision(item.conflict, field.field, choice)
        mutate(choiceField = field.field) {
            val accepted = withContext(ioDispatcher) { resolve(item.review, decision) }
            // A successful write queues the choice. Only observation can retire it.
            if (accepted && current.selected === item) {
                val queued = item.copy(awaiting = decision)
                current = current.copy(
                    items = current.items.map { if (it === item) queued else it },
                    selected = queued,
                )
            }
            accepted
        }
    }

    private fun confirmDiscard(item: ReviewItem, show: Boolean) {
        if (!current.busy && current.selected === item && item.conflict.deleted) {
            current = current.copy(confirmingDiscard = show)
        }
    }

    private fun discard(item: ReviewItem) {
        if (current.selected !== item || !current.confirmingDiscard || current.readFailed) return
        mutate { withContext(ioDispatcher) { resolve.discard(item.review) } }
    }

    private fun saveAsNew(item: ReviewItem) {
        if (current.selected !== item || !item.conflict.deleted || current.confirmingDiscard || current.readFailed) return
        mutate {
            val copy = withContext(ioDispatcher) { recover.prepare(item.review) } ?: return@mutate false
            if (current.selected !== item || copy.draft != item.conflict) return@mutate false
            current = current.copy(open = false, selected = null, visibleFields = emptyList(),
                recovery = TaskRecovery(item.review, copy))
            true
        }
    }

    private fun cancelRecovery(request: TaskRecovery) {
        if (!current.busy && current.recovery === request) {
            current = current.copy(recovery = null, actionFailed = false, bannerDismissed = false)
        }
    }

    private fun saveRecovery(request: TaskRecovery, form: TaskFormData) {
        if (current.recovery !== request || request.review.owner != owner) return
        mutate {
            val saved = withContext(ioDispatcher) { recover(request.review, request.copy, form) }
                ?: return@mutate false
            current = current.copy(
                recovery = null, savedTaskId = saved.value.id, reminderWarning = saved.postCommitWarning != null,
            )
            true
        }
    }

    private fun mutate(choiceField: ConflictField? = null, block: suspend () -> Boolean) {
        if (current.busy) return
        val selected = current.selected
        current = current.copy(busy = true, actionFailed = false, confirmingDiscard = false, oversizedField = null)
        viewModelScope.launch {
            try {
                if (!block()) current = current.copy(actionFailed = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (choiceField != null && failure is BackendException && failure.failure == BackendFailure.TOO_LARGE) {
                    if (current.selected === selected) current = current.copy(oversizedField = choiceField)
                } else {
                    current = current.copy(actionFailed = true)
                }
            } finally {
                current = current.copy(busy = false)
            }
        }
    }

    private fun project(conflict: TaskConflict, field: ConflictField, names: ReviewNames = ReviewNames()) = ReviewField(
        field = field,
        original = if (conflict.deleted) emptyList() else values(conflict.original, field, names),
        synced = if (conflict.deleted) emptyList() else values(conflict.synced, field, names),
        mine = values(conflict.mine, field, names, conflict.pendingOccurrence.takeUnless { conflict.deleted }),
    )

    private fun values(
        task: Task,
        field: ConflictField,
        names: ReviewNames,
        pendingOccurrence: Long? = null,
    ): List<ReviewValue> = with(task) {
        fun text(value: String) = if (value.isBlank()) emptyList() else listOf(ReviewValue(value))
        fun label(value: StringResource) = listOf(ReviewValue(resource = value))
        fun flag(value: Boolean) = label(if (value) Res.string.conflict_yes else Res.string.conflict_no)
        when (field) {
            ConflictField.TITLE -> text(title)
            ConflictField.CONTENT -> {
                val preview = taskPreviewText(content)
                when {
                    content.isEmpty() -> emptyList()
                    preview.isBlank() -> listOf(ReviewValue(resource = Res.string.none, source = content))
                    preview == content -> text(preview)
                    else -> listOf(ReviewValue(preview, source = content))
                }
            }
            ConflictField.SUBTASKS -> subtasks.toSubtaskItems().map {
                ReviewValue(it.text, if (it.isChecked) Res.string.conflict_checked else Res.string.conflict_unchecked)
            }
            ConflictField.PRIORITY -> label(when (priority) {
                TaskPriority.NONE -> Res.string.no_priority
                TaskPriority.LOW -> Res.string.low_priority
                TaskPriority.MEDIUM -> Res.string.medium_priority
                TaskPriority.HIGH -> Res.string.high_priority
            })
            ConflictField.SCHEDULE -> schedule(task, pendingOccurrence)
            ConflictField.STARRED -> flag(isStarred)
            ConflictField.SHORTLISTED -> flag(isShortlisted)
            ConflictField.CATEGORY -> buildList {
                add(if (categoryId == AppConstants.DEFAULT_INBOX_ID) ReviewValue(resource = Res.string.inbox)
                    else names.categories[categoryId]?.let { ReviewValue(it) }
                        ?: ReviewValue(resource = Res.string.task_list_unavailable))
                section?.takeIf { it.isNotBlank() }?.let { add(ReviewValue(it, label = Res.string.section)) }
            }
            ConflictField.URGENT -> flag(isUrgent)
            ConflictField.IMPORTANT -> flag(isImportant)
            ConflictField.SOURCE -> buildList {
                sourceNoteId?.let { id ->
                    val title = names.notes[id]
                    add(when {
                        title == null -> ReviewValue(resource = Res.string.note_link_unavailable, label = Res.string.source_note)
                        title.isBlank() -> ReviewValue(resource = Res.string.note_untitled, label = Res.string.source_note)
                        else -> ReviewValue(title, label = Res.string.source_note)
                    })
                }
                sourceExternalId?.let { add(ReviewValue(it, label = Res.string.conflict_import)) }
            }
            ConflictField.LOCATION -> text(location)
            ConflictField.URL -> text(url)
            ConflictField.ORGANIZER -> text(organizer)
            ConflictField.EVENT_STATUS -> when (eventStatus.uppercase()) {
                "CONFIRMED" -> label(Res.string.status_confirmed)
                "TENTATIVE" -> label(Res.string.status_tentative)
                "CANCELLED" -> label(Res.string.status_cancelled)
                else -> text(eventStatus)
            }
            ConflictField.ATTENDEES -> text(attendees)
        }
    }

    private fun schedule(task: Task, pendingOccurrence: Long?): List<ReviewValue> = buildList {
        fun timestamp(value: Long, allDay: Boolean): String {
            val date = formatter.formatDateWithYear(value)
            return if (allDay) date else "$date · ${formatter.formatTime(value)}"
        }
        fun reminders(offsets: String, label: StringResource) {
            for (offset in offsets.split(',')) {
                val minutes = offset.trim().toIntOrNull() ?: continue
                add(when (minutes) {
                    -1 -> ReviewValue(resource = Res.string.reminder_at_the_end, label = label)
                    0 -> ReviewValue(resource = Res.string.reminder_on_time, label = label)
                    else -> ReviewValue(minutes.toString(), Res.string.conflict_minutes_before, label)
                })
            }
        }
        with(task) {
            add(deadline?.let { ReviewValue(timestamp(it, isAllDay)) }
                ?: ReviewValue(resource = Res.string.shortlist_group_no_date))
            endDeadline?.let { add(ReviewValue(timestamp(it, isAllDay), label = Res.string.end)) }
            if (isAllDay) add(ReviewValue(resource = Res.string.all_day))
            val repeat = when (recurrenceType) {
                RecurrenceType.NONE -> null
                RecurrenceType.DAILY -> Res.string.daily
                RecurrenceType.WEEKLY -> Res.string.weekly
                RecurrenceType.MONTHLY -> Res.string.monthly
                RecurrenceType.YEARLY -> Res.string.yearly
                RecurrenceType.EVERY_WEEKDAY -> Res.string.every_weekday
            }
            if (repeat != null) add(ReviewValue(resource = repeat, label = Res.string.repeat))
            if (recurrenceInterval > 0) add(ReviewValue(recurrenceInterval.toString(), label = Res.string.conflict_interval))
            recurrenceAnchorDay?.let { add(ReviewValue(it.toString(), label = Res.string.conflict_anchor)) }
            reminders(dateReminders, Res.string.reminder)
            reminders(durationReminders, Res.string.conflict_duration_reminder)
            val unit = when (notifyBeforeUnit) {
                NotifyBeforeUnit.NONE -> null
                NotifyBeforeUnit.DAYS -> Res.string.days
                NotifyBeforeUnit.WEEKS -> Res.string.weeks
                NotifyBeforeUnit.MONTHS -> Res.string.months
            }
            if (unit != null) add(ReviewValue(notifyBeforeValue.toString(), Res.string.conflict_advance, unit))
            val statusLabel = when (status) {
                TaskStatus.TODO -> Res.string.status_todo
                TaskStatus.IN_PROGRESS -> Res.string.status_in_progress
                TaskStatus.DONE -> Res.string.status_done
            }
            add(ReviewValue(resource = statusLabel, label = Res.string.event_status_hint))
            completedAt?.let { add(ReviewValue(timestamp(it, false), label = Res.string.status_done)) }
            pendingOccurrence?.let {
                add(ReviewValue(timestamp(it, isAllDay), Res.string.conflict_complete_occurrence))
            }
        }
    }
}
