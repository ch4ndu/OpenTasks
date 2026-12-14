package com.udnahc.opentasks.data.repository

import com.udnahc.opentasks.data.attachment.AttachmentFileLeaseRecorder
import com.udnahc.opentasks.data.attachment.AttachmentFileStorage
import com.udnahc.opentasks.data.auth.AccountMutationGate
import com.udnahc.opentasks.data.database.AppDatabase
import com.udnahc.opentasks.data.extensions.localNow
import com.udnahc.opentasks.data.extensions.uuid4
import com.udnahc.opentasks.data.model.*
import com.udnahc.opentasks.data.settings.AccountStateStore
import com.udnahc.opentasks.data.sync.*
import com.udnahc.opentasks.data.sync.records.TaskRecord
import com.udnahc.opentasks.data.sync.records.taskTagLocalId
import com.udnahc.opentasks.domain.action.task.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withContext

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

    private suspend fun current(expected: TaskReview): Boolean {
        if (stateStore.readTransition() != null || stateStore.recordOwner() != expected.owner) return false
        val row = expected.row()
        return states.conflict(row.owner, row.taskId, row.generation) == row
    }

    override suspend fun decide(expected: TaskReview, decision: ConflictDecision): Boolean = mutationGate.withExclusive {
        val accepted = withContext(Dispatchers.IO) {
            database.recordTransaction {
                if (!current(expected)) return@recordTransaction false
                val conflict = expected.conflict
                val state = states.record(expected.owner, "tasks", conflict.mine.id) ?: return@recordTransaction false
                if (state.uncertainOperationId != null || state.acknowledgedRevision != conflict.revision ||
                    state.taskEdit()?.resolve(conflict, decision, null)?.deferred != decision) return@recordTransaction false
                val selected = expected.copy(choices = expected.choices + (decision.field to decision.choice))
                if (!states.replaceConflict(expected.row(), selected.row())) return@recordTransaction false
                // The journal reads persisted choices. An oversized merged proposal must roll back this choice.
                TaskSyncJournal(database).proposal(state).record.writeFields(TaskRecord.serializer())
                true
            }
        }
        if (accepted) signal()
        accepted
    }

    override suspend fun discard(expected: TaskReview): Boolean = mutationGate.withExclusive {
        val removed = withContext(Dispatchers.IO) {
            database.recordTransaction {
                expected.conflict.deleted && current(expected) && states.removeConflict(expected.row())
            }
        }
        if (removed) signal()
        removed
    }

    override suspend fun prepareCopy(expected: TaskReview): RecoveredTask? = mutationGate.withExclusive {
        withContext(Dispatchers.IO) {
            database.recordTransaction {
                if (!current(expected) || !expected.conflict.deleted) return@recordTransaction null
                val draft = expected.conflict
                val category = database.categoryDao().getCategoryById(draft.mine.categoryId)
                val note = draft.mine.sourceNoteId?.let { database.noteDao().getNoteById(it) }
                draft.prepareCopy(
                    expected.owner.ownerId, listOfNotNull(category?.id).toSet(),
                    database.tagDao().getActiveTagIds().toSet(), listOfNotNull(note?.id).toSet(),
                )
            }
        }
    }

    override suspend fun saveCopy(expected: TaskReview, copy: RecoveredTask, form: TaskFormData): Task? =
        mutationGate.withExclusive {
            val saved = withContext(Dispatchers.IO) {
                if (!current(expected) || copy.draft != expected.conflict || !copy.draft.deleted ||
                    form.pendingImages.isNotEmpty() || form.title.isBlank()) return@withContext null
                // Validate only persisted sources. Caller-supplied paths cannot grant file ownership.
                for (image in expected.conflict.attachments) {
                    if (!states.isPathHeld(image.localPath) ||
                        files.readBytes(image.localPath)?.size?.toLong() != image.fileSizeBytes ||
                        image.thumbnailPath.isNotBlank() && !files.exists(image.thumbnailPath)) return@withContext null
                }
                database.recordTransaction {
                    if (!current(expected) || !validCopy(copy)) return@recordTransaction null
                    val edited = normalizer.overlayForm(copy.task, form.copy(openingTask = null))
                    if (database.categoryDao().getCategoryById(edited.categoryId) == null) return@recordTransaction null
                    val note = edited.sourceNoteId?.takeIf { database.noteDao().getNoteById(it) != null }
                    val normalized = normalizer.normalize(
                        null, edited.copy(sourceNoteId = note), localNow(),
                        preserveProposalAnchor = edited.deadline == copy.task.deadline &&
                            edited.recurrenceType == copy.task.recurrenceType,
                    ).checkedTask()
                    val utc = normalized.withUtcTimestamps()
                    val task = utc.copy(
                        deadline = copy.draft.deadlineUtc?.takeIf { edited.deadline == copy.task.deadline } ?: utc.deadline,
                        endDeadline = copy.draft.endDeadlineUtc?.takeIf { edited.endDeadline == copy.task.endDeadline }
                            ?: utc.endDeadline,
                    )
                    require(task.endDeadline == null || task.deadline != null && task.endDeadline >= task.deadline)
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
                    check(states.consumeDraft(expected.row(), copy, task.id, childrenRecorded = true))
                    task.withLocalTimestamps()
                }
            }
            if (saved != null) signal()
            saved
        }

    private fun validCopy(copy: RecoveredTask): Boolean {
        val allocated = buildList {
            add(copy.task.id)
            addAll(copy.task.subtasks.toSubtaskItems().map { it.id })
            addAll(copy.attachments.map { it.id })
        }.iterator()
        if (!copy.draft.tagIds.containsAll(copy.tagIds)) return false
        val expected = copy.draft.prepareCopy(
            copy.draft.ownerId, setOf(copy.task.categoryId), copy.tagIds, listOfNotNull(copy.task.sourceNoteId).toSet(),
            newId = { allocated.next() },
        )
        return expected == copy && !allocated.hasNext()
    }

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
