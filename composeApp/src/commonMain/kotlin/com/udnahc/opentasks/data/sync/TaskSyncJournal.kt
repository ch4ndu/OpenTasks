package com.udnahc.opentasks.data.sync

import com.udnahc.opentasks.data.auth.FirebaseException
import com.udnahc.opentasks.data.auth.FirebaseFailure
import com.udnahc.opentasks.data.auth.malformed
import com.udnahc.opentasks.data.dao.AttachmentDao
import com.udnahc.opentasks.data.database.AppDatabase
import com.udnahc.opentasks.data.extensions.localToUtc
import com.udnahc.opentasks.data.extensions.utcNow
import com.udnahc.opentasks.data.extensions.utcToLocal
import com.udnahc.opentasks.data.extensions.uuid4
import com.udnahc.opentasks.data.model.*
import com.udnahc.opentasks.data.repository.withLocalTimestamps
import com.udnahc.opentasks.data.repository.withUtcTimestamps
import com.udnahc.opentasks.data.sync.records.TaskCompletionRecord
import com.udnahc.opentasks.data.sync.records.TaskRecord
import com.udnahc.opentasks.data.sync.records.taskTagLocalId
import com.udnahc.opentasks.data.sync.records.toTask
import com.udnahc.opentasks.data.sync.records.toTaskCompletion
import com.udnahc.opentasks.data.sync.records.toTaskCompletionRecord
import com.udnahc.opentasks.data.sync.records.toTaskRecord
import com.udnahc.opentasks.domain.action.task.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

internal fun RecordSyncState.taskHead() = acknowledgedSnapshot?.let { syncStateJson.decodeFromString<TaskRecord>(it) }

internal fun TaskRecord.version(owner: SyncOwner, revision: Long) =
    TaskVersion(owner.ownerId, revision, toTask().withLocalTimestamps(), lifecycleId)

private fun TaskCompletion.civil() = copy(
    completedAt = utcToLocal(completedAt), occurrenceAt = occurrenceAt?.let(::utcToLocal),
    createdAt = utcToLocal(createdAt), updatedAt = utcToLocal(updatedAt),
)

private fun TaskCompletion.withLabels(snapshot: TaskCompletion) = copy(
    title = snapshot.title, categoryId = snapshot.categoryId, categoryName = snapshot.categoryName,
)

// Never reconstruct an unchanged UTC range from a civil time in the repeated hour.
internal fun TaskMerge.stored(head: TaskRecord?): Task {
    val local = checkNotNull(edit.storedMine)
    val server = head?.toTask() ?: local
    val source = utcSchedule ?: if (task.sameField(server.withLocalTimestamps(), ConflictField.SCHEDULE)) server else local
    return task.copy(
        deadline = source.deadline, endDeadline = source.endDeadline, completedAt = source.completedAt,
        createdAt = server.createdAt, updatedAt = maxOf(server.updatedAt, local.updatedAt), isSynced = false,
    )
}

// An unsubmitted editor lives only as long as its collector. Room takes over the paths on save.
internal class TaskEditorHold(
    private val dao: AttachmentDao,
    private val owner: SyncOwner,
    val snapshot: TaskEditorSnapshot,
    val tagIds: Set<String>,
    val attachments: List<Attachment>,
) {
    fun acquire() = active.update { it + this }
    fun release() = active.update { it - this }

    companion object {
        private val active = MutableStateFlow(emptySet<TaskEditorHold>())

        fun find(dao: AttachmentDao, owner: SyncOwner, opening: Task): TaskEditorHold? {
            val matches = active.value.filter { it.dao === dao && it.owner == owner && it.snapshot.task == opening }
            return matches.firstOrNull { it.snapshot.task === opening } ?: matches.singleOrNull()
        }

        fun protects(dao: AttachmentDao, path: String) = active.value.any { hold ->
            hold.dao === dao && hold.attachments.any { it.localPath == path || it.thumbnailPath == path }
        }
    }
}

/** All operations here run inside the caller's Room writer transaction. */
internal class TaskSyncJournal(private val db: AppDatabase) {
    private val states = db.syncStateDao()
    private val tasks = db.taskDao()
    private val history = db.taskCompletionDao()
    private val lifecycleFields = setOf(ConflictField.SCHEDULE, ConflictField.SHORTLISTED)

    private suspend fun tags(id: String) = db.tagDao().getTaskTagsForTaskAnyState(id)
        .filterNot { it.isDeleted }.mapTo(mutableSetOf()) { it.tagId }

    private suspend fun images(id: String) = db.attachmentDao().getForOwnerAnyState(ATTACHMENT_OWNER_TASK, id)
        .filter { it.isTaskImage(id) && it.localPath.isNotBlank() }.sortedBy { it.id }

    suspend fun editorHold(owner: SyncOwner, snapshot: TaskEditorSnapshot): TaskEditorHold {
        val id = snapshot.task.id
        return TaskEditorHold(db.attachmentDao(), owner, snapshot, tags(id), images(id))
    }

    suspend fun edit(
        owner: SyncOwner, previous: Task?, next: Task, event: TaskCompletion?, opening: Task? = null,
        advanceFrom: Long? = null, openingRange: StoredTaskRange? = null,
        openingCompletedAtUtc: Long? = null,
    ): Task {
        val old = states.record(owner, "tasks", next.id)
        val state = old ?: RecordSyncState(owner, "tasks", next.id)
        val head = state.taskHead()
        val pending = state.taskEdit()?.let { restore(it) }
        val generation = state.generation + 1
        // A task created DONE has no prior recurring occurrence. Its first event is an ordinary completion.
        val before = previous ?: next.copy(
            status = TaskStatus.TODO, completedAt = null, isDeleted = false,
            recurrenceType = if (event == null) next.recurrenceType else RecurrenceType.NONE,
            recurrenceInterval = if (event == null) next.recurrenceInterval else 0,
            recurrenceAnchorDay = next.recurrenceAnchorDay.takeIf { event == null },
        )
        val changed = before.withLocalTimestamps().changedFields(next.withLocalTimestamps()).toMutableSet()
        if (!before.sameField(next, ConflictField.SCHEDULE)) changed += ConflictField.SCHEDULE
        val review = activeReview(owner, next.id)
        if (review != null && changed.any { it in review.conflict.fields }) {
            throw TaskReviewRequiredException(next.id)
        }
        val links = tags(next.id)
        val files = images(next.id)
        if (next.isDeleted && review != null && pending != null && state.uncertainOperationId == null) {
            val server = checkNotNull(head).toTask()
            val mine = checkNotNull(pending.storedMine)
            val schedule = pending.reviewLinkedCompletion()?.storedMine?.takeIf {
                ConflictField.SCHEDULE in review.conflict.fields
            } ?: mine
            // Keep the comparison's key. The queued deletion owns the next generation.
            saveReview(owner, next.id, review.conflict.copy(
                synced = next.withLocalTimestamps(), deleted = true, tagIds = links,
                attachments = files, deadlineUtc = schedule.deadline, endDeadlineUtc = schedule.endDeadline,
                completedAtUtc = schedule.completedAt,
            ))
            val deletion = TaskEdit(
                head.version(owner, state.acknowledgedRevision).copy(tagIds = links, attachments = files),
                generation, next.withLocalTimestamps(), storedBase = server, storedMine = next,
            )
            val retained = if (ConflictField.SCHEDULE in review.conflict.fields) {
                dropEvent(pending)
                for (later in pending.following) dropEvent(later)
                deletion
            } else if (pending.completion != null || pending.following.isNotEmpty()) {
                val cleared = mine.withFields(server, review.conflict.fields)
                pending.copy(
                    generation = generation, underReview = emptySet(), storedMine = cleared,
                    mine = cleared.withLocalTimestamps(), following = pending.following + deletion,
                )
            } else deletion
            check(states.replaceRecord(old, state.withEdit(retained).copy(pendingOperationId = uuid4(), pendingRevision = null)))
            return next
        }
        // While a schedule is held, even Shortlist targets the displayed open lifecycle.
        val heldSchedule = pending != null && ConflictField.SCHEDULE in pending.underReview &&
            event == null && ConflictField.SCHEDULE !in changed && !next.isDeleted
        val prior = if (heldSchedule) pending else pending?.following?.lastOrNull() ?: pending
        val separate = prior != null && (state.uncertainOperationId != null ||
            !heldSchedule && prior.completion != null && (ConflictField.SCHEDULE in changed ||
                ConflictField.SHORTLISTED in changed || next.isDeleted) ||
            event != null && !prior.canInclude(event, before) ||
            prior.base.task.status == TaskStatus.DONE && prior.mine.status != TaskStatus.DONE && next.isDeleted)
        val combine = prior?.takeUnless { separate }
        val lifecycle = if (heldSchedule) checkNotNull(head).lifecycleId
            else combine?.base?.lifecycleId ?: prior?.nextLifecycle ?: head?.lifecycleId ?: next.id
        val rawBase = combine?.storedBase ?: head?.takeIf { next.isDeleted }?.toTask() ?: before
        val baseline = if (opening == null) rawBase else {
            val holdSnapshot = TaskEditorHold.find(db.attachmentDao(), owner, opening)?.snapshot
            val effectiveRange = openingRange ?: holdSnapshot?.storedRange
            val effectiveCompletedAtUtc = openingCompletedAtUtc ?: holdSnapshot?.completedAtUtc
            val openingUtc = opening.withUtcTimestamps().let { utc ->
                utc.copy(
                    deadline = if (effectiveRange != null && opening.deadline != null) effectiveRange.startUtc else utc.deadline,
                    endDeadline = if (effectiveRange != null && opening.endDeadline != null) effectiveRange.endUtc else utc.endDeadline,
                    completedAt = if (effectiveCompletedAtUtc != null && opening.completedAt != null) effectiveCompletedAtUtc else utc.completedAt,
                )
            }
            val priorFields = combine?.let {
                val sb = it.storedBase
                val sm = it.storedMine
                if (sb != null && sm != null) sb.changedFields(sm) else it.fields
            }.orEmpty()
            val submitted = changed - priorFields
            val diverged = opening.changedFields(before.withLocalTimestamps()).toMutableSet()
            if (!openingUtc.sameField(before, ConflictField.SCHEDULE)) diverged += ConflictField.SCHEDULE
            rawBase.withFields(openingUtc, submitted.intersect(diverged))
        }
        val base = TaskVersion(
            owner.ownerId, state.acknowledgedRevision, baseline.withLocalTimestamps(), lifecycle,
            combine?.base?.tagIds ?: links, combine?.base?.attachments ?: files,
        )
        val held = combine?.underReview.orEmpty()
        val proposal = if (combine == null) next else next.withFields(checkNotNull(combine.storedMine), held)
        val transition = when {
            event != null -> event.id
            before.status == TaskStatus.DONE && next.status != TaskStatus.DONE -> uuid4()
            else -> combine?.nextLifecycle ?: lifecycle
        }
        val edit = TaskEdit(
            base, generation, proposal.withLocalTimestamps(), links, files, event?.civil() ?: combine?.completion,
            held, baseline, proposal, transition,
            advanceFrom = if (event == null) combine?.advanceFrom else advanceFrom,
        )
        val queued = when {
            pending == null -> edit
            separate -> pending.copy(generation = generation, following = pending.following + edit)
            heldSchedule -> edit.copy(following = pending.following)
            pending.following.isNotEmpty() -> pending.copy(
                generation = generation, following = pending.following.dropLast(1) + edit,
            )
            else -> edit
        }
        val current = head?.version(owner, state.acknowledgedRevision)?.copy(
            tagIds = queued.base.tagIds, attachments = queued.base.attachments,
        ) ?: queued.base
        val result = queued.merge(current, headUtc = head?.toTask() ?: queued.storedBase)
        val conflict = result.conflict
        if (state.uncertainOperationId == null || review == null) saveReview(owner, next.id, conflict)
        val heldFields = if (conflict?.deleted == false) conflict.fields else emptySet()
        // An editor can encounter a moved deadline on save, before a pull has rebased the proposal.
        val tracked = if (state.uncertainOperationId == null && ConflictField.SCHEDULE in heldFields &&
            queued.completion != null && queued.mine.isShortlisted != result.task.isShortlisted) {
            queued.copy(
                underReview = heldFields, mine = queued.mine.copy(isShortlisted = result.task.isShortlisted),
                storedMine = checkNotNull(queued.storedMine).copy(isShortlisted = result.task.isShortlisted),
            )
        } else queued.copy(underReview = heldFields)
        val ready = if (state.uncertainOperationId == null) tracked.withVisibleLabels(result.task) else tracked
        check(states.replaceRecord(old, state.withEdit(ready).copy(pendingOperationId = uuid4(), pendingRevision = null)))
        if (next.isDeleted || queued.following.isNotEmpty() || head == null) return next
        return result.stored(head).copy(updatedAt = next.updatedAt)
    }

