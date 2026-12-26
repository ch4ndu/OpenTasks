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
import com.udnahc.opentasks.domain.action.task.ConflictDisplay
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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import kotlinx.datetime.offsetAt
import kotlinx.datetime.toLocalDateTime
import opentasks.composeapp.generated.resources.*
import org.jetbrains.compose.resources.StringResource
import kotlin.time.Instant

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
    private var observeFailed = false
    private var projectionFailed = false

    fun onIntent(intent: ConflictReviewIntent.Action) {
        when (intent) {
            ConflictReviewIntent.Retry -> retry()
            ConflictReviewIntent.DismissBanner -> mutableState.update { it.copy(bannerDismissed = true) }
            ConflictReviewIntent.Open -> open()
            is ConflictReviewIntent.OpenTask -> openTask(intent.taskId)
            is ConflictReviewIntent.Select -> updateSelection(current.select(intent.item))
            ConflictReviewIntent.Close -> updateSelection(current.leaveSelection(close = true))
            ConflictReviewIntent.Back -> updateSelection(current.leaveSelection(close = false))
            is ConflictReviewIntent.Later -> updateSelection(current.defer(intent.item, intent.field))
            is ConflictReviewIntent.Choose -> choose(intent.item, intent.field, intent.choice)
            is ConflictReviewIntent.ConfirmDiscard -> confirmDiscard(intent.item, intent.show)
            is ConflictReviewIntent.Discard -> discard(intent.item)
            is ConflictReviewIntent.SaveAsNew -> saveAsNew(intent.item)
            is ConflictReviewIntent.CancelRecovery -> cancelRecovery(intent.request)
            is ConflictReviewIntent.SaveRecovery -> saveRecovery(intent.request, intent.form)
        }
    }

    private fun updateSelection(next: ConflictReviewState) {
        if (next.selected !== current.selected) projectionFailed = false
        current = next.copy(readFailed = observeFailed || projectionFailed)
    }

    fun onIntent(intent: ConflictReviewIntent.ConsumeSavedTask): Boolean {
        val snapshot = mutableState.value
        if (snapshot.savedTaskId != intent.id) return false
        return mutableState.compareAndSet(snapshot, snapshot.copy(savedTaskId = null, reminderWarning = false))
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
                    observeFailed = true
                    mutableState.update { it.copy(readFailed = true, bannerDismissed = false) }
                }
            }
        }
        state.map { it.selectionRevision to it.selected?.conflict }.distinctUntilChanged().collectLatest { (revision, conflict) ->
            if (conflict == null) {
                projectionFailed = false
                mutableState.update { it.copy(readFailed = observeFailed) }
                return@collectLatest
            }
            val review = state.value.selected?.review?.takeIf { it.conflict == conflict } ?: return@collectLatest
            var latestNames = ReviewNames()
            var latestDisplay: ConflictDisplay? = null

            suspend fun loadDisplay(): ConflictDisplay? {
                val latestReview = state.value.selected?.review?.takeIf { it.conflict == conflict } ?: review
                return try {
                    withContext(ioDispatcher) { observeConflicts.displayReview(latestReview) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (current.selectionRevision == revision && current.selected?.conflict == conflict) {
                        projectionFailed = true
                        current = current.copy(readFailed = true)
                    }
                    null
                }
            }

            val tracksSchedule = conflict.deleted || ConflictField.SCHEDULE in conflict.fields
            fun currentFormattingContext(): String =
                if (tracksSchedule) "${formatter.formattingContextKey}|${TimeZone.currentSystemDefault().id}" else ""
            val contexts = if (tracksSchedule) daySignal.formattingContexts(::currentFormattingContext) else flowOf("")
            coroutineScope {
                launch {
                    combine(contexts, retries) { context, retry -> context to retry }
                        .collectLatest refresh@{ (context, retry) ->
                            val display = loadDisplay() ?: return@refresh
                            val names = latestNames
                            val existing = current.visibleFields
                            val projected = withContext(projectionDispatcher) {
                                if (existing.isEmpty()) fields(display, names)
                                else existing.filter { it.field == ConflictField.SCHEDULE }
                                    .map { project(display, it.field, names) }
                            }
                            if (current.selectionRevision != revision || current.selected?.conflict != conflict ||
                                retry != retries.value || context != currentFormattingContext()
                            ) return@refresh
                            // Later can remove a field while the display is being projected.
                            val visible = current.visibleFields
                            val refreshed = if (visible.isEmpty()) projected else visible.map { field ->
                                projected.firstOrNull { it.field == field.field } ?: field
                            }
                            latestDisplay = display
                            projectionFailed = false
                            current = current.copy(visibleFields = refreshed, readFailed = observeFailed)
                            if (names != latestNames) {
                                reproject(revision, conflict, display, setOf(ConflictField.CATEGORY, ConflictField.SOURCE), latestNames)
                            }
                        }
                }
                try {
                    observeConflicts.names(conflict).flowOn(ioDispatcher).collect { updated ->
                        latestNames = updated
                        val display = latestDisplay ?: return@collect
                        reproject(revision, conflict, display, setOf(ConflictField.CATEGORY, ConflictField.SOURCE), updated)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Keep the comparison available with unavailable-link labels.
                }
            }
        }
    }

    private fun retry() {
        // A successful row read alone cannot validate the previous comparison.
        if (current.readFailed && current.selected != null) projectionFailed = true
        retries.update { it + 1 }
    }

    private suspend fun reproject(
        revision: Long,
        selectedConflict: TaskConflict,
        display: ConflictDisplay,
        changed: Set<ConflictField>,
        names: ReviewNames = ReviewNames(),
    ) {
        val fields = mutableState.value.visibleFields
        val updated = withContext(projectionDispatcher) {
            fields.filter { it.field in changed }.associate { it.field to project(display, it.field, names) }
        }
        mutableState.update {
            if (it.selectionRevision != revision || it.selected?.conflict != selectedConflict) it
            else it.copy(visibleFields = it.visibleFields.map { field -> updated[field.field] ?: field })
        }
    }

    private fun replaceReviews(rows: List<TaskReview>) {
        observeFailed = false
        val previous = current.items.associateBy { it.review }
        val items = rows.map { previous[it] ?: ReviewItem(it) }
        val old = current.selected
        val target = current.editorTaskId
        val selected = if (target != null) items.comparisonFor(target) else items.firstOrNull { it.key == old?.key }
        // A save may request review before Room emits the disputed row. Never substitute another task.
        val keepOpen = if (target != null) old == null || selected != null else current.open && items.isNotEmpty()
        val changed = old?.conflict != selected?.conflict
        if (changed) projectionFailed = false
        current = current.copy(
            items = items,
            readFailed = observeFailed || projectionFailed,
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

    private fun fields(display: ConflictDisplay, names: ReviewNames = ReviewNames()) = ConflictField.entries.mapNotNull { field ->
        if (!display.conflict.deleted && field !in display.conflict.fields) return@mapNotNull null
        project(display, field, names).takeUnless { display.conflict.deleted && it.mine.isEmpty() }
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

    private data class ScheduleDisambiguation(
        val offsetKeys: Set<String> = emptySet(),
        val secondKeys: Set<String> = emptySet(),
    )

    private fun project(display: ConflictDisplay, field: ConflictField, names: ReviewNames = ReviewNames()): ReviewField {
        val conflict = display.conflict
        val disambiguation = if (field == ConflictField.SCHEDULE) scheduleDisambiguation(display) else ScheduleDisambiguation()
        return ReviewField(
            field = field,
            original = if (conflict.deleted) emptyList() else values(
                task = conflict.original,
                field = field,
                names = names,
                utcTask = display.originalUtc,
                disambiguation = disambiguation,
            ),
            synced = if (conflict.deleted) emptyList() else values(
                task = conflict.synced,
                field = field,
                names = names,
                utcTask = display.syncedUtc,
                disambiguation = disambiguation,
            ),
            mine = values(
                task = conflict.mine,
                field = field,
                names = names,
                pendingOccurrence = conflict.pendingOccurrence.takeUnless { conflict.deleted },
                utcTask = display.mineUtc,
                pendingOccurrenceUtc = display.pendingOccurrenceUtc.takeUnless { conflict.deleted },
                disambiguation = disambiguation,
            ),
        )
    }

    private fun baseTimestampText(civilMillis: Long): String =
        "${formatter.formatDateWithYear(civilMillis)} · ${formatter.formatTime(civilMillis)}"

    private fun scheduleDisambiguation(display: ConflictDisplay): ScheduleDisambiguation {
        val zone = TimeZone.currentSystemDefault()
        val instantsByDisplay = mutableMapOf<String, MutableSet<Long>>()
        val instantsByDisplayAndOffset = mutableMapOf<String, MutableSet<Long>>()
        val offsetTransitionKeys = mutableSetOf<String>()

        fun record(civil: Long?, utc: Long?, allDay: Boolean = false) {
            if (allDay || civil == null || utc == null) return
            val key = baseTimestampText(civil)
            instantsByDisplay.getOrPut(key) { mutableSetOf() }.add(utc)
            val offsetKey = "$key|${utcOffsetLabel(utc, zone)}"
            instantsByDisplayAndOffset.getOrPut(offsetKey) { mutableSetOf() }.add(utc)
        }
        fun recordTask(civilTask: Task, utcTask: Task?) {
            if (utcTask == null) return
            record(civilTask.deadline, utcTask.deadline, civilTask.isAllDay)
            record(civilTask.endDeadline, utcTask.endDeadline, civilTask.isAllDay)
            record(civilTask.completedAt, utcTask.completedAt, allDay = false)
            if (!civilTask.isAllDay &&
                civilTask.deadline != null && civilTask.endDeadline != null &&
                utcTask.deadline != null && utcTask.endDeadline != null
            ) {
                val startOffset = zone.offsetAt(Instant.fromEpochMilliseconds(utcTask.deadline)).totalSeconds
                val endOffset = zone.offsetAt(Instant.fromEpochMilliseconds(utcTask.endDeadline)).totalSeconds
                if (startOffset != endOffset || civilTask.endDeadline < civilTask.deadline) {
                    offsetTransitionKeys += baseTimestampText(civilTask.deadline)
                    offsetTransitionKeys += baseTimestampText(civilTask.endDeadline)
                }
            }
        }
        if (!display.conflict.deleted) {
            recordTask(display.conflict.original, display.originalUtc)
            recordTask(display.conflict.synced, display.syncedUtc)
        }
        recordTask(display.conflict.mine, display.mineUtc)
        if (!display.conflict.deleted) {
            record(display.conflict.pendingOccurrence, display.pendingOccurrenceUtc, display.conflict.mine.isAllDay)
        }
        val offsetKeys = instantsByDisplay.filterValues { it.size > 1 }.keys + offsetTransitionKeys
        val secondKeys = instantsByDisplayAndOffset.filterValues { it.size > 1 }.keys
        return ScheduleDisambiguation(offsetKeys = offsetKeys, secondKeys = secondKeys)
    }

    private fun utcOffsetLabel(utcMillis: Long, zone: TimeZone = TimeZone.currentSystemDefault()): String {
        val offsetSeconds = zone
            .offsetAt(Instant.fromEpochMilliseconds(utcMillis))
            .totalSeconds
        val sign = if (offsetSeconds < 0) "-" else "+"
        val absSeconds = kotlin.math.abs(offsetSeconds)
        val hours = (absSeconds / 3600).toString().padStart(2, '0')
        val minutes = ((absSeconds % 3600) / 60).toString().padStart(2, '0')
        return "UTC$sign$hours:$minutes"
    }

    private fun values(
        task: Task,
        field: ConflictField,
        names: ReviewNames,
        pendingOccurrence: Long? = null,
        utcTask: Task? = null,
        pendingOccurrenceUtc: Long? = null,
        disambiguation: ScheduleDisambiguation = ScheduleDisambiguation(),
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
            ConflictField.SCHEDULE -> schedule(task, pendingOccurrence, utcTask, pendingOccurrenceUtc, disambiguation)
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

    private fun schedule(
        task: Task,
        pendingOccurrence: Long?,
        utcTask: Task?,
        pendingOccurrenceUtc: Long?,
        disambiguation: ScheduleDisambiguation,
    ): List<ReviewValue> = buildList {
        val zone = TimeZone.currentSystemDefault()
        fun timestamp(value: Long, utcValue: Long?, allDay: Boolean): String {
            if (allDay) return formatter.formatDateWithYear(value)
            val base = baseTimestampText(value)
            if (utcValue == null || base !in disambiguation.offsetKeys) return base
            val offset = utcOffsetLabel(utcValue, zone)
            val offsetKey = "$base|$offset"
            if (offsetKey in disambiguation.secondKeys) {
                val instant = Instant.fromEpochMilliseconds(utcValue)
                val second = instant.toLocalDateTime(zone).second.toString().padStart(2, '0')
                val millis = ((utcValue % 1000L) + 1000L) % 1000L
                val frac = if (millis == 0L) "" else ".${millis.toString().padStart(3, '0')}"
                return "$base (:$second$frac, $offset)"
            }
            return "$base ($offset)"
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
            add(deadline?.let { ReviewValue(timestamp(it, utcTask?.deadline, isAllDay)) }
                ?: ReviewValue(resource = Res.string.shortlist_group_no_date))
            endDeadline?.let { add(ReviewValue(timestamp(it, utcTask?.endDeadline, isAllDay), label = Res.string.end)) }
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
            completedAt?.let { add(ReviewValue(timestamp(it, utcTask?.completedAt, false), label = Res.string.status_done)) }
            pendingOccurrence?.let {
                add(ReviewValue(timestamp(it, pendingOccurrenceUtc, isAllDay), Res.string.conflict_complete_occurrence))
            }
        }
    }
}
