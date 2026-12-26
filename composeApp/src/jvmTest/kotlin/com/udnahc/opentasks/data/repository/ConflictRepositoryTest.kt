package com.udnahc.opentasks.data.repository

import com.udnahc.opentasks.data.attachment.AttachmentFileLeaseRecorder
import com.udnahc.opentasks.data.attachment.AttachmentTombstoneFileCleanup
import com.udnahc.opentasks.data.auth.CacheBinding
import com.udnahc.opentasks.data.auth.CacheMode
import com.udnahc.opentasks.data.auth.MutexAccountMutationGate
import com.udnahc.opentasks.data.auth.firebaseTestClient
import com.udnahc.opentasks.data.auth.testSession
import com.udnahc.opentasks.data.database.AppDatabase
import com.udnahc.opentasks.data.extensions.computeLocalMillis
import com.udnahc.opentasks.data.extensions.localToUtc
import com.udnahc.opentasks.data.model.*
import com.udnahc.opentasks.data.settings.RoomAccountStateStore
import com.udnahc.opentasks.data.sync.FirebaseRecord
import com.udnahc.opentasks.data.sync.SyncPassContext
import com.udnahc.opentasks.data.sync.TaskSyncJournal
import com.udnahc.opentasks.data.sync.adapters.*
import com.udnahc.opentasks.data.sync.attempt
import com.udnahc.opentasks.data.sync.decode
import com.udnahc.opentasks.data.sync.fields
import com.udnahc.opentasks.data.sync.markerDocument
import com.udnahc.opentasks.data.sync.recordOwner
import com.udnahc.opentasks.data.sync.recordTransaction
import com.udnahc.opentasks.data.sync.records.TaskRecord
import com.udnahc.opentasks.data.sync.records.toAttachmentRecord
import com.udnahc.opentasks.data.sync.records.toTaskRecord
import com.udnahc.opentasks.data.sync.syncRecordJson
import com.udnahc.opentasks.data.sync.version
import kotlinx.serialization.json.JsonPrimitive
import com.udnahc.opentasks.domain.action.task.*
import com.udnahc.opentasks.testutil.*
import com.udnahc.opentasks.ui.screens.toTaskFormData
import io.ktor.client.engine.mock.respond
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class ConflictRepositoryTest {
    private val gate = MutexAccountMutationGate()
    private val files = FakeAttachmentFileStorage()
    private val task = testTask(title = "Opening")
    private fun reviews(db: AppDatabase) = ConflictRepositoryImpl(
        db, RoomAccountStateStore(db), gate, RecordTrigger, files,
        AttachmentFileLeaseRecorder(db.attachmentDao(), db.syncStateDao()),
    )

    private suspend fun attachImage(db: AppDatabase): Attachment {
        val image = testAttachment(ownerId = task.id, fileSizeBytes = 1).copy(
            isSynced = true, syncState = AttachmentSyncState.SYNCED, remoteFileName = "v1",
        )
        db.attachmentDao().insert(image)
        files.addFile(image.localPath)
        files.addFile(image.thumbnailPath)
        return image
    }

    @Test
    fun staleEditorPreservesTheUntouchedScheduleAndOfflineChoiceSurvivesRestartUntilRefresh() = runTest {
        val file = File.createTempFile("review", ".db")
        try {
            val first = openRecords(file)
            val expected = try {
                first.bindRecords()
                first.receiveTask(task.toTaskRecord(), 1)
                val writer = first.taskWriter(gate)
                val opening = checkNotNull(writer.getTaskById(task.id))
                val remote = task.copy(title = "Cloud", deadline = 1_800_000_000_000, dateReminders = "20")
                first.receiveTask(remote.toTaskRecord(), 2)
                val form = TaskFormData("Mine", task.content, openingTask = opening, remindersEdited = false)
                TaskWriteCoordinator(writer).write(task.id, TaskWriteIntent.FormUpdate(form))
                val visible = checkNotNull(first.taskDao().getTaskById(task.id))
                assertEquals("Cloud", visible.title)
                assertEquals(remote.deadline, visible.deadline)
                assertEquals("20", visible.dateReminders)
                val repository = reviews(first)
                val review = repository.observe().first().single()
                assertEquals(setOf(ConflictField.TITLE), review.conflict.fields)
                assertEquals("Opening", review.conflict.original.title)
                assertEquals("Mine", review.conflict.mine.title)
                assertFalse(repository.discard(review))
                val decision = ConflictDecision(review.conflict, ConflictField.TITLE, ConflictChoice.MINE)
                assertTrue(repository.decide(review, decision))
                assertFalse(repository.decide(review, decision))
                repository.observe().first().single()
            } finally {
                first.close()
            }
            val reopened = openRecords(file)
            try {
                val repository = reviews(reopened)
                assertEquals(expected, repository.observe().first().single())
                val journal = TaskSyncJournal(reopened)
                val state = checkNotNull(reopened.syncStateDao().record(recordOwner, "tasks", task.id))
                assertEquals("Mine", journal.proposal(state).record.title)
                reopened.receiveTask(task.copy(title = "New cloud").toTaskRecord(), 3)
                val refreshed = repository.observe().first().single()
                assertTrue(refreshed.choices.isEmpty())
                assertFalse(repository.decide(expected, expected.decisions().single()))
                assertTrue(repository.decide(refreshed,
                    ConflictDecision(refreshed.conflict, ConflictField.TITLE, ConflictChoice.SYNCED)))
                val latest = checkNotNull(reopened.syncStateDao().record(recordOwner, "tasks", task.id))
                val sent = journal.proposal(latest)
                assertFalse(sent.needsWrite)
                reopened.recordTransaction { journal.accepted(latest, sent, sent.record, 3) }
                assertTrue(repository.observe().first().isEmpty())
                assertEquals("New cloud", reopened.taskDao().getTaskById(task.id)?.title)
            } finally {
                reopened.close()
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun deletionKeepsFilesAndLinksUntilASingleSuccessfulSave() = runTest {
        withRecords { db ->
            db.categoryDao().insert(Category(AppConstants.DEFAULT_INBOX_ID, "Inbox"))
            db.receiveTask(task.toTaskRecord(), 1)
            val tag = testTag()
            db.tagDao().insertTag(tag)
            db.tagDao().insertTaskTag(testTaskTag(taskId = task.id, tagId = tag.id))
            val image = testAttachment(ownerId = task.id, fileSizeBytes = 1)
            db.attachmentDao().insert(image)
            db.taskWriter(gate).mutateExisting(task.id) { it.copy(title = "Offline") }
            db.receiveTask(task.copy(isDeleted = true).toTaskRecord(), 2)
            val repository = reviews(db)
            val review = repository.observe().first().single()
            val copy = assertNotNull(repository.prepareCopy(review))
            val form = TaskFormData("Recovered", task.content)
            assertNull(repository.saveCopy(review, copy, form))
            assertTrue(db.syncStateDao().isPathHeld(image.localPath))
            assertTrue(db.taskDao().getActiveTasksOnce().isEmpty())
            files.addFile(image.localPath)
            files.addFile(image.thumbnailPath)
            val saved = assertNotNull(repository.saveCopy(review, copy, form))
            assertNotEquals(task.id, saved.id)
            assertNull(db.taskDao().getTaskById(task.id))
            assertEquals(saved.id, db.taskDao().getActiveTasksOnce().single().id)
            assertEquals(tag.id, db.tagDao().getTaskTagsForTaskAnyState(saved.id).single().tagId)
            val copied = db.attachmentDao().getForOwnerAnyState(ATTACHMENT_OWNER_TASK, saved.id).single()
            assertNotEquals(image.id, copied.id)
            assertEquals(image.localPath, copied.localPath)
            assertFalse(db.syncStateDao().isPathHeld(image.localPath))
            assertTrue(db.attachmentDao().isAttachmentFilePathReferenced(image.localPath))
            assertNull(repository.saveCopy(review, copy, form))
            assertFalse(repository.discard(review))
            assertTrue(repository.observe().first().isEmpty())
        }
    }

    @Test
    fun localDeleteCapturesACompetingRemoteEditBeforeTheConditionalTombstone() = runTest {
        withRecords { db ->
            db.categoryDao().insert(Category(AppConstants.DEFAULT_INBOX_ID, "Inbox"))
            db.receiveTask(task.toTaskRecord(), 1)
            val image = attachImage(db)
            val cleanup = AttachmentTombstoneFileCleanup(db.attachmentDao(), files)
            db.taskWriter(gate).deleteGraph(task.id)
            cleanup.retryAllRetainingRows()
            assertTrue(files.exists(image.localPath) && files.exists(image.thumbnailPath))
            val deleting = assertNotNull(db.syncStateDao().record(recordOwner, "tasks", task.id))
            assertTrue(db.syncStateDao().replaceRecord(deleting, deleting.attempt()))
            cleanup.retryAllRetainingRows()
            assertEquals(image.localPath, db.attachmentDao().findByIdAnyState(image.id)?.localPath)
            db.receiveTask(task.copy(title = "Edited elsewhere").toTaskRecord(), 2)
            val repository = reviews(db)
            val review = repository.observe().first().single()
            assertEquals("Edited elsewhere", review.conflict.mine.title)
            assertTrue(review.conflict.deleted)
            assertNull(db.taskDao().getTaskById(task.id))
            assertEquals(image, review.conflict.attachments.single())
            val state = checkNotNull(db.syncStateDao().record(recordOwner, "tasks", task.id))
            val journal = TaskSyncJournal(db)
            val sent = journal.proposal(state)
            assertTrue(sent.record.isDeleted)
            db.recordTransaction { journal.accepted(state, sent, sent.record, 3) }
            cleanup.retryAllRetainingRows()
            assertTrue(files.exists(image.localPath) && files.exists(image.thumbnailPath))
            val copy = assertNotNull(repository.prepareCopy(review))
            val saved = assertNotNull(repository.saveCopy(review, copy, TaskFormData(copy.task.title, task.content)))
            val child = db.attachmentDao().getForOwnerAnyState(ATTACHMENT_OWNER_TASK, saved.id).single()
            cleanup.retryAllRetainingRows()
            assertNotEquals(image.id, child.id)
            assertTrue(files.exists(child.localPath) && files.exists(child.thumbnailPath))
            assertTrue(repository.observe().first().isEmpty())
        }
    }

    @Test
    fun offlineRenameThenDeleteKeepsDistinctCopiesAndTheirImageOnlyWhileNeeded() = runTest {
        withRecords { db ->
            db.receiveTask(task.toTaskRecord(), 1)
            val image = attachImage(db)
            val writer = db.taskWriter(gate)
            writer.mutateExisting(task.id) { it.copy(title = "Mine") }
            writer.deleteGraph(task.id)
            db.receiveTask(task.copy(title = "Cloud").toTaskRecord(), 2)
            val repository = reviews(db)
            val drafts = repository.observe().first()
            assertEquals(listOf("Mine", "Cloud"), drafts.map { it.conflict.mine.title })
            for (review in drafts) {
                val copy = assertNotNull(repository.prepareCopy(review))
                assertEquals(review.conflict.mine.title, copy.task.title)
                assertEquals(image.localPath, copy.attachments.single().localPath)
            }
            assertTrue(repository.discard(drafts.first()))
            db.receiveTask(task.copy(title = "Newer").toTaskRecord(), 3)
            assertEquals(listOf("Cloud", "Newer"), repository.observe().first().map { it.conflict.mine.title })
            assertTrue(db.syncStateDao().isPathHeld(image.localPath))
        }
    }

    @Test
    fun matchingOfflineAndServerRenamesDoNotCreateADeletionReview() = runTest {
        withRecords { db ->
            db.receiveTask(task.toTaskRecord(), 1)
            val writer = db.taskWriter(gate)
            writer.mutateExisting(task.id) { it.copy(title = "Same") }
            writer.deleteGraph(task.id)
            db.receiveTask(task.copy(title = "Same").toTaskRecord(), 2)
            assertEquals(0, db.syncStateDao().reviewCount(recordOwner))
            db.receiveTask(task.copy(title = "Later").toTaskRecord(), 3)
            assertEquals("Later", reviews(db).observe().first().single().conflict.mine.title)
        }
    }

    @Test
    fun localComparisonAndLaterRemoteProposalsSurviveCancellationDeletionAndRestart() = runTest {
        val file = File.createTempFile("retained-proposals", ".db")
        var db = openRecords(file)
        try {
            db.bindRecords()
            db.receiveTask(task.toTaskRecord(), 1)
            val image = attachImage(db)
            val writer = db.taskWriter(gate)
            writer.mutateExisting(task.id) { it.copy(title = "Mine") }
            db.receiveTask(task.copy(title = "Cloud").toTaskRecord(), 2)
            val comparison = reviews(db).observe().first().single()
            val cancelled = TaskRepositoryImpl(
                db.taskDao(), RecordTrigger, db, mutationGate = gate,
                beforeTaskGraphParentTombstone = { throw CancellationException("Cancelled graph write") },
            )
            assertFailsWith<CancellationException> { cancelled.deleteGraph(task.id) }
            assertEquals(comparison, reviews(db).observe().first().single())
            assertEquals(image, db.attachmentDao().findByIdAnyState(image.id))
            assertEquals("Cloud", writer.getTaskById(task.id)?.title)

            writer.deleteGraph(task.id)
            db.receiveTask(task.copy(title = "Newer").toTaskRecord(), 3)
            db.receiveTask(task.copy(title = "Latest").toTaskRecord(), 4)
            db.close()
            db = openRecords(file)
            val repository = reviews(db)
            val drafts = repository.observe().first()
            assertEquals(listOf("Mine", "Newer", "Latest"), drafts.map { it.conflict.mine.title })
            assertEquals(3, drafts.map { it.conflict.generation }.distinct().size)
            for (draft in drafts) {
                val copy = assertNotNull(repository.prepareCopy(draft))
                assertEquals(draft.conflict.mine.title, copy.task.title)
                assertEquals(image.localPath, copy.attachments.single().localPath)
            }
            assertTrue(repository.discard(drafts.first()))
            assertTrue(db.syncStateDao().isPathHeld(image.localPath))
            assertEquals(drafts.drop(1), repository.observe().first())
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun deletionAfterLaterRecoversTheNewTitleWithTheLinkedSeriesSchedule() = runTest {
        val file = File.createTempFile("series-review", ".db")
        var db = openRecords(file)
        try {
            db.bindRecords()
            db.categoryDao().insert(Category(AppConstants.DEFAULT_INBOX_ID, "Inbox"))
            fun july(day: Int) = computeLocalMillis(2026, 7, day)
            val series = task.copy(
                title = "A", deadline = localToUtc(july(10)), recurrenceType = RecurrenceType.DAILY, recurrenceInterval = 1,
            )
            db.receiveTask(series.toTaskRecord("open"), 1)
            val writer = db.taskWriter(gate)
            val coordinator = TaskWriteCoordinator(writer)
            writer.mutateExisting(task.id) { it.copy(deadline = july(13)) }
            coordinator.write(task.id, TaskWriteIntent.CompleteSeries(july(13)))
            val tuesday = series.copy(deadline = localToUtc(july(14)))
            db.receiveTask(tuesday.toTaskRecord("open"), 2)
            val deferred = reviews(db).observe().first().single()
            assertEquals(july(13), deferred.conflict.pendingOccurrence)
            val open = assertNotNull(writer.getTaskById(task.id))
            assertEquals(july(14), open.deadline)
            val form = open.toTaskFormData().copy(title = "B", content = "New description", openingTask = open)
            coordinator.write(task.id, TaskWriteIntent.FormUpdate(form))
            assertEquals("B", writer.getTaskById(task.id)?.title)
            val image = attachImage(db)
            val tag = testTag()
            db.tagDao().insertTag(tag)
            db.tagDao().insertTaskTag(testTaskTag(taskId = task.id, tagId = tag.id))
            db.receiveTask(tuesday.copy(isDeleted = true).toTaskRecord("open"), 3)
            db.close()
            db = openRecords(file)

            val repository = reviews(db)
            val draft = repository.observe().first().single()
            assertTrue(draft.conflict.deleted)
            assertEquals("B", draft.conflict.mine.title)
            assertEquals(form.content, draft.conflict.mine.content)
            assertEquals(july(13), draft.conflict.mine.deadline)
            assertEquals(localToUtc(july(13)), draft.conflict.deadlineUtc)
            assertEquals(TaskStatus.DONE, draft.conflict.mine.status)
            assertEquals(RecurrenceType.NONE, draft.conflict.mine.recurrenceType)
            assertTrue(db.syncStateDao().isPathHeld(image.localPath))
            assertNull(db.taskDao().getTaskById(task.id))
            assertNull(db.syncStateDao().record(recordOwner, "tasks", task.id)?.taskEdit())
            assertTrue(db.taskCompletionDao().getAllTaskCompletionsOnce().isEmpty())

            val copy = assertNotNull(repository.prepareCopy(draft))
            assertEquals("B", copy.task.title)
            assertEquals(july(13), copy.task.deadline)
            assertEquals(TaskStatus.TODO, copy.task.status)
            assertEquals(setOf(tag.id), copy.tagIds)
            assertEquals(image.localPath, copy.attachments.single().localPath)
            val saved = assertNotNull(repository.saveCopy(draft, copy, copy.task.toTaskFormData()))
            assertNotEquals(task.id, saved.id)
            assertEquals("B", saved.title)
            assertEquals(localToUtc(july(13)), db.taskDao().getTaskById(saved.id)?.deadline)
            assertTrue(assertNotNull(db.taskDao().findTaskByIdAnyState(task.id)).isDeleted)
            assertTrue(db.taskCompletionDao().getAllTaskCompletionsOnce().isEmpty())
            assertTrue(repository.observe().first().isEmpty())
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun disputedWriteRollsBackAndUncertainChoiceKeepsBothTitleAndLaterStarOnDeletion() = runTest {
        withRecords { db ->
            db.receiveTask(task.copy(isStarred = false).toTaskRecord(), 1)
            val writer = db.taskWriter(gate)
            writer.mutateExisting(task.id) { it.copy(title = "Mine") }
            db.receiveTask(task.copy(title = "Cloud", isStarred = false).toTaskRecord(), 2)
            val repository = reviews(db)
            val comparison = repository.observe().first().single()
            val visible = assertNotNull(writer.getTaskById(task.id))
            val pending = assertNotNull(db.syncStateDao().record(recordOwner, "tasks", task.id))
            val blocked = visible.toTaskFormData().copy(
                title = "Overwrite", status = TaskStatus.DONE, openingTask = visible,
            )
            val rejection = assertFailsWith<TaskReviewRequiredException> {
                TaskWriteCoordinator(writer).write(task.id, TaskWriteIntent.FormUpdate(blocked))
            }
            assertEquals(task.id, rejection.taskId)
            assertEquals(visible, writer.getTaskById(task.id))
            assertEquals(pending, db.syncStateDao().record(recordOwner, "tasks", task.id))
            assertTrue(db.taskCompletionDao().getAllTaskCompletionsOnce().isEmpty())
            assertEquals(comparison, repository.observe().first().single())

            val choice = ConflictDecision(comparison.conflict, ConflictField.TITLE, ConflictChoice.MINE)
            assertTrue(repository.decide(comparison, choice))
            val chosen = assertNotNull(db.syncStateDao().record(recordOwner, "tasks", task.id))
            assertEquals("Mine", TaskSyncJournal(db).proposal(chosen).record.title)
            assertTrue(db.syncStateDao().replaceRecord(chosen, chosen.attempt()))
            writer.mutateExisting(task.id) { it.copy(isStarred = true) }
            assertEquals("Cloud", writer.getTaskById(task.id)?.title)
            db.receiveTask(task.copy(isDeleted = true).toTaskRecord(), 4)
            val draft = repository.observe().first().single()
            assertTrue(draft.conflict.deleted)
            assertTrue(draft.choices.isEmpty())
            assertEquals("Mine", draft.conflict.mine.title)
            assertTrue(draft.conflict.mine.isStarred)
            assertEquals(setOf(ConflictField.TITLE, ConflictField.STARRED), draft.conflict.fields)
            assertNull(writer.getTaskById(task.id))
            assertEquals(0, db.syncStateDao().pendingCount(recordOwner))
        }
    }

    @Test
    fun createdAndRecoveredDoneRecurringTasksKeepOneOrdinaryCompletionEach() = runTest {
        withRecords { db ->
            db.categoryDao().insert(Category(AppConstants.DEFAULT_INBOX_ID, "Inbox"))
            val date = computeLocalMillis(2026, 7, 10)
            val writer = db.taskWriter(gate)
            val created = task.copy(
                id = "initial-done", status = TaskStatus.DONE, completedAt = date, deadline = date,
                recurrenceType = RecurrenceType.DAILY, recurrenceInterval = 1,
            )
            writer.insert(created)
            db.receiveTask(task.toTaskRecord(), 1)
            writer.mutateExisting(task.id) { it.copy(title = "Draft") }
            db.receiveTask(task.copy(isDeleted = true).toTaskRecord(), 2)
            val repository = reviews(db)
            val draft = repository.observe().first().single()
            val copy = assertNotNull(repository.prepareCopy(draft))
            val recovered = assertNotNull(repository.saveCopy(draft, copy, TaskFormData(
                "Recovered", "", deadline = date, recurrence = RecurrenceType.DAILY, status = TaskStatus.DONE,
            )))
            assertTrue(repository.observe().first().isEmpty())
            val journal = TaskSyncJournal(db)
            for (id in listOf(created.id, recovered.id)) {
                val state = assertNotNull(db.syncStateDao().record(recordOwner, "tasks", id))
                val sent = journal.proposal(state)
                val event = assertNotNull(sent.event)
                assertEquals(id, event.taskId)
                assertNull(event.occurrenceAt)
                assertEquals(event.id, sent.record.completionId)
                assertEquals(event.id, sent.record.lifecycleId)
                assertNull(sent.record.advanceFrom)
                assertEquals(TaskStatus.DONE, sent.record.status)
                assertEquals(RecurrenceType.DAILY, sent.record.recurrenceType)
                assertEquals(event.completedAt, sent.record.completedAt)
                db.recordTransaction { journal.accepted(state, sent, sent.record, 1) }
            }
            val history = db.taskCompletionDao().getAllTaskCompletionsOnce()
            assertEquals(2, history.map { it.id }.distinct().size)
            assertTrue(history.all { it.isSynced })
        }
    }

    @Test
    fun uncertainComparisonThenLocalAndRemoteDeletionLeavesOnlyADiscardableDraftAfterRestart() = runTest {
        val file = File.createTempFile("deleted-review", ".db")
        var db = openRecords(file)
        try {
            db.bindRecords()
            db.receiveTask(task.toTaskRecord(), 1)
            val image = attachImage(db)
            val writer = db.taskWriter(gate)
            writer.mutateExisting(task.id) { it.copy(title = "Mine") }
            db.receiveTask(task.copy(title = "Cloud").toTaskRecord(), 2)
            val review = reviews(db).observe().first().single()
            val decision = ConflictDecision(review.conflict, ConflictField.TITLE, ConflictChoice.MINE)
            assertTrue(reviews(db).decide(review, decision))
            val prior = assertNotNull(db.syncStateDao().record(recordOwner, "tasks", task.id))
            assertEquals("Mine", TaskSyncJournal(db).proposal(prior).record.title)
            assertTrue(db.syncStateDao().replaceRecord(prior, prior.attempt()))
            writer.deleteGraph(task.id)
            AttachmentTombstoneFileCleanup(db.attachmentDao(), files).retryAllRetainingRows()
            db.receiveTask(task.copy(isDeleted = true).toTaskRecord(), 4)
            db.close()
            db = openRecords(file)
            val repository = reviews(db)
            val retained = repository.observe().first().single()
            assertTrue(retained.conflict.deleted)
            assertTrue(retained.choices.isEmpty())
            assertEquals("Mine", retained.conflict.mine.title)
            assertEquals(image, retained.conflict.attachments.single())
            assertFalse(repository.decide(review, decision))
            var page = ""
            firebaseTestClient { request ->
                if (request.url.encodedPath.endsWith(":runQuery")) respond(page)
                else respond(markerDocument(recordRoot, recordTime, "ready"))
            }.use { client ->
                val pass = SyncPassContext(client.testSession(epoch = recordOwner.epoch), recordOwner)
                val fields = image.copy(isDeleted = true).toAttachmentRecord("", null).fields()
                val document = pass.document("attachments", fields)
                page = """[{"document":$document,"readTime":"$recordTime"}]"""
                AttachmentSyncAdapter(db, files).pull(pass)
            }
            assertTrue(files.exists(image.localPath) && files.exists(image.thumbnailPath))
            assertTrue(repository.discard(retained))
            AttachmentTombstoneFileCleanup(db.attachmentDao(), files).retryAllRetainingRows()
            assertFalse(files.exists(image.localPath) || files.exists(image.thumbnailPath))
            assertEquals(0, db.syncStateDao().pendingCount(recordOwner))
            assertEquals(0, db.syncStateDao().reviewCount(recordOwner))
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun deletionBeforeEditorSaveCreatesADraftAndStaleEpochCannotConsumeIt() = runTest {
        withRecords { db ->
            val writer = db.taskWriter(gate)
            db.receiveTask(task.toTaskRecord(), 1)
            val image = attachImage(db)
            val tag = testTag()
            db.tagDao().insertTag(tag)
            db.tagDao().insertTaskTag(testTaskTag(taskId = task.id, tagId = tag.id).copy(isSynced = true))
            val cleanup = AttachmentTombstoneFileCleanup(db.attachmentDao(), files)
            val opened = CompletableDeferred<Task>()
            val editor = launch {
                writer.observeTaskForEditor(task.id).collect { if (it != null) opened.complete(it.task) }
            }
            try {
                val opening = opened.await()
                db.receiveTask(task.copy(isDeleted = true).toTaskRecord(), 2)
                val leases = AttachmentFileLeaseRecorder(db.attachmentDao())
                leases.lease(listOf(image.localPath, image.thumbnailPath))
                cleanup.retryAllRetainingRows()
                assertEquals(0, db.syncStateDao().reviewCount(recordOwner))
                assertEquals(setOf(image.localPath, image.thumbnailPath), leases.listedPaths().toSet())
                assertTrue(files.exists(image.localPath) && files.exists(image.thumbnailPath))
                val form = opening.toTaskFormData().copy(openingTask = opening, remindersEdited = false)
                suspend fun submit(data: TaskFormData) = writer.mutateFromEditor(task.id, data, null) {
                    error("A deleted task cannot be edited")
                }.value
                assertEquals(TaskMutationResult.Missing, submit(form))
                assertEquals(TaskMutationResult.DraftRetained, submit(form.copy(title = "Draft")))
            } finally {
                editor.cancelAndJoin()
            }
            cleanup.retryAllRetainingRows()
            val repository = reviews(db)
            val review = repository.observe().first().single()
            assertEquals("Draft", review.conflict.mine.title)
            assertEquals(setOf(tag.id), review.conflict.tagIds)
            assertEquals(image, review.conflict.attachments.single())
            assertTrue(files.exists(image.localPath) && files.exists(image.thumbnailPath))
            assertNull(writer.getTaskById(task.id))
            assertFalse(repository.discard(review.copy(owner = recordOwner.copy(epoch = 8))))
            assertTrue(repository.discard(review))
            assertFalse(repository.discard(review))
            cleanup.retryAllRetainingRows()
            assertFalse(files.exists(image.localPath) || files.exists(image.thumbnailPath))
            assertTrue(db.attachmentDao().getAttachmentFileCleanupPaths().isEmpty())
        }
    }

    @Test
    fun editorSaveAndCompetingEditDuringLocalDeletionKeepSeparateDrafts() = runTest {
        withRecords { db ->
            db.receiveTask(task.toTaskRecord(), 1)
            val image = attachImage(db)
            val writer = db.taskWriter(gate)
            val opening = assertNotNull(writer.getTaskById(task.id))
            writer.deleteGraph(task.id)
            val form = TaskFormData("In editor", task.content, openingTask = opening)
            val result = writer.mutateFromEditor(task.id, form, null) { error("Deleted task") }
            assertEquals(TaskMutationResult.DraftRetained, result.value)
            db.receiveTask(task.copy(title = "Elsewhere").toTaskRecord(), 2)
            val drafts = reviews(db).observe().first()
            assertEquals(listOf("In editor", "Elsewhere"), drafts.map { it.conflict.mine.title })
            assertTrue(drafts.all { it.conflict.deleted && it.conflict.attachments == listOf(image) })
        }
    }

    @Test
    fun closedEditorLeavesNoHoldOrReview() = runTest {
        withRecords { db ->
            db.receiveTask(task.toTaskRecord(), 1)
            val image = attachImage(db)
            assertNotNull(db.taskWriter(gate).observeTaskForEditor(task.id).first())
            db.receiveTask(task.copy(isDeleted = true).toTaskRecord(), 2)
            AttachmentTombstoneFileCleanup(db.attachmentDao(), files).retryAllRetainingRows()
            assertFalse(files.exists(image.localPath) || files.exists(image.thumbnailPath))
        assertEquals(0, db.syncStateDao().reviewCount(recordOwner))
        }
    }

    @Test
    fun conflictDiscardSucceedsWhenStoredSnapshotContainsUnknownJsonField() = runTest {
        withRecords { db ->
            val base = testTask(id = "task-unknown-key", title = "Original")
            val review = TaskReview(
                recordOwner,
                TaskConflict(recordOwner.ownerId, 1L, 2L, base, base.copy(title = "Mine"), base.copy(isDeleted = true), emptySet(), deleted = true),
            )
            val canonicalRow = review.row()
            db.syncStateDao().replaceConflict(null, canonicalRow.copy(snapshot = canonicalRow.snapshot.replaceFirst("{", """{"futureSchemaHint":"v99",""")))

            val repo = reviews(db)
            val observed = repo.observe().first().single()
            assertEquals(review, observed)
            assertTrue(repo.discard(observed))
            assertNull(db.syncStateDao().conflict(recordOwner, base.id, 1L))
        }
    }

    @Test
    fun deletedTaskRecoverySaveCopyHandlesBlankSubtaskAndStrictlyRejectsUnknownProperties() = runTest {
        withRecords { db ->
            db.categoryDao().insert(Category(id = "inbox", name = "Inbox"))
            val repo = reviews(db)

            val base = testTask(id = "task-blank-subtask", title = "Draft", categoryId = "inbox")
            val mine = base.copy(
                title = "Draft Edited",
                subtasks = """[{"id":"blank","text":" ","isChecked":false},{"id":"keep","text":"Keep me","isChecked":true}]""",
            )
            val blankReview = TaskReview(
                recordOwner,
                TaskConflict(recordOwner.ownerId, 1L, 2L, base, mine, base.copy(isDeleted = true), setOf(ConflictField.TITLE, ConflictField.SUBTASKS), deleted = true),
            )
            assertTrue(db.syncStateDao().replaceConflict(null, blankReview.row()))
            val copy = assertNotNull(repo.prepareCopy(blankReview))
            val surviving = copy.task.subtasks.toSubtaskItems().single()
            assertEquals("Keep me", surviving.text)
            assertTrue(surviving.isChecked && surviving.id.isNotBlank() && surviving.id != "keep" && surviving.id != "blank")
            assertEquals("Draft Edited", assertNotNull(repo.saveCopy(blankReview, copy, copy.task.toTaskFormData())).title)
            assertNull(db.syncStateDao().conflict(recordOwner, base.id, 1L))

            val unknownBase = testTask(id = "task-unknown-subtask", title = "Draft", categoryId = "inbox")
            val unknownMine = unknownBase.copy(title = "Draft Edited", subtasks = """[{"id":"keep","text":"Keep me","isChecked":false,"future":1}]""")
            val unknownReview = TaskReview(
                recordOwner,
                TaskConflict(recordOwner.ownerId, 1L, 2L, unknownBase, unknownMine, unknownBase.copy(isDeleted = true), setOf(ConflictField.TITLE, ConflictField.SUBTASKS), deleted = true),
            )
            assertTrue(db.syncStateDao().replaceConflict(null, unknownReview.row()))
            assertFailsWith<IllegalArgumentException> { repo.prepareCopy(unknownReview) }
            assertNotNull(db.syncStateDao().conflict(recordOwner, unknownBase.id, 1L))
        }
    }

    @Test
    fun decideAllowsMineAndSyncedOnUnchangedLegacyDuplicateSubtaskIds() = runTest {
        withRecords { db ->
            val stateStore = RoomAccountStateStore(db)
            stateStore.writeCacheBinding(
                CacheBinding("https://pb.example.com", "12345678901234567890123456789012", "pbuser123456789", 1, 16L, CacheMode.POCKETBASE_V1),
            )
            val owner = assertNotNull(stateStore.recordOwner())
            db.categoryDao().insert(Category(id = "inbox", name = "Inbox"))

            val canonicalDup = """[{"id":"dup","text":"First","isChecked":false},{"id":"dup","text":"Second","isChecked":true}]"""
            val noncanonicalDup = """[ { "text" : "First" , "id" : "dup" , "isChecked" : false } , { "id" : "dup" , "isChecked" : true , "text" : "Second" } ]"""
            val baseTask = testTask(id = "task-conflict-legacy-dup", title = "Base", categoryId = "inbox", createdAt = 100L, updatedAt = 100L)
                .copy(subtasks = canonicalDup)
            val serverFields = baseTask.copy(title = "Remote Title", updatedAt = 200L)
                .toTaskRecord(lifecycleId = baseTask.id).fields(TaskRecord.serializer()) + ("subtasks" to JsonPrimitive(noncanonicalDup))
            val decodedServer = FirebaseRecord(baseTask.id, "2026-04-01T00:00:00Z", 2L, "op-legacy-dup", "2026-04-01T00:00:00Z", serverFields)
                .decode(TaskRecord.serializer())
            assertEquals(canonicalDup, decodedServer.subtasks)

            val mine = baseTask.copy(title = "Local Title", updatedAt = 210L)
            db.taskDao().insert(mine)
            val edit = TaskEdit(
                TaskVersion(owner.ownerId, 1L, baseTask.withLocalTimestamps(), baseTask.id), 2L, mine.withLocalTimestamps(),
                underReview = setOf(ConflictField.TITLE), storedBase = baseTask, storedMine = mine, nextLifecycle = baseTask.id,
            )
            assertTrue(
                db.syncStateDao().replaceRecord(
                    null,
                    RecordSyncState(owner, "tasks", baseTask.id, 2L, syncRecordJson.encodeToString(decodedServer, pocketBase = true), generation = 2L).withEdit(edit),
                ),
            )
            val conflict = assertNotNull(edit.merge(decodedServer.version(owner, 2L)).conflict)
            val review = TaskReview(owner, conflict)
            assertTrue(db.syncStateDao().replaceConflict(null, review.row()))

            val repo = reviews(db)
            assertTrue(repo.decide(review, ConflictDecision(conflict, ConflictField.TITLE, ConflictChoice.MINE)))
            assertEquals(ConflictChoice.MINE, assertNotNull(db.syncStateDao().conflict(owner, baseTask.id, 2L)?.review()).choices[ConflictField.TITLE])

            assertTrue(db.syncStateDao().replaceConflict(db.syncStateDao().conflict(owner, baseTask.id, 2L), review.row()))
            assertTrue(repo.decide(review, ConflictDecision(conflict, ConflictField.TITLE, ConflictChoice.SYNCED)))
            assertEquals(ConflictChoice.SYNCED, assertNotNull(db.syncStateDao().conflict(owner, baseTask.id, 2L)?.review()).choices[ConflictField.TITLE])
        }
    }

    @Test
    fun deletedDraftAfterTimeZoneChangeMatchesAcrossReviewRecoveryEditorAndSave() = runTest {
        val originalTimeZone = java.util.TimeZone.getDefault()
        try {
            val t1500Z = java.time.Instant.parse("2026-07-01T15:00:00Z").toEpochMilli()
            val t1600Z = java.time.Instant.parse("2026-07-01T16:00:00Z").toEpochMilli()
            val t1630Z = java.time.Instant.parse("2026-07-01T16:30:00Z").toEpochMilli()
            val t1700Z = java.time.Instant.parse("2026-07-01T17:00:00Z").toEpochMilli()
            val t1800Z = java.time.Instant.parse("2026-07-01T18:00:00Z").toEpochMilli()

            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"))
            withRecords { db ->
                db.categoryDao().insert(Category(id = "inbox", name = "Inbox"))
                val repo = reviews(db)
                val journal = TaskSyncJournal(db)

                // 1) Partially edited endpoints (start changed 15:00Z -> 16:00Z, end unchanged 17:00Z) + completed draft:
                val base = testTask(
                    id = "task-deleted-tz-partial",
                    title = "Original",
                    categoryId = "inbox",
                    deadline = t1500Z,
                    endDeadline = t1700Z,
                    status = TaskStatus.DONE,
                    createdAt = 100L,
                    updatedAt = 100L,
                ).copy(completedAt = t1630Z)
                val deleted = base.copy(isDeleted = true, updatedAt = 200L)
                db.receiveTask(base.toTaskRecord(), 1)
                db.receiveTask(deleted.toTaskRecord(), 2)

                val opening = base.withLocalTimestamps()
                val formPartial = opening.toTaskFormData().copy(
                    title = "Partial Edit",
                    deadline = t1600Z, // 4:00 PM UTC
                    endDeadline = t1700Z, // unchanged 5:00 PM UTC
                    openingTask = opening,
                    openingRange = StoredTaskRange(t1500Z, t1700Z),
                )
                assertTrue(db.recordTransaction { journal.deletedEditor(recordOwner, deleted, opening, formPartial) })
                val partialReview = repo.observe().first().single { it.conflict.mine.id == base.id }
                assertEquals(t1600Z, partialReview.conflict.deadlineUtc)
                assertEquals(t1700Z, partialReview.conflict.endDeadlineUtc)
                assertEquals(t1630Z, partialReview.conflict.completedAtUtc)

                // Switch to America/Chicago (UTC-5 in July: 16:00Z -> 11:00 AM, 17:00Z -> 12:00 PM, 16:30Z -> 11:30 AM):
                java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/Chicago"))
                val expected1100 = com.udnahc.opentasks.data.extensions.utcToLocal(t1600Z)
                val expected1130 = com.udnahc.opentasks.data.extensions.utcToLocal(t1630Z)
                val expected1200 = com.udnahc.opentasks.data.extensions.utcToLocal(t1700Z)
                val expected1300 = com.udnahc.opentasks.data.extensions.utcToLocal(t1800Z)

                val displayed = repo.displayConflict(partialReview)
                assertEquals(expected1100, displayed.mine.deadline)
                assertEquals(expected1200, displayed.mine.endDeadline)
                assertEquals(expected1130, displayed.mine.completedAt)

                // Save as new seeds the same current-zone projection (11:00 AM..12:00 PM) while preserving copy.draft:
                val copyUnchanged = assertNotNull(repo.prepareCopy(partialReview))
                assertEquals(partialReview.conflict, copyUnchanged.draft)
                assertEquals(expected1100, copyUnchanged.task.deadline)
                assertEquals(expected1200, copyUnchanged.task.endDeadline)

                val savedUnchanged = assertNotNull(repo.saveCopy(partialReview, copyUnchanged, copyUnchanged.task.toTaskFormData()))
                val storedUnchanged = assertNotNull(db.taskDao().getTaskById(savedUnchanged.id))
                assertEquals(t1600Z, storedUnchanged.deadline)
                assertEquals(t1700Z, storedUnchanged.endDeadline)

                // 2) Explicitly edited Save as new in America/Chicago persists the new Chicago-chosen UTC endpoints:
                java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"))
                val base2 = base.copy(id = "task-deleted-tz-edited")
                val deleted2 = base2.copy(isDeleted = true, updatedAt = 200L)
                db.receiveTask(base2.toTaskRecord(), 1)
                db.receiveTask(deleted2.toTaskRecord(), 2)
                val opening2 = base2.withLocalTimestamps()
                val form2 = opening2.toTaskFormData().copy(
                    title = "Title Only",
                    openingTask = opening2,
                    openingRange = StoredTaskRange(t1500Z, t1700Z),
                )
                assertTrue(db.recordTransaction { journal.deletedEditor(recordOwner, deleted2, opening2, form2) })
                val review2 = repo.observe().first().single { it.conflict.mine.id == base2.id }

                java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/Chicago"))
                val copy2 = assertNotNull(repo.prepareCopy(review2))
                assertEquals(com.udnahc.opentasks.data.extensions.utcToLocal(t1500Z), copy2.task.deadline)
                assertEquals(expected1200, copy2.task.endDeadline)
                val editedForm = copy2.task.toTaskFormData().copy(deadline = expected1100, endDeadline = expected1300)
                val savedEdited = assertNotNull(repo.saveCopy(review2, copy2, editedForm))
                val storedEdited = assertNotNull(db.taskDao().getTaskById(savedEdited.id))
                assertEquals(t1600Z, storedEdited.deadline)
                assertEquals(t1800Z, storedEdited.endDeadline)
            }
        } finally {
            java.util.TimeZone.setDefault(originalTimeZone)
        }
    }
}