    suspend fun deletedEditor(owner: SyncOwner, deleted: Task, opening: Task, form: TaskFormData): Boolean {
        val normalizer = TaskWriteNormalizer()
        val now = utcNow()
        val proposed = normalizer.normalize(opening, normalizer.overlayForm(opening, form), utcToLocal(now))
        val fields = opening.changedFields(proposed)
        if (fields.isEmpty()) return false
        val old = states.record(owner, "tasks", deleted.id) ?: error("Missing task state")
        val existing = states.conflicts(owner, deleted.id).map { it.review().conflict }
        val editor = TaskEditorHold.find(db.attachmentDao(), owner, opening)
        val pending = old.taskEdit()
        val deletion = (pending?.following?.lastOrNull() ?: pending)?.takeIf { it.mine.isDeleted }
        val links = editor?.tagIds ?: deletion?.tagIds ?: existing.lastOrNull()?.tagIds.orEmpty()
        val files = editor?.attachments ?: deletion?.attachments ?: existing.lastOrNull()?.attachments.orEmpty()
        val range = form.openingRange ?: editor?.snapshot?.storedRange
        val deadlineUtc = when {
            proposed.deadline == null -> null
            proposed.deadline == opening.deadline -> range?.startUtc
                ?: deleted.deadline?.takeIf { utcToLocal(it) == proposed.deadline }
                ?: localToUtc(proposed.deadline)
            else -> localToUtc(proposed.deadline)
        }
        val endDeadlineUtc = when {
            proposed.endDeadline == null -> null
            proposed.endDeadline == opening.endDeadline -> range?.endUtc
                ?: deleted.endDeadline?.takeIf { utcToLocal(it) == proposed.endDeadline }
                ?: localToUtc(proposed.endDeadline)
            else -> localToUtc(proposed.endDeadline)
        }
        val completedAtUtc = when {
            proposed.completedAt == null -> null
            proposed.completedAt == opening.completedAt -> form.openingCompletedAtUtc
                ?: editor?.snapshot?.completedAtUtc
                ?: deleted.completedAt?.takeIf { utcToLocal(it) == proposed.completedAt }
                ?: localToUtc(proposed.completedAt)
            else -> now
        }
        require(endDeadlineUtc == null || deadlineUtc != null && endDeadlineUtc >= deadlineUtc)
        val retained = existing.any {
            it.deleted && it.original == opening && it.mine.changedFields(proposed).isEmpty() &&
                it.deadlineUtc == deadlineUtc && it.endDeadlineUtc == endDeadlineUtc &&
                it.completedAtUtc == completedAtUtc && it.tagIds == links && it.attachments == files
        }
        if (retained) return true
        val generation = old.generation + 1
        val draft = TaskConflict(
            owner.ownerId, generation, old.acknowledgedRevision, opening, proposed, deleted.withLocalTimestamps(),
            fields, true, links, files,
            deadlineUtc = deadlineUtc,
            endDeadlineUtc = endDeadlineUtc,
            completedAtUtc = completedAtUtc,
        )
        // A pending deletion can still discover a different proposal. Reserve a separate review key for it.
        val next = pending?.let { old.withEdit(it.copy(generation = generation + 1)) }
            ?: old.copy(generation = generation)
        check(states.replaceRecord(old, next))
        check(states.replaceConflict(null, TaskReview(owner, draft).row()))
        return true
    }

    private data class StoredReview(val row: SyncConflict, val review: TaskReview)

    private suspend fun activeReviewEntry(owner: SyncOwner, id: String): StoredReview? =
        states.conflicts(owner, id)
            .map { StoredReview(it, it.review()) }
            .singleOrNull { !it.review.conflict.deleted }

    suspend fun activeReview(owner: SyncOwner, id: String) =
        activeReviewEntry(owner, id)?.review

    private suspend fun saveReview(
        owner: SyncOwner,
        id: String,
        conflict: TaskConflict?,
        choices: Map<ConflictField, ConflictChoice> = emptyMap(),
    ) {
        val previous = activeReviewEntry(owner, id)
        if (conflict == null) {
            if (previous != null) check(states.removeConflict(previous.row))
        } else {
            val next = TaskReview(owner, conflict, choices)
            if (previous?.review == next) return
            val existing = previous?.row ?: states.conflict(owner, id, conflict.generation)
            check(states.replaceConflict(existing, next.row()))
        }
    }

    suspend fun tombstoneChildren(owner: SyncOwner?, id: String, time: Long) {
        val links = db.tagDao().getTaskTagsForTaskAnyState(id).filterNot { it.isDeleted }
        val files = db.attachmentDao().getForOwnerAnyState(ATTACHMENT_OWNER_TASK, id).filterNot { it.isDeleted }
        val stamp = maxOf(time, links.maxOfOrNull { it.updatedAt + 1 } ?: time, files.maxOfOrNull { it.updatedAt + 1 } ?: time)
        db.tagDao().tombstoneActiveTaskTagsForTask(id, stamp)
        db.attachmentDao().tombstoneActiveForOwner(ATTACHMENT_OWNER_TASK, id, stamp)
        if (owner != null) {
            for (link in links) db.changed(owner, "task_tags", taskTagLocalId(id, link.tagId))
            for (file in files) db.changed(owner, "attachments", file.id)
        }
    }

    suspend fun remote(
        owner: SyncOwner, old: RecordSyncState?, row: TaskRecord, remote: FirebaseRecord, credit: FirebaseRecord? = null,
    ) {
        val state = old ?: RecordSyncState(owner, "tasks", row.id)
        val current = tasks.findTaskByIdAnyState(row.id)
        if (state.taskHead()?.isDeleted == true && !row.isDeleted) malformed()
        if (remote.operationId == state.uncertainOperationId) {
            val paired = row.completionId ?: row.lifecycleId.takeIf {
                row.isDeleted && it != state.taskHead()?.lifecycleId
            }
            val sent = proposal(state, paired)
            if (sent.record.fields(TaskRecord.serializer(), owner.isPocketBase) != remote.fields) malformed()
            // The exact wire match confirms the full local deletion even when its payload was compacted.
            accepted(state, sent, if (row.isDeleted) sent.record else row, remote.revision)
            return
        }
        val observed = state.observed(remote.revision, syncRecordJson.encodeToString(row, pocketBase = owner.isPocketBase))
        val edit = state.taskEdit()?.let { restore(it) }
        if (row.isDeleted) {
            if (current != null && !current.isDeleted) preserveDeleted(owner, observed, current, row, edit)
            // A local deletion can be queued behind a choice whose commit was never confirmed.
            // Once the tombstone wins, no comparison can still be resolved against the original task.
            for (saved in states.conflicts(owner, row.id)) {
                val comparison = saved.review().conflict
                if (comparison.deleted) continue
                val deletion = (edit?.following?.lastOrNull() ?: edit)?.takeIf { it.mine.isDeleted }
                val raw = edit?.takeUnless { it.mine.isDeleted }?.recoveryTask()
                val mine = raw?.withLocalTimestamps() ?: comparison.mine
                val draft = comparison.copy(
                    revision = remote.revision, synced = row.toTask().withLocalTimestamps(), deleted = true,
                    mine = mine, fields = comparison.original.changedFields(mine),
                    tagIds = deletion?.tagIds ?: comparison.tagIds,
                    attachments = deletion?.attachments ?: comparison.attachments,
                    deadlineUtc = raw?.deadline, endDeadlineUtc = raw?.endDeadline,
                    completedAtUtc = raw?.completedAt,
                )
                check(states.replaceConflict(saved, TaskReview(owner, draft).row()))
            }
            edit?.let { pending -> (listOf(pending) + pending.following).forEach { dropEvent(it) } }
            tombstoneChildren(owner, row.id, row.updatedAt)
            tasks.upsert(row.toTask())
            check(states.replaceRecord(old, observed))
            return
        }
        if (edit == null) {
            if (current != null && !current.isSynced) malformed()
            tasks.upsert(row.toTask())
            check(states.replaceRecord(old, observed))
            return
        }
        val last = edit.following.lastOrNull() ?: edit
        if (last.mine.isDeleted && (state.acknowledgedSnapshot != null || edit.following.isNotEmpty())) {
            projectQueuedDeletion(state, observed, edit, last, row, credit)
        } else {
            val remaining = activeAfterAttempt(state, edit, row, remote.revision, credit)
            project(old, observed, remaining, row)
        }
    }

