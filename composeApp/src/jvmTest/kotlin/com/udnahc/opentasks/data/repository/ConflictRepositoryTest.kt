package com.udnahc.opentasks.data.repository

import com.udnahc.opentasks.data.attachment.AttachmentFileLeaseRecorder
import com.udnahc.opentasks.data.attachment.AttachmentTombstoneFileCleanup
import com.udnahc.opentasks.data.auth.MutexAccountMutationGate
import com.udnahc.opentasks.data.auth.firebaseTestClient
import com.udnahc.opentasks.data.auth.testSession
import com.udnahc.opentasks.data.database.AppDatabase
import com.udnahc.opentasks.data.extensions.computeLocalMillis
import com.udnahc.opentasks.data.extensions.localToUtc
import com.udnahc.opentasks.data.model.*
import com.udnahc.opentasks.data.settings.RoomAccountStateStore
import com.udnahc.opentasks.data.sync.SyncPassContext
import com.udnahc.opentasks.data.sync.TaskSyncJournal
import com.udnahc.opentasks.data.sync.adapters.*
import com.udnahc.opentasks.data.sync.attempt
import com.udnahc.opentasks.data.sync.markerDocument
import com.udnahc.opentasks.data.sync.recordTransaction
import com.udnahc.opentasks.data.sync.records.toAttachmentRecord
import com.udnahc.opentasks.data.sync.records.toTaskRecord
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
}
