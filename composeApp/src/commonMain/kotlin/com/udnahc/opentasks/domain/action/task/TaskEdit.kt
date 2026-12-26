package com.udnahc.opentasks.domain.action.task

import com.udnahc.opentasks.data.model.ATTACHMENT_KIND_IMAGE
import com.udnahc.opentasks.data.model.ATTACHMENT_OWNER_TASK
import com.udnahc.opentasks.data.model.Attachment
import com.udnahc.opentasks.data.model.RecurrenceType
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.TaskCompletion
import com.udnahc.opentasks.data.model.TaskFormData
import com.udnahc.opentasks.data.model.TaskStatus
import kotlinx.serialization.Serializable

internal fun Attachment.isTaskImage(taskId: String): Boolean =
    ownerType == ATTACHMENT_OWNER_TASK && ownerId == taskId && kind == ATTACHMENT_KIND_IMAGE && !isDeleted

/** lifecycleId identifies the open lifecycle or exact stored occurrence across unrelated revisions. */
@Serializable
internal data class TaskVersion(
    val ownerId: String,
    val revision: Long,
    val task: Task,
    val lifecycleId: String,
    val tagIds: Set<String> = emptySet(),
    val attachments: List<Attachment> = emptyList(),
) {
    init {
        require(ownerId.isNotBlank() && task.id.isNotBlank() && lifecycleId.isNotBlank())
        require(attachments.all { it.isTaskImage(task.id) })
    }

    /** Overlay on the opening snapshot. Merge the result against the writer's current read. */
    fun formEdit(form: TaskFormData, generation: Long, now: Long): TaskEdit {
        val normalizer = TaskWriteNormalizer()
        val proposal = normalizer.overlayForm(task, form)
        // Completion requires the coordinator's occurrence check and provisional event.
        require(proposal.status != TaskStatus.DONE || task.status == TaskStatus.DONE)
        return TaskEdit(this, generation, normalizer.normalize(task, proposal, now))
    }
}

@Serializable
internal data class TaskEdit(
    val base: TaskVersion,
    val generation: Long,
    val mine: Task,
    val tagIds: Set<String> = base.tagIds,
    val attachments: List<Attachment> = base.attachments,
    val completion: TaskCompletion? = null,
    val underReview: Set<ConflictField> = emptySet(),
    // Keep the exact instants alongside civil values, including the second hour of a DST fold.
    val storedBase: Task? = null,
    val storedMine: Task? = null,
    val nextLifecycle: String = base.lifecycleId,
    // Lifecycle transitions and attempts with unknown outcomes must be sent in order.
    val following: List<TaskEdit> = emptyList(),
    // Exact UTC starting point of an advance. The event still identifies the original occurrence.
    val advanceFrom: Long? = null,
) {
    init {
        require(!base.task.isDeleted && mine.id == base.task.id)
        require(attachments.all { it.isTaskImage(mine.id) })
        if (advanceFrom != null) {
            require(completion?.occurrenceAt != null && mine.status != TaskStatus.DONE &&
                mine.recurrenceType != RecurrenceType.NONE && storedMine?.deadline?.let { it > advanceFrom } == true)
        }
        if (completion != null) {
            require(completion.taskId == mine.id && !completion.isDeleted && base.task.status != TaskStatus.DONE)
            require(mine.status == TaskStatus.DONE || completion.occurrenceAt != null)
            val anchor = base.task.deadline
            if (base.task.recurrenceType != RecurrenceType.NONE && anchor != null) {
                // The coordinator also accepts notifications for a validated later occurrence.
                require(completion.occurrenceAt != null && completion.occurrenceAt >= anchor)
            }
        }
    }

    val fields: Set<ConflictField> get() = base.task.changedFields(mine)

    // A moved anchor and its credit are one review choice, but two conditional writes.
    fun linkedCompletion(): TaskEdit? {
        if (completion != null || mine.isDeleted || nextLifecycle != base.lifecycleId) return null
        val next = following.firstOrNull() ?: return null
        val event = next.completion ?: return null
        val anchor = storedMine ?: return null
        val before = next.storedBase ?: return null
        return next.takeIf {
            it.base.ownerId == base.ownerId && it.mine.id == mine.id && !it.mine.isDeleted && it.storedMine != null &&
                it.generation <= generation && it.base.lifecycleId == base.lifecycleId && it.nextLifecycle == event.id &&
                anchor.sameField(before, ConflictField.SCHEDULE)
        }
    }

    // Same-lifecycle moved anchor OR reopened recurring task whose first queued edit credits its schedule.
    fun reviewLinkedCompletion(): TaskEdit? {
        if (completion != null || mine.isDeleted) return null
        val next = following.firstOrNull() ?: return null
        val event = next.completion ?: return null
        val anchor = storedMine ?: return null
        val before = next.storedBase ?: return null
        return next.takeIf {
            it.base.ownerId == base.ownerId && it.mine.id == mine.id && !it.mine.isDeleted && it.storedMine != null &&
                it.generation <= generation && it.base.lifecycleId == nextLifecycle && it.nextLifecycle == event.id &&
                anchor.sameField(before, ConflictField.SCHEDULE)
        }
    }

    fun reviewMine(): Task {
        val credit = reviewLinkedCompletion() ?: return mine
        return mine.withFields(credit.mine, setOf(ConflictField.SCHEDULE))
            .checkedTask(credit.advanceFrom != null, authoritativeUtc = credit.storedMine)
    }

    /**
     * next is a narrow, normalized write against the currently displayed row. A disputed
     * field needs a review decision. Keep successive lifecycle transitions as separate writes.
     */
    fun coalesce(
        expected: TaskEdit,
        head: TaskVersion,
        next: Task,
        event: TaskCompletion? = null,
    ): TaskEdit? {
        if (expected != this || next.id != mine.id || mine.isDeleted || head.task.isDeleted ||
            head.ownerId != base.ownerId || head.task.id != mine.id || head.revision < base.revision
        ) return null
        val current = merge(head)
        val changes = current.task.changedFields(next)
        if (current.conflict?.fields?.any { it in changes } == true) return null
        if (completion != null && (event != null || ConflictField.SCHEDULE in changes)) return null
        if (event != null && ConflictField.SCHEDULE in fields) return null
        if (next.isDeleted && current.conflict != null) return null
        if (changes.isEmpty() && !next.isDeleted) return this

        // A previously untouched field may have been refreshed since the first edit.
        val untouched = ConflictField.entries.toSet() - fields
        val original = base.task.withFields(current.task, untouched)
        val proposed = mine.withFields(current.task, untouched).withFields(next, changes)
        val lifecycle = if (ConflictField.SCHEDULE in untouched) head.lifecycleId else base.lifecycleId
        return copy(
            base = base.copy(task = original, revision = head.revision, lifecycleId = lifecycle),
            generation = generation + 1,
            mine = proposed.copy(isDeleted = next.isDeleted),
            completion = event ?: completion,
            underReview = current.conflict?.fields.orEmpty(),
        )
    }
}