    // One credit and its deletion travel together regardless of the sizes of either side's edits.
    private suspend fun TaskEdit.terminalCompletion(): TaskEdit? {
        val deletion = following.lastOrNull() ?: return null
        if (!deletion.mine.isDeleted || deletion.completion != null || base.task.status == TaskStatus.DONE) return null
        val steps = listOf(this) + following.dropLast(1)
        val done = steps.singleOrNull { it.completion != null } ?: return null
        check((steps + deletion).all { it.base.ownerId == base.ownerId && it.mine.id == mine.id })
        var lifecycle = base.lifecycleId
        for (step in steps) {
            if (step.base.lifecycleId != lifecycle || step.mine.isDeleted) return null
            lifecycle = step.completion?.id ?: lifecycle
            if (step.nextLifecycle != lifecycle) return null
        }
        return restore(done).copy(generation = generation, following = listOf(deletion))
    }

    // A moved recurring anchor must be acknowledged before its credit. Publish only the real
    // schedule change against the checked task, leaving the full local edit on the queued pair.
    private fun TaskEdit.againstHead(head: TaskVersion, server: Task): TaskEdit {
        val source = checkNotNull(storedBase)
        val recurring = source.recurrenceType != RecurrenceType.NONE || server.recurrenceType != RecurrenceType.NONE
        if (!recurring || source.sameOccurrenceAs(server)) {
            return copy(base = head, storedBase = server, underReview = emptySet())
        }
        val anchor = server.copy(
            deadline = source.deadline, endDeadline = source.endDeadline, isAllDay = source.isAllDay,
            recurrenceType = source.recurrenceType, recurrenceInterval = source.recurrenceInterval,
            recurrenceAnchorDay = source.recurrenceAnchorDay, updatedAt = source.updatedAt,
        )
        val scheduled = anchor.withLocalTimestamps()
        val credit = copy(
            base = head.copy(task = scheduled), storedBase = anchor, following = emptyList(), underReview = emptySet(),
        )
        return TaskEdit(
            head, generation, scheduled, tagIds, attachments, storedBase = server, storedMine = anchor,
            following = listOf(credit, following.single()),
        )
    }

    // A previously split queue can already be deferred at this revision, with no new pull to rebase it.
    suspend fun regroupPending(state: RecordSyncState, edit: TaskEdit): RecordSyncState {
        if (state.uncertainOperationId != null || edit.following.isEmpty() || edit.following.last().mine.isDeleted ||
            ConflictField.SCHEDULE !in edit.underReview) return state
        val current = restore(edit)
        val grouped = current.combineFollowingFields()
        val head = checkNotNull(state.taskHead())
        if (grouped === current) {
            val linked = current.reviewLinkedCompletion() ?: return state
            val review = activeReview(state.owner, state.id) ?: return state
            if (review.conflict.mine.sameField(linked.mine, ConflictField.SCHEDULE) &&
                review.conflict.pendingOccurrence == linked.completion?.occurrenceAt) return state
            val headVersion = head.version(state.owner, state.acknowledgedRevision)
                .copy(tagIds = current.base.tagIds, attachments = current.base.attachments)
            val mergedConflict = current.merge(headVersion, headUtc = head.toTask()).conflict
            if (mergedConflict != null && mergedConflict.sameReviewIgnoringCivilTimeZone(review.conflict)) {
                return state
            }
        }
        project(state, state.observed(state.acknowledgedRevision, checkNotNull(state.acknowledgedSnapshot)), grouped, head)
        return checkNotNull(states.record(state.owner, "tasks", state.id))
    }

    // Persist the same queue as the attempt so a lost reply can be checked after restart.
    suspend fun preparePush(state: RecordSyncState, edit: TaskEdit): RecordSyncState {
        if (state.uncertainOperationId != null || edit.following.size < 2) return state
        val terminal = edit.terminalCompletion() ?: return state
        val current = state.taskHead() ?: return state.withEdit(terminal)
        val head = current.version(state.owner, state.acknowledgedRevision)
        if (head.lifecycleId != edit.base.lifecycleId || head.task.status == TaskStatus.DONE) return state
        return state.withEdit(terminal.againstHead(head, current.toTask()))
    }

    private fun TaskEdit.withDeletionBase(raw: Task, revision: Long): TaskEdit {
        require(mine.isDeleted && revision >= base.revision)
        return copy(base = base.copy(task = raw.withLocalTimestamps(), revision = revision), storedBase = raw)
    }

    // A reduced step leaves the comparison for omitted local fields intact.
    private fun TaskEdit.deletionBaseAfter(before: Task?, step: Task): Task =
        if (before == null) step else checkNotNull(storedBase).withFields(step, before.changedFields(step))

    private fun TaskEdit.rebaseDeletion(state: RecordSyncState, row: TaskRecord, revision: Long): TaskEdit {
        val deletion = following.lastOrNull() ?: this
        if (!deletion.mine.isDeleted) return this
        val base = deletion.deletionBaseAfter(state.taskHead()?.toTask(), row.toTask())
        val checked = deletion.withDeletionBase(base, revision)
        return if (following.isEmpty()) checked else copy(following = following.dropLast(1) + checked)
    }

    private suspend fun overtakenAttempt(
        state: RecordSyncState, edit: TaskEdit, row: TaskRecord, revision: Long,
    ): TaskProposal? {
        val attempted = state.uncertainRevision ?: return null
        if (revision <= attempted || edit.following.lastOrNull()?.mine?.isDeleted != true ||
            row.completionId != null || row.advanceFrom != null || row.lifecycleId != edit.nextLifecycle) return null
        val sent = proposal(state)
        return sent.takeIf { it.needsWrite && !it.record.isDeleted && it.record.lifecycleId == row.lifecycleId }
    }

    private fun TaskProposal.comparisonCredit(prior: Task): TaskCompletionRecord? {
        if (historyRecord?.occurrenceAt == null) return null
        val changed = prior.changedFields(record.toTask())
        return historyRecord.takeIf { changed.any { field -> field !in lifecycleFields } }
    }

    suspend fun comparisonCreditId(state: RecordSyncState, row: TaskRecord, revision: Long): String? {
        val edit = state.taskEdit() ?: return null
        if (edit.following.lastOrNull()?.mine?.isDeleted != true && !edit.mine.isDeleted) {
            if (edit.completion?.occurrenceAt == null && state.taskHead()?.hasRecurringAnchor() == true) return null
            return edit.completion?.id
        }
        val prior = state.taskHead()?.toTask() ?: return null
        return overtakenAttempt(state, edit, row, revision)?.comparisonCredit(prior)?.id
    }

    // The head may have advanced again, even through a reopen. Retire only the proved operation.
    private suspend fun activeAfterAttempt(
        state: RecordSyncState, edit: TaskEdit, row: TaskRecord, revision: Long, credit: FirebaseRecord?,
    ): TaskEdit? {
        // Agreement on the open anchor must not release a completion the user rejected.
        val linked = edit.reviewLinkedCompletion()
        if (linked != null && ConflictField.SCHEDULE in edit.underReview && row.lifecycleId == edit.base.lifecycleId &&
            row.toTask().sameField(checkNotNull(edit.storedMine), ConflictField.SCHEDULE) &&
            proposal(state).result.completion == CompletionDisposition.SUPERSEDED) {
            dropEvent(linked)
            return edit.copy(following = edit.following.drop(1))
        }
        val attempted = state.uncertainRevision ?: return edit
        val event = edit.completion ?: return edit
        if (revision <= attempted || edit.mine.isDeleted) return edit
        if (event.occurrenceAt == null && state.taskHead()?.hasRecurringAnchor() == true) {
            val sent = proposal(state)
            // A later revision can agree on the prerequisite without proving any other field was accepted.
            if (sent.result.completion == CompletionDisposition.PREPARE_SCHEDULE &&
                row.lifecycleId == sent.record.lifecycleId &&
                row.toTask().sameField(sent.record.toTask(), ConflictField.SCHEDULE)) {
                return edit.afterOpenSchedule(row, edit.fields)
            }
            return edit
        }
        val stored = history.findTaskCompletionByIdAnyState(event.id) ?: malformed()
        if (credit == null && !stored.isSynced && row.lifecycleId != event.id) return edit
        val expected = stored.withLabels(event).toTaskCompletionRecord()
        if (!ownsCredit(state, expected, credit)) return edit
        val sent = proposal(state, event.id)
        if (sent.historyRecord != expected || sent.record.completionId != event.id) malformed()
        val ack = edit.acknowledge(sent.result, sent.record.version(state.owner, attempted), sent.record.toTask())
            ?: malformed()
        dropEvent(edit)
        return ack.pending ?: edit.tail()
    }

