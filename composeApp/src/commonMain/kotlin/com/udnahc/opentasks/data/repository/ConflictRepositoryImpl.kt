package com.udnahc.opentasks.data.repository

import com.udnahc.opentasks.data.attachment.AttachmentFileLeaseRecorder
import com.udnahc.opentasks.data.attachment.AttachmentFileStorage
import com.udnahc.opentasks.data.auth.AccountMutationGate
import com.udnahc.opentasks.data.database.AppDatabase
import com.udnahc.opentasks.data.extensions.localNow
import com.udnahc.opentasks.data.extensions.taskEndpointUtc
import com.udnahc.opentasks.data.extensions.utcNow
import com.udnahc.opentasks.data.extensions.utcToLocal
import com.udnahc.opentasks.data.extensions.uuid4
import com.udnahc.opentasks.data.model.*
import com.udnahc.opentasks.data.settings.AccountStateStore
import com.udnahc.opentasks.data.sync.*
import com.udnahc.opentasks.data.sync.records.TaskCompletionRecord
import com.udnahc.opentasks.data.sync.records.TaskRecord
import com.udnahc.opentasks.data.sync.records.taskTagLocalId
import com.udnahc.opentasks.data.sync.records.toTask
import com.udnahc.opentasks.domain.action.task.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

internal class ConflictRepositoryImpl(
    private val database: AppDatabase,
    private val stateStore: AccountStateStore,
    private val mutationGate: AccountMutationGate,
    private val syncTrigger: SyncTrigger,
    private val files: AttachmentFileStorage,
    private val leases: AttachmentFileLeaseRecorder,
) : ConflictRepository {
    private val states = database.syncStateDao()
    private val normalizer = TaskWriteNormalizer()

    override fun observe(): Flow<List<TaskReview>> = flow<List<TaskReview>> {
        val owner = if (stateStore.readTransition() == null) stateStore.recordOwner() else null
        if (owner == null) emit(emptyList()) else {
            emitAll(states.observeConflicts(owner).map { rows ->
                if (stateStore.readTransition() == null && stateStore.recordOwner() == owner) {
                    rows.map { it.review() }
                } else emptyList()
            })
        }
    }.distinctUntilChanged().flowOn(Dispatchers.Default)

    override suspend fun displayConflict(review: TaskReview): TaskConflict =
        displayReview(review).conflict

    override suspend fun displayReview(review: TaskReview): ConflictDisplay = withContext(Dispatchers.IO) {
        if (stateStore.readTransition() != null || stateStore.recordOwner() != review.owner) {
            return@withContext ConflictDisplay(review.conflict)
        }
        if (review.conflict.deleted) {
            val mine = review.conflict.projectedDeletedMine(::utcToLocal)
            val mineUtc = mine.copy(
                deadline = review.conflict.deadlineUtc,
                endDeadline = review.conflict.endDeadlineUtc,
                completedAt = review.conflict.completedAtUtc,
            )
            return@withContext ConflictDisplay(
                conflict = review.conflict.copy(mine = mine),
                mineUtc = mineUtc,
            )
        }
        val state = states.record(review.owner, "tasks", review.conflict.mine.id)
            ?: return@withContext ConflictDisplay(review.conflict)
        val (edit, currentConflict) = TaskSyncJournal(database).currentConflictForReview(state, review)
            ?: return@withContext ConflictDisplay(review.conflict)
        val syncedUtc = state.taskHead()?.toTask() ?: edit.storedBase
        val linked = edit.reviewLinkedCompletion()
        val mineUtc = if (ConflictField.SCHEDULE in currentConflict.fields) {
            linked?.storedMine ?: edit.storedMine
        } else {
            syncedUtc
        }
        val pendingOccurrenceUtc = if (ConflictField.SCHEDULE in currentConflict.fields) {
            linked?.completion?.id?.let { database.taskCompletionDao().findTaskCompletionByIdAnyState(it)?.occurrenceAt }
        } else {
            null
        }
        ConflictDisplay(
            conflict = currentConflict,
            originalUtc = edit.storedBase,
            syncedUtc = syncedUtc,
            mineUtc = mineUtc,
            pendingOccurrenceUtc = pendingOccurrenceUtc,
        )
    }

    private suspend fun currentRow(expected: TaskReview): SyncConflict? {
        if (stateStore.readTransition() != null || stateStore.recordOwner() != expected.owner) return null
        val stored = states.conflict(expected.owner, expected.conflict.mine.id, expected.conflict.generation)
            ?: return null
        val decoded = try {
            stored.review()
        } catch (_: Exception) {
            return null
        }
        return stored.takeIf { decoded == expected }
    }

    override suspend fun decide(expected: TaskReview, decision: ConflictDecision): Boolean = mutationGate.withExclusive {
        val accepted = withContext(Dispatchers.IO) {
            database.recordTransaction {
                val storedRow = currentRow(expected) ?: return@recordTransaction false
                val conflict = expected.conflict
                if (decision.conflict != conflict) return@recordTransaction false
                val state = states.record(expected.owner, "tasks", conflict.mine.id) ?: return@recordTransaction false
                val journal = TaskSyncJournal(database)
                val (pendingEdit, currentConflict) = journal.currentConflictForReview(state, expected)
                    ?: return@recordTransaction false
                val currentDecision = decision.copy(conflict = currentConflict)
                if (state.uncertainOperationId != null || state.acknowledgedRevision != conflict.revision ||
                    pendingEdit.resolve(currentConflict, currentDecision, null, headUtc = state.taskHead()?.toTask())?.deferred != currentDecision) {
                    return@recordTransaction false
                }
                if (decision.field == ConflictField.SCHEDULE && decision.choice == ConflictChoice.MINE) {
                    val frontEventId = pendingEdit.completion?.id
                    if (frontEventId != null) {
                        val storedCredit = database.taskCompletionDao().findTaskCompletionByIdAnyState(frontEventId)
                        if (storedCredit != null && storedCredit.isSynced &&
                            (pendingEdit.storedMine?.status == TaskStatus.DONE ||
                                storedCredit.occurrenceAt != state.taskHead()?.deadline)
                        ) {
                            return@recordTransaction false
                        }
                    }
                    val linked = pendingEdit.reviewLinkedCompletion()
                    val linkedEventId = linked?.completion?.id
                    if (linked != null && linkedEventId != null) {
                        val storedCredit = database.taskCompletionDao().findTaskCompletionByIdAnyState(linkedEventId)
                        if (storedCredit != null && storedCredit.isSynced &&
                            (linked.storedMine?.status == TaskStatus.DONE ||
                                storedCredit.occurrenceAt != pendingEdit.storedMine?.deadline)
                        ) {
                            return@recordTransaction false
                        }
                    }
                }
                val selected = expected.copy(choices = expected.choices + (decision.field to decision.choice))
                if (!states.replaceConflict(storedRow, selected.row())) return@recordTransaction false
                // The journal reads persisted choices. An oversized merged proposal must roll back this choice.
                val proposal = journal.proposal(state, preflightFutureSteps = true)
                if (decision.field in proposal.result.conflict?.fields.orEmpty()) {
                    check(states.replaceConflict(selected.row(), storedRow))
                    return@recordTransaction false
                }
                if (proposal.needsWrite) {
                    val previousSubtasks = state.taskHead()?.subtasks
                    val allowLegacySubtasks = previousSubtasks != null && proposal.record.subtasks == previousSubtasks
                    proposal.record.writeFields(TaskRecord.serializer(), proposal.pocketBase, allowLegacySubtasks)
                    proposal.historyRecord?.writeFields(TaskCompletionRecord.serializer(), proposal.pocketBase)
                }
                true
            }
        }
        if (accepted) signal()
        accepted
    }

    override suspend fun discard(expected: TaskReview): Boolean = mutationGate.withExclusive {
        val removed = withContext(Dispatchers.IO) {
            database.recordTransaction {
                val storedRow = currentRow(expected) ?: return@recordTransaction false
                expected.conflict.deleted && states.removeConflict(storedRow)
            }
        }
        if (removed) signal()
        removed
    }

    override suspend fun prepareCopy(expected: TaskReview): RecoveredTask? = mutationGate.withExclusive {
        withContext(Dispatchers.IO) {
            database.recordTransaction {
                if (currentRow(expected) == null || !expected.conflict.deleted) return@recordTransaction null
                val draft = expected.conflict
                val category = database.categoryDao().getCategoryById(draft.mine.categoryId)
                val note = draft.mine.sourceNoteId?.let { database.noteDao().getNoteById(it) }
                val zone = TimeZone.currentSystemDefault()
                draft.prepareCopy(
                    expected.owner.ownerId, listOfNotNull(category?.id).toSet(),
                    database.tagDao().getActiveTagIds().toSet(), listOfNotNull(note?.id).toSet(),
                    projectedMine = draft.projectedDeletedMine { utcToLocalInZone(it, zone) },
                    projectedTimeZoneId = zone.id,
                )
            }
        }
    }

    override suspend fun saveCopy(expected: TaskReview, copy: RecoveredTask, form: TaskFormData): Task? =
        mutationGate.withExclusive {
            val saved = withContext(Dispatchers.IO) {
                if (currentRow(expected) == null || copy.draft != expected.conflict || !copy.draft.deleted ||
                    form.pendingImages.isNotEmpty() || form.title.isBlank()) return@withContext null
                // Validate only persisted sources. Caller-supplied paths cannot grant file ownership.
                for (image in expected.conflict.attachments) {
                    if (!states.isPathHeld(image.localPath) ||
                        files.readBytes(image.localPath)?.size?.toLong() != image.fileSizeBytes ||
                        image.thumbnailPath.isNotBlank() && !files.exists(image.thumbnailPath)) return@withContext null
                }
                database.recordTransaction {
                    val storedRow = currentRow(expected) ?: return@recordTransaction null
                    val zone = validatedCopyZone(copy) ?: return@recordTransaction null
                    val edited = normalizer.overlayForm(copy.task, form.copy(openingTask = null))
                    if (database.categoryDao().getCategoryById(edited.categoryId) == null) return@recordTransaction null
                    val note = edited.sourceNoteId?.takeIf { database.noteDao().getNoteById(it) != null }
                    val normalized = normalizer.normalize(
                        null, edited.copy(sourceNoteId = note), localNow(),
                        preserveProposalAnchor = edited.deadline == copy.task.deadline &&
                            edited.recurrenceType == copy.task.recurrenceType,
                    )
                    val now = utcNow()
                    val task = normalized.copy(
                        deadline = edited.deadline?.let {
                            taskEndpointUtc(it, copy.task.deadline, copy.draft.deadlineUtc, zone)
                        },
                        endDeadline = edited.endDeadline?.let {
                            taskEndpointUtc(it, copy.task.endDeadline, copy.draft.endDeadlineUtc, zone)
                        },
                        completedAt = now.takeIf { edited.status == TaskStatus.DONE },
                        createdAt = now,
                        updatedAt = now,
                    ).checkedTask()
                    val time = task.createdAt
                    database.taskDao().insert(task)
                    val event = if (task.status == TaskStatus.DONE) {
                        TaskCompletion(
                            uuid4(), task.id, task.title, task.categoryId,
                            database.categoryDao().getCategoryById(task.categoryId)?.name.orEmpty(),
                            checkNotNull(task.completedAt), createdAt = time, updatedAt = time,
                        ).also { database.taskCompletionDao().insert(it) }
                    } else null
                    for (tagId in copy.tagIds) {
                        if (!database.tagDao().hasActiveTag(tagId)) continue
                        database.tagDao().restoreTaskTagPreservingCreatedAt(TaskTag(
                            task.id, tagId, createdAt = time, updatedAt = time,
                        ))
                        database.changed(expected.owner, "task_tags", taskTagLocalId(task.id, tagId))
                    }
                    val images = copy.attachments.map { it.copy(createdAt = time, updatedAt = time) }
                    for (image in images) {
                        database.attachmentDao().insert(image)
                        database.changed(expected.owner, "attachments", image.id)
                    }
                    TaskSyncJournal(database).edit(expected.owner, null, task, event)
                    leases.transfer(task.id, images)
                    check(states.consumeDraft(storedRow, copy, task.id, childrenRecorded = true))
                    task.withLocalTimestamps()
                }
            }
            if (saved != null) signal()
            saved
        }

    private fun validatedCopyZone(copy: RecoveredTask): TimeZone? {
        val allocated = buildList {
            add(copy.task.id)
            addAll(decodeRecoverableSubtasks(copy.task.subtasks).map { it.id })
            addAll(copy.attachments.map { it.id })
        }.iterator()
        if (!copy.draft.tagIds.containsAll(copy.tagIds)) return null
        val zone = copy.projectedTimeZoneId?.let { id ->
            try {
                TimeZone.of(id)
            } catch (_: Exception) {
                return null
            }
        } ?: TimeZone.currentSystemDefault()
        val expected = copy.draft.prepareCopy(
            copy.draft.ownerId, setOf(copy.task.categoryId), copy.tagIds, listOfNotNull(copy.task.sourceNoteId).toSet(),
            newId = { allocated.next() },
            projectedMine = copy.draft.projectedDeletedMine { utcToLocalInZone(it, zone) },
            projectedTimeZoneId = copy.projectedTimeZoneId,
        )
        return zone.takeIf { expected == copy && !allocated.hasNext() }
    }

    private fun utcToLocalInZone(utcMillis: Long, zone: TimeZone): Long =
        Instant.fromEpochMilliseconds(utcMillis)
            .toLocalDateTime(zone)
            .toInstant(TimeZone.UTC)
            .toEpochMilliseconds()

    private suspend fun signal() {
        try {
            syncTrigger.triggerSync()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The durable choice or copy remains available to the next pass.
        }
    }
}
