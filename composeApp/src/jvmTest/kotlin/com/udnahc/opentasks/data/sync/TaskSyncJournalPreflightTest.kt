package com.udnahc.opentasks.data.sync

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.udnahc.opentasks.data.attachment.AttachmentFileLeaseRecorder
import com.udnahc.opentasks.data.auth.CacheBinding
import com.udnahc.opentasks.data.auth.CacheMode
import com.udnahc.opentasks.data.auth.FirebaseException
import com.udnahc.opentasks.data.auth.FirebaseFailure
import com.udnahc.opentasks.data.auth.MutexAccountMutationGate
import com.udnahc.opentasks.data.auth.firebaseTestClient
import com.udnahc.opentasks.data.auth.testSession
import com.udnahc.opentasks.data.database.AppDatabase
import com.udnahc.opentasks.data.extensions.utcToLocal
import com.udnahc.opentasks.data.model.Category
import com.udnahc.opentasks.data.model.RecordSyncState
import com.udnahc.opentasks.data.model.RecurrenceType
import com.udnahc.opentasks.data.model.StoredTaskRange
import com.udnahc.opentasks.data.model.SyncOwner
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.TaskCompletion
import com.udnahc.opentasks.data.model.TaskEditorSnapshot
import com.udnahc.opentasks.data.model.TaskReview
import com.udnahc.opentasks.data.model.TaskStatus
import com.udnahc.opentasks.data.repository.ConflictRepository
import com.udnahc.opentasks.data.repository.ConflictRepositoryImpl
import com.udnahc.opentasks.data.repository.withLocalTimestamps
import com.udnahc.opentasks.data.settings.RoomAccountStateStore
import com.udnahc.opentasks.data.sync.adapters.TaskCompletionSyncAdapter
import com.udnahc.opentasks.data.sync.adapters.TaskSyncAdapter
import com.udnahc.opentasks.data.sync.adapters.document
import com.udnahc.opentasks.data.sync.records.TaskCompletionRecord
import com.udnahc.opentasks.data.sync.records.TaskRecord
import com.udnahc.opentasks.data.sync.records.toTask
import com.udnahc.opentasks.data.sync.records.toTaskCompletionRecord
import com.udnahc.opentasks.data.sync.records.toTaskRecord
import com.udnahc.opentasks.domain.action.account.RecoverTaskAction
import com.udnahc.opentasks.domain.action.account.ResolveSyncConflictAction
import com.udnahc.opentasks.domain.action.countdown.ScheduleCountdownRemindersAction
import com.udnahc.opentasks.domain.action.reminder.RebuildReminderQueueAction
import com.udnahc.opentasks.domain.action.task.CompletionDisposition
import com.udnahc.opentasks.domain.action.task.ConflictChoice
import com.udnahc.opentasks.domain.action.task.ConflictDecision
import com.udnahc.opentasks.domain.action.task.ConflictDisplay
import com.udnahc.opentasks.domain.action.task.ConflictField
import com.udnahc.opentasks.domain.action.task.ScheduleTaskRemindersAction
import com.udnahc.opentasks.domain.action.task.TaskConflict
import com.udnahc.opentasks.domain.action.task.TaskEdit
import com.udnahc.opentasks.domain.action.task.TaskVersion
import com.udnahc.opentasks.domain.action.task.merge
import com.udnahc.opentasks.domain.time.EnglishDateTimeFormatter
import com.udnahc.opentasks.domain.time.LocalDaySignal
import com.udnahc.opentasks.domain.usecase.account.ObserveSyncConflictsUseCase
import com.udnahc.opentasks.domain.usecase.category.ObserveAllCategoriesUseCase
import com.udnahc.opentasks.domain.usecase.note.ObserveNoteByIdUseCase
import com.udnahc.opentasks.data.notification.NotificationScheduler
import com.udnahc.opentasks.testutil.FakeAttachmentFileStorage
import com.udnahc.opentasks.testutil.FakeCategoryRepository
import com.udnahc.opentasks.testutil.FakeCountdownRepository
import com.udnahc.opentasks.testutil.FakeNoteRepository
import com.udnahc.opentasks.testutil.FakeTaskRepository
import com.udnahc.opentasks.testutil.testTask
import com.udnahc.opentasks.viewmodel.ConflictReviewIntent
import com.udnahc.opentasks.viewmodel.ConflictReviewViewModel
import io.ktor.client.engine.mock.respond
import java.time.Instant
import java.util.TimeZone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TaskSyncJournalPreflightTest {

    private companion object {
        const val D0 = 1_780_000_000_000L
        const val D1 = 1_780_086_400_000L
        const val D2 = 1_780_172_800_000L
        const val D3 = 1_780_259_200_000L
        const val D4 = 1_780_345_600_000L
        const val PB_ENDPOINT = "https://pb.example.com"
        const val PB_INSTANCE = "12345678901234567890123456789012"
        const val PB_ACCOUNT = "pbuser123456789"
    }

    private suspend fun <T> withJournalDb(
        pocketBase: Boolean = true,
        epoch: Long = 1L,
        block: suspend (AppDatabase, SyncOwner, ConflictRepositoryImpl) -> T,
    ): T {
        val db = Room.inMemoryDatabaseBuilder<AppDatabase>()
            .setDriver(BundledSQLiteDriver())
            .build()
        try {
            val stateStore = RoomAccountStateStore(db)
            val binding = if (pocketBase) {
                CacheBinding(PB_ENDPOINT, PB_INSTANCE, PB_ACCOUNT, 1, epoch, CacheMode.POCKETBASE_V1)
            } else {
                CacheBinding("test-project", "test-project", "owner", 1, epoch, CacheMode.FIREBASE)
            }
            stateStore.writeCacheBinding(binding)
            val owner = assertNotNull(stateStore.recordOwner())
            val repo = ConflictRepositoryImpl(
                database = db,
                stateStore = stateStore,
                mutationGate = MutexAccountMutationGate(),
                syncTrigger = object : SyncTrigger { override suspend fun triggerSync() = Unit },
                files = FakeAttachmentFileStorage(),
                leases = AttachmentFileLeaseRecorder(db.attachmentDao(), db.syncStateDao()),
            )
            return block(db, owner, repo)
        } finally {
            db.close()
        }
    }

    private fun TaskCompletion.toCivil() = copy(
        completedAt = utcToLocal(completedAt),
        occurrenceAt = occurrenceAt?.let(::utcToLocal),
        createdAt = utcToLocal(createdAt),
        updatedAt = utcToLocal(updatedAt),
    )

    private fun credit(
        task: Task,
        id: String,
        occurrenceAt: Long?,
        completedAt: Long,
        categoryId: String = task.categoryId,
        categoryName: String = "Inbox",
        isSynced: Boolean = false,
    ) = TaskCompletion(
        id = id, taskId = task.id, title = task.title, categoryId = categoryId, categoryName = categoryName,
        completedAt = completedAt, occurrenceAt = occurrenceAt, isSynced = isSynced, isDeleted = false,
        createdAt = completedAt, updatedAt = completedAt,
    )

    private suspend fun AppDatabase.seedSyncedCredit(owner: SyncOwner, event: TaskCompletion, pocketBase: Boolean) {
        taskCompletionDao().insert(event)
        assertTrue(
            syncStateDao().replaceRecord(
                null,
                RecordSyncState(
                    owner, "task_completions", event.id, 1L,
                    syncRecordJson.encodeToString(event.toTaskCompletionRecord(), pocketBase = pocketBase),
                ),
            ),
        )
    }

    private suspend fun AppDatabase.seedTaskReview(
        owner: SyncOwner,
        remote: TaskRecord,
        edit: TaskEdit,
        revision: Long = 1L,
        generation: Long = edit.generation,
        pocketBase: Boolean = true,
        choices: Map<ConflictField, ConflictChoice> = emptyMap(),
    ): Pair<RecordSyncState, TaskReview> {
        val state = RecordSyncState(
            owner, "tasks", remote.id, revision,
            syncRecordJson.encodeToString(remote, pocketBase = pocketBase),
            generation = generation,
        ).withEdit(edit)
        assertTrue(syncStateDao().replaceRecord(null, state))
        val conflict = assertNotNull(edit.merge(remote.version(owner, revision), headUtc = remote.toTask()).conflict)
        val review = TaskReview(owner, conflict, choices)
        assertTrue(syncStateDao().replaceConflict(null, review.row()))
        return state to review
    }

    private suspend fun assertDecideTooLargeRollsBack(
        db: AppDatabase,
        owner: SyncOwner,
        repo: ConflictRepositoryImpl,
        review: TaskReview,
        field: ConflictField = ConflictField.SCHEDULE,
        choice: ConflictChoice = ConflictChoice.MINE,
    ) {
        val err = assertFailsWith<FirebaseException> {
            repo.decide(review, ConflictDecision(review.conflict, field, choice))
        }
        assertEquals(FirebaseFailure.TOO_LARGE, err.failure)
        assertEquals(emptyMap(), db.syncStateDao().conflict(owner, review.conflict.mine.id, review.conflict.generation)?.review()?.choices)
    }

    @Test
    fun conflictJournalHandlesNoncanonicalActiveReviewOnLocalDeleteAndRemoteTombstone() = runTest {
        withJournalDb(pocketBase = false, epoch = 4L) { db, owner, _ ->
            suspend fun seedNoncanonical(id: String, hint: Int): Pair<Task, RecordSyncState> {
                val base = testTask(id = id, title = "Base", createdAt = 100L, updatedAt = 100L)
                val mine = base.copy(title = "Mine", updatedAt = 200L)
                val server = base.copy(title = "Remote", updatedAt = 250L)
                val serverRecord = server.toTaskRecord(lifecycleId = id)
                val edit = TaskEdit(
                    TaskVersion(owner.ownerId, 1L, server, id), 1L, mine,
                    underReview = setOf(ConflictField.TITLE), storedBase = server, storedMine = mine, nextLifecycle = id,
                )
                val state = RecordSyncState(owner, "tasks", id, 1L, syncRecordJson.encodeToString(serverRecord, pocketBase = false), generation = 1L).withEdit(edit)
                db.taskDao().insert(mine)
                db.syncStateDao().replaceRecord(null, state)
                val row = TaskReview(owner, TaskConflict(owner.ownerId, 1L, 1L, base, mine, server, setOf(ConflictField.TITLE), false)).row()
                assertTrue(db.syncStateDao().replaceConflict(null, row.copy(snapshot = row.snapshot.replaceFirst("{", """{"futureField":$hint,"""))))
                return mine to state
            }

            val journal = TaskSyncJournal(db)
            val (mine1, _) = seedNoncanonical("task-journal-cas", 123)
            db.recordTransaction { journal.edit(owner, previous = mine1, next = mine1.copy(isDeleted = true, updatedAt = 300L), event = null) }
            assertTrue(db.syncStateDao().conflicts(owner, mine1.id).single().review().conflict.deleted)

            val (mine2, state2) = seedNoncanonical("task-journal-cas-remote", 456)
            val remoteTombstone = mine2.copy(title = "Remote", isDeleted = true, updatedAt = 400L).toTaskRecord(lifecycleId = mine2.id)
            val envelope = FirebaseRecord(mine2.id, "2026-04-01T00:00:00Z", 2L, "remote-del-op", "2026-04-01T00:00:00Z", remoteTombstone.fields(TaskRecord.serializer(), pocketBase = false))
            db.recordTransaction { journal.remote(owner, state2, remoteTombstone, envelope) }
            assertTrue(db.syncStateDao().conflicts(owner, mine2.id).single().review().conflict.deleted)
        }
    }

    @Test
    fun pocketBaseConflictDecisionRejectsProposalExceedingSerializedJsonBudget() = runTest {
        withJournalDb(pocketBase = true, epoch = 5L) { db, owner, repo ->
            val quotes = "\"".repeat(300_000)
            val base = testTask(id = "pb-oversized-task", title = "Base", content = "short", createdAt = 100L, updatedAt = 100L)
            val mine = base.copy(title = "Mine", content = quotes, updatedAt = 200L)
            val server = base.copy(title = quotes, content = "remote-short", updatedAt = 250L).toTaskRecord(lifecycleId = base.id)
            db.taskDao().insert(mine)
            val edit = TaskEdit(
                TaskVersion(owner.ownerId, 1L, base.withLocalTimestamps(), base.id), 1L, mine.withLocalTimestamps(),
                underReview = setOf(ConflictField.TITLE, ConflictField.CONTENT), storedBase = base, storedMine = mine, nextLifecycle = base.id,
            )
            val (_, review) = db.seedTaskReview(owner, server, edit)
            assertDecideTooLargeRollsBack(db, owner, repo, review, field = ConflictField.CONTENT)
        }
    }

    @Test
    fun pocketBasePrepareSchedulePreflightsOversizedHistoryAndUncertainReplaySucceeds() = runTest {
        withJournalDb(pocketBase = true, epoch = 6L) { db, owner, repo ->
            val quotes = "\"".repeat(300_000)
            val base = testTask(id = "pb-prepare-history", title = quotes, categoryId = "cat-big", deadline = D0, status = TaskStatus.TODO, createdAt = 100L, updatedAt = 100L)
            val mine = base.copy(status = TaskStatus.DONE, completedAt = 200L, updatedAt = 200L)
            val server = base.copy(recurrenceType = RecurrenceType.DAILY, recurrenceInterval = 1, updatedAt = 250L)
            val event = credit(base, "comp-oversized-1", null, 200L, categoryId = "cat-big", categoryName = quotes)
            db.taskDao().insert(mine)
            db.taskCompletionDao().insert(event)
            val edit = TaskEdit(
                TaskVersion(owner.ownerId, 1L, base.withLocalTimestamps(), base.id), 1L, mine.withLocalTimestamps(),
                completion = event.toCivil(), underReview = setOf(ConflictField.SCHEDULE),
                storedBase = base, storedMine = mine, nextLifecycle = event.id,
            )
            val serverRecord = server.toTaskRecord(lifecycleId = base.id)
            val (state, review) = db.seedTaskReview(owner, serverRecord, edit)
            assertDecideTooLargeRollsBack(db, owner, repo, review)

            // An already-sent uncertain PREPARE_SCHEDULE write must still acknowledge without future-history preflight blocking replay.
            val decided = review.copy(choices = mapOf(ConflictField.SCHEDULE to ConflictChoice.MINE))
            assertTrue(db.syncStateDao().replaceConflict(review.row(), decided.row()))
            val uncertain = state.copy(uncertainOperationId = "op-prepare-1", uncertainRevision = 2L, uncertainGeneration = 1L)
            assertTrue(db.syncStateDao().replaceRecord(state, uncertain))
            val openRecord = server.copy(recurrenceType = RecurrenceType.NONE, recurrenceInterval = 0, recurrenceAnchorDay = null).toTaskRecord(lifecycleId = base.id)
            val envelope = FirebaseRecord(base.id, "2026-04-01T00:00:00Z", 2L, "op-prepare-1", "2026-04-01T00:00:00Z", openRecord.fields(TaskRecord.serializer(), pocketBase = true))
            db.recordTransaction { TaskSyncJournal(db).remote(owner, uncertain, openRecord, envelope) }
            val afterAck = assertNotNull(db.syncStateDao().record(owner, "tasks", base.id))
            assertEquals(2L, afterAck.acknowledgedRevision)
            assertNull(afterAck.uncertainOperationId)
        }
    }

    @Test
    fun linkedReopenedAndScheduleOnlyRecurringCompletionsPreflightOversizedFutureSteps() = runTest {
        withJournalDb(pocketBase = true, epoch = 8L) { db, owner, repo ->
            val quotes = "\"".repeat(300_000)
            db.categoryDao().insert(Category(id = "inbox", name = "Inbox"))
            db.categoryDao().insert(Category(id = "cat-big", name = quotes))

            // 1) Linked recurring completion on moved anchor rejects oversized future history.
            val base1 = testTask(id = "pb-linked-recurring", title = quotes, categoryId = "cat-big", deadline = D0, recurrenceType = RecurrenceType.DAILY, recurrenceInterval = 1, createdAt = 100L, updatedAt = 100L)
            val moved1 = base1.copy(deadline = D1, updatedAt = 200L)
            val adv1 = moved1.copy(deadline = D2, updatedAt = 210L)
            val ev1 = credit(base1, "${base1.id}:$D1", D1, 210L, categoryId = "cat-big", categoryName = quotes)
            db.taskDao().insert(adv1)
            db.taskCompletionDao().insert(ev1)
            val linkedEdit1 = TaskEdit(TaskVersion(owner.ownerId, 1L, moved1.withLocalTimestamps(), base1.id), 2L, adv1.withLocalTimestamps(), completion = ev1.toCivil(), storedBase = moved1, storedMine = adv1, nextLifecycle = ev1.id, advanceFrom = D1)
            val headEdit1 = TaskEdit(TaskVersion(owner.ownerId, 1L, base1.withLocalTimestamps(), base1.id), 2L, moved1.withLocalTimestamps(), underReview = setOf(ConflictField.SCHEDULE), storedBase = base1, storedMine = moved1, nextLifecycle = base1.id, following = listOf(linkedEdit1))
            val (_, review1) = db.seedTaskReview(owner, base1.copy(deadline = D3, updatedAt = 250L).toTaskRecord(lifecycleId = base1.id), headEdit1)
            assertDecideTooLargeRollsBack(db, owner, repo, review1)

            // 2) Already-synced recurring credit rejects oversized schedule-only advance.
            val base2 = testTask(id = "task-synced-credit-oversized", title = "Recurring", content = "a".repeat(1_039_600), categoryId = "inbox", deadline = D0, recurrenceType = RecurrenceType.DAILY, recurrenceInterval = 1, createdAt = 100L, updatedAt = 100L)
            val moved2 = base2.copy(deadline = D1, updatedAt = 200L)
            val adv2 = moved2.copy(deadline = D2, durationReminders = (1..200).joinToString(","), updatedAt = 210L)
            val ev2 = credit(base2, "${base2.id}:$D1", D1, 210L, isSynced = true)
            db.taskDao().insert(adv2)
            db.seedSyncedCredit(owner, ev2, pocketBase = true)
            val creditEdit2 = TaskEdit(TaskVersion(owner.ownerId, 1L, moved2.withLocalTimestamps(), base2.id), 2L, adv2.withLocalTimestamps(), completion = ev2.toCivil(), storedBase = moved2, storedMine = adv2, nextLifecycle = ev2.id, advanceFrom = D1)
            val headEdit2 = TaskEdit(TaskVersion(owner.ownerId, 1L, base2.withLocalTimestamps(), base2.id), 2L, moved2.withLocalTimestamps(), underReview = setOf(ConflictField.SCHEDULE), storedBase = base2, storedMine = moved2, nextLifecycle = base2.id, following = listOf(creditEdit2))
            val (_, review2) = db.seedTaskReview(owner, base2.copy(deadline = D3, updatedAt = 250L).toTaskRecord(lifecycleId = base2.id), headEdit2)
            assertDecideTooLargeRollsBack(db, owner, repo, review2)

            // 3) Reopened DONE task with two-step queued completions projects D1 outcome and rejects oversized D2 history.
            val baseDone = testTask(id = "task-two-step-oversized", title = quotes, categoryId = "inbox", deadline = D0, status = TaskStatus.DONE, createdAt = 100L, updatedAt = 100L).copy(completedAt = 1_779_900_000_000L)
            val reopenLc = "reopen-lc-two-step"
            val reopened = baseDone.copy(status = TaskStatus.TODO, completedAt = null, deadline = D1, recurrenceType = RecurrenceType.DAILY, recurrenceInterval = 1, updatedAt = 200L)
            val afterD1 = reopened.copy(deadline = D2, updatedAt = 210L)
            val bigCatStep = afterD1.copy(categoryId = "cat-big", updatedAt = 220L)
            val afterD2 = bigCatStep.copy(deadline = D3, updatedAt = 230L)
            val evD1 = credit(baseDone, "${baseDone.id}:$D1", D1, 210L)
            val evD2 = credit(baseDone, "${baseDone.id}:$D2", D2, 230L, categoryId = "cat-big", categoryName = quotes)
            db.taskDao().insert(afterD2)
            db.taskCompletionDao().insert(evD1)
            db.taskCompletionDao().insert(evD2)
            val eD1 = TaskEdit(TaskVersion(owner.ownerId, 1L, reopened.withLocalTimestamps(), reopenLc), 2L, afterD1.withLocalTimestamps(), completion = evD1.toCivil(), storedBase = reopened, storedMine = afterD1, nextLifecycle = evD1.id, advanceFrom = D1)
            val eCat = TaskEdit(TaskVersion(owner.ownerId, 1L, afterD1.withLocalTimestamps(), evD1.id), 2L, bigCatStep.withLocalTimestamps(), storedBase = afterD1, storedMine = bigCatStep, nextLifecycle = evD1.id)
            val eD2 = TaskEdit(TaskVersion(owner.ownerId, 1L, bigCatStep.withLocalTimestamps(), evD1.id), 2L, afterD2.withLocalTimestamps(), completion = evD2.toCivil(), storedBase = bigCatStep, storedMine = afterD2, nextLifecycle = evD2.id, advanceFrom = D2)
            val reopenEdit = TaskEdit(TaskVersion(owner.ownerId, 1L, baseDone.withLocalTimestamps(), baseDone.id), 2L, reopened.withLocalTimestamps(), underReview = setOf(ConflictField.SCHEDULE), storedBase = baseDone, storedMine = reopened, nextLifecycle = reopenLc, following = listOf(eD1, eCat, eD2))
            val (_, review3) = db.seedTaskReview(owner, baseDone.copy(deadline = D4, updatedAt = 250L).toTaskRecord(lifecycleId = baseDone.id), reopenEdit)
            assertEquals(afterD1.withLocalTimestamps().deadline, review3.conflict.mine.deadline)
            assertEquals(evD1.toCivil().occurrenceAt, review3.conflict.pendingOccurrence)
            assertDecideTooLargeRollsBack(db, owner, repo, review3)
        }
    }

    @Test
    fun prepareScheduleAndSyncedCreditLifecycleAliasesPreflightFollowingOversizedCompletions() = runTest {
        withJournalDb(pocketBase = true, epoch = 14L) { db, owner, repo ->
            val bigTitle = "\"".repeat(300_000)
            val bigCategory = "\"".repeat(300_000)
            val bigUtf8Cat = "界".repeat(347_000)
            db.categoryDao().insert(Category(id = "inbox", name = "Inbox"))
            db.categoryDao().insert(Category(id = "cat-big", name = bigCategory))
            db.categoryDao().insert(Category(id = "cat-utf8", name = bigUtf8Cat))

            // 1) PREPARE_SCHEDULE followed by reopen + oversized recurring completion.
            val b1 = testTask(id = "task-prep-sched-chain", title = bigTitle, categoryId = "inbox", deadline = D0, status = TaskStatus.TODO, createdAt = 100L, updatedAt = 100L)
            val done1 = b1.copy(status = TaskStatus.DONE, completedAt = 200L, updatedAt = 200L)
            val ev1 = credit(b1, "ev-ord-1", null, 200L)
            val reopen1 = done1.copy(status = TaskStatus.TODO, completedAt = null, categoryId = "cat-big", deadline = D1, recurrenceType = RecurrenceType.DAILY, recurrenceInterval = 1, updatedAt = 210L)
            val afterD1 = reopen1.copy(deadline = D2, updatedAt = 220L)
            val evBig = credit(b1, "${b1.id}:$D1", D1, 220L, categoryId = "cat-big", categoryName = bigCategory)
            db.taskDao().insert(afterD1)
            db.taskCompletionDao().insert(ev1)
            db.taskCompletionDao().insert(evBig)
            val reopenLc = "reopen-after-ord"
            val headOrd = TaskEdit(
                TaskVersion(owner.ownerId, 1L, b1.withLocalTimestamps(), b1.id), 2L, done1.withLocalTimestamps(),
                completion = ev1.toCivil(), underReview = setOf(ConflictField.SCHEDULE), storedBase = b1, storedMine = done1, nextLifecycle = ev1.id,
                following = listOf(
                    TaskEdit(TaskVersion(owner.ownerId, 1L, done1.withLocalTimestamps(), ev1.id), 2L, reopen1.withLocalTimestamps(), storedBase = done1, storedMine = reopen1, nextLifecycle = reopenLc),
                    TaskEdit(TaskVersion(owner.ownerId, 1L, reopen1.withLocalTimestamps(), reopenLc), 2L, afterD1.withLocalTimestamps(), completion = evBig.toCivil(), storedBase = reopen1, storedMine = afterD1, nextLifecycle = evBig.id, advanceFrom = D1),
                ),
            )
            val (_, r1) = db.seedTaskReview(owner, b1.copy(recurrenceType = RecurrenceType.DAILY, recurrenceInterval = 1, deadline = D3, updatedAt = 250L).toTaskRecord(lifecycleId = b1.id), headOrd)
            assertDecideTooLargeRollsBack(db, owner, repo, r1)

            // 2) Synced D1 credit inside following, aliased to oversized D2.
            val b2 = testTask(id = "task-synced-alias-d2", title = bigTitle, categoryId = "inbox", deadline = D0, recurrenceType = RecurrenceType.DAILY, recurrenceInterval = 1, createdAt = 100L, updatedAt = 100L)
            val moved2 = b2.copy(deadline = D1, updatedAt = 200L)
            val afterS1 = moved2.copy(deadline = D2, updatedAt = 210L)
            val bigCat2 = afterS1.copy(categoryId = "cat-big", updatedAt = 215L)
            val afterS2 = bigCat2.copy(deadline = D3, updatedAt = 220L)
            val sD1 = credit(b2, "${b2.id}:$D1", D1, 210L, isSynced = true)
            val uD2 = credit(b2, "${b2.id}:$D2", D2, 220L, categoryId = "cat-big", categoryName = bigCategory)
            db.taskDao().insert(afterS2)
            db.seedSyncedCredit(owner, sD1, pocketBase = true)
            db.taskCompletionDao().insert(uD2)
            val head2 = TaskEdit(
                TaskVersion(owner.ownerId, 1L, b2.withLocalTimestamps(), b2.id), 2L, moved2.withLocalTimestamps(),
                underReview = setOf(ConflictField.SCHEDULE), storedBase = b2, storedMine = moved2, nextLifecycle = b2.id,
                following = listOf(
                    TaskEdit(TaskVersion(owner.ownerId, 1L, moved2.withLocalTimestamps(), b2.id), 2L, afterS1.withLocalTimestamps(), completion = sD1.toCivil(), storedBase = moved2, storedMine = afterS1, nextLifecycle = sD1.id, advanceFrom = D1),
                    TaskEdit(TaskVersion(owner.ownerId, 1L, afterS1.withLocalTimestamps(), sD1.id), 2L, bigCat2.withLocalTimestamps(), storedBase = afterS1, storedMine = bigCat2, nextLifecycle = sD1.id),
                    TaskEdit(TaskVersion(owner.ownerId, 1L, bigCat2.withLocalTimestamps(), sD1.id), 2L, afterS2.withLocalTimestamps(), completion = uD2.toCivil(), storedBase = bigCat2, storedMine = afterS2, nextLifecycle = uD2.id, advanceFrom = D2),
                ),
            )
            val (_, r2) = db.seedTaskReview(owner, b2.copy(deadline = D4, updatedAt = 250L).toTaskRecord(lifecycleId = b2.id), head2)
            assertDecideTooLargeRollsBack(db, owner, repo, r2)

            // 3) Synced D1 credit at the FRONT edit, aliased to oversized D2 in following.
            val b3 = testTask(id = "task-front-synced-credit", title = "Front Credit", categoryId = "inbox", deadline = D1, recurrenceType = RecurrenceType.DAILY, recurrenceInterval = 1, createdAt = 100L, updatedAt = 100L)
            val fAfter1 = b3.copy(deadline = D2, updatedAt = 200L)
            val fAfter2 = fAfter1.copy(deadline = D3, categoryId = "cat-utf8", updatedAt = 210L)
            val fD1 = credit(b3, "${b3.id}:$D1", D1, 200L, isSynced = true)
            val fD2 = credit(b3, "${b3.id}:$D2", D2, 210L, categoryId = "cat-utf8", categoryName = bigUtf8Cat)
            db.taskDao().insert(fAfter2)
            db.seedSyncedCredit(owner, fD1, pocketBase = true)
            db.taskCompletionDao().insert(fD2)
            val front3 = TaskEdit(
                TaskVersion(owner.ownerId, 1L, b3.withLocalTimestamps(), b3.id), 2L, fAfter1.withLocalTimestamps(),
                completion = fD1.toCivil(), underReview = setOf(ConflictField.SCHEDULE), storedBase = b3, storedMine = fAfter1, nextLifecycle = fD1.id, advanceFrom = D1,
                following = listOf(
                    TaskEdit(TaskVersion(owner.ownerId, 1L, fAfter1.withLocalTimestamps(), fD1.id), 2L, fAfter2.withLocalTimestamps(), completion = fD2.toCivil(), storedBase = fAfter1, storedMine = fAfter2, nextLifecycle = fD2.id, advanceFrom = D2),
                ),
            )
            val (_, r3) = db.seedTaskReview(owner, b3.copy(durationReminders = "[15]", updatedAt = 250L).toTaskRecord(lifecycleId = b3.id), front3)
            assertDecideTooLargeRollsBack(db, owner, repo, r3)
        }
    }

    @Test
    fun settledCategoryChoicePropagatesToMatchingLaterCompletionsAndAcknowledgesWithoutWrite() = runTest {
        // 1) Propagation past earlier historical category A to later matching completion C -> B.
        withJournalDb(pocketBase = true, epoch = 15L) { db, owner, _ ->
            db.categoryDao().insert(Category(id = "cat-a", name = "Cat A"))
            db.categoryDao().insert(Category(id = "cat-b", name = "Cat B"))
            db.categoryDao().insert(Category(id = "cat-c", name = "Cat C"))

            val b1 = testTask(id = "task-label-propagate", title = "Label Task", categoryId = "cat-a", deadline = D0, recurrenceType = RecurrenceType.DAILY, recurrenceInterval = 1, createdAt = 100L, updatedAt = 100L)
            val movedC = b1.copy(deadline = D1, categoryId = "cat-c", updatedAt = 200L)
            val d1InA = b1.copy(deadline = D2, categoryId = "cat-a", updatedAt = 210L)
            val d2InC = b1.copy(deadline = D3, categoryId = "cat-c", updatedAt = 220L)
            val evD1 = credit(b1, "${b1.id}:$D1", D1, 210L, categoryId = "cat-a", categoryName = "Cat A")
            val evD2 = credit(b1, "${b1.id}:$D2", D2, 220L, categoryId = "cat-c", categoryName = "Cat C")
            db.taskDao().insert(d2InC)
            db.taskCompletionDao().insert(evD1)
            db.taskCompletionDao().insert(evD2)
            val head1 = TaskEdit(
                TaskVersion(owner.ownerId, 1L, b1.withLocalTimestamps(), b1.id), 2L, movedC.withLocalTimestamps(),
                underReview = setOf(ConflictField.CATEGORY), storedBase = b1, storedMine = movedC, nextLifecycle = b1.id,
                following = listOf(
                    TaskEdit(TaskVersion(owner.ownerId, 1L, b1.copy(deadline = D1).withLocalTimestamps(), b1.id), 2L, d1InA.withLocalTimestamps(), completion = evD1.toCivil(), storedBase = b1.copy(deadline = D1), storedMine = d1InA, nextLifecycle = evD1.id, advanceFrom = D1),
                    TaskEdit(TaskVersion(owner.ownerId, 1L, d1InA.withLocalTimestamps(), evD1.id), 2L, d2InC.withLocalTimestamps(), completion = evD2.toCivil(), storedBase = d1InA, storedMine = d2InC, nextLifecycle = evD2.id, advanceFrom = D2),
                ),
            )
            val (state1, _) = db.seedTaskReview(owner, b1.copy(categoryId = "cat-b", updatedAt = 250L).toTaskRecord(lifecycleId = b1.id), head1, pocketBase = true, choices = mapOf(ConflictField.CATEGORY to ConflictChoice.SYNCED))
            val prop1 = TaskSyncJournal(db).proposal(state1, preflightFutureSteps = true)
            assertEquals("cat-a", prop1.result.edit.following[0].completion?.categoryId)
            assertEquals("Cat A", prop1.result.edit.following[0].completion?.categoryName)
            assertEquals("cat-b", prop1.result.edit.following[1].completion?.categoryId)
            assertEquals("Cat B", prop1.result.edit.following[1].completion?.categoryName)
        }

        // 2) End-to-end no-write acknowledgement through TaskSyncAdapter when category B was renamed.
        withJournalDb(pocketBase = false, epoch = 19L) { db, owner, _ ->
            db.categoryDao().insert(Category(id = "cat-a", name = "Cat A"))
            db.categoryDao().insert(Category(id = "cat-b", name = "Cat B Renamed"))
            db.categoryDao().insert(Category(id = "cat-c", name = "Cat C"))

            val b2 = testTask(id = "task-nowrite-label", title = "No-Write Label Task", categoryId = "cat-a", deadline = D1, recurrenceType = RecurrenceType.DAILY, recurrenceInterval = 1, createdAt = 100L, updatedAt = 100L)
            val mine2 = b2.copy(categoryId = "cat-c", deadline = D2, updatedAt = 200L)
            val ev2 = credit(b2, "${b2.id}:$D1", D1, 200L, categoryId = "cat-c", categoryName = "Cat C")
            db.taskDao().insert(mine2)
            db.taskCompletionDao().insert(ev2)
            val remote2 = b2.copy(categoryId = "cat-b", durationReminders = "[30]", updatedAt = 250L).toTaskRecord(lifecycleId = b2.id)
            val edit2 = TaskEdit(
                TaskVersion(owner.ownerId, 1L, b2.withLocalTimestamps(), b2.id), 2L, mine2.withLocalTimestamps(),
                completion = ev2.toCivil().copy(categoryId = "cat-b", categoryName = "Cat B Old"),
                underReview = setOf(ConflictField.CATEGORY, ConflictField.SCHEDULE),
                storedBase = b2, storedMine = mine2, nextLifecycle = ev2.id, advanceFrom = D1,
            )
            val (state2, _) = db.seedTaskReview(owner, remote2, edit2, revision = 2L, pocketBase = false, choices = mapOf(ConflictField.CATEGORY to ConflictChoice.SYNCED))
            val pre = TaskSyncJournal(db).proposal(state2, preflightFutureSteps = true)
            assertFalse(pre.needsWrite)
            assertEquals("Cat B Renamed", pre.result.edit.completion?.categoryName)

            var commits = 0
            var docJson = ""
            firebaseTestClient { request ->
                val path = request.url.encodedPath
                when {
                    path.endsWith(":commit") -> { commits++; error("No-write acknowledgement must not commit") }
                    path.endsWith("/tasks/${b2.id}") -> respond(docJson)
                    else -> error("Unexpected request: $path")
                }
            }.use { client ->
                val pass = SyncPassContext(client.testSession(epoch = owner.epoch), owner)
                docJson = pass.document("tasks", remote2.fields(TaskRecord.serializer()), 2L).toString()
                TaskSyncAdapter(db).push(pass)
            }
            assertEquals(0, commits)
            val after2 = assertNotNull(db.syncStateDao().record(owner, "tasks", b2.id))
            assertNull(after2.uncertainOperationId)
            assertEquals("Cat B Renamed", after2.taskEdit()?.completion?.categoryName)
            assertEquals(setOf(ConflictField.SCHEDULE), assertNotNull(db.syncStateDao().conflicts(owner, b2.id).singleOrNull()?.review()).conflict.fields)
        }
    }

    @Test
    fun confirmedImmutableCreditInvalidatesLinkedAndFrontSeriesReviewsAcrossPullAndPush() = runTest {
        withJournalDb(pocketBase = false, epoch = 20L) { db, owner, repo ->
            db.categoryDao().insert(Category(id = "inbox", name = "Inbox"))

            // 1) Reopened task with linked DONE series completion invalidated by confirmed credit.
            val doneBase = testTask(id = "task-stale-linked-done", title = "Series Task", categoryId = "inbox", deadline = D0, status = TaskStatus.DONE, createdAt = 100L, updatedAt = 100L).copy(completedAt = 1_779_900_000_000L)
            val reopenLc = "reopen-lc-stale-done"
            val reopened = doneBase.copy(status = TaskStatus.TODO, completedAt = null, deadline = D1, recurrenceType = RecurrenceType.DAILY, recurrenceInterval = 1, updatedAt = 200L)
            val ended1 = reopened.copy(status = TaskStatus.DONE, completedAt = 210L, recurrenceType = RecurrenceType.NONE, recurrenceInterval = 0, updatedAt = 210L)
            val ev1 = credit(doneBase, "${doneBase.id}:$D1", D1, 210L)
            db.taskDao().insert(ended1)
            db.taskCompletionDao().insert(ev1)
            val reopenEdit = TaskEdit(
                TaskVersion(owner.ownerId, 1L, doneBase.withLocalTimestamps(), doneBase.id), 2L, reopened.withLocalTimestamps(),
                underReview = setOf(ConflictField.SCHEDULE), storedBase = doneBase, storedMine = reopened, nextLifecycle = reopenLc,
                following = listOf(TaskEdit(TaskVersion(owner.ownerId, 1L, reopened.withLocalTimestamps(), reopenLc), 2L, ended1.withLocalTimestamps(), completion = ev1.toCivil(), storedBase = reopened, storedMine = ended1, nextLifecycle = ev1.id)),
            )
            val (_, staleLinkedReview) = db.seedTaskReview(owner, doneBase.copy(deadline = D3, updatedAt = 250L).toTaskRecord(lifecycleId = doneBase.id), reopenEdit, pocketBase = false)
            assertEquals(TaskStatus.DONE, staleLinkedReview.conflict.mine.status)

            db.taskCompletionDao().upsert(ev1.copy(isSynced = true))
            db.recordTransaction { TaskSyncJournal(db).refreshLinkedReviewOnConfirmedCredit(owner, doneBase.id, ev1.toTaskCompletionRecord()) }
            assertFalse(repo.decide(staleLinkedReview, ConflictDecision(staleLinkedReview.conflict, ConflictField.SCHEDULE, ConflictChoice.MINE)))
            val refreshedLinked = assertNotNull(db.syncStateDao().conflicts(owner, doneBase.id).singleOrNull()?.review())
            assertEquals(TaskStatus.TODO, refreshedLinked.conflict.mine.status)
            assertNull(refreshedLinked.conflict.pendingOccurrence)

            // 2) Direct front CompleteSeries review rejected directly, cleared by fresh pull, cleared on acceptCredit() + competing reminder, and reconciled on push.
            val frontBase = testTask(id = "task-front-complete-series", title = "Direct Series", categoryId = "inbox", deadline = D1, recurrenceType = RecurrenceType.DAILY, recurrenceInterval = 1, createdAt = 100L, updatedAt = 100L)
            val ended2 = frontBase.copy(status = TaskStatus.DONE, completedAt = 210L, recurrenceType = RecurrenceType.NONE, recurrenceInterval = 0, updatedAt = 210L)
            val ev2 = credit(frontBase, "${frontBase.id}:$D1", D1, 210L)
            db.taskDao().insert(ended2)
            db.taskCompletionDao().insert(ev2)
            val remoteRem = frontBase.copy(durationReminders = "[10]", updatedAt = 250L).toTaskRecord(lifecycleId = frontBase.id)
            val frontEdit = TaskEdit(
                TaskVersion(owner.ownerId, 1L, frontBase.withLocalTimestamps(), frontBase.id), 2L, ended2.withLocalTimestamps(),
                completion = ev2.toCivil(), underReview = setOf(ConflictField.SCHEDULE), storedBase = frontBase, storedMine = ended2, nextLifecycle = ev2.id,
            )
            val (_, staleFrontReview) = db.seedTaskReview(owner, remoteRem, frontEdit, pocketBase = false)
            val confirmed2 = ev2.copy(isSynced = true)
            db.taskCompletionDao().upsert(confirmed2)
            assertFalse(repo.decide(staleFrontReview, ConflictDecision(staleFrontReview.conflict, ConflictField.SCHEDULE, ConflictChoice.MINE)))

            // Fresh pull clears stale DONE review.
            db.taskCompletionDao().upsert(ev2)
            var page = ""
            firebaseTestClient { request ->
                if (request.url.encodedPath.endsWith(":runQuery")) respond(page) else error("Unexpected: ${request.url.encodedPath}")
            }.use { client ->
                val pass = SyncPassContext(client.testSession(epoch = owner.epoch), owner)
                val doc = pass.document("task_completions", confirmed2.toTaskCompletionRecord().fields(TaskCompletionRecord.serializer()), 1L)
                page = """[{"document":$doc,"readTime":"2026-04-01T00:00:00Z"}]"""
                TaskCompletionSyncAdapter(db).pull(pass)
            }
            assertTrue(db.syncStateDao().conflicts(owner, frontBase.id).isEmpty())
            assertEquals(TaskStatus.TODO, db.taskDao().getTaskById(frontBase.id)?.status)

            // acceptCredit() + competing reminder edit immediately supersedes without creating a stale DONE review,
            // and a pre-existing stale review alongside acknowledged history is removed on push.
            val b3 = frontBase.copy(id = "task-ack-credit-reconcile")
            val ended3 = ended2.copy(id = b3.id)
            val ev3 = credit(b3, "${b3.id}:$D1", D1, 210L)
            val confirmed3Rec = ev3.copy(isSynced = true).toTaskCompletionRecord()
            db.taskDao().insert(ended3)
            db.taskCompletionDao().insert(ev3)
            val frontEdit3 = TaskEdit(TaskVersion(owner.ownerId, 1L, b3.withLocalTimestamps(), b3.id), 2L, ended3.withLocalTimestamps(), completion = ev3.toCivil(), storedBase = b3, storedMine = ended3, nextLifecycle = ev3.id)
            val attempt3 = RecordSyncState(owner, "tasks", b3.id, 1L, syncRecordJson.encodeToString(b3.toTaskRecord(lifecycleId = b3.id), pocketBase = false), generation = 2L).withEdit(frontEdit3).attempt()
            assertTrue(db.syncStateDao().replaceRecord(null, attempt3))
            db.recordTransaction {
                val journal = TaskSyncJournal(db)
                journal.acceptCredit(attempt3, journal.proposal(attempt3), confirmed3Rec)
            }
            val competing3 = b3.copy(durationReminders = "[20]", updatedAt = 300L).toTaskRecord(lifecycleId = b3.id)
            var pullPage = ""
            firebaseTestClient { request ->
                if (request.url.encodedPath.endsWith(":runQuery")) respond(pullPage) else error("Unexpected: ${request.url.encodedPath}")
            }.use { client ->
                val pass = SyncPassContext(client.testSession(epoch = owner.epoch), owner)
                pullPage = """[{"document":${pass.document("tasks", competing3.fields(TaskRecord.serializer()), 2L)},"readTime":"2026-04-01T00:00:00Z"}]"""
                TaskSyncAdapter(db).pull(pass)
            }
            assertTrue(db.syncStateDao().conflicts(owner, b3.id).isEmpty())
            assertEquals("[20]", db.taskDao().getTaskById(b3.id)?.durationReminders)

            val staleEdit3 = frontEdit3.copy(underReview = setOf(ConflictField.SCHEDULE))
            val staleState3 = RecordSyncState(owner, "tasks", b3.id, 2L, syncRecordJson.encodeToString(competing3, pocketBase = false), generation = 3L).withEdit(staleEdit3)
            assertTrue(db.syncStateDao().replaceRecord(db.syncStateDao().record(owner, "tasks", b3.id), staleState3))
            db.taskDao().upsert(ended3.copy(isSynced = false))
            assertTrue(db.syncStateDao().replaceConflict(null, TaskReview(owner, assertNotNull(staleEdit3.merge(competing3.version(owner, 2L)).conflict)).row()))
            firebaseTestClient { request ->
                if (request.url.encodedPath.endsWith(":runQuery")) respond(pullPage) else error("Unexpected: ${request.url.encodedPath}")
            }.use { client ->
                val pass = SyncPassContext(client.testSession(epoch = owner.epoch), owner)
                pullPage = """[{"document":${pass.document("task_completions", confirmed3Rec.fields(TaskCompletionRecord.serializer()), 1L)},"readTime":"2026-04-01T00:00:00Z"}]"""
                TaskCompletionSyncAdapter(db).pull(pass)
                TaskSyncAdapter(db).push(pass)
            }
            assertTrue(db.syncStateDao().conflicts(owner, b3.id).isEmpty())
            assertEquals(TaskStatus.TODO, db.taskDao().getTaskById(b3.id)?.status)
            assertNull(db.syncStateDao().record(owner, "tasks", b3.id)?.taskEdit())
        }
    }

    @Test
    fun timeZoneChangePreservesFrontCreditPreflightNoWriteAcknowledgementAndUncertainPrepareSchedule() = runTest {
        val originalTimeZone = TimeZone.getDefault()
        try {
            // 1) Changed-zone front-credit preflight (UTC -> America/Chicago).
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            withJournalDb(pocketBase = true, epoch = 21L) { db, owner, repo ->
                val bigCat = "界".repeat(347_000)
                db.categoryDao().insert(Category(id = "inbox", name = "Inbox"))
                db.categoryDao().insert(Category(id = "big-cat", name = bigCat))
                val base = testTask(id = "task-tz-front-credit", title = "TZ Front Credit", categoryId = "inbox", deadline = D1, recurrenceType = RecurrenceType.DAILY, recurrenceInterval = 1, createdAt = 100L, updatedAt = 100L)
                val after1 = base.copy(deadline = D2, updatedAt = 200L)
                val after2 = after1.copy(deadline = D3, categoryId = "big-cat", updatedAt = 210L)
                val sD1 = credit(base, "${base.id}:$D1", D1, 200L, isSynced = true)
                val uD2 = credit(base, "${base.id}:$D2", D2, 210L, categoryId = "big-cat", categoryName = bigCat)
                db.taskDao().insert(after2)
                db.seedSyncedCredit(owner, sD1, pocketBase = true)
                db.taskCompletionDao().insert(uD2)
                val front = TaskEdit(
                    TaskVersion(owner.ownerId, 1L, base.withLocalTimestamps(), base.id), 2L, after1.withLocalTimestamps(),
                    completion = sD1.toCivil(), underReview = setOf(ConflictField.SCHEDULE), storedBase = base, storedMine = after1, nextLifecycle = sD1.id, advanceFrom = D1,
                    following = listOf(TaskEdit(TaskVersion(owner.ownerId, 1L, after1.withLocalTimestamps(), sD1.id), 2L, after2.withLocalTimestamps(), completion = uD2.toCivil(), storedBase = after1, storedMine = after2, nextLifecycle = uD2.id, advanceFrom = D2)),
                )
                val (_, review) = db.seedTaskReview(owner, base.copy(durationReminders = "[15]", updatedAt = 250L).toTaskRecord(lifecycleId = base.id), front)

                TimeZone.setDefault(TimeZone.getTimeZone("America/Chicago"))
                assertDecideTooLargeRollsBack(db, owner, repo, review)
            }

            // 2) Changed-zone no-write category acknowledgement (UTC -> America/Chicago).
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            withJournalDb(pocketBase = false, epoch = 22L) { db, owner, _ ->
                db.categoryDao().insert(Category(id = "cat-a", name = "Cat A"))
                db.categoryDao().insert(Category(id = "cat-b", name = "Cat B Renamed"))
                db.categoryDao().insert(Category(id = "cat-c", name = "Cat C"))
                val base = testTask(id = "task-tz-nowrite", title = "TZ NoWrite", categoryId = "cat-a", deadline = D1, recurrenceType = RecurrenceType.DAILY, recurrenceInterval = 1, createdAt = 100L, updatedAt = 100L)
                val mine = base.copy(categoryId = "cat-c", deadline = D2, updatedAt = 200L)
                val ev = credit(base, "${base.id}:$D1", D1, 200L, categoryId = "cat-c", categoryName = "Cat C")
                db.taskDao().insert(mine)
                db.taskCompletionDao().insert(ev)
                val remote = base.copy(categoryId = "cat-b", durationReminders = "[30]", updatedAt = 250L).toTaskRecord(lifecycleId = base.id)
                val edit = TaskEdit(
                    TaskVersion(owner.ownerId, 1L, base.withLocalTimestamps(), base.id), 2L, mine.withLocalTimestamps(),
                    completion = ev.toCivil().copy(categoryId = "cat-b", categoryName = "Cat B Old"),
                    underReview = setOf(ConflictField.CATEGORY, ConflictField.SCHEDULE), storedBase = base, storedMine = mine, nextLifecycle = ev.id, advanceFrom = D1,
                )
                db.seedTaskReview(owner, remote, edit, revision = 2L, pocketBase = false, choices = mapOf(ConflictField.CATEGORY to ConflictChoice.SYNCED))

                TimeZone.setDefault(TimeZone.getTimeZone("America/Chicago"))
                var docJson = ""
                firebaseTestClient { request ->
                    if (request.url.encodedPath.endsWith("/tasks/${base.id}")) respond(docJson) else error("Unexpected: ${request.url.encodedPath}")
                }.use { client ->
                    val pass = SyncPassContext(client.testSession(epoch = owner.epoch), owner)
                    docJson = pass.document("tasks", remote.fields(TaskRecord.serializer()), 2L).toString()
                    TaskSyncAdapter(db).push(pass)
                }
                assertEquals(setOf(ConflictField.SCHEDULE), assertNotNull(db.syncStateDao().conflicts(owner, base.id).singleOrNull()?.review()).conflict.fields)
                assertEquals("Cat B Renamed", db.syncStateDao().record(owner, "tasks", base.id)?.taskEdit()?.completion?.categoryName)
            }

            // 3) Changed-zone uncertain PREPARE_SCHEDULE acknowledgement (UTC -> America/Chicago).
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            withJournalDb(pocketBase = false, epoch = 23L) { db, owner, _ ->
                db.categoryDao().insert(Category(id = "inbox", name = "Inbox"))
                val base = testTask(id = "task-tz-uncertain-prepare", title = "Uncertain Prepare", categoryId = "inbox", deadline = D1, status = TaskStatus.TODO, createdAt = 100L, updatedAt = 100L)
                val done = base.copy(status = TaskStatus.DONE, completedAt = 200L, updatedAt = 200L)
                val ev = credit(base, "event-ordinary-tz", null, 200L)
                db.taskDao().insert(done)
                db.taskCompletionDao().insert(ev)
                val remote = base.copy(recurrenceType = RecurrenceType.DAILY, recurrenceInterval = 1, updatedAt = 250L).toTaskRecord(lifecycleId = base.id)
                val edit = TaskEdit(
                    TaskVersion(owner.ownerId, 1L, base.withLocalTimestamps(), base.id), 2L, done.withLocalTimestamps(),
                    completion = ev.toCivil(), underReview = setOf(ConflictField.SCHEDULE), storedBase = base, storedMine = done, nextLifecycle = ev.id,
                )
                val (initialState, _) = db.seedTaskReview(owner, remote, edit, pocketBase = false, choices = mapOf(ConflictField.SCHEDULE to ConflictChoice.MINE))
                val sentInUtc = TaskSyncJournal(db).proposal(initialState)
                assertEquals(CompletionDisposition.PREPARE_SCHEDULE, sentInUtc.result.completion)
                assertEquals(RecurrenceType.NONE, sentInUtc.record.recurrenceType)
                val uncertain = initialState.attempt()
                val opId = assertNotNull(uncertain.uncertainOperationId)
                assertTrue(db.syncStateDao().replaceRecord(initialState, uncertain))

                TimeZone.setDefault(TimeZone.getTimeZone("America/Chicago"))
                var pullPage = ""
                firebaseTestClient { request ->
                    if (request.url.encodedPath.endsWith(":runQuery")) respond(pullPage) else error("Unexpected: ${request.url.encodedPath}")
                }.use { client ->
                    val pass = SyncPassContext(client.testSession(epoch = owner.epoch), owner)
                    val doc = pass.document("tasks", sentInUtc.record.fields(TaskRecord.serializer()), revision = 2L, operation = opId)
                    pullPage = """[{"document":$doc,"readTime":"2026-04-01T00:00:00Z"}]"""
                    TaskSyncAdapter(db).pull(pass)
                }
                val ack = assertNotNull(db.syncStateDao().record(owner, "tasks", base.id))
                assertEquals(2L, ack.acknowledgedRevision)
                assertNull(ack.uncertainOperationId)
                assertTrue(db.syncStateDao().conflicts(owner, base.id).isEmpty())
            }
        } finally {
            TimeZone.setDefault(originalTimeZone)
        }
    }

    @Test
    fun repeatedHourScheduleChoicePreservesUtcDeadlineAndAcknowledgesUncertainWrite() = runTest {
        val originalTimeZone = TimeZone.getDefault()
        try {
            val t0530 = Instant.parse("2026-11-01T05:30:00Z").toEpochMilli()
            val t0630 = Instant.parse("2026-11-01T06:30:00Z").toEpochMilli()
            val t0730 = Instant.parse("2026-11-01T07:30:00Z").toEpochMilli()

            // Scenario 1: Unattempted MINE choice (06:30Z vs server 07:30Z) evaluated in America/Chicago
            // where both project to 01:30 must keep needsWrite=true and write 06:30Z!
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            withJournalDb(pocketBase = false, epoch = 25L) { db, owner, _ ->
                db.categoryDao().insert(Category(id = "inbox", name = "Inbox"))
                val base = testTask(id = "task-dst-unattempted", title = "DST Task", categoryId = "inbox", deadline = t0530, createdAt = 100L, updatedAt = 100L)
                val mine = base.copy(deadline = t0630, updatedAt = 200L)
                val remote = base.copy(deadline = t0730, updatedAt = 250L).toTaskRecord(lifecycleId = base.id)
                db.taskDao().insert(mine)
                val edit = TaskEdit(
                    TaskVersion(owner.ownerId, 1L, base.withLocalTimestamps(), base.id), 2L, mine.withLocalTimestamps(),
                    underReview = setOf(ConflictField.SCHEDULE), storedBase = base, storedMine = mine, nextLifecycle = base.id,
                )
                val (state, _) = db.seedTaskReview(owner, remote, edit, revision = 2L, pocketBase = false, choices = mapOf(ConflictField.SCHEDULE to ConflictChoice.MINE))

                TimeZone.setDefault(TimeZone.getTimeZone("America/Chicago"))
                val proposal = TaskSyncJournal(db).proposal(state, preflightFutureSteps = true)
                assertTrue(proposal.needsWrite)
                assertEquals(t0630, proposal.record.deadline)
            }

            // Scenario 2: Uncertain write committed 06:30Z in UTC, reply lost, pull arrives in America/Chicago ->
            // exact wire match succeeds, revision advances to 3, uncertainty clears, and 06:30Z persists.
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            withJournalDb(pocketBase = false, epoch = 26L) { db, owner, _ ->
                db.categoryDao().insert(Category(id = "inbox", name = "Inbox"))
                val base = testTask(id = "task-dst-uncertain", title = "DST Uncertain", categoryId = "inbox", deadline = t0530, createdAt = 100L, updatedAt = 100L)
                val mine = base.copy(deadline = t0630, updatedAt = 200L)
                val remote = base.copy(deadline = t0730, updatedAt = 250L).toTaskRecord(lifecycleId = base.id)
                db.taskDao().insert(mine)
                val edit = TaskEdit(
                    TaskVersion(owner.ownerId, 1L, base.withLocalTimestamps(), base.id), 2L, mine.withLocalTimestamps(),
                    underReview = setOf(ConflictField.SCHEDULE), storedBase = base, storedMine = mine, nextLifecycle = base.id,
                )
                val (state, _) = db.seedTaskReview(owner, remote, edit, revision = 2L, pocketBase = false, choices = mapOf(ConflictField.SCHEDULE to ConflictChoice.MINE))
                val sentInUtc = TaskSyncJournal(db).proposal(state)
                assertTrue(sentInUtc.needsWrite)
                assertEquals(t0630, sentInUtc.record.deadline)
                val uncertain = state.attempt()
                val opId = assertNotNull(uncertain.uncertainOperationId)
                assertTrue(db.syncStateDao().replaceRecord(state, uncertain))

                TimeZone.setDefault(TimeZone.getTimeZone("America/Chicago"))
                var pullPage = ""
                firebaseTestClient { request ->
                    if (request.url.encodedPath.endsWith(":runQuery")) respond(pullPage) else error("Unexpected: ${request.url.encodedPath}")
                }.use { client ->
                    val pass = SyncPassContext(client.testSession(epoch = owner.epoch), owner)
                    val doc = pass.document("tasks", sentInUtc.record.fields(TaskRecord.serializer()), revision = 3L, operation = opId)
                    pullPage = """[{"document":$doc,"readTime":"2026-11-01T08:00:00Z"}]"""
                    TaskSyncAdapter(db).pull(pass)
                }
                val ack = assertNotNull(db.syncStateDao().record(owner, "tasks", base.id))
                assertEquals(3L, ack.acknowledgedRevision)
                assertNull(ack.uncertainOperationId)
                assertEquals(t0630, db.taskDao().getTaskById(base.id)?.deadline)
            }
        } finally {
            TimeZone.setDefault(originalTimeZone)
        }
    }

    @Test
    fun timeZoneChangePreservesLinkedCompletionDecisionsThroughAdapterRegrouping() = runTest {
        val originalTimeZone = TimeZone.getDefault()
        try {
            for ((idx, choice) in listOf(ConflictChoice.MINE, ConflictChoice.SYNCED).withIndex()) {
                TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
                withJournalDb(pocketBase = false, epoch = 27L + idx) { db, owner, _ ->
                    db.categoryDao().insert(Category(id = "inbox", name = "Inbox"))
                    val base = testTask(id = "task-tz-linked-$choice", title = "Linked TZ", categoryId = "inbox", deadline = D1, recurrenceType = RecurrenceType.DAILY, recurrenceInterval = 1, createdAt = 100L, updatedAt = 100L)
                    val moved = base.copy(deadline = D2, updatedAt = 200L)
                    val afterD2 = moved.copy(deadline = D3, updatedAt = 210L)
                    val evD2 = credit(base, "${base.id}:$D2", D2, 210L)
                    db.taskDao().insert(afterD2)
                    db.taskCompletionDao().insert(evD2)
                    val linkedEdit = TaskEdit(TaskVersion(owner.ownerId, 1L, moved.withLocalTimestamps(), base.id), 2L, afterD2.withLocalTimestamps(), completion = evD2.toCivil(), storedBase = moved, storedMine = afterD2, nextLifecycle = evD2.id, advanceFrom = D2)
                    val headEdit = TaskEdit(TaskVersion(owner.ownerId, 1L, base.withLocalTimestamps(), base.id), 2L, moved.withLocalTimestamps(), underReview = setOf(ConflictField.SCHEDULE), storedBase = base, storedMine = moved, nextLifecycle = base.id, following = listOf(linkedEdit))
                    val remote = base.copy(durationReminders = "[15]", updatedAt = 250L).toTaskRecord(lifecycleId = base.id)
                    val (state, _) = db.seedTaskReview(owner, remote, headEdit, revision = 1L, pocketBase = false, choices = mapOf(ConflictField.SCHEDULE to choice))

                    // Switch to America/Chicago and execute the exact adapter sequence: regroupPending -> reconcile -> preparePush -> proposal!
                    TimeZone.setDefault(TimeZone.getTimeZone("America/Chicago"))
                    val journal = TaskSyncJournal(db)
                    val regrouped = db.recordTransaction {
                        val r = journal.regroupPending(state, assertNotNull(state.taskEdit()))
                        journal.reconcileConfirmedCreditReview(r)
                    }
                    val ready = journal.preparePush(regrouped, assertNotNull(regrouped.taskEdit()))
                    val proposal = journal.proposal(ready, preflightFutureSteps = true)

                    assertEquals(mapOf(ConflictField.SCHEDULE to choice), assertNotNull(db.syncStateDao().conflicts(owner, base.id).singleOrNull()?.review()).choices)
                    if (choice == ConflictChoice.MINE) {
                        assertTrue(proposal.needsWrite)
                        assertEquals(D2, proposal.record.deadline)
                    } else {
                        assertFalse(proposal.needsWrite)
                        assertEquals(CompletionDisposition.SUPERSEDED, proposal.result.completion)
                    }
                }
            }
        } finally {
            TimeZone.setDefault(originalTimeZone)
        }
    }

    @Test
    fun confirmedCreditReconciliationPreservesUnchangedIndependentTitleChoice() = runTest {
        for ((idx, titleChoice) in listOf(ConflictChoice.MINE, ConflictChoice.SYNCED).withIndex()) {
            withJournalDb(pocketBase = false, epoch = 30L + idx) { db, owner, _ ->
                db.categoryDao().insert(Category(id = "inbox", name = "Inbox"))
                val base = testTask(id = "task-credit-keep-title-$titleChoice", title = "Original", categoryId = "inbox", deadline = D1, recurrenceType = RecurrenceType.DAILY, recurrenceInterval = 1, createdAt = 100L, updatedAt = 100L)
                val mine = base.copy(title = "Local", status = TaskStatus.DONE, completedAt = 210L, recurrenceType = RecurrenceType.NONE, recurrenceInterval = 0, updatedAt = 210L)
                val ev = credit(base, "${base.id}:$D1", D1, 210L)
                val confirmedRec = ev.copy(isSynced = true).toTaskCompletionRecord()
                db.taskDao().insert(mine)
                db.taskCompletionDao().insert(ev)

                val remote = base.copy(title = "Remote", durationReminders = "[15]", updatedAt = 250L).toTaskRecord(lifecycleId = base.id)
                val frontEdit = TaskEdit(
                    TaskVersion(owner.ownerId, 1L, base.withLocalTimestamps(), base.id), 2L, mine.withLocalTimestamps(),
                    completion = ev.toCivil(), underReview = setOf(ConflictField.TITLE, ConflictField.SCHEDULE),
                    storedBase = base, storedMine = mine, nextLifecycle = ev.id,
                )
                val (state, _) = db.seedTaskReview(
                    owner, remote, frontEdit, revision = 2L, pocketBase = false,
                    choices = mapOf(ConflictField.TITLE to titleChoice, ConflictField.SCHEDULE to ConflictChoice.MINE),
                )
                val attempt = state.attempt()
                assertTrue(db.syncStateDao().replaceRecord(state, attempt))

                // acceptCredit() confirms immutable history, then reconcileConfirmedCreditReview() retires
                // obsolete SCHEDULE while preserving the unchanged independent TITLE choice!
                val reconciled = db.recordTransaction {
                    val journal = TaskSyncJournal(db)
                    journal.acceptCredit(attempt, journal.proposal(attempt), confirmedRec)
                    val afterCredit = assertNotNull(db.syncStateDao().record(owner, "tasks", base.id))
                    journal.reconcileConfirmedCreditReview(afterCredit)
                }
                val review = assertNotNull(db.syncStateDao().conflicts(owner, base.id).singleOrNull()?.review())
                assertEquals(setOf(ConflictField.TITLE), review.conflict.fields)
                assertEquals(mapOf(ConflictField.TITLE to titleChoice), review.choices)

                val proposal = TaskSyncJournal(db).proposal(reconciled, preflightFutureSteps = true)
                if (titleChoice == ConflictChoice.MINE) {
                    assertTrue(proposal.needsWrite)
                    assertEquals("Local", proposal.record.title)
                } else {
                    assertFalse(proposal.needsWrite)
                    assertEquals("Remote", proposal.record.title)
                }
                assertTrue(db.taskCompletionDao().findTaskCompletionByIdAnyState(ev.id)?.isSynced == true)
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun conflictReviewViewModelDisplaysReprojectedTimestampsAfterTimeZoneChange() = runTest {
        val originalTimeZone = TimeZone.getDefault()
        try {
            val t1500Z = Instant.parse("2026-07-01T15:00:00Z").toEpochMilli()
            val t1600Z = Instant.parse("2026-07-01T16:00:00Z").toEpochMilli()
            val t1700Z = Instant.parse("2026-07-01T17:00:00Z").toEpochMilli()

            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            withJournalDb(pocketBase = false, epoch = 35L) { db, owner, repo ->
                db.categoryDao().insert(Category(id = "inbox", name = "Inbox"))
                val base = testTask(id = "task-vm-tz-display", title = "TZ Display", categoryId = "inbox", deadline = t1500Z, createdAt = 100L, updatedAt = 100L)
                val mine = base.copy(deadline = t1600Z, updatedAt = 200L)
                val remote = base.copy(deadline = t1700Z, updatedAt = 250L).toTaskRecord(lifecycleId = base.id)
                db.taskDao().insert(mine)
                val edit = TaskEdit(
                    TaskVersion(owner.ownerId, 1L, base.withLocalTimestamps(), base.id), 2L, mine.withLocalTimestamps(),
                    underReview = setOf(ConflictField.SCHEDULE), storedBase = base, storedMine = mine, nextLifecycle = base.id,
                )
                val (_, storedReview) = db.seedTaskReview(owner, remote, edit, revision = 2L, pocketBase = false)

                // Switch to America/Chicago (UTC-5 in July: 15:00Z -> 10:00 AM, 16:00Z -> 11:00 AM, 17:00Z -> 12:00 PM).
                TimeZone.setDefault(TimeZone.getTimeZone("America/Chicago"))
                val dispatcher = UnconfinedTestDispatcher(testScheduler)
                val daySignal = LocalDaySignal()
                val vm = ConflictReviewViewModel(
                    owner = owner,
                    formatter = EnglishDateTimeFormatter,
                    observeConflicts = ObserveSyncConflictsUseCase(
                        repository = repo,
                        observeCategories = ObserveAllCategoriesUseCase(FakeCategoryRepository()),
                        observeNote = ObserveNoteByIdUseCase(FakeNoteRepository()),
                    ),
                    resolve = ResolveSyncConflictAction(repo),
                    recover = run {
                        val scheduler = NotificationScheduler()
                        val fakeTasks = FakeTaskRepository()
                        val fakeCountdowns = FakeCountdownRepository()
                        val taskRem = ScheduleTaskRemindersAction(scheduler, fakeTasks)
                        val countdownRem = ScheduleCountdownRemindersAction(scheduler, fakeCountdowns)
                        RecoverTaskAction(
                            repository = repo,
                            scheduleReminders = taskRem,
                            rebuildQueue = RebuildReminderQueueAction(fakeTasks, fakeCountdowns, taskRem, countdownRem, scheduler),
                            accountBoundaryExecutor = null,
                        )
                    },
                    daySignal = daySignal,
                    ioDispatcher = dispatcher,
                    projectionDispatcher = dispatcher,
                )
                val job = launch(dispatcher) { vm.observe() }
                try {
                    vm.state.first { it.items.size == 1 }
                    vm.onIntent(ConflictReviewIntent.Open)
                    val ready = vm.state.first { it.visibleFields.isNotEmpty() }
                    val scheduleField = ready.visibleFields.single { it.field == ConflictField.SCHEDULE }
                    assertTrue(scheduleField.original.first().text.endsWith("10:00 AM"), "Expected 10:00 AM, got ${scheduleField.original.first().text}")
                    assertTrue(scheduleField.mine.first().text.endsWith("11:00 AM"), "Expected 11:00 AM, got ${scheduleField.mine.first().text}")
                    assertTrue(scheduleField.synced.first().text.endsWith("12:00 PM"), "Expected 12:00 PM, got ${scheduleField.synced.first().text}")

                    // Live time-zone change while already open reprojects via daySignal.refresh().
                    TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
                    daySignal.refresh()
                    val refreshed = vm.state.first { s ->
                        s.visibleFields.singleOrNull { it.field == ConflictField.SCHEDULE }?.original?.firstOrNull()?.text?.endsWith("3:00 PM") == true
                    }
                    val utcSchedule = refreshed.visibleFields.single { it.field == ConflictField.SCHEDULE }
                    assertTrue(utcSchedule.mine.first().text.endsWith("4:00 PM"))
                    assertTrue(utcSchedule.synced.first().text.endsWith("5:00 PM"))
                    // Original serialized validation token remains intact and accepted by decide().
                    assertEquals(storedReview, assertNotNull(refreshed.selected).review)
                    assertTrue(repo.decide(storedReview, ConflictDecision(storedReview.conflict, ConflictField.SCHEDULE, ConflictChoice.MINE)))
                } finally {
                    job.cancelAndJoin()
                }
            }
        } finally {
            TimeZone.setDefault(originalTimeZone)
        }
    }

    @Test
    fun crossFoldUtcIntervalReconstructsAndAcknowledgesInAffectedTimeZone() = runTest {
        val originalTimeZone = TimeZone.getDefault()
        try {
            val t0530 = Instant.parse("2026-11-01T05:30:00Z").toEpochMilli()
            val t0650 = Instant.parse("2026-11-01T06:50:00Z").toEpochMilli()
            val t0710 = Instant.parse("2026-11-01T07:10:00Z").toEpochMilli()
            val t0730 = Instant.parse("2026-11-01T07:30:00Z").toEpochMilli()

            // 1) Unattempted MINE choice on 06:50Z..07:10Z (1:50 AM CDT..1:10 AM CST in Chicago).
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            withJournalDb(pocketBase = false, epoch = 36L) { db, owner, repo ->
                db.categoryDao().insert(Category(id = "inbox", name = "Inbox"))
                val base = testTask(id = "task-cross-fold-mine", title = "Cross Fold", categoryId = "inbox", deadline = t0530, createdAt = 100L, updatedAt = 100L)
                val mine = base.copy(deadline = t0650, endDeadline = t0710, updatedAt = 200L)
                val remote = base.copy(deadline = t0730, updatedAt = 250L).toTaskRecord(lifecycleId = base.id)
                db.taskDao().insert(mine)
                val edit = TaskEdit(
                    TaskVersion(owner.ownerId, 1L, base.withLocalTimestamps(), base.id), 2L, mine.withLocalTimestamps(),
                    underReview = setOf(ConflictField.SCHEDULE), storedBase = base, storedMine = mine, nextLifecycle = base.id,
                )
                val (state, review) = db.seedTaskReview(owner, remote, edit, revision = 2L, pocketBase = false)

                TimeZone.setDefault(TimeZone.getTimeZone("America/Chicago"))
                assertTrue(repo.decide(review, ConflictDecision(review.conflict, ConflictField.SCHEDULE, ConflictChoice.MINE)))
                val proposal = TaskSyncJournal(db).proposal(state, preflightFutureSteps = true)
                assertTrue(proposal.needsWrite)
                assertEquals(t0650, proposal.record.deadline)
                assertEquals(t0710, proposal.record.endDeadline)
            }

            // 2) Lost-response uncertain acknowledgement in America/Chicago on 06:50Z..07:10Z.
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            withJournalDb(pocketBase = false, epoch = 37L) { db, owner, _ ->
                db.categoryDao().insert(Category(id = "inbox", name = "Inbox"))
                val base = testTask(id = "task-cross-fold-ack", title = "Cross Fold Ack", categoryId = "inbox", deadline = t0530, createdAt = 100L, updatedAt = 100L)
                val mine = base.copy(deadline = t0650, endDeadline = t0710, updatedAt = 200L)
                val remote = base.copy(deadline = t0730, updatedAt = 250L).toTaskRecord(lifecycleId = base.id)
                db.taskDao().insert(mine)
                val edit = TaskEdit(
                    TaskVersion(owner.ownerId, 1L, base.withLocalTimestamps(), base.id), 2L, mine.withLocalTimestamps(),
                    underReview = setOf(ConflictField.SCHEDULE), storedBase = base, storedMine = mine, nextLifecycle = base.id,
                )
                val (state, _) = db.seedTaskReview(owner, remote, edit, revision = 2L, pocketBase = false, choices = mapOf(ConflictField.SCHEDULE to ConflictChoice.MINE))
                val sentInUtc = TaskSyncJournal(db).proposal(state)
                assertEquals(t0650, sentInUtc.record.deadline)
                assertEquals(t0710, sentInUtc.record.endDeadline)
                val uncertain = state.attempt()
                val opId = assertNotNull(uncertain.uncertainOperationId)
                assertTrue(db.syncStateDao().replaceRecord(state, uncertain))

                TimeZone.setDefault(TimeZone.getTimeZone("America/Chicago"))
                var pullPage = ""
                firebaseTestClient { request ->
                    if (request.url.encodedPath.endsWith(":runQuery")) respond(pullPage) else error("Unexpected: ${request.url.encodedPath}")
                }.use { client ->
                    val pass = SyncPassContext(client.testSession(epoch = owner.epoch), owner)
                    val doc = pass.document("tasks", sentInUtc.record.fields(TaskRecord.serializer()), revision = 3L, operation = opId)
                    pullPage = """[{"document":$doc,"readTime":"2026-11-01T08:00:00Z"}]"""
                    TaskSyncAdapter(db).pull(pass)
                }
                val ack = assertNotNull(db.syncStateDao().record(owner, "tasks", base.id))
                assertEquals(3L, ack.acknowledgedRevision)
                assertNull(ack.uncertainOperationId)
                assertEquals(t0650, db.taskDao().getTaskById(base.id)?.deadline)
                assertEquals(t0710, db.taskDao().getTaskById(base.id)?.endDeadline)
            }

            // 3) Unchanged cross-fold range accompanying an independent TITLE dispute in America/Chicago.
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            withJournalDb(pocketBase = false, epoch = 38L) { db, owner, repo ->
                db.categoryDao().insert(Category(id = "inbox", name = "Inbox"))
                val base = testTask(id = "task-cross-fold-title", title = "Original", categoryId = "inbox", deadline = t0650, endDeadline = t0710, createdAt = 100L, updatedAt = 100L)
                val mine = base.copy(title = "Local Title", updatedAt = 200L)
                val remote = base.copy(title = "Remote Title", updatedAt = 250L).toTaskRecord(lifecycleId = base.id)
                db.taskDao().insert(mine)
                val edit = TaskEdit(
                    TaskVersion(owner.ownerId, 1L, base.withLocalTimestamps(), base.id), 2L, mine.withLocalTimestamps(),
                    underReview = setOf(ConflictField.TITLE), storedBase = base, storedMine = mine, nextLifecycle = base.id,
                )
                val (state, review) = db.seedTaskReview(owner, remote, edit, revision = 2L, pocketBase = false)

                TimeZone.setDefault(TimeZone.getTimeZone("America/Chicago"))
                assertTrue(repo.decide(review, ConflictDecision(review.conflict, ConflictField.TITLE, ConflictChoice.MINE)))
                val proposal = TaskSyncJournal(db).proposal(state, preflightFutureSteps = true)
                assertTrue(proposal.needsWrite)
                assertEquals("Local Title", proposal.record.title)
                assertEquals(t0650, proposal.record.deadline)
                assertEquals(t0710, proposal.record.endDeadline)
            }
        } finally {
            TimeZone.setDefault(originalTimeZone)
        }
    }

    @Test
    fun openEditorPreservesOpeningUtcBaselineAcrossConcurrentRepeatedHourRemoteChange() = runTest {
        val originalTimeZone = TimeZone.getDefault()
        try {
            val t0630 = Instant.parse("2026-11-01T06:30:00Z").toEpochMilli()
            val t0730 = Instant.parse("2026-11-01T07:30:00Z").toEpochMilli()
            val t0830 = Instant.parse("2026-11-01T08:30:00Z").toEpochMilli()

            for ((idx, zoneId) in listOf("UTC", "America/Chicago").withIndex()) {
                TimeZone.setDefault(TimeZone.getTimeZone(zoneId))
                withJournalDb(pocketBase = false, epoch = 39L + idx) { db, owner, _ ->
                    db.categoryDao().insert(Category(id = "inbox", name = "Inbox"))
                    val initialUtc = testTask(id = "task-editor-fold-$idx", title = "Fold Editor", categoryId = "inbox", deadline = t0630, createdAt = 100L, updatedAt = 100L)
                    val remoteUtc = initialUtc.copy(deadline = t0730, updatedAt = 200L)
                    val submittedUtc = remoteUtc.copy(deadline = t0830, updatedAt = 300L)

                    val openingCivil = initialUtc.withLocalTimestamps()
                    val openingRange = StoredTaskRange(t0630, null)
                    val journal = TaskSyncJournal(db)

                    // Editor opens while local row is at 06:30Z and holds StoredTaskRange(06:30Z, null).
                    db.taskDao().insert(initialUtc)
                    val hold = journal.editorHold(owner, TaskEditorSnapshot(openingCivil, openingRange))
                    hold.acquire()
                    try {
                        // Remote concurrently updates deadline to 07:30Z and sync applies it locally.
                        db.taskDao().upsert(remoteUtc)
                        val remoteRec = remoteUtc.toTaskRecord(lifecycleId = initialUtc.id)
                        assertTrue(
                            db.syncStateDao().replaceRecord(
                                null,
                                RecordSyncState(owner, "tasks", initialUtc.id, 2L, syncRecordJson.encodeToString(remoteRec, pocketBase = false), generation = 1L),
                            ),
                        )

                        // User submits 08:30Z via editor: must detect concurrent 06:30Z -> 07:30Z change,
                        // retain 06:30Z as original baseline, enter SCHEDULE review, and NOT overwrite silently!
                        val builtForm = com.udnahc.opentasks.ui.screens.buildTaskFormDataForSave(
                            draft = com.udnahc.opentasks.data.model.TaskFormData(
                                title = openingCivil.title,
                                content = openingCivil.content,
                                openingTask = openingCivil,
                            ),
                            dateState = com.udnahc.opentasks.ui.screens.TaskEditorDateState(
                                deadline = submittedUtc.withLocalTimestamps().deadline,
                                endDeadline = null,
                                pendingStartHour = 0,
                                pendingStartMinute = 0,
                                pendingEndHour = 0,
                                pendingEndMinute = 0,
                            ),
                            status = openingCivil.status,
                            storedRange = openingRange,
                        )
                        assertTrue(builtForm is com.udnahc.opentasks.ui.screens.TaskFormBuildResult.Ready)
                        assertEquals(openingRange, builtForm.formData.openingRange)
                        db.recordTransaction {
                            journal.edit(owner, remoteUtc, submittedUtc, event = null, opening = openingCivil)
                        }
                        val state = assertNotNull(db.syncStateDao().record(owner, "tasks", initialUtc.id))
                        val edit = assertNotNull(state.taskEdit())
                        assertEquals(t0630, edit.storedBase?.deadline, "Zone $zoneId must retain 06:30Z baseline")
                        val reviews = db.syncStateDao().conflicts(owner, initialUtc.id)
                        assertEquals(1, reviews.size, "Zone $zoneId must produce a schedule review")
                        val proposal = journal.proposal(state)
                        assertFalse(proposal.needsWrite, "Zone $zoneId must not silently overwrite 07:30Z")
                        assertEquals(t0730, proposal.record.deadline)
                    } finally {
                        hold.release()
                    }
                }
            }
        } finally {
            TimeZone.setDefault(originalTimeZone)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun conflictReviewViewModelBlocksStaleDecisionOnFailedLiveRefreshAndRecoversOnRetry() = runTest {
        val originalTimeZone = TimeZone.getDefault()
        try {
            val t1500Z = Instant.parse("2026-07-01T15:00:00Z").toEpochMilli()
            val t1600Z = Instant.parse("2026-07-01T16:00:00Z").toEpochMilli()
            val t1700Z = Instant.parse("2026-07-01T17:00:00Z").toEpochMilli()

            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            withJournalDb(pocketBase = false, epoch = 41L) { db, owner, realRepo ->
                db.categoryDao().insert(Category(id = "inbox", name = "Inbox"))
                val base = testTask(id = "task-vm-fail-refresh", title = "Refresh Fail", categoryId = "inbox", deadline = t1500Z, createdAt = 100L, updatedAt = 100L)
                val mine = base.copy(deadline = t1600Z, updatedAt = 200L)
                val remote = base.copy(deadline = t1700Z, updatedAt = 250L).toTaskRecord(lifecycleId = base.id)
                db.taskDao().insert(mine)
                val edit = TaskEdit(
                    TaskVersion(owner.ownerId, 1L, base.withLocalTimestamps(), base.id), 2L, mine.withLocalTimestamps(),
                    underReview = setOf(ConflictField.SCHEDULE), storedBase = base, storedMine = mine, nextLifecycle = base.id,
                )
                val (_, storedReview) = db.seedTaskReview(owner, remote, edit, revision = 2L, pocketBase = false)

                var displayCalls = 0
                var failOnceOnLiveRefresh = false
                val recordedDecisions = mutableListOf<Pair<TaskReview, ConflictDecision>>()
                val flakyRepo = object : ConflictRepository by realRepo {
                    override suspend fun displayConflict(review: TaskReview): TaskConflict {
                        displayCalls++
                        if (failOnceOnLiveRefresh) {
                            failOnceOnLiveRefresh = false
                            throw IllegalStateException("Transient display read failure")
                        }
                        return realRepo.displayConflict(review)
                    }

                    override suspend fun displayReview(review: TaskReview): ConflictDisplay {
                        displayCalls++
                        if (failOnceOnLiveRefresh) {
                            failOnceOnLiveRefresh = false
                            throw IllegalStateException("Transient display read failure")
                        }
                        return realRepo.displayReview(review)
                    }

                    override suspend fun decide(expected: TaskReview, decision: ConflictDecision): Boolean {
                        recordedDecisions += expected to decision
                        return realRepo.decide(expected, decision)
                    }
                }

                val dispatcher = UnconfinedTestDispatcher(testScheduler)
                Dispatchers.setMain(dispatcher)
                val daySignal = LocalDaySignal()
                val vm = ConflictReviewViewModel(
                    owner = owner,
                    formatter = EnglishDateTimeFormatter,
                    observeConflicts = ObserveSyncConflictsUseCase(
                        repository = flakyRepo,
                        observeCategories = ObserveAllCategoriesUseCase(FakeCategoryRepository()),
                        observeNote = ObserveNoteByIdUseCase(FakeNoteRepository()),
                    ),
                    resolve = ResolveSyncConflictAction(flakyRepo),
                    recover = run {
                        val scheduler = NotificationScheduler()
                        val fakeTasks = FakeTaskRepository()
                        val fakeCountdowns = FakeCountdownRepository()
                        val taskRem = ScheduleTaskRemindersAction(scheduler, fakeTasks)
                        val countdownRem = ScheduleCountdownRemindersAction(scheduler, fakeCountdowns)
                        RecoverTaskAction(
                            repository = flakyRepo,
                            scheduleReminders = taskRem,
                            rebuildQueue = RebuildReminderQueueAction(fakeTasks, fakeCountdowns, taskRem, countdownRem, scheduler),
                            accountBoundaryExecutor = null,
                        )
                    },
                    daySignal = daySignal,
                    ioDispatcher = dispatcher,
                    projectionDispatcher = dispatcher,
                )
                val job = launch(dispatcher) { vm.observe() }
                try {
                    vm.state.first { it.items.size == 1 }
                    vm.onIntent(ConflictReviewIntent.Open)
                    val initial = vm.state.first { it.visibleFields.isNotEmpty() }
                    assertFalse(initial.readFailed)
                    assertTrue(initial.visibleFields.single().mine.first().text.endsWith("4:00 PM"))

                    // Switch to Chicago with one injected transient display failure:
                    failOnceOnLiveRefresh = true
                    TimeZone.setDefault(TimeZone.getTimeZone("America/Chicago"))
                    daySignal.refresh()
                    val failedState = vm.state.first { it.readFailed }
                    val staleItem = assertNotNull(failedState.selected)
                    val staleField = failedState.visibleFields.single()
                    // Stale decision MUST be blocked while readFailed is true:
                    vm.onIntent(ConflictReviewIntent.Choose(staleItem, staleField, ConflictChoice.MINE))
                    assertTrue(recordedDecisions.isEmpty(), "Stale decision must be blocked after failed refresh")

                    // Retry recovers WITHOUT another time-zone change:
                    vm.onIntent(ConflictReviewIntent.Retry)
                    val recovered = vm.state.first { s ->
                        !s.readFailed &&
                            s.visibleFields.singleOrNull()?.mine?.firstOrNull()?.text?.endsWith("11:00 AM") == true
                    }
                    assertTrue(recovered.visibleFields.single().original.first().text.endsWith("10:00 AM"))
                    assertTrue(recovered.visibleFields.single().synced.first().text.endsWith("12:00 PM"))
                    vm.onIntent(ConflictReviewIntent.Choose(assertNotNull(recovered.selected), recovered.visibleFields.single(), ConflictChoice.MINE))
                    vm.state.first { !it.busy && (it.selected?.awaiting != null || it.selected?.pending?.containsKey(ConflictField.SCHEDULE) == true) }
                    assertEquals(1, recordedDecisions.size)
                    assertEquals(storedReview, recordedDecisions.single().first)
                } finally {
                    job.cancelAndJoin()
                    Dispatchers.resetMain()
                }
            }
        } finally {
            TimeZone.setDefault(originalTimeZone)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun conflictReviewViewModelDisambiguatesRepeatedHourScheduleChoices() = runTest {
        val originalTimeZone = TimeZone.getDefault()
        try {
            val t0530 = Instant.parse("2026-11-01T05:30:00Z").toEpochMilli()
            val t0630 = Instant.parse("2026-11-01T06:30:00Z").toEpochMilli()
            val t0730 = Instant.parse("2026-11-01T07:30:00Z").toEpochMilli()

            TimeZone.setDefault(TimeZone.getTimeZone("America/Chicago"))
            withJournalDb(pocketBase = false, epoch = 42L) { db, owner, repo ->
                db.categoryDao().insert(Category(id = "inbox", name = "Inbox"))
                val base = testTask(id = "task-vm-fold-offset", title = "Fold Offset", categoryId = "inbox", deadline = t0530, createdAt = 100L, updatedAt = 100L)
                val mine = base.copy(deadline = t0630, updatedAt = 200L)
                val remote = base.copy(deadline = t0730, updatedAt = 250L).toTaskRecord(lifecycleId = base.id)
                db.taskDao().insert(mine)
                val edit = TaskEdit(
                    TaskVersion(owner.ownerId, 1L, base.withLocalTimestamps(), base.id), 2L, mine.withLocalTimestamps(),
                    underReview = setOf(ConflictField.SCHEDULE), storedBase = base, storedMine = mine, nextLifecycle = base.id,
                )
                val (state, storedReview) = db.seedTaskReview(owner, remote, edit, revision = 2L, pocketBase = false)

                val dispatcher = UnconfinedTestDispatcher(testScheduler)
                val vm = ConflictReviewViewModel(
                    owner = owner,
                    formatter = EnglishDateTimeFormatter,
                    observeConflicts = ObserveSyncConflictsUseCase(
                        repository = repo,
                        observeCategories = ObserveAllCategoriesUseCase(FakeCategoryRepository()),
                        observeNote = ObserveNoteByIdUseCase(FakeNoteRepository()),
                    ),
                    resolve = ResolveSyncConflictAction(repo),
                    recover = run {
                        val scheduler = NotificationScheduler()
                        val fakeTasks = FakeTaskRepository()
                        val fakeCountdowns = FakeCountdownRepository()
                        val taskRem = ScheduleTaskRemindersAction(scheduler, fakeTasks)
                        val countdownRem = ScheduleCountdownRemindersAction(scheduler, fakeCountdowns)
                        RecoverTaskAction(
                            repository = repo,
                            scheduleReminders = taskRem,
                            rebuildQueue = RebuildReminderQueueAction(fakeTasks, fakeCountdowns, taskRem, countdownRem, scheduler),
                            accountBoundaryExecutor = null,
                        )
                    },
                    daySignal = LocalDaySignal(),
                    ioDispatcher = dispatcher,
                    projectionDispatcher = dispatcher,
                )
                val job = launch(dispatcher) { vm.observe() }
                try {
                    vm.state.first { it.items.size == 1 }
                    vm.onIntent(ConflictReviewIntent.Open)
                    val ready = vm.state.first { it.visibleFields.isNotEmpty() }
                    val scheduleField = ready.visibleFields.single { it.field == ConflictField.SCHEDULE }
                    val mineText = scheduleField.mine.first().text
                    val syncedText = scheduleField.synced.first().text
                    assertNotEquals(mineText, syncedText, "Repeated-hour choices must be visibly distinct")
                    assertTrue(mineText.contains("UTC-05:00"), "Expected CDT offset on 06:30Z, got $mineText")
                    assertTrue(syncedText.contains("UTC-06:00"), "Expected CST offset on 07:30Z, got $syncedText")

                    // Both choices preserve their exact UTC instants via the original serialized review token:
                    assertTrue(repo.decide(storedReview, ConflictDecision(storedReview.conflict, ConflictField.SCHEDULE, ConflictChoice.MINE)))
                    val mineProposal = TaskSyncJournal(db).proposal(state, preflightFutureSteps = true)
                    assertTrue(mineProposal.needsWrite)
                    assertEquals(t0630, mineProposal.record.deadline)

                    val storedRow = assertNotNull(db.syncStateDao().conflict(owner, base.id, storedReview.conflict.generation))
                    assertTrue(db.syncStateDao().replaceConflict(storedRow, storedReview.row()))
                    assertTrue(repo.decide(storedReview, ConflictDecision(storedReview.conflict, ConflictField.SCHEDULE, ConflictChoice.SYNCED)))
                    val syncedProposal = TaskSyncJournal(db).proposal(state, preflightFutureSteps = true)
                    assertFalse(syncedProposal.needsWrite)
                    assertEquals(t0730, syncedProposal.record.deadline)
                } finally {
                    job.cancelAndJoin()
                }
            }
        } finally {
            TimeZone.setDefault(originalTimeZone)
        }
    }
}