    // A recurring key identifies an occurrence. Only its immutable operation can confirm the other fields.
    private fun ownsCredit(state: RecordSyncState, expected: TaskCompletionRecord, remote: FirebaseRecord?): Boolean {
        if (remote == null) throw FirebaseException(FirebaseFailure.STALE)
        val credit = remote.decode(TaskCompletionRecord.serializer())
        if (state.uncertainRevision != state.acknowledgedRevision + 1 || remote.revision != 1L ||
            remote.importId != null || credit.isDeleted || credit.id != expected.id ||
            credit.taskId != state.id || credit.occurrenceAt != expected.occurrenceAt) malformed()
        if (remote.operationId != state.uncertainOperationId) return false
        if (credit != expected) malformed()
        return true
    }

    // Compare only. The history pull still owns the immutable event.
    private suspend fun overtakenStep(
        state: RecordSyncState, edit: TaskEdit, prior: Task?, row: TaskRecord, revision: Long, credit: FirebaseRecord?,
    ): TaskRecord? {
        // An exact reply was handled in remote(). A still-paired advance here belongs to another operation.
        if (prior != null && row.lifecycleId == edit.nextLifecycle &&
            row.completionId != null && row.completionId == edit.completion?.id &&
            row.advanceFrom != null && row.advanceFrom == edit.advanceFrom &&
            state.uncertainRevision?.let { revision >= it } == true &&
            checkNotNull(edit.storedMine).sameField(row.toTask(), ConflictField.SCHEDULE)) {
            return prior.withFields(row.toTask(), lifecycleFields).toTaskRecord(row.lifecycleId)
        }
        val sent = overtakenAttempt(state, edit, row, revision) ?: return null
        val step = sent.record
        val expected = prior?.let { sent.comparisonCredit(it) }
        if (prior != null && expected != null && !ownsCredit(state, expected, credit)) {
            return prior.withFields(step.toTask(), lifecycleFields).toTaskRecord(row.lifecycleId)
        }
        if (row.lifecycleId == edit.base.lifecycleId) {
            val raw = step.toTask()
            if (!raw.sameField(row.toTask(), ConflictField.SCHEDULE)) return null
            // A matching anchor does not prove an ordinary rename committed.
            if (prior != null && !sent.isDeletionPrerequisite) {
                if (prior.sameField(raw, ConflictField.SCHEDULE)) return null
                return prior.withFields(raw, setOf(ConflictField.SCHEDULE)).toTaskRecord(row.lifecycleId)
            }
        }
        return step
    }

    private suspend fun projectQueuedDeletion(
        old: RecordSyncState, observed: RecordSyncState, edit: TaskEdit, deletion: TaskEdit, row: TaskRecord,
        credit: FirebaseRecord?,
    ) {
        val owner = old.owner
        require(deletion.base.ownerId == owner.ownerId && deletion.mine.id == row.id)
        val prior = old.taskHead()?.toTask()
        val intermediate = overtakenStep(old, edit, prior, row, observed.acknowledgedRevision, credit)
        val previous = intermediate?.toTask() ?: prior ?: checkNotNull(edit.storedBase)
        val head = row.version(owner, observed.acknowledgedRevision)
        val server = row.toTask()
        val reviewEntries = states.conflicts(owner, row.id).map { StoredReview(it, it.review()) }
        val reviews = reviewEntries.map { it.review }
        val currentEntry = reviewEntries.singleOrNull { !it.review.conflict.deleted }
        val current = currentEntry?.review
        val local = (if (current != null) edit.recoveryTask() else checkNotNull(deletion.storedMine)).copy(isDeleted = false)
        val baseline = if (intermediate == null) {
            checkNotNull(deletion.storedBase)
        } else deletion.deletionBaseAfter(prior, previous)
        val changed = previous.changedFields(server)
        val distinct = changed.filterNot { local.sameField(server, it) }
        var generation = old.generation

        // Save as new reads the proposal. Retain each side before rebasing onto the checked head.
        suspend fun retain(raw: Task, original: Task) {
            val mine = raw.withLocalTimestamps()
            val exists = reviews.any { review ->
                val saved = review.conflict
                saved.deleted && saved.mine.changedFields(mine).isEmpty() &&
                    saved.deadlineUtc == raw.deadline && saved.endDeadlineUtc == raw.endDeadline &&
                    saved.completedAtUtc == raw.completedAt &&
                    saved.tagIds == deletion.tagIds && saved.attachments == deletion.attachments
            }
            if (exists) return
            generation++
            val draft = TaskConflict(
                owner.ownerId, generation, head.revision, original.withLocalTimestamps(), mine, deletion.mine,
                original.changedFields(raw), true, deletion.tagIds, deletion.attachments,
                deadlineUtc = raw.deadline, endDeadlineUtc = raw.endDeadline, completedAtUtc = raw.completedAt,
            )
            check(states.replaceConflict(null, TaskReview(owner, draft).row()))
        }

        val keepLocal = current != null || distinct.any { !baseline.sameField(local, it) }
        if (keepLocal) retain(local, baseline)
        if (distinct.isNotEmpty()) retain(server, previous)
        if (currentEntry != null) check(states.removeConflict(currentEntry.row))

        // Settle the compared fields so another pull cannot recreate a discarded proposal
        // or mistake an unchanged deletion for an offline edit.
        val compared = if (keepLocal) local else baseline.withFields(local, changed)
        val checked = deletion.withDeletionBase(compared, head.revision)
        if (edit.mine.isDeleted) {
            project(old, observed.copy(generation = generation + 1), checked, row)
            return
        }

        val queued = edit.copy(
            following = edit.following.dropLast(1) + checked, underReview = edit.underReview.intersect(lifecycleFields),
        )
        val terminal = queued.terminalCompletion()
        if (terminal == null) {
            project(old, observed.copy(generation = generation + 1), queued, row, intermediate)
            return
        }
        val recurring = previous.recurrenceType != RecurrenceType.NONE || server.recurrenceType != RecurrenceType.NONE
        val stale = row.status == TaskStatus.DONE || row.lifecycleId != terminal.base.lifecycleId ||
            recurring && !previous.sameOccurrenceAs(server) && !checkNotNull(terminal.storedBase).sameOccurrenceAs(server)
        val pending = if (stale) {
            dropEvent(terminal)
            checked.copy(base = checked.base.copy(lifecycleId = row.lifecycleId), nextLifecycle = row.lifecycleId)
        } else {
            terminal.againstHead(head, server)
        }
        val next = observed.withEdit(pending.copy(generation = generation + 1))
        check(states.replaceRecord(old, next.copy(pendingOperationId = uuid4())))
    }

    private fun TaskEdit.recoveryTask(displayed: Task? = null): Task {
        val local = checkNotNull(storedMine)
        if (underReview.isEmpty()) {
            val last = following.lastOrNull { !it.mine.isDeleted }?.storedMine ?: return local
            // An ordered step may predate the latest independent edits on the displayed row.
            return displayed?.withFields(last, lifecycleFields) ?: last
        }
        // The displayed row (or its queued deletion) includes edits made after Later.
        // A linked completion owns only the proposed schedule, not its older title or other fields.
        val linked = reviewLinkedCompletion()
        val latest = displayed ?: following.lastOrNull { it !== linked }?.storedMine?.copy(isDeleted = false) ?: local
        val proposal = linked?.storedMine?.let { local.withFields(it, setOf(ConflictField.SCHEDULE)) } ?: local
        val advanced = (advanceFrom ?: linked?.advanceFrom) != null && ConflictField.SCHEDULE in underReview
        return latest.withFields(proposal, underReview).checkedTask(advanced)
    }

    private suspend fun preserveDeleted(
        owner: SyncOwner, state: RecordSyncState, current: Task, row: TaskRecord, edit: TaskEdit?,
    ) {
        val pendingLinks = db.tagDao().getTaskTagsForTaskAnyState(row.id).any { !it.isSynced }
        val pendingImages = db.attachmentDao().getForOwnerAnyState(ATTACHMENT_OWNER_TASK, row.id)
            .any { !it.isSynced && it.localPath.isNotBlank() }
        if (edit == null && !pendingLinks && !pendingImages && current.isSynced) return
        val before = edit?.base?.task ?: current.withLocalTimestamps()
        val raw = edit?.recoveryTask(current) ?: current
        val mine = raw.withLocalTimestamps()
        val draft = TaskConflict(
            owner.ownerId, state.generation, state.acknowledgedRevision, before, mine, row.toTask().withLocalTimestamps(),
            (edit?.storedBase ?: current).changedFields(raw), true, tags(row.id), images(row.id),
            deadlineUtc = raw.deadline, endDeadlineUtc = raw.endDeadline, completedAtUtc = raw.completedAt,
        )
        saveReview(owner, row.id, draft)
    }

    private suspend fun dropEvent(edit: TaskEdit) {
        edit.completion?.let { history.removeProvisional(it.id, it.taskId) }
    }

    // An edit can be resumed in a different time zone from the one in which it was recorded.
    private suspend fun restore(edit: TaskEdit): TaskEdit {
        val base = checkNotNull(edit.storedBase).withLocalTimestamps()
        val mine = checkNotNull(edit.storedMine).withLocalTimestamps()
        val linked = edit.reviewLinkedCompletion()
        val credit = linked?.let { restore(it) }
        if (edit.base.task == base && edit.mine == mine && credit === linked) return edit
        val event = edit.completion?.let { checkNotNull(history.findTaskCompletionByIdAnyState(it.id)).civil().withLabels(it) }
        return edit.copy(
            base = edit.base.copy(task = base), mine = mine, completion = event,
            following = if (credit == null) edit.following else listOf(credit) + edit.following.drop(1),
        )
    }

