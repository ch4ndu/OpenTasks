package com.udnahc.opentasks.domain.action.task

import com.udnahc.opentasks.data.model.RecurrenceType
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.TaskStatus
import kotlinx.serialization.json.Json

/** Only an existing provisional event can accompany a conditional push. Pull never creates one. */
internal enum class CompletionDisposition { NONE, COMMIT_WITH_TASK, HOLD_FOR_REVIEW, PREPARE_SCHEDULE, SUPERSEDED }

internal data class TaskMerge(
    val edit: TaskEdit,
    val head: TaskVersion?,
    val task: Task,
    val conflict: TaskConflict?,
    val completion: CompletionDisposition = CompletionDisposition.NONE,
    val deferred: ConflictDecision? = null,
)

internal fun Task.sameOccurrenceAs(other: Task) =
    deadline == other.deadline && recurrenceType == other.recurrenceType

internal fun TaskEdit.merge(
    head: TaskVersion, reviewedFields: Set<ConflictField> = underReview, supersedeOccurrence: Boolean = false,
    supersedeShortlist: Boolean = false,
): TaskMerge {
    require(head.ownerId == base.ownerId && head.task.id == mine.id && head.revision >= base.revision)
    if (mine.isDeleted || head.task.isDeleted) return mergeDeletion(head)

    val disputed = mutableSetOf<ConflictField>()
    val remote = head.task
    val localChanges = fields
    val remoteChanges = base.task.changedFields(remote)
    val newLifecycle = base.lifecycleId != head.lifecycleId
    val movedOccurrence = !base.task.sameOccurrenceAs(remote)
    // A deferred schedule keeps its original comparison base. Later membership belongs
    // to the accepted schedule instead, until that occurrence or lifecycle changes.
    val ignoreShortlist = when {
        newLifecycle -> true
        ConflictField.SCHEDULE in underReview -> supersedeShortlist
        else -> completion != null || base.task.recurrenceType != RecurrenceType.NONE && movedOccurrence
    }
    val linked = linkedCompletion()
    val reopening = base.task.status == TaskStatus.DONE && mine.status != TaskStatus.DONE
    val completing = base.task.status != TaskStatus.DONE && mine.status == TaskStatus.DONE
    val staleTransition = when {
        supersedeOccurrence && completion?.occurrenceAt != null -> true
        completion?.occurrenceAt != null && movedOccurrence -> true
        completion != null || completing || linked != null -> newLifecycle || remote.status == TaskStatus.DONE
        reopening -> newLifecycle
        else -> false
    }
    if (completing && !staleTransition) requireNotNull(completion)
    var merged = remote
    for (field in localChanges) {
        if (field == ConflictField.SCHEDULE && staleTransition) continue
        if (field == ConflictField.SHORTLISTED && ignoreShortlist) continue
        // A linked choice includes the credit. Matching its open anchor or next deadline
        // in the same lifecycle cannot settle an outstanding completion decision.
        val heldCredit = field == ConflictField.SCHEDULE && field in reviewedFields && linked != null
        if (!heldCredit && remote.sameField(mine, field)) continue
        if (field in remoteChanges || field in reviewedFields) {
            disputed += field
        } else {
            merged = merged.withField(mine, field)
        }
    }

    val disposition = when {
        completion == null -> CompletionDisposition.NONE
        staleTransition -> CompletionDisposition.SUPERSEDED
        ConflictField.SCHEDULE in disputed -> CompletionDisposition.HOLD_FOR_REVIEW
        // Rescheduling back one interval can advance to the original deadline in the same open lifecycle.
        advanceFrom == null && remote.sameField(mine, ConflictField.SCHEDULE) -> CompletionDisposition.SUPERSEDED
        else -> CompletionDisposition.COMMIT_WITH_TASK
    }
    val advanced = disposition == CompletionDisposition.COMMIT_WITH_TASK && completion?.occurrenceAt != null
    merged = merged.checkedTask(advanced)
    val conflict = if (disputed.isEmpty()) null else TaskConflict(
        ownerId = base.ownerId, generation = generation, revision = head.revision,
        original = base.task,
        mine = merged.withFields(reviewMine(), disputed).checkedTask(
            completion?.occurrenceAt != null && !staleTransition ||
                ConflictField.SCHEDULE in disputed && linked?.advanceFrom != null,
        ),
        synced = remote, fields = disputed, deleted = false, tagIds = tagIds, attachments = attachments,
        pendingOccurrence = linked?.completion?.occurrenceAt?.takeIf { ConflictField.SCHEDULE in disputed },
    )
    return TaskMerge(this, head, merged, conflict, disposition)
}

