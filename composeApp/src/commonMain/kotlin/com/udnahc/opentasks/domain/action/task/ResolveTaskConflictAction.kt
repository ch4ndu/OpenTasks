package com.udnahc.opentasks.domain.action.task

import com.udnahc.opentasks.data.model.Task

/** A null result rejects a callback. Apply a proposed change only against the exact server read. */
internal fun TaskEdit.resolve(
    current: TaskConflict?,
    decision: ConflictDecision,
    head: TaskVersion?,
    headUtc: Task? = null,
): TaskMerge? {
    val proposal = reviewMine()
    val linked = reviewLinkedCompletion()
    if (current == null || current != decision.conflict || current.deleted || decision.field !in current.fields ||
        current.ownerId != base.ownerId || current.generation != generation || current.original != base.task ||
        current.revision < base.revision || mine.isDeleted ||
        ConflictField.SCHEDULE in current.fields && current.pendingOccurrence != linked?.completion?.occurrenceAt ||
        current.fields.any { !current.mine.sameField(proposal, it) }
    ) return null

    if (head == null) {
        val held = ConflictField.SCHEDULE in current.fields && (completion != null || linked != null)
        val restore = if (held) current.fields + ConflictField.SHORTLISTED else current.fields
        val displayedUtc = if (ConflictField.SCHEDULE in restore) {
            headUtc
        } else {
            val localScheduleChanged = if (storedBase != null && storedMine != null) {
                !storedBase.sameField(storedMine, ConflictField.SCHEDULE)
            } else {
                ConflictField.SCHEDULE in fields
            }
            if (localScheduleChanged) (linked?.storedMine ?: storedMine) else headUtc
        }
        val displayed = current.mine.withFields(current.synced, restore).checkedTask(authoritativeUtc = displayedUtc)
        return TaskMerge(this, null, displayed, current, deferred = decision)
    }
    if (head.ownerId != current.ownerId || head.task.id != mine.id || head.revision < current.revision) return null
    if (head.task.isDeleted) {
        val draft = current.copy(revision = head.revision, synced = head.task, deleted = true)
        val disposition = if (completion == null) CompletionDisposition.NONE else CompletionDisposition.SUPERSEDED
        return TaskMerge(this, head, head.task, draft, disposition)
    }

    val latest = merge(head, current.fields, headUtc = headUtc)
    if (head.revision != current.revision || head.task != current.synced || latest.conflict != current) {
        return latest
    }

    return latest.choose(current, mapOf(decision.field to decision.choice))
}

internal fun TaskMerge.choose(current: TaskConflict, choices: Map<ConflictField, ConflictChoice>): TaskMerge {
    if (conflict != current || current.deleted || !current.fields.containsAll(choices.keys)) return this
    // The comparison shows the outcome. Only the current step is eligible for this write.
    val selected = task.withFields(edit.mine, choices.filterValues { it == ConflictChoice.MINE }.keys)
    val disposition = when {
        choices[ConflictField.SCHEDULE] == ConflictChoice.SYNCED && edit.reviewLinkedCompletion() != null ->
            CompletionDisposition.SUPERSEDED
        ConflictField.SCHEDULE !in choices || edit.completion == null -> completion
        choices[ConflictField.SCHEDULE] == ConflictChoice.MINE -> CompletionDisposition.COMMIT_WITH_TASK
        else -> CompletionDisposition.SUPERSEDED
    }
    val advanced = disposition == CompletionDisposition.COMMIT_WITH_TASK && edit.completion?.occurrenceAt != null
    val chosenUtcSchedule = when (choices[ConflictField.SCHEDULE]) {
        ConflictChoice.MINE -> edit.storedMine?.checkedTask(advanced)
        ConflictChoice.SYNCED -> utcSchedule
        null -> utcSchedule
    }
    val task = selected.checkedTask(advanced, authoritativeUtc = chosenUtcSchedule)
    val remaining = current.fields - choices.keys
    val conflictUtcSchedule = if (ConflictField.SCHEDULE in remaining) {
        edit.reviewLinkedCompletion()?.storedMine ?: edit.storedMine
    } else {
        chosenUtcSchedule
    }
    val conflict = if (remaining.isEmpty()) null else current.copy(
        fields = remaining,
        pendingOccurrence = current.pendingOccurrence.takeIf { ConflictField.SCHEDULE in remaining },
        mine = task.withFields(current.mine, remaining).checkedTask(
            disposition == CompletionDisposition.HOLD_FOR_REVIEW && edit.completion?.occurrenceAt != null,
            authoritativeUtc = conflictUtcSchedule,
        ),
    )
    return TaskMerge(edit, head, task, conflict, disposition, utcSchedule = chosenUtcSchedule)
}