    // An ordinary completion can carry a deadline change. A recurring credit needs its exact UTC anchor first.
    private fun TaskEdit.canInclude(event: TaskCompletion, before: Task): Boolean {
        if (completion != null || nextLifecycle != base.lifecycleId || base.task.status == TaskStatus.DONE) return false
        val original = checkNotNull(storedBase)
        val anchored = original.recurrenceType != RecurrenceType.NONE && original.deadline != null
        return if (event.occurrenceAt == null) !anchored else anchored && original.sameOccurrenceAs(before)
    }

    // Only after the attempted write is settled can later field edits join its comparison.
    private suspend fun TaskEdit.combineFollowingFields(): TaskEdit {
        val held = ConflictField.SCHEDULE in underReview
        if (mine.isDeleted || following.isEmpty()) return this
        val deleting = following.last().mine.isDeleted
        // Appending advances both generations. A newer head contains edits made after Later,
        // including reversals that no longer differ from the baseline.
        val newerHead = held && generation > following.last().generation
        val dirty = checkNotNull(storedBase).changedFields(checkNotNull(storedMine)).toMutableSet()
        val ordered = mutableListOf<TaskEdit>()
        var combined = this
        for ((index, later) in following.withIndex()) {
            check(later.base.ownerId == base.ownerId && later.mine.id == mine.id)
            val event = later.completion
            val baseline = checkNotNull(later.storedBase)
            val raw = checkNotNull(later.storedMine)
            val changes = baseline.changedFields(raw).toMutableSet()
            val sameLifecycle = later.base.lifecycleId == base.lifecycleId &&
                later.nextLifecycle == (event?.id ?: base.lifecycleId)
            val displayed = held && sameLifecycle && event == null && ConflictField.SCHEDULE !in changes
            val joinLifecycle = displayed || sameLifecycle && ordered.isEmpty() && combined.completion == null &&
                combined.nextLifecycle == base.lifecycleId && (event == null || combined.canInclude(event, baseline))
            if (later.generation > generation || later.mine.isDeleted || deleting && (!joinLifecycle || event != null)) {
                ordered += following.drop(index)
                break
            }
            val previous = checkNotNull(combined.storedMine)
            // Only lifecycle fields need a compatible step. Consume every other delta once,
            // including those carried by a reopen or another completion.
            if (!joinLifecycle) {
                val hasLifecycleFields = changes.removeAll(lifecycleFields)
                if (hasLifecycleFields || event != null || later.nextLifecycle != later.base.lifecycleId) {
                    ordered += if (changes.isEmpty()) later else later.copy(
                        base = later.base.copy(task = later.base.task.withFields(later.mine, changes)),
                        storedBase = baseline.withFields(raw, changes),
                    )
                    if (changes.isEmpty()) continue
                }
            } else if (!displayed && previous.recurrenceType != RecurrenceType.NONE && !previous.sameOccurrenceAs(baseline)) {
                changes.remove(ConflictField.SHORTLISTED)
            }
            val latest = if (newerHead) this else later
            if (newerHead) changes.retainAll(underReview)
            val fresh = changes - dirty
            dirty += changes
            val paired = if (joinLifecycle && event != null) restore(later) else null
            combined = combined.copy(
                base = combined.base.copy(task = combined.base.task.withFields(baseline.withLocalTimestamps(), fresh)),
                mine = combined.mine.withFields(raw.withLocalTimestamps(), changes),
                storedBase = checkNotNull(combined.storedBase).withFields(baseline, fresh),
                storedMine = previous.withFields(raw, changes).copy(updatedAt = checkNotNull(latest.storedMine).updatedAt),
                tagIds = latest.tagIds, attachments = latest.attachments,
                completion = paired?.completion ?: combined.completion, advanceFrom = paired?.advanceFrom ?: combined.advanceFrom,
                nextLifecycle = paired?.nextLifecycle ?: combined.nextLifecycle,
            )
        }
        return if (combined === this) this else combined.copy(following = ordered)
    }

    // Carry only the deferred groups. The next edit keeps its own lifecycle, event and UTC anchor.
    private fun TaskEdit.withDeferredFields(earlier: TaskEdit, fields: Set<ConflictField>): TaskEdit {
        val before = checkNotNull(storedBase)
        val local = checkNotNull(storedMine)
        val original = before.withFields(checkNotNull(earlier.storedBase), fields)
        val proposal = local.withFields(checkNotNull(earlier.storedMine), fields - before.changedFields(local))
        return copy(
            base = base.copy(task = original.withLocalTimestamps()), storedBase = original,
            mine = proposal.withLocalTimestamps(), storedMine = proposal, underReview = fields,
        )
    }

    // History keeps the event-time snapshot. The journal keeps settled labels across partial acknowledgements.
    private suspend fun TaskEdit.withVisibleLabels(visible: Task, reviewed: Set<ConflictField> = underReview): TaskEdit {
        if (visible.isDeleted || following.lastOrNull()?.mine?.isDeleted == true) return this
        if (ConflictField.TITLE !in reviewed && ConflictField.CATEGORY !in reviewed) return this
        val event = completion
        val updatedSelf = if (event == null) {
            this
        } else {
            val stored = checkNotNull(history.findTaskCompletionByIdAnyState(event.id))
            if (stored.isSynced) {
                this
            } else {
                val original = stored.civil()
                check(original.withLabels(event) == event)
                val title = ConflictField.TITLE in reviewed && original.title == mine.title
                val category = ConflictField.CATEGORY in reviewed && original.categoryId == mine.categoryId
                val projected = event.copy(
                    title = if (title) visible.title else event.title,
                    categoryId = if (category) visible.categoryId else event.categoryId,
                    categoryName = when {
                        !category -> event.categoryName
                        visible.categoryId == original.categoryId -> original.categoryName
                        else -> db.categoryDao().getCategoryById(visible.categoryId)?.name.orEmpty()
                    },
                )
                copy(completion = projected)
            }
        }
        if (updatedSelf.following.isEmpty()) return updatedSelf
        var expectedLifecycle = updatedSelf.nextLifecycle
        var changed = false
        val updatedFollowing = updatedSelf.following.map { step ->
            if (step.mine.isDeleted || step.base.lifecycleId != expectedLifecycle) {
                expectedLifecycle = ""
                step
            } else {
                expectedLifecycle = step.nextLifecycle
                // Compare each queued step directly against the front edit's disputed proposal
                // so an earlier historical completion in another category/title never suppresses
                // settling a later completion that actually carried the resolved proposal.
                val carry = reviewed.filterTo(mutableSetOf()) { updatedSelf.mine.sameField(step.mine, it) }
                if (carry.isEmpty()) {
                    step
                } else {
                    val restored = restore(step)
                    val updated = restored.withVisibleLabels(visible, carry)
                    if (updated != step) changed = true
                    updated
                }
            }
        }
        return if (changed) updatedSelf.copy(following = updatedFollowing) else updatedSelf
    }