private fun TaskEdit.mergeDeletion(head: TaskVersion): TaskMerge {
    val localDelete = mine.isDeleted
    val edited = if (localDelete) head.task else mine
    val tags = if (localDelete) head.tagIds else tagIds
    val images = if (localDelete) head.attachments else attachments
    val tombstone = if (head.task.isDeleted) head.task else head.task.copy(isDeleted = true)
    // The journal has already retained proposals for the checked revision of a pending deletion.
    val checked = localDelete && storedBase != null && base.revision > 0 && base.revision == head.revision
    val changed = if (checked) emptySet() else base.task.changedFields(edited)
    val draft = if (edited.isDeleted || changed.isEmpty() && tags == base.tagIds && images == base.attachments) {
        null
    } else {
        TaskConflict(
            ownerId = base.ownerId, generation = generation, revision = head.revision,
            original = base.task, mine = edited, synced = tombstone, fields = changed,
            deleted = true, tagIds = tags, attachments = images,
        )
    }
    val disposition = if (completion == null) CompletionDisposition.NONE else CompletionDisposition.SUPERSEDED
    return TaskMerge(this, head, tombstone, draft, disposition)
}

internal fun Task.checkedTask(advanced: Boolean = false): Task {
    require(endDeadline == null || deadline != null && endDeadline >= deadline)
    val canAnchor = deadline != null && (recurrenceType == RecurrenceType.MONTHLY || recurrenceType == RecurrenceType.YEARLY)
    return copy(
        recurrenceAnchorDay = recurrenceAnchorDay?.takeIf { canAnchor && it in 1..31 },
        completedAt = completedAt.takeIf { status == TaskStatus.DONE },
        isShortlisted = isShortlisted && status != TaskStatus.DONE && !advanced,
    )
}

internal fun Task.changedFields(other: Task): Set<ConflictField> =
    ConflictField.entries.filterTo(mutableSetOf()) { !sameField(other, it) }

internal fun Task.sameField(other: Task, field: ConflictField): Boolean {
    if (field == ConflictField.SUBTASKS && subtasks != other.subtasks) {
        return Json.parseToJsonElement(subtasks.ifBlank { "[]" }) ==
            Json.parseToJsonElement(other.subtasks.ifBlank { "[]" })
    }
    return withField(other, field) == this
}

internal fun Task.withFields(source: Task, fields: Set<ConflictField>): Task =
    fields.fold(this) { task, field -> task.withField(source, field) }

private fun Task.withField(source: Task, field: ConflictField): Task = when (field) {
    ConflictField.TITLE -> copy(title = source.title)
    ConflictField.CONTENT -> copy(content = source.content)
    ConflictField.SUBTASKS -> copy(subtasks = source.subtasks)
    ConflictField.PRIORITY -> copy(priority = source.priority)
    ConflictField.SCHEDULE -> copy(
        deadline = source.deadline, endDeadline = source.endDeadline, isAllDay = source.isAllDay,
        notifyBeforeValue = source.notifyBeforeValue, notifyBeforeUnit = source.notifyBeforeUnit,
        durationReminders = source.durationReminders, dateReminders = source.dateReminders,
        recurrenceType = source.recurrenceType, recurrenceInterval = source.recurrenceInterval,
        recurrenceAnchorDay = source.recurrenceAnchorDay, status = source.status, completedAt = source.completedAt,
    )
    ConflictField.STARRED -> copy(isStarred = source.isStarred)
    ConflictField.SHORTLISTED -> copy(isShortlisted = source.isShortlisted)
    ConflictField.CATEGORY -> copy(categoryId = source.categoryId, section = source.section)
    ConflictField.URGENT -> copy(isUrgent = source.isUrgent)
    ConflictField.IMPORTANT -> copy(isImportant = source.isImportant)
    ConflictField.SOURCE -> copy(sourceExternalId = source.sourceExternalId, sourceNoteId = source.sourceNoteId)
    ConflictField.LOCATION -> copy(location = source.location)
    ConflictField.URL -> copy(url = source.url)
    ConflictField.ORGANIZER -> copy(organizer = source.organizer)
    ConflictField.EVENT_STATUS -> copy(eventStatus = source.eventStatus)
    ConflictField.ATTENDEES -> copy(attendees = source.attendees)
}