internal data class TaskAcknowledgement(val pending: TaskEdit?, val review: TaskConflict?)

/** Check the current pending row against the exact attempt after a confirmed conditional commit. */
internal fun TaskEdit?.acknowledge(
    sent: TaskMerge, accepted: TaskVersion, acceptedUtc: Task? = null,
): TaskAcknowledgement? {
    val head = sent.head ?: return null
    if (this == null || this != sent.edit || accepted.ownerId != base.ownerId || accepted.task.id != mine.id ||
        acceptedUtc != null && acceptedUtc.id != mine.id ||
        accepted.revision < head.revision || accepted.task.isDeleted != sent.task.isDeleted ||
        accepted.task.changedFields(sent.task).isNotEmpty() ||
        accepted.revision == head.revision && accepted.task != head.task
    ) return null

    val review = sent.conflict ?: return TaskAcknowledgement(null, null)
    val confirmed = review.copy(revision = accepted.revision, synced = accepted.task)
    if (review.deleted) return TaskAcknowledgement(null, confirmed)

    // Queue grouping reads the UTC snapshots before the next projection. Keep both views aligned.
    val original = accepted.task.withFields(review.original, review.fields)
    val held = completion.takeIf { sent.completion == CompletionDisposition.HOLD_FOR_REVIEW }
    val remaining = copy(
        base = accepted.copy(task = original),
        mine = accepted.task.withFields(mine, review.fields),
        storedBase = storedBase?.let { acceptedUtc?.withFields(it, review.fields) ?: return null },
        storedMine = storedMine?.let { acceptedUtc?.withFields(it, review.fields) ?: return null },
        completion = held,
        advanceFrom = advanceFrom.takeIf { held != null },
        underReview = review.fields,
    )
    // Only the completion proposal clears membership. The accepted open row still owns it.
    val proposal = if (ConflictField.SCHEDULE in review.fields) {
        remaining.reviewMine().checkedTask(
            held?.occurrenceAt != null,
            authoritativeUtc = remaining.reviewLinkedCompletion()?.storedMine ?: remaining.storedMine,
        )
    } else remaining.mine
    return TaskAcknowledgement(remaining, confirmed.copy(original = original, mine = proposal))
}