    // Rebase untouched groups, retaining the earliest unresolved values of dirty groups.
    private suspend fun project(
        old: RecordSyncState?, state: RecordSyncState, edit: TaskEdit?, row: TaskRecord, intermediate: TaskRecord? = null,
        forceSupersedeOccurrence: Boolean = false,
        preserveUnchangedFrom: TaskReview? = null,
    ) {
        val owner = state.owner
        val head = row.version(owner, state.acknowledgedRevision)
        val rowUtc = row.toTask()
        if (edit == null) {
            saveReview(owner, row.id, null)
            tasks.upsert(rowUtc)
            check(states.replaceRecord(old, state))
            return
        }
        val queued = edit.copy(generation = state.generation).combineFollowingFields()
        // Once competing proposals are retained, each prerequisite compares only what it will send.
        val prepared = if (queued.following.lastOrNull()?.mine?.isDeleted == true && queued.underReview.isEmpty()) {
            val local = checkNotNull(queued.storedMine)
            val step = rowUtc.withFields(local, lifecycleFields).copy(updatedAt = local.updatedAt)
            queued.copy(mine = step.withLocalTimestamps(), storedMine = step)
        } else queued
        val actual = if (isLinkedCompletionSupersededBySyncedCredit(prepared)) {
            prepared.copy(following = prepared.following.drop(1))
        } else prepared
        val reviewed = if (ConflictField.SCHEDULE in actual.underReview) old?.taskHead() else null
        val frontCreditSuperseded = forceSupersedeOccurrence ||
            isFrontCompletionSupersededBySyncedCredit(actual, row.deadline)
        val result = actual.merge(
            head.copy(tagIds = actual.base.tagIds, attachments = actual.base.attachments),
            supersedeOccurrence = frontCreditSuperseded ||
                actual.completion?.occurrenceAt != null && actual.storedBase?.deadline != row.deadline,
            supersedeShortlist = reviewed != null && reviewed.recurrenceType != RecurrenceType.NONE &&
                (reviewed.deadline != row.deadline || reviewed.recurrenceType != row.recurrenceType),
            headUtc = rowUtc,
        )
        if (result.completion == CompletionDisposition.SUPERSEDED) dropEvent(actual)
        val changed = result.task.changedFields(head.task).toMutableSet()
        if (!actual.mine.isDeleted && !result.stored(row).sameField(rowUtc, ConflictField.SCHEDULE)) {
            changed += ConflictField.SCHEDULE
        }
        val disputed = result.conflict?.fields.orEmpty()
        if (changed.isEmpty() && !actual.mine.isDeleted && result.completion != CompletionDisposition.COMMIT_WITH_TASK) {
            if (disputed.isEmpty()) {
                project(old, state, actual.tail(intermediate), row)
                return
            }
            if (ConflictField.SCHEDULE !in disputed && actual.following.lastOrNull()?.mine?.isDeleted == false) {
                val next = checkNotNull(actual.tail(intermediate)).withDeferredFields(actual, disputed)
                project(old, state, next, row, preserveUnchangedFrom = preserveUnchangedFrom)
                return
            }
        }
        val pendingFields = if (actual.mine.isDeleted) emptySet() else changed + disputed
        val original = checkNotNull(actual.storedBase)
        val base = if (actual.mine.isDeleted && actual.base.revision == head.revision) {
            original
        } else rowUtc.withFields(original, pendingFields)
        val stored = checkNotNull(actual.storedMine)
        val mine = if (actual.mine.isDeleted) stored else rowUtc.withFields(stored, pendingFields).copy(
            updatedAt = stored.updatedAt, isSynced = false,
        )
        val lifecycle = if (ConflictField.SCHEDULE in pendingFields) actual.base.lifecycleId else row.lifecycleId
        // An independent field can keep this edit pending after the reviewed lifecycle ended.
        val obsolete = if (reviewed != null && row.lifecycleId != actual.base.lifecycleId) actual.reviewLinkedCompletion() else null
        if (obsolete != null) dropEvent(obsolete)
        val rebased = actual.copy(
            base = actual.base.copy(task = base.withLocalTimestamps(), revision = head.revision, lifecycleId = lifecycle),
            mine = mine.withLocalTimestamps(), storedBase = base, storedMine = mine,
            completion = actual.completion.takeUnless { result.completion == CompletionDisposition.SUPERSEDED },
            advanceFrom = actual.advanceFrom.takeUnless { result.completion == CompletionDisposition.SUPERSEDED },
            underReview = result.conflict?.fields.orEmpty().takeUnless { actual.mine.isDeleted }.orEmpty(),
            nextLifecycle = if (ConflictField.SCHEDULE in pendingFields) actual.nextLifecycle else row.lifecycleId,
            following = if (obsolete == null) actual.following else actual.following.drop(1),
        )
        val display = rebased.merge(head.copy(tagIds = rebased.base.tagIds, attachments = rebased.base.attachments), headUtc = rowUtc)
        val conflict = if (actual.mine.isDeleted) result.conflict?.copy(
            generation = state.generation + 1,
            tagIds = actual.tagIds, attachments = actual.attachments,
            deadlineUtc = row.deadline, endDeadlineUtc = row.endDeadline, completedAtUtc = row.completedAt,
        ) else display.conflict
        val preservedChoices = if (conflict != null && !conflict.deleted && preserveUnchangedFrom != null &&
            preserveUnchangedFrom.owner == owner && !preserveUnchangedFrom.conflict.deleted &&
            preserveUnchangedFrom.conflict.revision == conflict.revision
        ) {
            preserveUnchangedFrom.choices.filterKeys { field ->
                field !in lifecycleFields &&
                    field in conflict.fields &&
                    preserveUnchangedFrom.conflict.original.sameField(conflict.original, field) &&
                    preserveUnchangedFrom.conflict.mine.sameField(conflict.mine, field) &&
                    preserveUnchangedFrom.conflict.synced.sameField(conflict.synced, field)
            }
        } else emptyMap()
        saveReview(owner, row.id, conflict, preservedChoices)
        val heldCredit = ConflictField.SCHEDULE in rebased.underReview && rebased.nextLifecycle == rebased.base.lifecycleId &&
            rebased.following.singleOrNull()?.completion != null
        if (rebased.following.isEmpty() || heldCredit) {
            tasks.upsert(if (mine.isDeleted) mine else display.stored(row))
        } else if (conflict != null && !conflict.deleted) {
            // A later edit starts from the displayed row. During schedule review the front
            // comparison now owns every independent field, including untouched server edits.
            val visible = tasks.getTaskById(row.id)
            val fields = if (ConflictField.SCHEDULE in conflict.fields) ConflictField.entries.toSet()
                else conflict.fields - lifecycleFields
            if (visible != null) tasks.update(visible.withFields(display.stored(row), fields))
        }
        // A fresh head can end a dispute by agreement. An acknowledgement already removed settled fields.
        val pending = if (conflict?.deleted == true) rebased.copy(generation = conflict.generation + 1)
            else rebased.withVisibleLabels(display.task, actual.underReview + disputed)
        check(states.replaceRecord(old, state.withEdit(pending).copy(pendingOperationId = uuid4())))
    }

    private suspend fun TaskEdit.tail(confirmed: TaskRecord? = null): TaskEdit? {
        val first = following.firstOrNull() ?: return null
        val next = restore(first).copy(generation = generation, following = following.drop(1))
        if (confirmed == null || next.following.lastOrNull()?.mine?.isDeleted != true ||
            confirmed.lifecycleId != next.base.lifecycleId) return next
        // Reminder text omitted by our own bounded write is not a competing schedule edit.
        val original = checkNotNull(next.storedBase)
        if (!original.sameField(checkNotNull(storedMine), ConflictField.SCHEDULE)) return next
        val checked = original.copy(durationReminders = confirmed.durationReminders, dateReminders = confirmed.dateReminders)
        return next.copy(base = next.base.copy(task = checked.withLocalTimestamps()), storedBase = checked)
    }

    private fun historyState(owner: SyncOwner, row: TaskCompletionRecord) = RecordSyncState(
        owner, "task_completions", row.id, 1, syncRecordJson.encodeToString(row, pocketBase = owner.isPocketBase),
    )

    suspend fun acceptCredit(state: RecordSyncState, sent: TaskProposal, credit: TaskCompletionRecord) {
        val provisional = checkNotNull(sent.event)
        check(!provisional.isSynced && history.findTaskCompletionByIdAnyState(credit.id) == provisional)
        check(states.replaceRecord(null, historyState(state.owner, credit)))
        history.upsert(credit.toTaskCompletion())
        // The paired attempt never committed. Keep the occurrence guard until the task itself advances.
        val retry = state.observed(state.acknowledgedRevision, checkNotNull(state.acknowledgedSnapshot))
        check(states.replaceRecord(state, retry.withEdit(sent.result.edit)))
    }

    suspend fun proposal(
        state: RecordSyncState,
        preflightFutureSteps: Boolean = false,
    ) = proposal(state, confirmedEventId = null, preflightFutureSteps = preflightFutureSteps)

    private fun TaskRecord.hasRecurringAnchor() = recurrenceType != RecurrenceType.NONE && deadline != null

    private fun TaskEdit.afterOpenSchedule(row: TaskRecord, pending: Set<ConflictField>): TaskEdit {
        val fields = pending - ConflictField.SCHEDULE
        val open = row.toTask()
        val before = open.withFields(checkNotNull(storedBase), fields)
        val local = open.withFields(checkNotNull(storedMine), fields + ConflictField.SCHEDULE)
        return copy(
            base = base.copy(task = before.withLocalTimestamps()), storedBase = before,
            mine = local.withLocalTimestamps(), storedMine = local, underReview = underReview.intersect(fields),
        )
    }

    private suspend fun completionForProposal(
        state: RecordSyncState, current: TaskRecord?, result: TaskMerge, confirmingPair: Boolean,
    ): Pair<TaskCompletion?, Long?> {
        if (result.completion != CompletionDisposition.COMMIT_WITH_TASK) return null to null
        val provisional = checkNotNull(result.edit.completion)
        val stored = checkNotNull(history.findTaskCompletionByIdAnyState(provisional.id))
        if (!stored.isSynced || confirmingPair) {
            val snapshot = if (stored.isSynced) stored else stored.withLabels(provisional)
            check(snapshot.civil().copy(isSynced = provisional.isSynced) == provisional)
            return stored to null
        }
        // A history pull can also have credited a queued occurrence before it reaches the front.
        val occurrence = stored.occurrenceAt ?: malformed()
        val deadline = current?.deadline ?: malformed()
        val proof = states.record(state.owner, "task_completions", stored.id)
        val validTransition = if (result.task.status == TaskStatus.DONE) {
            result.task.recurrenceType == RecurrenceType.NONE && occurrence == deadline
        } else result.task.recurrenceType != RecurrenceType.NONE && occurrence >= deadline
        if (stored.isDeleted || stored.taskId != state.id || stored.id != "${state.id}:$occurrence" ||
            utcToLocal(occurrence) != provisional.occurrenceAt || !validTransition ||
            deadline != result.edit.storedBase?.deadline || current.recurrenceType == RecurrenceType.NONE ||
            proof != historyState(state.owner, stored.toTaskCompletionRecord())
        ) malformed()
        return null to occurrence
    }

    /**
     * Reprojects an active stored review into the current device time zone from authoritative
     * UTC snapshots on [state], returning `null` if the stored review no longer matches the
     * current merge identity.
     */
    suspend fun currentConflictForReview(
        state: RecordSyncState,
        review: TaskReview,
    ): Pair<TaskEdit, TaskConflict>? {
        val rawEdit = state.taskEdit() ?: return null
        val edit = restore(rawEdit)
        val current = state.taskHead()
        val head = current?.version(state.owner, state.acknowledgedRevision)?.copy(
            tagIds = edit.base.tagIds, attachments = edit.base.attachments,
        ) ?: edit.base
        val mergedConflict = edit.merge(head, headUtc = current?.toTask() ?: edit.storedBase).conflict ?: return null
        val expected = if (state.uncertainOperationId != null && state.uncertainGeneration == review.conflict.generation) {
            review.conflict.copy(generation = edit.generation)
        } else {
            review.conflict
        }
        return if (mergedConflict.sameReviewIgnoringCivilTimeZone(expected)) edit to mergedConflict else null
    }

