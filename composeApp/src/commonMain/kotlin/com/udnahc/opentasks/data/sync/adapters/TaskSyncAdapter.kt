package com.udnahc.opentasks.data.sync.adapters

import com.udnahc.opentasks.data.auth.FirebaseException
import com.udnahc.opentasks.data.auth.FirebaseFailure
import com.udnahc.opentasks.data.auth.malformed
import com.udnahc.opentasks.data.database.AppDatabase
import com.udnahc.opentasks.data.model.RecordSyncState
import com.udnahc.opentasks.data.model.RecurrenceType
import com.udnahc.opentasks.data.model.TaskStatus
import com.udnahc.opentasks.data.sync.*
import com.udnahc.opentasks.data.sync.records.*
import com.udnahc.opentasks.domain.action.task.CompletionDisposition
import kotlinx.serialization.json.JsonPrimitive

internal class TaskSyncAdapter(database: AppDatabase) :
    BaseSyncAdapter<TaskRecord>(database, "tasks", TaskRecord.serializer()) {
    private val dao = database.taskDao()
    private val journal = TaskSyncJournal(database)

    override suspend fun all() = dao.getAllTasksOnce().map { it.toTaskRecord() }
    override suspend fun pending() = dao.getUnsynced().map { it.toTaskRecord() }
    override suspend fun find(id: String) = dao.findTaskByIdAnyState(id)?.toTaskRecord()
    override suspend fun store(row: TaskRecord, synced: Boolean) = dao.upsert(row.toTask().copy(isSynced = synced))
    override suspend fun markSeeded(row: TaskRecord) = dao.markSyncedIfUnchanged(row.id, row.updatedAt, row.isDeleted)
    override fun parents(row: TaskRecord) =
        if (row.isDeleted) emptySet() else setOf(FirebaseKey("categories", row.categoryId))

    override suspend fun prepareMerge(
        pass: SyncPassContext, row: TaskRecord, remote: FirebaseRecord,
    ): suspend (RecordSyncState?) -> Unit {
        fun overtaken(state: RecordSyncState?) = state?.takeIf {
            !row.isDeleted && it.uncertainOperationId != remote.operationId &&
                it.uncertainRevision?.let { revision -> remote.revision > revision } == true
        }
        val attempt = if (!row.isDeleted && remote.revision > 1) {
            overtaken(states.record(pass.owner, collectionName, row.id))
        } else null
        val credit = if (attempt != null) {
            val id = local(pass) {
                if (states.record(pass.owner, collectionName, row.id) != attempt) throw FirebaseException(FirebaseFailure.STALE)
                journal.comparisonCreditId(attempt, row, remote.revision)
            }
            id?.let { pass.gateway.read("task_completions", it) }
        } else null
        return { old ->
            if (overtaken(old) != attempt) throw FirebaseException(FirebaseFailure.STALE)
            if (!row.isDeleted && database.categoryDao().getCategoryById(row.categoryId) == null) malformed()
            journal.remote(pass.owner, old, row, remote, credit)
        }
    }

    override suspend fun push(pass: SyncPassContext) {
        ensureOwner(pass)
        for (task in dao.getUnsynced()) {
            val key = FirebaseKey(collectionName, task.id)
            var races = 0
            while (true) {
                val previous = states.record(pass.owner, collectionName, task.id) ?: malformed()
                val edit = previous.taskEdit() ?: break
                if (previous.uncertainOperationId != null) {
                    val current = pass.gateway.read(collectionName, task.id)
                    if ((current?.revision ?: 0L) < previous.acknowledgedRevision) malformed()
                    if (current != null && current.revision > previous.acknowledgedRevision) {
                        receive(pass, current)
                        continue
                    }
                }
                val prepared = local(pass) {
                    if (states.record(pass.owner, collectionName, task.id) != previous) return@local null
                    val regrouped = journal.regroupPending(previous, edit)
                    val pending = journal.reconcileConfirmedCreditReview(regrouped)
                    val current = if (pending === previous) edit else pending.taskEdit() ?: return@local null
                    val ready = journal.preparePush(pending, current)
                    val sent = journal.proposal(
                        ready,
                        preflightFutureSteps = ready.uncertainOperationId == null,
                    )
                    // A superseded occurrence still needs one acknowledgement to restore the live schedule.
                    if (!sent.needsWrite && sent.review?.choices.isNullOrEmpty() && sent.result.conflict != null &&
                        sent.result.completion != CompletionDisposition.SUPERSEDED) {
                        return@local null
                    }
                    val previousSubtasks = ready.taskHead()?.subtasks
                    val writes = if (sent.needsWrite) writes(key, sent, previousSubtasks) else emptyMap()
                    // A review choice can change the event labels just before the first attempt or no-write acknowledgement.
                    val state = if (ready.uncertainOperationId == null) {
                        val chosen = sent.result.edit
                        val updated = if (chosen.completion == current.completion && chosen.following == current.following) {
                            ready
                        } else {
                            ready.withEdit(chosen)
                        }
                        if (sent.needsWrite) updated.attempt() else updated
                    } else ready
                    check(states.replaceRecord(pending, state))
                    Triple(state, sent, writes)
                } ?: break
                val (state, sent, writes) = prepared
                val accepted = try {
                    if (sent.needsWrite) commit(pass, key, state, sent, writes) else null
                } catch (credit: ExistingCredit) {
                    val applied = local(pass) {
                        if (!isCurrent(state, sent)) return@local false
                        journal.acceptCredit(state, sent, credit.row)
                        true
                    }
                    if (!applied) break
                    continue
                }
                if (accepted == null) {
                    val current = pass.gateway.read(collectionName, task.id) ?: throw FirebaseException(FirebaseFailure.STALE)
                    if (current.revision < state.acknowledgedRevision) malformed()
                    if (current.revision != state.acknowledgedRevision) {
                        receive(pass, current)
                        if (++races >= 3) throw FirebaseException(FirebaseFailure.CONTENTION)
                        continue
                    }
                    if (sent.needsWrite || current.decode(serializer) != sent.record) malformed()
                }
                val applied = local(pass) {
                    if (!isCurrent(state, sent)) return@local false
                    journal.accepted(state, sent, sent.record, accepted ?: state.acknowledgedRevision)
                    true
                }
                if (!applied) break
            }
        }
    }

    private suspend fun isCurrent(state: RecordSyncState, sent: TaskProposal) =
        states.record(state.owner, collectionName, state.id) == state &&
            journal.activeReview(state.owner, state.id) == sent.review

    private fun writes(
        key: FirebaseKey,
        sent: TaskProposal,
        previousSubtasks: String?,
    ): Map<FirebaseKey, Map<String, JsonPrimitive>> {
        val allowLegacySubtasks = previousSubtasks != null && sent.record.subtasks == previousSubtasks
        val writes = linkedMapOf<FirebaseKey, Map<String, JsonPrimitive>>(
            key to sent.record.writeFields(serializer, sent.pocketBase, allowLegacySubtasks),
        )
        sent.historyRecord?.let {
            val eventKey = FirebaseKey("task_completions", it.id)
            writes[eventKey] = it.writeFields(TaskCompletionRecord.serializer(), sent.pocketBase)
        }
        return writes
    }

    private fun eligibleCompletion(previous: TaskRecord, sent: TaskProposal): Boolean {
        val event = sent.event ?: return false
        if (previous.lifecycleId == event.id) return false
        val deadline = previous.deadline
        val occurrence = event.occurrenceAt
        if (occurrence == null) return sent.record.status == TaskStatus.DONE &&
            (previous.recurrenceType == RecurrenceType.NONE || deadline == null)
        if (previous.recurrenceType == RecurrenceType.NONE || deadline == null ||
            occurrence < deadline || sent.result.edit.storedBase?.deadline != deadline) return false
        return when (sent.record.status) {
            TaskStatus.DONE -> sent.record.recurrenceType == RecurrenceType.NONE
            TaskStatus.TODO -> sent.record.advanceFrom != null
            else -> false
        }
    }

    // Abort the paired transaction without side effects in its retryable computation.
    private class ExistingCredit(val row: TaskCompletionRecord) : Exception()

    private suspend fun commit(
        pass: SyncPassContext, key: FirebaseKey, state: RecordSyncState, sent: TaskProposal,
        writes: Map<FirebaseKey, Map<String, JsonPrimitive>>,
    ): Long? {
        val event = sent.event?.let { FirebaseKey("task_completions", it.id) }
        val dependencies = parents(sent.record)
        val operation = checkNotNull(state.uncertainOperationId)
        val revisions = pass.transaction.writeRecords(writes.keys, operation, dependencies) { rows ->
            val current = rows[key]
            // A changed head must go through the Room merge (including any deletion draft) before retrying.
            if ((current?.revision ?: 0L) != state.acknowledgedRevision) return@writeRecords emptyMap()
            val snapshot = current?.decode(serializer)
            if (snapshot != state.taskHead()) malformed()
            checkParents(rows, dependencies)
            if (event != null) {
                val head = sent.result.head ?: malformed()
                val paired = if (sent.record.isDeleted) {
                    sent.record.status == TaskStatus.DONE && sent.record.completionId == null &&
                        sent.record.advanceFrom == null
                } else sent.record.completionId == event.id
                if (head.lifecycleId != sent.result.edit.base.lifecycleId || head.task.status == TaskStatus.DONE ||
                    head.task.isDeleted || sent.record.lifecycleId != event.id || !paired) malformed()
                rows[event]?.let { remote ->
                    val credit = remote.decode(TaskCompletionRecord.serializer())
                    val deadline = snapshot?.deadline ?: malformed()
                    val edit = sent.result.edit
                    val endsSeries = edit.mine.status == TaskStatus.DONE &&
                        edit.mine.recurrenceType == RecurrenceType.NONE && credit.occurrenceAt == deadline
                    val advanced = sent.record.advanceFrom != null ||
                        sent.record.isDeleted && edit.advanceFrom != null
                    if (remote.revision != 1L || credit.isDeleted || snapshot.recurrenceType == RecurrenceType.NONE ||
                        credit.taskId != key.id || credit.id != event.id || credit.occurrenceAt == null ||
                        credit.occurrenceAt != sent.event?.occurrenceAt || (!endsSeries && !advanced) ||
                        credit.occurrenceAt < deadline || edit.storedBase?.deadline != deadline) malformed()
                    throw ExistingCredit(credit)
                }
                if (snapshot != null && !eligibleCompletion(snapshot, sent)) malformed()
            }
            writes
        }
        if (revisions.isEmpty()) return null
        if (revisions[key.path] != state.uncertainRevision || event != null && revisions[event.path] != 1L) malformed()
        return revisions.getValue(key.path)
    }
}