    private suspend fun proposal(
        state: RecordSyncState,
        confirmedEventId: String?,
        preflightFutureSteps: Boolean = false,
    ): TaskProposal {
        val pocketBase = state.owner.isPocketBase
        val edit = restore(checkNotNull(state.taskEdit()))
        val current = state.taskHead()
        val head = current?.version(state.owner, state.acknowledgedRevision)?.copy(
            tagIds = edit.base.tagIds, attachments = edit.base.attachments,
        ) ?: edit.base
        val merged = edit.merge(head, headUtc = current?.toTask() ?: edit.storedBase)
        val review = activeReview(state.owner, state.id)
        val requested = if (review == null) merged else {
            val expected = if (state.uncertainOperationId != null && state.uncertainGeneration == review.conflict.generation)
                review.conflict.copy(generation = edit.generation) else review.conflict
            val currentConflict = merged.conflict?.takeIf { it.sameReviewIgnoringCivilTimeZone(expected) } ?: expected
            merged.choose(currentConflict, review.choices)
        }
        val confirmingPair = confirmedEventId != null && confirmedEventId == edit.completion?.id
        val (event, creditedOccurrenceUtc) = completionForProposal(state, current, requested, confirmingPair)
        // Only a credit for the stored anchor can advance the schedule without a new event.
        val result = if (creditedOccurrenceUtc != null &&
            (requested.task.status == TaskStatus.DONE || creditedOccurrenceUtc != current?.deadline)) {
            val stale = edit.merge(head, supersedeOccurrence = true, headUtc = current?.toTask() ?: edit.storedBase)
            val conflict = stale.conflict
            if (conflict == null || review == null) stale else {
                val resolved = conflict.fields - requested.conflict?.fields.orEmpty()
                stale.choose(conflict, review.choices.filterKeys { it in resolved })
            }
        } else if (state.uncertainOperationId == null && requested.conflict != merged.conflict &&
            (event != null || requested.completion == CompletionDisposition.HOLD_FOR_REVIEW ||
                edit.following.any { it.completion != null })) {
            val resolvedFields = merged.conflict?.fields.orEmpty() - requested.conflict?.fields.orEmpty()
            requested.copy(edit = edit.withVisibleLabels(requested.task, resolvedFields))
        } else requested
        // An ordinary event cannot be credited against a dated series. Keep the exact event
        // and choice in the journal until the checked open schedule has been acknowledged.
        if (event != null && event.occurrenceAt == null && current?.hasRecurringAnchor() == true) {
            val done = result.stored(current)
            if (preflightFutureSteps && state.uncertainOperationId == null) {
                val doneRecord = done.toTaskRecord(event.id, event.id)
                doneRecord.writeFields(
                    TaskRecord.serializer(),
                    pocketBase,
                    allowLegacySubtasks = current.subtasks == doneRecord.subtasks,
                )
                val hasQueuedDeletion = edit.following.lastOrNull()?.let {
                    it.mine.isDeleted && it.completion == null &&
                        it.generation <= (state.uncertainGeneration ?: state.generation)
                } == true
                if (!hasQueuedDeletion) {
                    event.withLabels(checkNotNull(result.edit.completion))
                        .toTaskCompletionRecord()
                        .writeFields(TaskCompletionRecord.serializer(), pocketBase)
                    preflightFollowingSteps(
                        edit = result.edit,
                        initialRecord = doneRecord,
                        initialLifecycle = event.id,
                        previousServerSubtasks = current.subtasks,
                        pocketBase = pocketBase,
                    )
                }
            }
            val open = done.copy(
                status = current.status, completedAt = null, isShortlisted = current.isShortlisted,
                recurrenceType = RecurrenceType.NONE, recurrenceInterval = 0, recurrenceAnchorDay = null,
            )
            val step = result.copy(task = open.withLocalTimestamps(), completion = CompletionDisposition.PREPARE_SCHEDULE)
            return TaskProposal(step, open.toTaskRecord(head.lifecycleId), null, true, review, pocketBase = pocketBase)
        }
        val lifecycle = when {
            event != null -> event.id
            head.task.status == TaskStatus.DONE && result.task.status != TaskStatus.DONE -> edit.nextLifecycle
            else -> head.lifecycleId
        }
        // A later deletion cannot change an active write whose response was lost.
        val deletion = edit.following.lastOrNull()?.takeIf {
            it.mine.isDeleted && it.completion == null && it.generation <= (state.uncertainGeneration ?: state.generation)
        }
        if (deletion != null && edit.following.size == 1 && edit.completion != null &&
            (event != null || creditedOccurrenceUtc != null || result.completion == CompletionDisposition.SUPERSEDED)
        ) {
            val raw = checkNotNull(deletion.storedMine)
            check(deletion.base.ownerId == state.owner.ownerId && raw.id == state.id && raw.isDeleted)
            val record = if (result.completion == CompletionDisposition.SUPERSEDED) {
                checkNotNull(current).toTask().copy(isDeleted = true, updatedAt = raw.updatedAt).toTaskRecord(lifecycle)
            } else raw.deletionRecord(lifecycle, event, edit.storedBase)
            val deleted = record.toTask().withLocalTimestamps()
            val draft = result.conflict?.copy(
                generation = edit.generation, deleted = true, synced = deleted,
                tagIds = deletion.tagIds, attachments = deletion.attachments,
                deadlineUtc = raw.deadline, endDeadlineUtc = raw.endDeadline, completedAtUtc = raw.completedAt,
            )
            return TaskProposal(
                result.copy(task = deleted, conflict = draft), record, event, true, review, pocketBase = pocketBase,
            )
        }
        // Earlier lifecycle steps only need their real schedule on the checked active document.
        // The deletion keeps the full payload, which may be too large for an active write.
        val active = if (deletion != null && current != null && result.conflict == null) {
            result.copy(task = head.task.withFields(result.task, lifecycleFields))
        } else result
        val storedActive = active.stored(current)
        val scheduleDiffersUtc = current != null && !storedActive.sameField(current.toTask(), ConflictField.SCHEDULE)
        val needsWrite = current == null || active.task.isDeleted != head.task.isDeleted ||
            active.task.changedFields(head.task).isNotEmpty() || scheduleDiffersUtc || event != null
        val record = if (needsWrite) {
            val advanceFrom = if (event?.occurrenceAt != null && active.task.status != TaskStatus.DONE &&
                active.task.recurrenceType != RecurrenceType.NONE) edit.advanceFrom ?: event.occurrenceAt else null
            storedActive.toTaskRecord(lifecycle, event?.id, advanceFrom)
        } else checkNotNull(current)
        if (deletion != null && needsWrite && record.exceedsWriteLimit(TaskRecord.serializer(), pocketBase)) {
            val step = record.deletionPrerequisite(pocketBase)
            return TaskProposal(
                active.copy(task = step.toTask().withLocalTimestamps()), step, event, true, review,
                isDeletionPrerequisite = true, pocketBase = pocketBase,
            )
        }
        if (preflightFutureSteps && state.uncertainOperationId == null && deletion == null &&
            active.completion != CompletionDisposition.SUPERSEDED &&
            ConflictField.SCHEDULE !in active.conflict?.fields.orEmpty()
        ) {
            val initialAliases = if (event == null && active.completion == CompletionDisposition.COMMIT_WITH_TASK) {
                active.edit.completion?.id?.takeIf { it != lifecycle }?.let { mapOf(it to lifecycle) }.orEmpty()
            } else {
                emptyMap()
            }
            preflightFollowingSteps(
                edit = active.edit,
                initialRecord = record,
                initialLifecycle = lifecycle,
                previousServerSubtasks = current?.subtasks,
                pocketBase = pocketBase,
                initialLifecycleAliases = initialAliases,
            )
        }
        return TaskProposal(
            active, record, event, needsWrite, review, isDeletionPrerequisite = deletion != null, pocketBase = pocketBase,
        )
    }

    private suspend fun preflightFollowingSteps(
        edit: TaskEdit,
        initialRecord: TaskRecord,
        initialLifecycle: String,
        previousServerSubtasks: String?,
        pocketBase: Boolean,
        initialLifecycleAliases: Map<String, String> = emptyMap(),
    ) {
        var projectedRecord = initialRecord
        var projectedLifecycle = initialLifecycle
        var projectedTask = projectedRecord.toTask()
        var currentSubtasks = previousServerSubtasks
        val lifecycleAliases = initialLifecycleAliases.toMutableMap()
        fun resolveLifecycle(id: String): String {
            var currentId = id
            val visited = mutableSetOf<String>()
            while (currentId in lifecycleAliases && visited.add(currentId)) {
                currentId = lifecycleAliases.getValue(currentId)
            }
            return currentId
        }
        for (rawStep in edit.following) {
            if (rawStep.mine.isDeleted) break
            if (rawStep.base.ownerId != edit.base.ownerId || rawStep.mine.id != edit.mine.id ||
                rawStep.generation > edit.generation
            ) {
                break
            }
            val step = restore(rawStep)
            val stepBase = step.storedBase ?: break
            val stepRawMine = step.storedMine ?: break
            val stepProvisional = step.completion
            if (stepProvisional == null) {
                if (resolveLifecycle(step.base.lifecycleId) != projectedLifecycle ||
                    !projectedTask.sameField(stepBase, ConflictField.SCHEDULE)
                ) {
                    break
                }
                val nextTask = projectedTask.withFields(stepRawMine, stepBase.changedFields(stepRawMine))
                val nextLifecycle = if (stepBase.status == TaskStatus.DONE && nextTask.status != TaskStatus.DONE) {
                    step.nextLifecycle
                } else {
                    projectedLifecycle
                }
                val nextRecord = nextTask.toTaskRecord(nextLifecycle)
                nextRecord.writeFields(
                    TaskRecord.serializer(),
                    pocketBase,
                    allowLegacySubtasks = currentSubtasks != null && nextRecord.subtasks == currentSubtasks,
                )
                projectedRecord = nextRecord
                projectedTask = nextRecord.toTask()
                projectedLifecycle = nextLifecycle
                currentSubtasks = nextRecord.subtasks
                continue
            }
            if (resolveLifecycle(step.base.lifecycleId) != projectedLifecycle || step.nextLifecycle != stepProvisional.id ||
                !projectedTask.sameField(stepBase, ConflictField.SCHEDULE)
            ) {
                break
            }
            val storedStep = history.findTaskCompletionByIdAnyState(stepProvisional.id) ?: break
            val finalTask = projectedTask
                .withFields(stepRawMine, stepBase.changedFields(stepRawMine))
                .checkedTask(advanced = step.advanceFrom != null && stepRawMine.status != TaskStatus.DONE)
            if (!storedStep.isSynced) {
                storedStep.withLabels(stepProvisional)
                    .toTaskCompletionRecord()
                    .writeFields(TaskCompletionRecord.serializer(), pocketBase)
                val stepAdvanceFrom = step.advanceFrom?.takeIf {
                    finalTask.status != TaskStatus.DONE && finalTask.recurrenceType != RecurrenceType.NONE
                }
                val nextRecord = finalTask.toTaskRecord(stepProvisional.id, stepProvisional.id, stepAdvanceFrom)
                nextRecord.writeFields(
                    TaskRecord.serializer(),
                    pocketBase,
                    allowLegacySubtasks = currentSubtasks != null && nextRecord.subtasks == currentSubtasks,
                )
                projectedRecord = nextRecord
                projectedTask = nextRecord.toTask()
                projectedLifecycle = stepProvisional.id
                currentSubtasks = nextRecord.subtasks
            } else if (stepRawMine.status != TaskStatus.DONE && storedStep.occurrenceAt == projectedRecord.deadline) {
                val nextRecord = finalTask.toTaskRecord(projectedLifecycle, null, null)
                nextRecord.writeFields(
                    TaskRecord.serializer(),
                    pocketBase,
                    allowLegacySubtasks = currentSubtasks != null && nextRecord.subtasks == currentSubtasks,
                )
                // Mirror accepted()'s retainLifecycle(): subsequent steps reference this provisional
                // event ID as their base lifecycle, even though the server stayed on projectedLifecycle.
                lifecycleAliases[stepProvisional.id] = projectedLifecycle
                projectedRecord = nextRecord
                projectedTask = nextRecord.toTask()
                currentSubtasks = nextRecord.subtasks
            } else {
                break
            }
        }
    }

    private suspend fun isFrontCompletionSupersededBySyncedCredit(edit: TaskEdit, headDeadline: Long?): Boolean {
        val eventId = edit.completion?.id ?: return false
        val stored = history.findTaskCompletionByIdAnyState(eventId) ?: return false
        if (!stored.isSynced) return false
        val frontMine = edit.storedMine ?: return false
        return frontMine.status == TaskStatus.DONE || stored.occurrenceAt != headDeadline
    }

    private suspend fun isLinkedCompletionSupersededBySyncedCredit(edit: TaskEdit): Boolean {
        val linked = edit.reviewLinkedCompletion() ?: return false
        val eventId = linked.completion?.id ?: return false
        val stored = history.findTaskCompletionByIdAnyState(eventId) ?: return false
        if (!stored.isSynced) return false
        val linkedMine = linked.storedMine ?: return false
        return linkedMine.status == TaskStatus.DONE || stored.occurrenceAt != edit.storedMine?.deadline
    }

    /**
     * Reconciles a non-uncertain pending task state whose front or linked completion is already
     * superseded by a confirmed immutable credit in `task_completions`, returning the reloaded
     * state (which may have cleared its pending edit and obsolete DONE review).
     */
    suspend fun reconcileConfirmedCreditReview(state: RecordSyncState): RecordSyncState {
        if (state.uncertainOperationId != null) return state
        val pending = state.taskEdit()?.let { restore(it) } ?: return state
        val head = state.taskHead() ?: return state
        val frontInvalidated = isFrontCompletionSupersededBySyncedCredit(pending, head.deadline)
        val linkedInvalidated = !frontInvalidated && isLinkedCompletionSupersededBySyncedCredit(pending)
        if (!frontInvalidated && !linkedInvalidated) return state
        val existingReview = activeReview(state.owner, state.id)
        val observed = state.observed(state.acknowledgedRevision, checkNotNull(state.acknowledgedSnapshot))
            .copy(generation = state.generation + 1L)
        val updated = if (linkedInvalidated) {
            pending.copy(generation = state.generation + 1L, following = pending.following.drop(1))
        } else {
            pending.copy(generation = state.generation + 1L)
        }
        project(
            state,
            observed,
            updated,
            head,
            forceSupersedeOccurrence = frontInvalidated,
            preserveUnchangedFrom = existingReview,
        )
        return checkNotNull(states.record(state.owner, "tasks", state.id))
    }

    /**
     * When a history pull confirms an immutable credit that supersedes either a front completion
     * (e.g. a direct CompleteSeries under schedule review) or a queued linked completion, retire
     * that stale completion and re-project the task review so the user is never shown a stale DONE outcome.
     */
    suspend fun refreshLinkedReviewOnConfirmedCredit(owner: SyncOwner, taskId: String, credit: TaskCompletionRecord) {
        val state = states.record(owner, "tasks", taskId) ?: return
        reconcileConfirmedCreditReview(state)
    }

    // Only the intermediate wire copy is bounded. The pending deletion owns the full local payload.
    private fun TaskRecord.deletionPrerequisite(pocketBase: Boolean): TaskRecord {
        val serializer = TaskRecord.serializer()
        val brief = copy(content = "")
        if (!brief.exceedsWriteLimit(serializer, pocketBase)) return brief
        val step = brief.copy(
            subtasks = "", section = null, sourceExternalId = null,
            location = "", url = "", organizer = "", eventStatus = "", attendees = "",
        )
        if (!step.exceedsWriteLimit(serializer, pocketBase)) return step
        val schedule = step.copy(durationReminders = "", dateReminders = "")
        return if (schedule.exceedsWriteLimit(serializer, pocketBase)) schedule.copy(title = "…") else schedule
    }

    // The paired tombstone describes the completed occurrence, never the advanced TODO.
    // The full deleted local row remains the source for recovery.
    private fun Task.deletionRecord(lifecycle: String, event: TaskCompletion?, anchor: Task?): TaskRecord {
        val occurrence = event?.occurrenceAt ?: return toTaskRecord(lifecycle)
        if (status == TaskStatus.DONE) return toTaskRecord(lifecycle)
        return copy(
            status = TaskStatus.DONE, completedAt = event.completedAt, isShortlisted = false,
            recurrenceType = RecurrenceType.NONE, recurrenceInterval = 0, recurrenceAnchorDay = null,
            deadline = occurrence, endDeadline = anchor?.takeIf { it.deadline == occurrence }?.endDeadline,
        ).toTaskRecord(lifecycle)
    }

    suspend fun accepted(state: RecordSyncState, sent: TaskProposal, row: TaskRecord, revision: Long) {
        val owner = state.owner
        val confirmed = row.version(owner, revision)
        val edit = restore(checkNotNull(state.taskEdit()))
        val ack = checkNotNull(edit.acknowledge(sent.result, confirmed, row.toTask()))
        val event = sent.event
        val rejected = if (sent.result.completion == CompletionDisposition.SUPERSEDED)
            sent.result.edit.reviewLinkedCompletion() else null
        if (event != null) {
            val snapshot = checkNotNull(sent.effectiveEvent)
            if (!event.isSynced && event != snapshot) {
                check(history.findTaskCompletionByIdAnyState(event.id) == event)
                history.upsert(snapshot.copy(isSynced = true))
            } else if (!event.isSynced) {
                check(history.markSyncedIfUnchanged(event.id, event.updatedAt, false) == 1)
            }
            val record = checkNotNull(sent.historyRecord)
            val historyState = historyState(owner, record)
            val prior = states.record(owner, "task_completions", event.id)
            check(prior == historyState || states.replaceRecord(null, historyState))
        } else if (sent.result.completion == CompletionDisposition.SUPERSEDED) {
            dropEvent(rejected ?: sent.result.edit)
        }
        val observed = state.observed(revision, syncRecordJson.encodeToString(row, pocketBase = owner.isPocketBase))
        val last = sent.result.edit.following.singleOrNull() ?: sent.result.edit
        val deletion = last.storedMine?.takeIf { row.isDeleted && it.isDeleted }
        val remaining = when {
            deletion != null -> null
            rejected != null -> {
                val later = sent.result.edit.following.drop(1)
                ack.pending?.copy(following = later) ?: sent.result.edit.copy(following = later).tail()
            }
            sent.result.completion == CompletionDisposition.PREPARE_SCHEDULE ->
                sent.result.edit.afterOpenSchedule(row, sent.result.conflict?.fields.orEmpty())
            else -> ack.pending ?: sent.result.edit.tail(row.takeIf { sent.needsWrite })
        }
        val pending = if (event == null && sent.result.completion == CompletionDisposition.COMMIT_WITH_TASK) {
            remaining?.retainLifecycle(checkNotNull(sent.result.edit.completion).id, row.lifecycleId)
        } else remaining
        if (ack.review?.deleted == true) saveReview(owner, row.id, ack.review)
        val next = pending?.rebaseDeletion(state, row, revision)
        project(state, observed, next, deletion?.toTaskRecord(row.lifecycleId) ?: row)
    }

    // Later edits were queued against a provisional lifecycle the server never entered.
    private fun TaskEdit.retainLifecycle(provisional: String, actual: String): TaskEdit = copy(
        base = if (base.lifecycleId == provisional) base.copy(lifecycleId = actual) else base,
        nextLifecycle = if (nextLifecycle == provisional) actual else nextLifecycle,
        following = following.map { it.retainLifecycle(provisional, actual) },
    )
}

internal data class TaskProposal(
    val result: TaskMerge,
    val record: TaskRecord,
    val event: TaskCompletion?,
    val needsWrite: Boolean,
    val review: TaskReview?,
    val isDeletionPrerequisite: Boolean = false,
    val pocketBase: Boolean = false,
) {
    val effectiveEvent = event?.withLabels(checkNotNull(result.edit.completion))
    val historyRecord = effectiveEvent?.toTaskCompletionRecord()?.let { row ->
        val serializer = TaskCompletionRecord.serializer()
        if ((!record.isDeleted && !isDeletionPrerequisite) || !row.exceedsWriteLimit(serializer, pocketBase)) return@let row
        // The local event keeps both original labels. Only the paired wire copy is bounded.
        val shortTitle = row.copy(title = "…")
        if (!shortTitle.exceedsWriteLimit(serializer, pocketBase)) return@let shortTitle
        val shortCategory = row.copy(categoryName = "…")
        if (!shortCategory.exceedsWriteLimit(serializer, pocketBase)) return@let shortCategory
        shortTitle.copy(categoryName = "…")
    }
}
