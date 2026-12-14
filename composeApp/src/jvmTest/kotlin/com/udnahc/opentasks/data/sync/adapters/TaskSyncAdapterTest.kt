package com.udnahc.opentasks.data.sync.adapters

import com.udnahc.opentasks.data.attachment.AttachmentFileLeaseRecorder
import com.udnahc.opentasks.data.auth.*
import com.udnahc.opentasks.data.database.AppDatabase
import com.udnahc.opentasks.data.extensions.MILLIS_PER_HOUR
import com.udnahc.opentasks.data.extensions.localToUtc
import com.udnahc.opentasks.data.extensions.startOfDayLocalMillis
import com.udnahc.opentasks.data.model.*
import com.udnahc.opentasks.data.repository.ConflictRepositoryImpl
import com.udnahc.opentasks.data.repository.TaskRepositoryImpl
import com.udnahc.opentasks.data.settings.RoomAccountStateStore
import com.udnahc.opentasks.data.sync.*
import com.udnahc.opentasks.data.sync.records.*
import com.udnahc.opentasks.domain.action.task.*
import com.udnahc.opentasks.testutil.FakeAttachmentFileStorage
import com.udnahc.opentasks.testutil.testCategory
import com.udnahc.opentasks.testutil.testNote
import com.udnahc.opentasks.testutil.testTask
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlinx.serialization.json.*
import kotlin.test.*

internal object RecordTrigger : SyncTrigger {
    override suspend fun triggerSync() = Unit
}

internal fun AppDatabase.taskWriter(gate: AccountMutationGate = MutexAccountMutationGate()) =
    TaskRepositoryImpl(taskDao(), RecordTrigger, this, mutationGate = gate)

internal suspend fun AppDatabase.receiveTask(
    row: TaskRecord, revision: Long, operation: String = "remote", owner: SyncOwner = recordOwner,
) {
    val remote = FirebaseRecord(row.id, recordTime, revision, operation, recordTime, row.fields(TaskRecord.serializer()))
    recordTransaction {
        val state = syncStateDao().record(owner, "tasks", row.id)
        TaskSyncJournal(this).remote(owner, state, row, remote)
    }
}

class TaskSyncAdapterTest {
    @Test
    fun pocketBaseBoundTaskPassScopesDuplicatePagesAndFailuresToTheFullBoundary() = runTest {
        withRecords { db ->
            val destination = BackendConfig.PocketBase("https://sync.example:8443", "instance-a")
                .binding(recordOwner.uid, recordOwner.epoch)
            val task = testTask(isSynced = true)
            db.categoryDao().insert(testCategory(id = task.categoryId))
            val record = FirebaseRecord(
                task.id, "42", 1, "create", "42", task.toTaskRecord().fields(TaskRecord.serializer()),
            )
            var reads = 0
            firebaseTestClient { error("Unexpected Firebase request") }.use { client ->
                val fixture = client.testSession(epoch = recordOwner.epoch)
                val fixtureStores = fixture.stores(null, false)
                val pages = object : SyncRecordGateway by fixtureStores.gateway {
                    override suspend fun page(
                        collection: String, cursor: FirebaseCursor?, limit: Int, knownRevision: (String) -> Long?,
                    ): FirebasePage {
                        assertEquals("tasks", collection)
                        assertEquals(if (reads == 0) null else FirebaseCursor("42"), cursor)
                        reads++
                        return FirebasePage(listOf(record), FirebaseCursor("42", task.id), false)
                    }
                }
                val pass = SyncPassContext(object : BackendSession by fixture {
                    override val binding = destination
                    override val namespace = object : SyncNamespace by fixture.namespace {
                        override suspend fun read() = FirebaseMarker(FirebaseNamespaceState.READY, null, "42")
                    }
                    override fun stores(importId: String?, unclaimed: Boolean) =
                        SyncBackend(pages, fixtureStores.transaction, fixtureStores.images)
                })
                val adapter = TaskSyncAdapter(db)
                val adapters = testAdapters { operation, _ ->
                    if (operation == "pull:notes") error("independent collection failure")
                }.map { if (it.collectionName == "tasks") adapter else it }
                val service = testSyncService({ pass }, adapters)
                assertEquals(BackendFailure.STALE, assertFailsWith<BackendException> { adapter.pull(pass) }.failure)
                assertEquals(0, reads)
                val account = RoomAccountStateStore(db)
                account.writeCacheBinding(destination)
                val failure = assertFailsWith<SyncException> { service.syncAll() }
                assertEquals(destination.asAccountBoundary(), failure.boundary)
                assertEquals("notes", failure.failures.single().collectionName)
                adapter.pull(pass)
                assertEquals(task, db.taskDao().getTaskById(task.id))
                assertEquals("42", db.syncStateDao().checkpoint(destination.syncOwner(), "tasks")?.changedAt)
                assertNull(db.syncStateDao().checkpoint(recordOwner, "tasks"))
                account.writeCacheBinding(destination.copy(serverInstanceId = "instance-b"))
                assertEquals(BackendFailure.STALE, assertFailsWith<BackendException> { adapter.pull(pass) }.failure)
                assertEquals(2, reads)
            }
        }
    }

    @Test
    fun oversizedOfflineDeletionAcceptsTheSameRevisionAfterReopen() = runTest {
        checkOversizedDeletion(lostReply = false)
    }

    @Test
    fun oversizedOfflineDeletionRecoversALostReplyAndRetainsTheEditorDraft() = runTest {
        checkOversizedDeletion(lostReply = true)
    }

    @Test
    fun oversizedCompletedDeletionCommitsOneCreditAndRecoversAfterALostReply() = runTest {
        checkOversizedDeletion(lostReply = false, scenario = Deletion.COMPLETED)
        checkOversizedDeletion(lostReply = true, scenario = Deletion.COMPLETED)
    }

    @Test
    fun oversizedDeadlineEditThenCompletionAndDeletionSyncsOnceAcrossRestart() = runTest {
        checkOversizedDeletion(lostReply = false, scenario = Deletion.RESCHEDULED)
        checkOversizedDeletion(lostReply = true, scenario = Deletion.RESCHEDULED)
    }

    @Test
    fun oversizedCompletedDeletionRetainsBothCompetingTitlesForRecoveryAfterRestart() = runTest {
        checkOversizedDeletion(lostReply = false, scenario = Deletion.COMPETING_TITLE)
    }

    @Test
    fun lostRescheduledDeletionKeepsBothTitlesAndTheLaterEditorDraft() = runTest {
        checkOversizedDeletion(lostReply = true, scenario = Deletion.RESCHEDULED_CONFLICT)
    }

    @Test
    fun oversizedDeletionRetainsTheUnmergedServerTaskForAnIndependentTitleEdit() = runTest {
        checkOversizedDeletion(lostReply = false, scenario = Deletion.REMOTE_TITLE)
    }

    @Test
    fun individuallyValidEditsRetainTheUnmergedServerTaskWhenTheirCombinationIsTooLarge() = runTest {
        checkOversizedDeletion(lostReply = false, scenario = Deletion.COMBINED_LIMIT)
    }

    @Test
    fun oversizedReminderEditThenCompleteSeriesAndDeleteCreditsTheUnchangedOccurrence() = runTest {
        checkOversizedDeletion(lostReply = false, scenario = Deletion.SERIES)
    }

    @Test
    fun movedOccurrenceIsAnchoredBeforeItsCompletedDeletionAndRecoversALostReply() = runTest {
        checkOversizedDeletion(lostReply = true, scenario = Deletion.MOVED_OCCURRENCE)
    }

    private enum class Deletion {
        OPEN, COMPLETED, RESCHEDULED, COMPETING_TITLE, RESCHEDULED_CONFLICT, REMOTE_TITLE,
        COMBINED_LIMIT, SERIES, MOVED_OCCURRENCE,
    }

    private suspend fun checkOversizedDeletion(lostReply: Boolean, scenario: Deletion = Deletion.OPEN) {
        val file = File.createTempFile("tasks", ".db")
        var db = openRecords(file)
        try {
            db.bindRecords()
            val writer = db.taskWriter()
            val combined = scenario == Deletion.COMBINED_LIMIT
            val large = (if (combined) "x" else "é").repeat(530_000)
            val completed = scenario != Deletion.OPEN
            val largeTitle = scenario == Deletion.COMPLETED && !lostReply
            val rescheduled = scenario == Deletion.RESCHEDULED || scenario == Deletion.RESCHEDULED_CONFLICT
            val competing = scenario == Deletion.COMPETING_TITLE || scenario == Deletion.RESCHEDULED_CONFLICT
            val remoteTitle = competing || scenario == Deletion.REMOTE_TITLE || combined
            val serverTitle = if (combined) "C".repeat(530_000) else "C"
            val moved = scenario == Deletion.MOVED_OCCURRENCE
            val recurring = moved || scenario == Deletion.SERIES
            val occurrence = startOfDayLocalMillis(2026, 7, if (moved) 8 else 9)
            val task = when {
                largeTitle -> testTask(title = large)
                competing -> testTask(title = "B", content = large)
                remoteTitle -> testTask(title = "A", content = large)
                recurring -> testTask(
                    content = large, deadline = localToUtc(startOfDayLocalMillis(2026, 7, 9)),
                    recurrenceType = RecurrenceType.DAILY, recurrenceInterval = 1,
                )
                else -> testTask(content = large)
            }
            val list = testCategory(id = task.categoryId)
            db.categoryDao().insert(list)
            val original = when {
                largeTitle -> task.copy(title = "Existing task")
                recurring -> task.copy(content = "Original")
                rescheduled || remoteTitle -> task.copy(
                    title = if (remoteTitle) "A" else task.title, content = "Original",
                    deadline = if (rescheduled) localToUtc(startOfDayLocalMillis(2026, 7, 9)) else null,
                )
                else -> null
            }?.toTaskRecord("open")
            if (original != null) db.receiveTask(original, 1)
            val coordinator = TaskWriteCoordinator(writer)
            when {
                original == null -> writer.insert(task)
                largeTitle -> writer.mutateExisting(task.id) { it.copy(title = large) }
                else -> {
                    val before = assertNotNull(writer.getTaskById(task.id))
                    val deadline = when {
                        rescheduled -> startOfDayLocalMillis(2026, 7, 10)
                        recurring -> occurrence
                        else -> before.deadline
                    }
                    val form = TaskFormData(
                        task.title, large, deadline = deadline, categoryId = task.categoryId, openingTask = before,
                        recurrence = before.recurrenceType, reminderDays = if (recurring) 1 else 0,
                    )
                    coordinator.write(task.id, TaskWriteIntent.FormUpdate(form))
                    val edited = assertNotNull(writer.getTaskById(task.id))
                    assertEquals(deadline, edited.deadline)
                    assertEquals(task.title, edited.title)
                    assertEquals(large, edited.content)
                    if (recurring) assertEquals(1, edited.notifyBeforeValue)
                }
            }
            if (completed) {
                val intent = when (scenario) {
                    Deletion.SERIES -> TaskWriteIntent.CompleteSeries(occurrence)
                    Deletion.MOVED_OCCURRENCE -> TaskWriteIntent.CompleteOccurrence(occurrence)
                    else -> TaskWriteIntent.SetStatus(TaskStatus.DONE)
                }
                coordinator.write(task.id, intent)
            }
            val event = db.taskCompletionDao().getUnsynced().singleOrNull()
            assertEquals(completed, event != null)
            if (recurring) {
                val credit = assertNotNull(event)
                assertEquals(localToUtc(occurrence), credit.occurrenceAt)
                assertEquals("${task.id}:${localToUtc(occurrence)}", credit.id)
            }
            val opening = checkNotNull(writer.getTaskById(task.id))
            val active = assertNotNull(db.taskDao().getTaskById(task.id))
            val server = if (remoteTitle) assertNotNull(original).copy(title = serverTitle) else original
            if (combined) {
                active.toTaskRecord().writeFields(TaskRecord.serializer())
                assertNotNull(server).writeFields(TaskRecord.serializer())
            }
            assertEquals(FirebaseFailure.TOO_LARGE, assertFailsWith<FirebaseException> {
                val oversized = if (combined) active.copy(title = serverTitle) else active
                oversized.toTaskRecord().writeFields(TaskRecord.serializer())
            }.failure)
            writer.deleteGraph(task.id)
            val deleted = db.taskDao().getUnsynced().single()
            val head = if (moved) {
                assertEquals(TaskStatus.TODO, deleted.status)
                assertEquals(task.deadline, deleted.deadline)
                val states = db.syncStateDao()
                val state = assertNotNull(states.record(recordOwner, "tasks", task.id))
                val journal = TaskSyncJournal(db)
                val ready = journal.preparePush(state, assertNotNull(state.taskEdit()))
                val schedule = journal.proposal(ready)
                assertNull(schedule.event)
                assertEquals("Original", schedule.record.content)
                assertEquals("open", schedule.record.lifecycleId)
                assertEquals(localToUtc(occurrence), schedule.record.deadline)
                assertFalse(schedule.record.isDeleted)
                val attempted = ready.attempt()
                assertTrue(states.replaceRecord(state, attempted))
                db.receiveTask(schedule.record, 2, assertNotNull(attempted.uncertainOperationId))
                schedule.record
            } else server
            val revision = when {
                head == null -> 1L
                remoteTitle || moved -> 3L
                else -> 2L
            }
            val tombstone = if (moved) {
                val credit = assertNotNull(event)
                deleted.copy(
                    status = TaskStatus.DONE, completedAt = credit.completedAt,
                    deadline = credit.occurrenceAt, recurrenceType = RecurrenceType.NONE, recurrenceInterval = 0,
                )
            } else deleted
            val wire = tombstone.toTaskRecord(event?.id ?: deleted.id).writeFields(TaskRecord.serializer())
            val independent = testTask(id = "independent").copy(categoryId = list.id)
            lateinit var pass: SyncPassContext
            var commits = 0
            var operation = ""
            var page = ""
            var next = false
            firebaseTestClient { request ->
                when (request.url.encodedPath.substringAfterLast(':')) {
                    "beginTransaction" -> respond("""{"transaction":"tx"}""")
                    "batchGet" -> {
                        if (!next && commits > 0) throw IOException("lost verification")
                        val id = if (next) independent.id else task.id
                        val target = if (!next && head != null) {
                            val remote = pass.document("tasks", head.fields(TaskRecord.serializer()), revision - 1)
                            """{"found":$remote,"readTime":"$recordTime"}"""
                        } else """{"missing":"$recordRoot/tasks/$id","readTime":"$recordTime"}"""
                        val extra = when {
                            next -> {
                                val fields = list.toCategoryRecord().fields(CategoryRecord.serializer())
                                val category = pass.document("categories", fields)
                                """,{"found":$category,"readTime":"$recordTime"}"""
                            }
                            event != null ->
                                """,{"missing":"$recordRoot/task_completions/${event.id}","readTime":"$recordTime"}"""
                            else -> ""
                        }
                        respond("""[${readyRow()},$target$extra]""")
                    }
                    "commit" -> {
                        commits++
                        val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                        val updates = body.getValue("writes").jsonArray.map { it.jsonObject.getValue("update").jsonObject }
                        if (next) {
                            assertEquals(JsonPrimitive("$recordRoot/tasks/${independent.id}"), updates.single()["name"])
                            return@firebaseTestClient respond(commitResult(1))
                        }
                        assertEquals(if (completed) 2 else 1, updates.size)
                        val fields = updates.first().getValue("fields").jsonObject
                        assertEquals(JsonPrimitive(revision.toString()), fields.getValue("revision").jsonObject["integerValue"])
                        assertEquals(JsonPrimitive(if (combined) large else ""), fields.getValue("content").jsonObject["stringValue"])
                        assertEquals(JsonPrimitive(true), fields.getValue("isDeleted").jsonObject["booleanValue"])
                        if (recurring) {
                            assertEquals(JsonPrimitive("DONE"), fields.getValue("status").jsonObject["stringValue"])
                            assertEquals(JsonPrimitive("NONE"), fields.getValue("recurrenceType").jsonObject["stringValue"])
                            val expected = JsonPrimitive(localToUtc(occurrence).toString())
                            assertEquals(expected, fields.getValue("deadline").jsonObject["integerValue"])
                        }
                        if (event != null) {
                            assertEquals(JsonPrimitive(event.id), fields.getValue("lifecycleId").jsonObject["stringValue"])
                            assertEquals(JsonPrimitive("$recordRoot/task_completions/${event.id}"), updates.last()["name"])
                            val history = updates.last().getValue("fields").jsonObject
                            if (recurring) assertEquals(fields["deadline"], history["occurrenceAt"])
                            assertEquals(fields["operationId"], history["operationId"])
                            assertEquals(JsonPrimitive(false), history.getValue("isDeleted").jsonObject["booleanValue"])
                            val title = if (largeTitle) "…" else task.title
                            assertEquals(JsonPrimitive(title), history.getValue("title").jsonObject["stringValue"])
                        }
                        operation = fields.getValue("operationId").jsonObject.getValue("stringValue").jsonPrimitive.content
                        if (lostReply) throw IOException("lost reply")
                        respond(commitResult(updates.size))
                    }
                    "rollback" -> respond("{}")
                    "runQuery" -> respond(page)
                    else -> error("Unexpected request")
                }
            }.use { client ->
                pass = SyncPassContext(client.testSession(epoch = recordOwner.epoch), recordOwner)
                val adapter = TaskSyncAdapter(db)
                if (remoteTitle) {
                    page = pageOf(pass.document("tasks", assertNotNull(head).fields(TaskRecord.serializer()), 2))
                    adapter.pull(pass)
                }
                if (lostReply) {
                    assertEquals(FirebaseFailure.UNCERTAIN, assertFailsWith<FirebaseException> { adapter.push(pass) }.failure)
                    assertEquals(operation, db.syncStateDao().record(recordOwner, "tasks", task.id)?.uncertainOperationId)
                    if (scenario == Deletion.RESCHEDULED) {
                        val edit = assertNotNull(db.syncStateDao().record(recordOwner, "tasks", task.id)?.taskEdit())
                        assertEquals(assertNotNull(original).deadline, edit.storedBase?.deadline)
                        assertEquals(deleted.deadline, edit.storedMine?.deadline)
                        assertEquals(assertNotNull(event).id, edit.completion?.id)
                    }
                    val form = TaskFormData("retained", "editor content", openingTask = opening)
                    writer.mutateFromEditor(task.id, form, null) { error("Deleted task") }
                } else {
                    adapter.push(pass)
                }
                val drafts = db.syncStateDao().conflicts(recordOwner, task.id)
                if (lostReply && competing) {
                    val editor = drafts.single { it.review().conflict.mine.title == "retained" }
                    assertEquals("editor content", editor.review().conflict.mine.content)
                } else if (lostReply) assertEquals("editor content", drafts.single().review().conflict.mine.content)
                db.close()
                db = openRecords(file)
                val reopened = TaskSyncAdapter(db)
                val states = db.syncStateDao()
                if (lostReply) {
                    val changed = wire + ("title" to JsonPrimitive("different"))
                    page = pageOf(pass.document("tasks", changed, revision, operation = operation))
                    assertFailsWith<FirebaseException> { reopened.pull(pass) }
                    if (remoteTitle) assertEquals(recordTime, states.checkpoint(recordOwner, "tasks")?.changedAt)
                    else assertNull(states.checkpoint(recordOwner, "tasks"))
                    assertEquals(drafts, states.conflicts(recordOwner, task.id))
                    assertEquals(operation, states.record(recordOwner, "tasks", task.id)?.uncertainOperationId)
                }
                page = pageOf(pass.document("tasks", wire, revision, operation = operation))
                reopened.pull(pass)
                reopened.pull(pass)
                reopened.push(pass)
                val state = checkNotNull(states.record(recordOwner, "tasks", task.id))
                assertEquals(1, commits)
                assertEquals(revision, state.acknowledgedRevision)
                assertEquals(JsonObject(wire).toString(), state.acknowledgedSnapshot)
                assertNull(state.uncertainOperationId)
                assertNull(state.taskEdit())
                assertEquals(recordTime, states.checkpoint(recordOwner, "tasks")?.changedAt)
                assertEquals(deleted.copy(isSynced = true), db.taskDao().findTaskByIdAnyState(task.id))
                assertEquals(drafts, states.conflicts(recordOwner, task.id))
                if (event != null) {
                    val credit = event.toTaskCompletionRecord().let { if (largeTitle) it.copy(title = "…") else it }
                    val fields = credit.fields(TaskCompletionRecord.serializer())
                    page = pageOf(pass.document("task_completions", fields, operation = operation))
                    TaskCompletionSyncAdapter(db).pull(pass)
                    assertEquals(event.copy(isSynced = true), db.taskCompletionDao().getAllTaskCompletionsOnce().single())
                    next = true
                    db.taskWriter().insert(independent)
                    reopened.push(pass)
                    assertEquals(2, commits)
                    assertEquals(0, states.pendingCount(recordOwner))
                    assertNull(db.taskDao().getTaskById(task.id))
                    assertEquals(deleted.copy(isSynced = true), db.taskDao().findTaskByIdAnyState(task.id))
                    assertEquals(drafts, states.conflicts(recordOwner, task.id))
                    if (remoteTitle) {
                        val reviews = ConflictRepositoryImpl(
                            db, RoomAccountStateStore(db), MutexAccountMutationGate(), RecordTrigger,
                            FakeAttachmentFileStorage(), AttachmentFileLeaseRecorder(db.attachmentDao(), states),
                        )
                        val titles = reviews.observe().first().map { review ->
                            assertTrue(review.conflict.deleted)
                            val copy = assertNotNull(reviews.prepareCopy(review))
                            assertEquals(review.conflict.mine.title, copy.task.title)
                            if (copy.task.title == "B") assertEquals(large, copy.task.content)
                            if (copy.task.title == serverTitle) {
                                assertEquals("Original", copy.task.content)
                                assertEquals(assertNotNull(head).deadline, review.conflict.deadlineUtc)
                                assertEquals(TaskStatus.TODO, review.conflict.mine.status)
                            }
                            assertNotEquals(task.id, copy.task.id)
                            assertFalse(copy.task.isDeleted)
                            copy.task.title
                        }
                        when {
                            lostReply -> assertEquals(listOf("B", "C", "retained"), titles.sorted())
                            competing -> assertEquals(listOf("B", "C"), titles.sorted())
                            else -> assertEquals(listOf(serverTitle), titles)
                        }
                        assertEquals(drafts, states.conflicts(recordOwner, task.id))
                    }
                }
            }
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun oversizedMergedChoiceRollsBackAndLeavesTheSyncedAlternativeAvailable() = runTest {
        withRecords { db ->
            val task = testTask().copy(content = "original")
            db.receiveTask(task.toTaskRecord("open"), 1)
            val mine = "x".repeat(530_000)
            db.taskWriter().mutateExisting(task.id) { it.copy(content = mine) }
            val remote = task.copy(title = "y".repeat(530_000), content = "synced")
            db.receiveTask(remote.toTaskRecord("open"), 2)
            var signals = 0
            val trigger = object : SyncTrigger {
                override suspend fun triggerSync() { signals++ }
            }
            val reviews = ConflictRepositoryImpl(
                db, RoomAccountStateStore(db), MutexAccountMutationGate(), trigger,
                FakeAttachmentFileStorage(), AttachmentFileLeaseRecorder(db.attachmentDao(), db.syncStateDao()),
            )
            val review = reviews.observe().first().single()
            val decision = ConflictDecision(review.conflict, ConflictField.CONTENT, ConflictChoice.MINE)
            val error = assertFailsWith<FirebaseException> { reviews.decide(review, decision) }
            assertEquals(FirebaseFailure.TOO_LARGE, error.failure)
            assertEquals(0, signals)
            assertEquals(review, reviews.observe().first().single())
            assertEquals(mine, review.conflict.mine.content)
            assertTrue(reviews.decide(review, decision.copy(choice = ConflictChoice.SYNCED)))
            assertEquals(ConflictChoice.SYNCED, reviews.observe().first().single().choices[ConflictField.CONTENT])
            assertEquals(1, signals)
        }
    }

    @Test
    fun inventoryRejectsAnOversizedNoteBeforeCreatingAnyUploadState() = runTest {
        withRecords { db ->
            val note = testNote(content = "é".repeat(530_000))
            db.noteDao().insert(note)
            assertEquals(FirebaseFailure.TOO_LARGE, assertFailsWith<FirebaseException> {
                NoteSyncAdapter(db).localInventory()
            }.failure)
            assertEquals(note, db.noteDao().getNoteById(note.id))
            assertTrue(db.syncStateDao().records(recordOwner, "notes").isEmpty())
        }
    }

    @Test
    fun completedDeletionKeepsAnEarlierOccurrenceAndTheFollowingSeriesCreditInOrder() = runTest {
        checkOrderedDeletion()
    }

    @Test
    fun newOversizedSeriesRecoversBothCreditsAfterALostFirstReply() = runTest {
        checkOrderedDeletion(newTask = true)
    }

    @Test
    fun oversizedSeriesKeepsBothRenamesAndBothCreditsAfterRestart() = runTest {
        checkOrderedDeletion(competing = true)
    }

    @Test
    fun renameOvertakingTheFirstCreditRetainsTheNewerTaskBeforeDeletion() = runTest {
        checkOrderedDeletion(newTask = true, reply = FirstReply.RENAMED)
        checkOrderedDeletion(competing = true, reply = FirstReply.RENAMED)
    }

    @Test
    fun newerRevisionOfTheSameIntermediateTaskCreatesNoDeletionReview() = runTest {
        checkOrderedDeletion(newTask = true, reply = FirstReply.UNCHANGED)
        checkOrderedDeletion(reply = FirstReply.UNCHANGED)
    }

    @Test
    fun renameAfterAnUncertainFirstCreditRetainsOnlyDistinctProposals() = runTest {
        checkOrderedDeletion(newTask = true, lateRename = true, reply = FirstReply.RENAMED)
        checkOrderedDeletion(newTask = true, lateRename = true, reply = FirstReply.MATCHING)
        checkOrderedDeletion(lateRename = true, reply = FirstReply.RENAMED)
    }

    @Test
    fun firstCreditAcknowledgementRebasesTheDeletionPastTheQueuedRename() = runTest {
        checkOrderedDeletion(newTask = true, lateRename = true, reply = FirstReply.RENAMED_AFTER_ACK)
    }

    @Test
    fun independentOccurrenceCreditKeepsOnlyCompetingRenamesAfterRestart() = runTest {
        checkOrderedDeletion(reply = FirstReply.INDEPENDENT_CREDIT)
        checkOrderedDeletion(reply = FirstReply.INDEPENDENT_MATCH)
        checkOrderedDeletion(reply = FirstReply.PAIRED_MATCH)
    }

    @Test
    fun matchingFirstCreditConfirmsTheAttemptedTitleBeforeTheLaterRename() = runTest {
        checkOrderedDeletion(reply = FirstReply.OUR_CREDIT)
    }

    private enum class FirstReply(val editedFirst: Boolean = false) {
        EXACT, RENAMED, UNCHANGED, MATCHING, RENAMED_AFTER_ACK,
        INDEPENDENT_CREDIT(true), INDEPENDENT_MATCH(true), PAIRED_MATCH(true), OUR_CREDIT(true),
    }

    private suspend fun checkOrderedDeletion(
        newTask: Boolean = false, competing: Boolean = false, reply: FirstReply = FirstReply.EXACT,
        lateRename: Boolean = false,
    ) {
        val file = File.createTempFile("ordered-deletion", ".db")
        var db = openRecords(file)
        try {
            db.bindRecords()
            val first = startOfDayLocalMillis(2026, 7, 9)
            val next = startOfDayLocalMillis(2026, 7, 10)
            val task = testTask(
                title = "A", deadline = localToUtc(first), recurrenceType = RecurrenceType.DAILY, recurrenceInterval = 1,
            )
            db.categoryDao().insert(testCategory(id = task.categoryId))
            val writer = db.taskWriter()
            val renameAfterAttempt = lateRename || reply.editedFirst
            val paired = reply == FirstReply.PAIRED_MATCH
            val independent = reply.editedFirst && reply != FirstReply.OUR_CREDIT
            val content = if (renameAfterAttempt) task.content else "é".repeat(530_000)
            val title = when {
                reply.editedFirst -> "B"
                competing -> "Mine"
                else -> task.title
            }
            val laterTitle = if (reply.editedFirst) "C" else "B"
            val competingTitle = if (reply.editedFirst) "B" else "C"
            val coordinator = TaskWriteCoordinator(writer)
            if (newTask) {
                coordinator.create(task.copy(deadline = first, content = content))
            } else {
                db.receiveTask(task.toTaskRecord("open"), 1)
                if (!renameAfterAttempt) writer.mutateExisting(task.id) { it.copy(title = title, content = content) }
            }
            val complete = if (reply.editedFirst) {
                val form = TaskFormData(
                    title, content, deadline = first, recurrence = RecurrenceType.DAILY, status = TaskStatus.DONE,
                    categoryId = task.categoryId, openingTask = writer.getTaskById(task.id),
                )
                TaskWriteIntent.ApplyFormAndComplete(form, first, FormCompletionScope.OCCURRENCE)
            } else TaskWriteIntent.CompleteOccurrence(first)
            coordinator.write(task.id, complete)
            val firstAttempt = if (renameAfterAttempt) {
                val states = db.syncStateDao()
                val state = assertNotNull(states.record(recordOwner, "tasks", task.id))
                val sent = TaskSyncJournal(db).proposal(state)
                val attempted = state.attempt()
                assertTrue(states.replaceRecord(state, attempted))
                writer.mutateExisting(task.id) { it.copy(title = laterTitle) }
                attempted to sent
            } else null
            coordinator.write(task.id, TaskWriteIntent.CompleteSeries(next))
            writer.deleteGraph(task.id)
            val deleted = db.taskDao().getUnsynced().single()
            val credits = db.taskCompletionDao().getUnsynced().sortedBy { it.occurrenceAt }
            assertEquals(listOf(localToUtc(first), localToUtc(next)), credits.map { assertNotNull(it.occurrenceAt) })
            val firstCredit = when {
                paired -> credits.first().copy(title = laterTitle)
                independent -> credits.first().copy(title = task.title)
                else -> credits.first()
            }
            val committed = listOf(firstCredit, credits.last())
            val overtaken = reply != FirstReply.EXACT && reply != FirstReply.RENAMED_AFTER_ACK
            if (!newTask && reply == FirstReply.EXACT) db.receiveTask(task.copy(title = "Server").toTaskRecord("open"), 2)
            val operations = mutableListOf<String>()
            for ((index, credit) in credits.withIndex()) {
                val states = db.syncStateDao()
                val journal = TaskSyncJournal(db)
                val state = assertNotNull(states.record(recordOwner, "tasks", task.id))
                val ready = journal.preparePush(state, assertNotNull(state.taskEdit()))
                val sent = journal.proposal(ready)
                assertTrue(sent.needsWrite)
                assertNull(sent.result.conflict)
                assertEquals(credit, sent.event)
                assertEquals(if (renameAfterAttempt && index == 1) laterTitle else title, credit.title)
                assertEquals(credit.toTaskCompletionRecord(), sent.historyRecord)
                assertEquals(credit.id, sent.record.lifecycleId)
                assertEquals(localToUtc(next), sent.record.deadline)
                assertEquals(index == 1, sent.record.isDeleted)
                sent.record.writeFields(TaskRecord.serializer())
                assertNotNull(sent.historyRecord).writeFields(TaskCompletionRecord.serializer())
                val revision = state.acknowledgedRevision + 1
                val attempt = if (index == 0 && firstAttempt != null) {
                    val (original, proposal) = firstAttempt
                    assertEquals(state, ready)
                    assertEquals(original.uncertainOperationId, ready.uncertainOperationId)
                    assertEquals(original.uncertainRevision, ready.uncertainRevision)
                    assertEquals(original.generation, ready.uncertainGeneration)
                    assertTrue(ready.generation > original.generation)
                    assertNotEquals(ready.uncertainOperationId, ready.pendingOperationId)
                    assertFalse(sent.isDeletionPrerequisite)
                    assertEquals(proposal.record, sent.record)
                    assertEquals(proposal.historyRecord, sent.historyRecord)
                    ready
                } else ready.attempt().also { assertTrue(states.replaceRecord(state, it)) }
                val operation = assertNotNull(attempt.uncertainOperationId)
                operations += if (independent && index == 0) "other-credit" else operation
                if (index == 0) {
                    val firstTitle = when {
                        reply.editedFirst -> "B"
                        newTask || reply != FirstReply.EXACT -> task.title
                        else -> "Server"
                    }
                    assertEquals(firstTitle, sent.record.title)
                    assertEquals(if (newTask && !renameAfterAttempt) "" else task.content, sent.record.content)
                    assertEquals(credit.id, sent.record.completionId)
                    assertEquals(credit.occurrenceAt, sent.record.advanceFrom)
                    assertEquals(TaskStatus.TODO, sent.record.status)
                    assertEquals(RecurrenceType.DAILY, sent.record.recurrenceType)
                    db.close()
                    db = openRecords(file)
                    val restored = assertNotNull(db.syncStateDao().record(recordOwner, "tasks", task.id))
                    assertEquals(attempt.uncertainOperationId, restored.uncertainOperationId)
                    assertEquals(attempt.uncertainGeneration, restored.uncertainGeneration)
                    assertEquals(revision, restored.uncertainRevision)
                    val replay = TaskSyncJournal(db).proposal(restored)
                    assertEquals(sent.record, replay.record)
                    assertEquals(sent.historyRecord, replay.historyRecord)
                    if (!overtaken) db.receiveTask(sent.record, revision, operations.first())
                    if (reply != FirstReply.EXACT) {
                        val newer = if (independent) {
                            val advanced = task.copy(
                                title = if (reply == FirstReply.INDEPENDENT_CREDIT) competingTitle else laterTitle,
                                deadline = localToUtc(next), updatedAt = sent.record.updatedAt + 1,
                            )
                            if (paired) advanced.toTaskRecord(credit.id, credit.id, credit.occurrenceAt)
                            else advanced.toTaskRecord(credit.id)
                        } else sent.record.copy(
                            title = when (reply) {
                                FirstReply.UNCHANGED, FirstReply.OUR_CREDIT -> sent.record.title
                                FirstReply.MATCHING -> laterTitle
                                else -> competingTitle
                            },
                            completionId = null, advanceFrom = null, updatedAt = sent.record.updatedAt + 1,
                        )
                        db.receiveCreditHead(
                            newer, if (paired) revision else revision + 1, firstCredit.toTaskCompletionRecord(),
                            operations.first(), expectedReads = if (reply.editedFirst && !paired) 1 else 0,
                            checkMismatch = restored.takeIf { reply == FirstReply.OUR_CREDIT },
                        )
                        val storedCredit = db.syncStateDao().record(recordOwner, "task_completions", credit.id)
                        if (overtaken) assertNull(storedCredit) else assertNotNull(storedCredit)
                    }
                    assertEquals(credits.last(), db.taskCompletionDao().getUnsynced().single())
                } else {
                    assertEquals(credits.first().id, sent.result.head?.lifecycleId)
                    assertNull(sent.record.completionId)
                    assertNull(sent.record.advanceFrom)
                    assertEquals(TaskStatus.DONE, sent.record.status)
                    assertEquals(RecurrenceType.NONE, sent.record.recurrenceType)
                    db.recordTransaction { journal.accepted(attempt, sent, sent.record, revision) }
                }
                assertNull(db.taskDao().getTaskById(task.id))
            }
            if (reply != FirstReply.EXACT) {
                assertNotEquals(operations.first(), operations.last())
                var page = ""
                firebaseTestClient { respond(page) }.use { client ->
                    val pass = SyncPassContext(client.testSession(epoch = recordOwner.epoch), recordOwner)
                    page = pageOf(*committed.mapIndexed { index, credit ->
                        val fields = credit.toTaskCompletionRecord().fields(TaskCompletionRecord.serializer())
                        pass.document("task_completions", fields, operation = operations[index])
                    }.toTypedArray())
                    val history = TaskCompletionSyncAdapter(db)
                    history.pull(pass)
                    history.push(pass)
                }
            }
            db.close()
            db = openRecords(file)
            val states = db.syncStateDao()
            val history = db.taskCompletionDao().getAllTaskCompletionsOnce()
            assertEquals(committed.map { it.copy(isSynced = true) }, history.sortedBy { it.occurrenceAt })
            assertEquals(content, deleted.content)
            if (renameAfterAttempt) assertEquals(laterTitle, deleted.title)
            assertEquals(deleted.copy(isSynced = true), db.taskDao().findTaskByIdAnyState(task.id))
            assertNull(states.record(recordOwner, "tasks", task.id)?.taskEdit())
            val drafts = states.conflicts(recordOwner, task.id).map { it.review().conflict }
            val expected = when {
                reply == FirstReply.INDEPENDENT_CREDIT -> listOf("C", "B")
                reply.editedFirst -> emptyList()
                reply == FirstReply.UNCHANGED || reply == FirstReply.MATCHING -> emptyList()
                lateRename -> listOf("B", "C")
                reply == FirstReply.RENAMED -> if (competing) listOf("Mine", "C") else listOf("C")
                newTask -> emptyList()
                competing -> listOf("Mine", "Server")
                else -> listOf("Server")
            }
            assertEquals(expected, drafts.map { it.mine.title })
            assertEquals(expected.size, states.reviewCount(recordOwner))
            for (draft in drafts) {
                val copy = draft.prepareCopy(recordOwner.ownerId, setOf(task.categoryId), emptySet(), emptySet())
                assertEquals(draft.mine.title, copy.task.title)
                val expectedContent = when (copy.task.title) {
                    "Mine", "B" -> content
                    "C" -> if (newTask && !renameAfterAttempt) "" else task.content
                    else -> task.content
                }
                assertEquals(expectedContent, copy.task.content)
                if (renameAfterAttempt) {
                    assertEquals("A", draft.original.title)
                    assertEquals(localToUtc(next), draft.deadlineUtc)
                    assertEquals(next, copy.task.deadline)
                }
                if (copy.task.title == competingTitle) {
                    assertEquals(setOf(ConflictField.TITLE), draft.fields)
                    assertEquals(localToUtc(next), draft.deadlineUtc)
                    assertEquals(next, copy.task.deadline)
                    assertEquals(RecurrenceType.DAILY, copy.task.recurrenceType)
                }
                assertFalse(copy.task.isDeleted)
            }
            assertTrue(db.taskDao().getUnsynced().isEmpty())
            val other = testTask(id = "independent")
            db.taskWriter().insert(other)
            val journal = TaskSyncJournal(db)
            val pending = assertNotNull(states.record(recordOwner, "tasks", other.id))
            val sent = journal.proposal(pending)
            assertTrue(sent.needsWrite && !sent.record.isDeleted)
            db.recordTransaction { journal.accepted(pending, sent, sent.record, 1) }
            assertTrue(db.taskDao().getTaskById(other.id)?.isSynced == true)
            assertEquals(0, states.pendingCount(recordOwner))
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun renamedReopenThenDeletionLeavesNoReviewAfterRestart() = runTest {
        checkRenamedReopenDeletion()
        checkRenamedReopenDeletion(lostReply = true)
    }

    @Test
    fun renamedReopenKeepsTheCompetingServerVersionAcrossALostReplyAndDeletion() = runTest {
        checkRenamedReopenDeletion(Rename.BEFORE_REOPEN, lostReply = true)
    }

    @Test
    fun competingRenameAfterReopenAcknowledgementRetainsBothSchedulesOnce() = runTest {
        checkRenamedReopenDeletion(Rename.AFTER_REOPEN)
        checkRenamedReopenDeletion(Rename.AFTER_REOPEN, lostReply = true)
    }

    private enum class Rename { NONE, BEFORE_REOPEN, AFTER_REOPEN }

    private suspend fun checkRenamedReopenDeletion(rename: Rename = Rename.NONE, lostReply: Boolean = false) {
        val file = File.createTempFile("reopen-delete", ".db")
        var db = openRecords(file)
        try {
            db.bindRecords()
            val task = testTask(title = "A")
            db.receiveTask(task.toTaskRecord("open"), 1)
            val writer = db.taskWriter()
            val coordinator = TaskWriteCoordinator(writer)
            val journal = TaskSyncJournal(db)
            val states = db.syncStateDao()
            coordinator.write(task.id, TaskWriteIntent.SetStatus(TaskStatus.DONE))
            val initial = assertNotNull(states.record(recordOwner, "tasks", task.id))
            val done = journal.proposal(initial)
            db.recordTransaction { journal.accepted(initial, done, done.record, 2) }
            val credit = db.taskCompletionDao().getAllTaskCompletionsOnce().single()
            val opening = assertNotNull(writer.getTaskById(task.id))
            val deadline = if (lostReply) startOfDayLocalMillis(2026, 7, 10) else opening.deadline
            val form = TaskFormData(
                "B", opening.content, deadline = deadline, categoryId = task.categoryId,
                status = TaskStatus.TODO, openingTask = opening,
            )
            coordinator.write(task.id, TaskWriteIntent.FormUpdate(form))
            writer.deleteGraph(task.id)
            if (rename == Rename.BEFORE_REOPEN) db.receiveTask(done.record.copy(title = "C", completionId = null), 3)

            val queued = assertNotNull(states.record(recordOwner, "tasks", task.id))
            val reopen = journal.proposal(queued)
            assertEquals(if (rename == Rename.BEFORE_REOPEN) "C" else "A", reopen.record.title)
            assertEquals(TaskStatus.TODO, reopen.record.status)
            assertEquals(deadline?.let(::localToUtc), reopen.record.deadline)
            assertNotEquals(done.record.lifecycleId, reopen.record.lifecycleId)
            assertNull(reopen.event)
            if (lostReply) {
                val attempt = queued.attempt()
                assertTrue(states.replaceRecord(queued, attempt))
                db.close()
                db = openRecords(file)
                db.receiveTask(reopen.record, queued.acknowledgedRevision + 1, assertNotNull(attempt.uncertainOperationId))
            } else db.recordTransaction { journal.accepted(queued, reopen, reopen.record, 3) }

            val serverDeadline = if (lostReply) startOfDayLocalMillis(2026, 7, 11) else deadline
            if (rename == Rename.AFTER_REOPEN) {
                val server = reopen.record.copy(title = "C", deadline = serverDeadline?.let(::localToUtc))
                val pending = assertNotNull(db.syncStateDao().record(recordOwner, "tasks", task.id))
                assertTrue(db.syncStateDao().replaceRecord(pending, pending.attempt()))
                db.receiveTask(server, 4)
                val retained = db.syncStateDao().conflicts(recordOwner, task.id)
                assertEquals(2, retained.size)
                db.receiveTask(server.copy(updatedAt = server.updatedAt + 1), 5)
                assertEquals(retained, db.syncStateDao().conflicts(recordOwner, task.id))
            }
            val next = assertNotNull(db.syncStateDao().record(recordOwner, "tasks", task.id))
            val resumed = TaskSyncJournal(db)
            val deletion = resumed.proposal(next)
            assertTrue(deletion.record.isDeleted)
            assertNull(deletion.result.conflict)
            assertEquals(reopen.record.lifecycleId, deletion.record.lifecycleId)
            assertNull(deletion.event)
            db.recordTransaction { resumed.accepted(next, deletion, deletion.record, next.acknowledgedRevision + 1) }
            db.close()
            db = openRecords(file)
            assertNull(db.taskDao().getTaskById(task.id))
            val deleted = assertNotNull(db.taskDao().findTaskByIdAnyState(task.id))
            assertTrue(deleted.isDeleted && deleted.isSynced)
            assertEquals("B", deleted.title)
            assertEquals(reopen.record.deadline, deleted.deadline)
            assertEquals(credit, db.taskCompletionDao().getAllTaskCompletionsOnce().single())
            assertEquals(0, db.syncStateDao().pendingCount(recordOwner))
            assertEquals(if (rename == Rename.NONE) 0 else 2, db.syncStateDao().reviewCount(recordOwner))
            if (rename != Rename.NONE) {
                val drafts = db.syncStateDao().conflicts(recordOwner, task.id).map { it.review().conflict }
                assertTrue(drafts.all { it.deleted })
                assertEquals(setOf("B", "C"), drafts.map { it.mine.title }.toSet())
                val local = drafts.single { it.mine.title == "B" }
                val server = drafts.single { it.mine.title == "C" }
                assertEquals(deadline, local.mine.deadline)
                assertEquals(reopen.record.deadline, local.deadlineUtc)
                if (rename == Rename.BEFORE_REOPEN) {
                    assertEquals(opening.copy(title = "C"), server.mine)
                } else {
                    assertEquals(serverDeadline, server.mine.deadline)
                    assertEquals(serverDeadline?.let(::localToUtc), server.deadlineUtc)
                }
            }
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun offlineReopenKeepsDistinctCompletionsAndAdvancesEachLifecycleExactlyOnce() = runTest {
        checkRecompletion(competingTitle = false)
    }

    @Test
    fun deferredTitleSurvivesReplayedReopenAndRecompletion() = runTest {
        checkRecompletion(competingTitle = true)
    }

    private suspend fun checkRecompletion(competingTitle: Boolean) {
        val file = File.createTempFile("recompletion", ".db")
        var db = openRecords(file)
        try {
            db.bindRecords()
            val deadline = kotlin.time.Instant.parse("2026-11-01T07:30:00.123Z").toEpochMilliseconds()
            val task = testTask(title = "A", deadline = deadline)
            db.receiveTask(task.toTaskRecord("open"), 1)
            val writer = db.taskWriter()
            val coordinator = TaskWriteCoordinator(writer)
            coordinator.write(task.id, TaskWriteIntent.SetStatus(TaskStatus.DONE))
            coordinator.write(task.id, TaskWriteIntent.SetStatus(TaskStatus.TODO))
            val renamed = if (competingTitle) "B" else "Reopened"
            writer.mutateExisting(task.id) { it.copy(title = renamed, isStarred = !competingTitle) }
            coordinator.write(task.id, TaskWriteIntent.SetStatus(TaskStatus.DONE))
            if (!competingTitle) writer.mutateExisting(task.id) { it.copy(title = "Latest", isStarred = false) }
            val remote = task.copy(title = if (competingTitle) "C" else task.title, updatedAt = task.updatedAt + 1)
            db.receiveTask(remote.toTaskRecord("open"), 2)
            suspend fun pending() = assertNotNull(db.syncStateDao().record(recordOwner, "tasks", task.id))
            val lifecycles = mutableSetOf("open")
            val historyTitles = listOf(task.title, null, if (competingTitle) "C" else renamed)
            val credits = mutableSetOf<TaskCompletion>()
            for ((index, title) in historyTitles.withIndex()) {
                val journal = TaskSyncJournal(db)
                val state = pending()
                val sent = journal.proposal(state)
                assertTrue(sent.needsWrite)
                assertTrue(lifecycles.add(sent.record.lifecycleId))
                assertEquals(if (competingTitle) "C" else "Latest", sent.record.title)
                assertEquals(deadline, sent.record.deadline)
                assertEquals(if (title == null) TaskStatus.TODO else TaskStatus.DONE, sent.record.status)
                assertFalse(sent.record.isStarred)
                assertEquals(title != null, sent.event != null)
                assertEquals(title, sent.historyRecord?.title)
                sent.historyRecord?.let { credits += it.toTaskCompletion() }
                if (competingTitle && index == 1) {
                    val attempt = state.attempt()
                    assertTrue(db.syncStateDao().replaceRecord(state, attempt))
                    db.close()
                    db = openRecords(file)
                    assertEquals(sent.record, TaskSyncJournal(db).proposal(pending()).record)
                    db.receiveTask(sent.record, 4, assertNotNull(attempt.uncertainOperationId))
                    val next = assertNotNull(pending().taskEdit())
                    assertEquals(sent.record.toTask().copy(title = "A"), next.storedBase)
                    assertEquals(TaskStatus.DONE, next.storedMine?.status)
                    assertEquals("B", next.mine.title)
                } else db.recordTransaction { journal.accepted(state, sent, sent.record, 3L + index) }
            }
            if (competingTitle) {
                db.close()
                db = openRecords(file)
                val reviews = ConflictRepositoryImpl(
                    db, RoomAccountStateStore(db), MutexAccountMutationGate(), RecordTrigger,
                    FakeAttachmentFileStorage(), AttachmentFileLeaseRecorder(db.attachmentDao(), db.syncStateDao()),
                )
                val review = reviews.observe().first().single()
                assertEquals(setOf(ConflictField.TITLE), review.conflict.fields)
                assertEquals("A", review.conflict.original.title)
                assertEquals("B", review.conflict.mine.title)
                assertEquals("C", review.conflict.synced.title)
                assertEquals("C", db.taskDao().getTaskById(task.id)?.title)
                assertTrue(reviews.decide(review, ConflictDecision(review.conflict, ConflictField.TITLE, ConflictChoice.MINE)))
                val state = pending()
                val journal = TaskSyncJournal(db)
                val chosen = journal.proposal(state)
                assertTrue(chosen.needsWrite)
                assertNull(chosen.historyRecord)
                assertNull(chosen.record.completionId)
                assertEquals("B", chosen.record.title)
                assertEquals(deadline, chosen.record.deadline)
                assertEquals(state.taskHead()?.lifecycleId, chosen.record.lifecycleId)
                db.recordTransaction { journal.accepted(state, chosen, chosen.record, 6) }
                db.close()
                db = openRecords(file)
                assertEquals(chosen.record.toTask(), db.taskDao().getTaskById(task.id))
            }
            assertEquals(credits, db.taskCompletionDao().getAllTaskCompletionsOnce().toSet())
            assertEquals(2, db.taskCompletionDao().getAllTaskCompletionsOnce().size)
            assertTrue(db.taskCompletionDao().getUnsynced().isEmpty())
            assertEquals(TaskStatus.DONE, db.taskDao().getTaskById(task.id)?.status)
            assertNull(pending().taskEdit())
            assertEquals(0, db.syncStateDao().reviewCount(recordOwner))
            assertEquals(0, db.syncStateDao().pendingCount(recordOwner))
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun pristineInboxCannotClaimAnAccount() = runTest {
        withRecords { db ->
            db.categoryDao().insert(Category(AppConstants.DEFAULT_INBOX_ID, "Inbox"))
            firebaseTestClient { error("A placeholder cannot make a network write") }.use { client ->
                CategorySyncAdapter(db).push(SyncPassContext(client.testSession(epoch = recordOwner.epoch), recordOwner))
            }
            assertEquals(0, db.syncStateDao().pendingCount(recordOwner))
        }
    }

    @Test
    fun taskAndHistoryCommitOnceWithTheReadLifecycleAndNoSeparateHistoryPush() = runTest {
        withRecords { db ->
            val task = testTask()
            val list = testCategory(id = task.categoryId)
            db.categoryDao().insert(list)
            val record = task.toTaskRecord("opening")
            db.receiveTask(record, 3)
            TaskWriteCoordinator(db.taskWriter()).write(task.id, TaskWriteIntent.SetStatus(TaskStatus.DONE))
            val event = db.taskCompletionDao().getUnsynced().single()
            lateinit var pass: SyncPassContext
            var commits = 0
            firebaseTestClient { request ->
                when (request.url.encodedPath.substringAfterLast(':')) {
                    "beginTransaction" -> respond("""{"transaction":"tx"}""")
                    "batchGet" -> {
                        val current = pass.document("tasks", record.fields(TaskRecord.serializer()), 3)
                        val category = pass.document("categories", list.toCategoryRecord().fields(CategoryRecord.serializer()))
                        respond("""[${readyRow()},{"found":$current,"readTime":"$recordTime"},
                          {"found":$category,"readTime":"$recordTime"},
                          {"missing":"$recordRoot/task_completions/${event.id}","readTime":"$recordTime"}]""")
                    }
                    "commit" -> {
                        commits++
                        val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                        val writes = body.getValue("writes").jsonArray.map { it.jsonObject.getValue("update").jsonObject }
                        assertEquals(2, writes.size)
                        val fields = writes.first().getValue("fields").jsonObject
                        assertEquals(JsonPrimitive(event.id), fields.getValue("completionId").jsonObject["stringValue"])
                        assertEquals(JsonPrimitive(event.id), fields.getValue("lifecycleId").jsonObject["stringValue"])
                        assertEquals(JsonPrimitive("$recordRoot/task_completions/${event.id}"), writes.last()["name"])
                        assertEquals(fields["operationId"], writes.last().getValue("fields").jsonObject["operationId"])
                        respond(commitResult(2))
                    }
                    else -> error("Unexpected request")
                }
            }.use { client ->
                pass = SyncPassContext(client.testSession(epoch = recordOwner.epoch), recordOwner)
                TaskSyncAdapter(db).push(pass)
                TaskCompletionSyncAdapter(db).push(pass)
                TaskSyncAdapter(db).push(pass)
                assertEquals(1, commits)
                assertTrue(db.taskDao().getUnsynced().isEmpty())
                assertTrue(db.taskCompletionDao().getUnsynced().isEmpty())
                assertEquals(0, db.syncStateDao().pendingCount(recordOwner))
            }
        }
    }

    @Test
    fun taskFirstPullReusesTheRemoteCreditAndRecoversTheScheduleWriteAfterRestart() = runTest {
        checkTaskFirstPull(endSeries = false)
    }

    @Test
    fun creditedSeriesCompletionIsStaleWhetherPulledOrFoundInTheTransaction() = runTest {
        checkTaskFirstPull(endSeries = true)
        checkTaskFirstPull(endSeries = true, pullCredit = true)
    }

    @Test
    fun creditedProjectedNotificationKeepsTheEarlierOccurrenceActionable() = runTest {
        checkTaskFirstPull(projected = true)
        checkTaskFirstPull(projected = true, pullCredit = true)
    }

    @Test
    fun deletingACreditedProjectedNotificationKeepsTheEarlierAnchorAndImmutableCredit() = runTest {
        checkTaskFirstPull(projected = true, delete = true)
        checkTaskFirstPull(projected = true, delete = true, pullCredit = true)
    }

    @Test
    fun creditedProjectedNotificationRestoresTheEarlierOccurrenceWhileTitleReviewWaits() = runTest {
        checkTaskFirstPull(projected = true, competingTitle = true)
        checkTaskFirstPull(projected = true, competingTitle = true, pullCredit = true)
    }

    private fun committedDocuments(body: JsonObject) = body.getValue("writes").jsonArray.map {
        val update = it.jsonObject.getValue("update").jsonObject
        val stamp = buildJsonObject { put("timestampValue", recordTime) }
        buildJsonObject {
            put("name", update.getValue("name"))
            put("updateTime", recordTime)
            put("fields", JsonObject(update.getValue("fields").jsonObject + ("changedAt" to stamp)))
        }
    }

    private suspend fun checkTaskFirstPull(
        endSeries: Boolean = false, pullCredit: Boolean = false, projected: Boolean = false,
        competingTitle: Boolean = false, delete: Boolean = false,
    ) {
        fun july(day: Int) = startOfDayLocalMillis(2026, 7, day) + 9 * MILLIS_PER_HOUR
        fun utc(day: Int) = localToUtc(july(day))
        fun event(day: Int) = "series:${utc(day)}"
        val task = testTask(id = "series", deadline = utc(10), recurrenceType = RecurrenceType.DAILY, recurrenceInterval = 1)
        val category = testCategory(id = task.categoryId)
        val credit = TaskCompletionRecord(
            event(10), task.id, "Other device", category.id, "Original list", utc(8), utc(10), false, utc(8), utc(8),
        )
        val file = File.createTempFile("task-first", ".db")
        var db = openRecords(file)
        try {
            db.bindRecords()
            db.categoryDao().insert(category)
            db.receiveTask(task.toTaskRecord("open"), 1)
            lateinit var pass: SyncPassContext
            lateinit var current: JsonObject
            lateinit var remoteCredit: JsonObject
            var page = ""
            val writes = mutableListOf<TaskRecord>()
            val events = mutableListOf<JsonObject>()
            firebaseTestClient { request ->
                when (request.url.encodedPath.substringAfterLast(':')) {
                    "runQuery" -> respond(page)
                    "beginTransaction" -> respond("""{"transaction":"tx"}""")
                    "rollback" -> respond("{}")
                    "batchGet" -> {
                        val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                        if ("transaction" !in body) throw IOException("lost verification")
                        val key = body.getValue("documents").jsonArray.map { it.jsonPrimitive.content }
                            .singleOrNull { "/task_completions/" in it }
                        val history = when (key) {
                            null -> ""
                            "$recordRoot/task_completions/${credit.id}" -> """,{"found":$remoteCredit,"readTime":"$recordTime"}"""
                            else -> """,{"missing":"$key","readTime":"$recordTime"}"""
                        }
                        val parent = if (delete) "" else {
                            val list = pass.document("categories", category.toCategoryRecord().fields(CategoryRecord.serializer()))
                            """,{"found":$list,"readTime":"$recordTime"}"""
                        }
                        respond("""[${readyRow()},{"found":$current,"readTime":"$recordTime"}$parent$history]""")
                    }
                    "commit" -> {
                        val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                        val updates = committedDocuments(body)
                        current = updates.first()
                        writes += pass.gateway.decode(current, "$recordRoot/tasks/series").decode(TaskRecord.serializer())
                        events.addAll(updates.drop(1))
                        if (!projected && writes.size == 2) throw IOException("lost schedule reply")
                        respond(commitResult(updates.size))
                    }
                    else -> {
                        assertTrue(request.url.encodedPath.endsWith("/tasks/series"))
                        respond(current.toString())
                    }
                }
            }.use { client ->
                pass = SyncPassContext(client.testSession(epoch = recordOwner.epoch), recordOwner)
                val moved = task.copy(deadline = utc(9)).toTaskRecord(credit.id, credit.id, utc(8))
                current = pass.document("tasks", moved.fields(TaskRecord.serializer()), 2)
                page = pageOf(current)
                val adapter = TaskSyncAdapter(db)
                adapter.pull(pass)
                assertTrue(db.taskCompletionDao().getAllTaskCompletionsOnce().isEmpty())
                val writer = db.taskWriter()
                val coordinator = TaskWriteCoordinator(writer)
                val fields = credit.fields(TaskCompletionRecord.serializer())
                if (projected) {
                    coordinator.write(task.id, TaskWriteIntent.NotificationMarkDone(july(10)))
                    val states = db.syncStateDao()
                    val pending = assertNotNull(states.record(recordOwner, "tasks", task.id))
                    val proposal = TaskSyncJournal(db).proposal(pending)
                    assertEquals(credit.id, proposal.event?.id)
                    assertEquals(utc(10), proposal.record.advanceFrom)
                    assertEquals(utc(11), proposal.record.deadline)
                    remoteCredit = pass.document("task_completions", fields)
                    if (pullCredit || competingTitle) writer.mutateExisting(task.id) { it.copy(title = "Keep me") }
                    if (competingTitle) {
                        val other = moved.copy(title = "New title", completionId = null, advanceFrom = null)
                        current = pass.document("tasks", other.fields(TaskRecord.serializer()), 3)
                        page = pageOf(current)
                        adapter.pull(pass)
                    }
                    if (pullCredit) {
                        page = pageOf(remoteCredit)
                        TaskCompletionSyncAdapter(db).pull(pass)
                    }
                    if (delete) writer.deleteGraph(task.id)
                    adapter.push(pass)
                    adapter.push(pass)
                    if (delete) {
                        val deleted = writes.single()
                        assertTrue(deleted.isDeleted)
                        assertEquals(utc(9), deleted.deadline)
                        assertEquals(moved.lifecycleId, deleted.lifecycleId)
                        assertNull(deleted.completionId)
                        assertTrue(events.isEmpty())
                        assertEquals(credit.toTaskCompletion(), db.taskCompletionDao().getAllTaskCompletionsOnce().single())
                        assertNull(db.taskDao().getTaskById(task.id))
                        assertEquals(0, states.pendingCount(recordOwner))
                        return@use
                    }
                    if (competingTitle) {
                        assertEquals(utc(9), db.taskDao().getTaskById(task.id)?.deadline)
                        db.close()
                        db = openRecords(file)
                        val resumed = TaskSyncAdapter(db)
                        page = pageOf(current)
                        resumed.pull(pass)
                        resumed.push(pass)
                        val active = assertNotNull(db.taskDao().getTaskById(task.id))
                        assertEquals(utc(9), active.deadline)
                        assertEquals("New title", active.title)
                        val pendingTitle = db.syncStateDao().conflicts(recordOwner, task.id).single().review()
                        assertTrue(pendingTitle.choices.isEmpty())
                        assertEquals(setOf(ConflictField.TITLE), pendingTitle.conflict.fields)
                        assertEquals("Keep me", pendingTitle.conflict.mine.title)
                        val edit = assertNotNull(db.syncStateDao().record(recordOwner, "tasks", task.id)?.taskEdit())
                        assertNull(edit.completion)
                        assertEquals(setOf(ConflictField.TITLE), edit.fields)
                        assertEquals(credit.toTaskCompletion(), db.taskCompletionDao().getAllTaskCompletionsOnce().single())
                        assertTrue(writes.isEmpty() && events.isEmpty())
                        TaskWriteCoordinator(db.taskWriter()).write(task.id, TaskWriteIntent.CompleteOccurrence(july(9)))
                        resumed.push(pass)
                        assertEquals(event(9), writes.single().completionId)
                        assertEquals(utc(11), writes.single().deadline)
                        assertEquals("New title", writes.single().title)
                        assertEquals(1, events.size)
                        val retained = db.syncStateDao().conflicts(recordOwner, task.id).single().review()
                        assertEquals("Keep me", retained.conflict.mine.title)
                        return@use
                    }
                    val active = assertNotNull(db.taskDao().getTaskById(task.id))
                    assertEquals(utc(9), active.deadline)
                    assertEquals(if (pullCredit) "Keep me" else task.title, active.title)
                    assertTrue(active.isSynced)
                    assertEquals(credit.toTaskCompletion(), db.taskCompletionDao().getAllTaskCompletionsOnce().single())
                    assertEquals(0, states.pendingCount(recordOwner))
                    assertTrue(events.isEmpty())
                    if (pullCredit) {
                        assertEquals(active.toTaskRecord(moved.lifecycleId), writes.single())
                    } else {
                        assertTrue(writes.isEmpty())
                        assertEquals(moved, states.record(recordOwner, "tasks", task.id)?.taskHead())
                    }
                    coordinator.write(task.id, TaskWriteIntent.CompleteOccurrence(july(9)))
                    adapter.push(pass)
                    assertEquals(event(9), writes.last().completionId)
                    assertEquals(utc(11), writes.last().deadline)
                    assertEquals(1, events.size)
                    assertEquals(0, states.pendingCount(recordOwner))
                    return@use
                }
                coordinator.write(task.id, TaskWriteIntent.CompleteOccurrence(july(9)))
                val second = when {
                    !endSeries -> TaskWriteIntent.CompleteOccurrence(july(10))
                    pullCredit -> TaskWriteIntent.ApplyFormAndComplete(
                        TaskFormData(task.title, task.content, deadline = july(10), recurrence = RecurrenceType.DAILY,
                            categoryId = task.categoryId, status = TaskStatus.DONE, openingTask = writer.getTaskById(task.id)),
                        july(10), FormCompletionScope.SERIES,
                    )
                    else -> TaskWriteIntent.CompleteSeries(july(10))
                }
                coordinator.write(task.id, second)
                writer.mutateExisting(task.id) { it.copy(title = "Keep me") }
                val provisional = assertNotNull(db.taskCompletionDao().findTaskCompletionByIdAnyState(credit.id))
                assertFalse(provisional.isSynced)
                remoteCredit = pass.document("task_completions", fields + ("occurrenceAt" to JsonNull))
                assertFailsWith<FirebaseException> { adapter.push(pass) }
                assertEquals(event(9), writes.single().completionId)
                assertEquals(provisional, db.taskCompletionDao().findTaskCompletionByIdAnyState(credit.id))
                remoteCredit = pass.document("task_completions", fields)
                if (pullCredit) {
                    page = pageOf(remoteCredit)
                    TaskCompletionSyncAdapter(db).pull(pass)
                }
                assertEquals(FirebaseFailure.UNCERTAIN, assertFailsWith<FirebaseException> { adapter.push(pass) }.failure)
                assertEquals(credit.toTaskCompletion(), db.taskCompletionDao().findTaskCompletionByIdAnyState(credit.id))
                if (!endSeries) coordinator.write(task.id, TaskWriteIntent.CompleteOccurrence(july(11)))
                db.close()
                db = openRecords(file)
                val resumed = TaskSyncAdapter(db)
                page = pageOf(current)
                resumed.pull(pass)
                resumed.push(pass)
                if (endSeries) {
                    val active = assertNotNull(db.taskDao().getTaskById(task.id))
                    assertEquals("Keep me", active.title)
                    assertEquals(TaskStatus.TODO, active.status)
                    assertEquals(RecurrenceType.DAILY, active.recurrenceType)
                    assertEquals(utc(10), active.deadline)
                    assertEquals(listOf(event(9), null), writes.map { it.completionId })
                    assertEquals(event(9), writes.last().lifecycleId)
                    assertNull(writes.last().advanceFrom)
                    assertEquals(1, events.size)
                    assertEquals(0, db.syncStateDao().pendingCount(recordOwner))
                    val next = TaskWriteCoordinator(db.taskWriter())
                    next.write(task.id, TaskWriteIntent.CompleteOccurrence(july(10)))
                    assertEquals(utc(11), db.taskDao().getTaskById(task.id)?.deadline)
                    assertTrue(db.taskCompletionDao().getUnsynced().isEmpty())
                    next.write(task.id, TaskWriteIntent.CompleteOccurrence(july(11)))
                    resumed.push(pass)
                    assertEquals(event(11), writes.last().completionId)
                    assertEquals(utc(12), writes.last().deadline)
                    assertEquals(credit.toTaskCompletion(), db.taskCompletionDao().findTaskCompletionByIdAnyState(credit.id))
                    assertEquals(0, db.syncStateDao().pendingCount(recordOwner))
                    return@use
                }
                assertEquals(listOf(utc(10), utc(11), utc(12)), writes.map { it.deadline })
                assertEquals(listOf(event(9), null, event(11)), writes.map { it.completionId })
                assertEquals(listOf(event(9), event(9), event(11)), writes.map { it.lifecycleId })
                assertEquals(listOf(utc(9), null, utc(11)), writes.map { it.advanceFrom })
                assertEquals("Keep me", writes.last().title)
                assertEquals(
                    listOf(9, 11).map { "$recordRoot/task_completions/${event(it)}" },
                    events.map { it.getValue("name").jsonPrimitive.content },
                )
                val history = TaskCompletionSyncAdapter(db)
                page = pageOf(events.first(), remoteCredit, events.last())
                history.pull(pass)
                history.push(pass)
                page = pageOf(current)
                resumed.pull(pass)
                resumed.push(pass)
                val rows = db.taskCompletionDao().getAllTaskCompletionsOnce()
                assertEquals(3, writes.size)
                assertEquals(3, rows.size)
                assertTrue(rows.all { it.isSynced })
                assertEquals(credit.toTaskCompletion(), rows.single { it.id == credit.id })
                assertEquals(writes.last().toTask(), db.taskDao().getTaskById(task.id))
                assertEquals(0, db.syncStateDao().pendingCount(recordOwner))
            }
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun newerScheduleSupersedesTheAdvanceWithoutLosingTheCreditOrTitle() = runTest {
        withRecords { db ->
            val task = testTask(
                deadline = localToUtc(startOfDayLocalMillis(2026, 7, 10)),
                recurrenceType = RecurrenceType.DAILY, recurrenceInterval = 1,
            )
            db.receiveTask(task.toTaskRecord("open"), 1)
            val writer = db.taskWriter()
            val occurrence = checkNotNull(writer.getTaskById(task.id)?.deadline)
            TaskWriteCoordinator(writer).write(task.id, TaskWriteIntent.CompleteOccurrence(occurrence))
            writer.mutateExisting(task.id) { it.copy(title = "Local title") }
            val credit = db.taskCompletionDao().getUnsynced().single().toTaskCompletionRecord().copy(title = "Original")
            var page = ""
            firebaseTestClient { respond(page) }.use { client ->
                val pass = SyncPassContext(client.testSession(epoch = recordOwner.epoch), recordOwner)
                page = pageOf(pass.document("task_completions", credit.fields(TaskCompletionRecord.serializer())))
                TaskCompletionSyncAdapter(db).pull(pass)
            }
            val states = db.syncStateDao()
            val journal = TaskSyncJournal(db)
            val pending = checkNotNull(states.record(recordOwner, "tasks", task.id))
            assertNull(journal.proposal(pending).event)
            assertTrue(states.replaceRecord(pending, pending.attempt()))
            val later = task.copy(deadline = localToUtc(startOfDayLocalMillis(2026, 7, 20)))
            db.receiveTask(later.toTaskRecord("new"), 2)
            val sent = journal.proposal(checkNotNull(states.record(recordOwner, "tasks", task.id)))
            assertEquals("Local title", sent.record.title)
            assertEquals(later.deadline, sent.record.deadline)
            assertEquals("new", sent.record.lifecycleId)
            assertNull(sent.record.completionId)
            assertNull(sent.record.advanceFrom)
            assertEquals(credit.toTaskCompletion(), db.taskCompletionDao().getAllTaskCompletionsOnce().single())
        }
    }

    @Test
    fun concurrentRecurringAdvanceDropsOnlyTheProvisionalEventAndKeepsTheTitle() = runTest {
        withRecords { db ->
            val task = testTask(deadline = 1_800_000_000_000, recurrenceType = RecurrenceType.DAILY, recurrenceInterval = 1)
            db.receiveTask(task.toTaskRecord("first"), 1)
            val tasks = db.taskWriter()
            val occurrence = checkNotNull(tasks.getTaskById(task.id)?.deadline)
            TaskWriteCoordinator(tasks).write(task.id, TaskWriteIntent.CompleteOccurrence(occurrence))
            val event = db.taskCompletionDao().getUnsynced().single()
            tasks.mutateExisting(task.id) { it.copy(title = "unrelated") }
            val advanced = checkNotNull(db.taskDao().getTaskById(task.id))
            val remote = advanced.copy(title = task.title).toTaskRecord(event.id, event.id)
            db.receiveTask(remote.copy(advanceFrom = event.occurrenceAt), 2)
            assertTrue(db.taskCompletionDao().getAllTaskCompletionsOnce().isEmpty())
            val pending = db.taskDao().getUnsynced().single()
            assertEquals("unrelated", pending.title)
            assertEquals(advanced.deadline, pending.deadline)
            assertNull(db.syncStateDao().record(recordOwner, "tasks", task.id)?.taskEdit()?.completion)
        }
    }

    @Test
    fun explicitShortlistFollowsTheRecurringAdvanceAcrossRestart() = runTest {
        val file = File.createTempFile("shortlist", ".db")
        var db = openRecords(file)
        try {
            db.bindRecords()
            val task = testTask(
                deadline = localToUtc(startOfDayLocalMillis(2026, 7, 9)),
                recurrenceType = RecurrenceType.DAILY, recurrenceInterval = 1,
            ).copy(isShortlisted = true)
            db.receiveTask(task.toTaskRecord("open"), 1)
            val writer = db.taskWriter()
            val occurrence = assertNotNull(writer.getTaskById(task.id)?.deadline)
            TaskWriteCoordinator(writer).write(task.id, TaskWriteIntent.CompleteOccurrence(occurrence))
            assertEquals(false, writer.getTaskById(task.id)?.isShortlisted)
            writer.mutateExisting(task.id) { it.copy(isShortlisted = true) }
            val advanced = assertNotNull(db.taskDao().getTaskById(task.id))
            assertTrue(advanced.isShortlisted)
            assertNotEquals(task.deadline, advanced.deadline)
            db.close()
            db = openRecords(file)
            assertEquals(advanced, db.taskDao().getTaskById(task.id))
            val event = db.taskCompletionDao().getUnsynced().single()
            val journal = TaskSyncJournal(db)
            for (revision in 2L..3L) {
                val state = assertNotNull(db.syncStateDao().record(recordOwner, "tasks", task.id))
                val sent = journal.proposal(state)
                assertTrue(sent.needsWrite)
                assertEquals(revision == 3L, sent.record.isShortlisted)
                assertEquals(if (revision == 2L) event.id else null, sent.record.completionId)
                assertEquals(event.id, sent.record.lifecycleId)
                assertEquals(advanced.deadline, sent.record.deadline)
                db.recordTransaction { journal.accepted(state, sent, sent.record, revision) }
                assertEquals(true, db.taskDao().getTaskById(task.id)?.isShortlisted)
            }
            assertEquals(event.copy(isSynced = true), db.taskCompletionDao().getAllTaskCompletionsOnce().single())
            assertEquals(0, db.syncStateDao().pendingCount(recordOwner))
        } finally {
            db.close()
            file.delete()
        }
    }

    private suspend fun AppDatabase.receiveCreditHead(
        newer: TaskRecord, revision: Long, credit: TaskCompletionRecord, operation: String, expectedReads: Int,
        checkMismatch: RecordSyncState? = null, pushFirst: Boolean = false,
    ) {
        lateinit var head: JsonObject
        lateinit var proof: JsonObject
        var reads = 0
        firebaseTestClient { request ->
            val path = request.url.encodedPath
            when {
                path.endsWith(":runQuery") -> respond(pageOf(head))
                path.endsWith("/tasks/${newer.id}") -> respond(head.toString())
                "/task_completions/" in path -> {
                    reads++
                    respond(proof.toString())
                }
                else -> error("Unexpected write while receiving a completed task")
            }
        }.use { client ->
            val pass = SyncPassContext(client.testSession(epoch = recordOwner.epoch), recordOwner)
            head = pass.document(
                "tasks", newer.fields(TaskRecord.serializer()), revision,
                if (newer.completionId == credit.id) operation else "other",
            )
            val adapter = TaskSyncAdapter(this)
            val fields = credit.fields(TaskCompletionRecord.serializer())
            if (checkMismatch != null) {
                val altered = fields + ("title" to JsonPrimitive("wrong"))
                proof = pass.document("task_completions", altered, operation = operation)
                assertEquals(FirebaseFailure.MALFORMED, assertFailsWith<FirebaseException> { adapter.push(pass) }.failure)
                assertEquals(1, reads)
                assertEquals(checkMismatch, syncStateDao().record(recordOwner, "tasks", newer.id))
                reads = 0
            }
            proof = pass.document("task_completions", fields, operation = operation)
            if (pushFirst) adapter.push(pass) else adapter.pull(pass)
            adapter.pull(pass)
            assertEquals(expectedReads, reads)
        }
    }

    @Test
    fun overtakenCompletionDoesNotReplayTheConfirmedRenameOnAnActiveTask() = runTest {
        checkActiveCredit(RecurrenceType.DAILY)
        checkActiveCredit(RecurrenceType.NONE, historyFirst = true)
    }

    @Test
    fun overtakenCompletionRetainsOnlyGenuineLocalWorkAgainstTheProvedBaseline() = runTest {
        checkActiveCredit(RecurrenceType.DAILY, laterTitle = "D")
        checkActiveCredit(RecurrenceType.DAILY, independent = true)
        checkActiveCredit(RecurrenceType.DAILY, deferredTitle = "C")
    }

    private suspend fun checkActiveCredit(
        recurrence: RecurrenceType, laterTitle: String? = null, independent: Boolean = false, historyFirst: Boolean = false,
        deferredTitle: String? = null,
    ) {
        val file = File.createTempFile("active-credit", ".db")
        var db = openRecords(file)
        try {
            db.bindRecords()
            val first = startOfDayLocalMillis(2026, 7, 9)
            val daily = recurrence == RecurrenceType.DAILY
            val task = testTask(
                title = "A", deadline = localToUtc(first), recurrenceType = recurrence, recurrenceInterval = if (daily) 1 else 0,
            )
            db.categoryDao().insert(testCategory(id = task.categoryId))
            db.receiveTask(task.toTaskRecord("open"), 1)
            val writer = db.taskWriter()
            val form = TaskFormData(
                "B", task.content, deadline = first, recurrence = recurrence, status = TaskStatus.DONE,
                openingTask = writer.getTaskById(task.id),
            )
            val intent = if (daily) TaskWriteIntent.ApplyFormAndComplete(form, first, FormCompletionScope.OCCURRENCE)
                else TaskWriteIntent.FormUpdate(form)
            TaskWriteCoordinator(writer).write(task.id, intent)
            if (deferredTitle != null) {
                db.categoryDao().insert(testCategory(id = "moved"))
                writer.mutateExisting(task.id) { it.copy(categoryId = "moved") }
                db.receiveTask(task.copy(title = deferredTitle).toTaskRecord("open"), 2)
            }
            val states = db.syncStateDao()
            val pending = assertNotNull(states.record(recordOwner, "tasks", task.id))
            val sent = TaskSyncJournal(db).proposal(pending)
            val attempt = pending.attempt()
            assertTrue(states.replaceRecord(pending, attempt))
            val event = assertNotNull(sent.historyRecord)
            assertEquals(deferredTitle ?: "B", event.title)
            assertEquals(task.categoryId, event.categoryId)
            assertEquals(testCategory(id = task.categoryId).name, event.categoryName)
            if (deferredTitle != null) assertEquals("moved", sent.record.categoryId)
            assertEquals(event.id, sent.record.lifecycleId)
            if (laterTitle != null) writer.mutateExisting(task.id) { it.copy(title = laterTitle) }
            val newer = sent.record.copy(
                title = when {
                    independent -> "C"
                    deferredTitle != null -> "B"
                    else -> "A"
                },
                completionId = null, advanceFrom = null,
                updatedAt = sent.record.updatedAt + 1,
            )
            val credit = if (independent) event.copy(title = "A") else event
            val operation = if (independent) "other-credit" else assertNotNull(attempt.uncertainOperationId)
            db.close()
            db = openRecords(file)
            var page = ""
            firebaseTestClient { request ->
                assertTrue(request.url.encodedPath.endsWith(":runQuery"))
                respond(page)
            }.use { client ->
                val pass = SyncPassContext(client.testSession(epoch = recordOwner.epoch), recordOwner)
                val proof = pass.document("task_completions", credit.fields(TaskCompletionRecord.serializer()), operation = operation)
                page = pageOf(proof)
                if (historyFirst) TaskCompletionSyncAdapter(db).pull(pass)
                db.receiveCreditHead(
                    newer, assertNotNull(attempt.uncertainRevision) + 1, credit, operation, expectedReads = 1, pushFirst = !daily,
                    checkMismatch = attempt.takeIf { daily && !independent && laterTitle == null },
                )
                val stored = db.syncStateDao().record(recordOwner, "task_completions", event.id)
                if (historyFirst) assertNotNull(stored) else assertNull(stored)
                TaskSyncAdapter(db).push(pass)
                TaskCompletionSyncAdapter(db).pull(pass)
                db.close()
                db = openRecords(file)
                TaskSyncAdapter(db).push(pass)
                TaskCompletionSyncAdapter(db).push(pass)
            }
            val saved = assertNotNull(db.syncStateDao().record(recordOwner, "tasks", task.id))
            assertEquals(newer, saved.taskHead())
            assertNull(saved.uncertainOperationId)
            val visible = assertNotNull(db.taskDao().getTaskById(task.id))
            assertEquals(newer.title, visible.title)
            assertEquals(if (daily) TaskStatus.TODO else TaskStatus.DONE, visible.status)
            assertEquals(localToUtc(if (daily) startOfDayLocalMillis(2026, 7, 10) else first), visible.deadline)
            assertEquals(listOf(credit.toTaskCompletion()), db.taskCompletionDao().getAllTaskCompletionsOnce())
            val reviews = db.syncStateDao().conflicts(recordOwner, task.id)
            if (independent || laterTitle != null) {
                val conflict = reviews.single().review().conflict
                assertEquals(setOf(ConflictField.TITLE), conflict.fields)
                assertEquals(if (independent) "A" else "B", conflict.original.title)
                assertEquals(laterTitle ?: "B", conflict.mine.title)
                assertEquals(newer.title, conflict.synced.title)
                assertNull(assertNotNull(saved.taskEdit()).completion)
            } else {
                assertTrue(reviews.isEmpty())
                assertEquals(0, db.syncStateDao().pendingCount(recordOwner))
                assertEquals(newer.toTask(), visible)
            }
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun twoSavesKeepCompletionWithTheDisputedDeadlineWhilePrioritySyncs() = runTest {
        checkDeferredSchedule(ConflictChoice.MINE)
        checkDeferredSchedule(ConflictChoice.SYNCED)
    }

    @Test
    fun shortlistAfterLaterBelongsToTheDisplayedOpenTask() = runTest {
        checkDeferredSchedule(ConflictChoice.SYNCED, shortlist = true)
        checkDeferredSchedule(ConflictChoice.SYNCED, FormCompletionScope.SERIES, shortlist = true)
        checkDeferredSchedule(ConflictChoice.MINE, shortlist = true)
    }

    @Test
    fun shortlistDuringAnUncertainEditStaysWithTheReviewedOccurrence() = runTest {
        withRecords { db ->
            fun july(day: Int) = startOfDayLocalMillis(2026, 7, day)
            val task = testTask(deadline = localToUtc(july(10)), recurrenceType = RecurrenceType.DAILY, recurrenceInterval = 1)
            db.receiveTask(task.toTaskRecord("open"), 1)
            val writer = db.taskWriter()
            val actions = TaskWriteCoordinator(writer)
            writer.mutateExisting(task.id) { it.copy(deadline = july(13)) }
            actions.write(task.id, TaskWriteIntent.CompleteSeries(july(13)))
            db.receiveTask(task.copy(deadline = localToUtc(july(14))).toTaskRecord("open"), 2)
            actions.write(task.id, TaskWriteIntent.SetStarred(true))
            suspend fun state() = assertNotNull(db.syncStateDao().record(recordOwner, "tasks", task.id))
            val journal = TaskSyncJournal(db)
            val before = state()
            val sent = journal.proposal(before)
            val attempt = before.attempt()
            assertTrue(db.syncStateDao().replaceRecord(before, attempt))
            actions.write(task.id, TaskWriteIntent.SetShortlisted(true))
            assertEquals(sent.record, journal.proposal(state()).record)
            db.receiveTask(sent.record, 3, assertNotNull(attempt.uncertainOperationId))
            val pending = journal.proposal(state())
            assertTrue(pending.needsWrite)
            assertEquals(sent.record.copy(isShortlisted = true, updatedAt = pending.record.updatedAt), pending.record)
            assertNull(pending.historyRecord)

            val moved = sent.record.copy(deadline = localToUtc(july(15)))
            db.receiveTask(moved, 4)
            assertFalse(assertNotNull(writer.getTaskById(task.id)).isShortlisted)
            assertFalse(journal.proposal(state()).needsWrite)
            actions.write(task.id, TaskWriteIntent.SetShortlisted(true))
            actions.write(task.id, TaskWriteIntent.SetStarred(false))
            val reopened = moved.copy(lifecycleId = "reopened")
            db.receiveTask(reopened, 5)
            val visible = assertNotNull(writer.getTaskById(task.id))
            assertFalse(visible.isShortlisted)
            assertFalse(visible.isStarred)
            val latest = state()
            val remaining = journal.proposal(latest)
            assertEquals(reopened.copy(isStarred = false, updatedAt = remaining.record.updatedAt), remaining.record)
            assertNull(remaining.historyRecord)
            db.recordTransaction { journal.accepted(latest, remaining, remaining.record, 6) }
            assertEquals(remaining.record.toTask(), db.taskDao().getTaskById(task.id))
            assertTrue(db.taskCompletionDao().getAllTaskCompletionsOnce().isEmpty())
            assertEquals(0, db.syncStateDao().pendingCount(recordOwner))
            assertEquals(0, db.syncStateDao().reviewCount(recordOwner))
        }
    }

    @Test
    fun starAfterUncertainCompletionSyncsAndItsReversalSurvivesUseSynced() = runTest {
        checkDeferredSchedule(ConflictChoice.SYNCED, offline = OfflineEdit.INTERRUPTED_COMPLETION)
    }

    @Test
    fun starOnQueuedReopenSyncsAndItsReversalSurvivesUseSynced() = runTest {
        checkDeferredSchedule(ConflictChoice.SYNCED, offline = OfflineEdit.REOPEN)
    }

    @Test
    fun reminderReviewKeepsLaterEditsWhenTheRecurringCompletionIsRejected() = runTest {
        checkDeferredSchedule(ConflictChoice.SYNCED, FormCompletionScope.SERIES, OfflineEdit.INTERRUPTED_COMPLETION)
        checkDeferredSchedule(ConflictChoice.SYNCED, FormCompletionScope.OCCURRENCE, OfflineEdit.INTERRUPTED_COMPLETION)
    }

    @Test
    fun settledAttemptCanGroupAnOrdinaryCompletionButAMovedOccurrenceStillNeedsItsAnchor() = runTest {
        checkDeferredSchedule(ConflictChoice.MINE, offline = OfflineEdit.INTERRUPTED_MOVE)
        checkDeferredSchedule(ConflictChoice.MINE, FormCompletionScope.SERIES)
        checkDeferredSchedule(ConflictChoice.SYNCED, FormCompletionScope.SERIES, serverRecurring = false)
    }

    @Test
    fun ordinaryCompletionMustRemoveTheNewServerAnchorBeforeItsCredit() = runTest {
        checkDeferredSchedule(ConflictChoice.MINE, serverRecurring = true)
        checkDeferredSchedule(ConflictChoice.SYNCED, serverRecurring = true)
        checkDeferredSchedule(ConflictChoice.MINE, serverRecurring = true, overtaken = true)
    }

    @Test
    fun matchingTheOpenAnchorKeepsTheDeferredSeriesDecisionAcrossRestart() = runTest {
        checkDeferredSchedule(ConflictChoice.MINE, FormCompletionScope.SERIES, matchingAnchor = true)
        checkDeferredSchedule(ConflictChoice.SYNCED, FormCompletionScope.SERIES, matchingAnchor = true)
    }

    @Test
    fun identicalNextDeadlinesStillRequireAChoiceForTheMovedOccurrenceCredit() = runTest {
        checkDeferredSchedule(ConflictChoice.MINE, FormCompletionScope.OCCURRENCE)
        checkDeferredSchedule(ConflictChoice.SYNCED, FormCompletionScope.OCCURRENCE)
    }

    @Test
    fun matchingTheIntermediateAnchorCannotReviveARejectedSeriesCompletion() = runTest {
        withRecords { db ->
            fun july(day: Int) = startOfDayLocalMillis(2026, 7, day)
            val task = testTask(deadline = localToUtc(july(10)), recurrenceType = RecurrenceType.DAILY, recurrenceInterval = 1)
            db.categoryDao().insert(testCategory(id = task.categoryId))
            db.receiveTask(task.toTaskRecord("open"), 1)
            val writer = db.taskWriter()
            writer.mutateExisting(task.id) { it.copy(deadline = july(13)) }
            TaskWriteCoordinator(writer).write(task.id, TaskWriteIntent.CompleteSeries(july(13)))
            db.receiveTask(task.copy(deadline = localToUtc(july(14))).toTaskRecord("open"), 2)
            val reviews = ConflictRepositoryImpl(
                db, RoomAccountStateStore(db), MutexAccountMutationGate(), RecordTrigger,
                FakeAttachmentFileStorage(), AttachmentFileLeaseRecorder(db.attachmentDao(), db.syncStateDao()),
            )
            val review = reviews.observe().first().single()
            assertEquals(TaskStatus.DONE, review.conflict.mine.status)
            assertTrue(reviews.decide(review, ConflictDecision(review.conflict, ConflictField.SCHEDULE, ConflictChoice.SYNCED)))
            val open = task.copy(deadline = localToUtc(july(13))).toTaskRecord("open")
            db.receiveTask(open, 3)
            assertEquals(open.toTask(), db.taskDao().getTaskById(task.id))
            assertTrue(db.taskCompletionDao().getAllTaskCompletionsOnce().isEmpty())
            assertEquals(0, db.syncStateDao().pendingCount(recordOwner))
            assertEquals(0, db.syncStateDao().reviewCount(recordOwner))
        }
    }

    private enum class OfflineEdit { INTERRUPTED_MOVE, INTERRUPTED_COMPLETION, REOPEN }

    private suspend fun checkDeferredSchedule(
        choice: ConflictChoice, scope: FormCompletionScope? = null, offline: OfflineEdit? = null,
        serverRecurring: Boolean = scope != null, overtaken: Boolean = false, matchingAnchor: Boolean = false,
        shortlist: Boolean = false,
    ) {
        val recurring = scope != null
        val advance = scope == FormCompletionScope.OCCURRENCE
        val reopen = offline == OfflineEdit.REOPEN
        val interrupted = offline != null && !reopen
        val completedFirst = reopen || offline == OfflineEdit.INTERRUPTED_COMPLETION
        val reminderOnly = recurring && completedFirst
        val starOnly = reminderOnly && !advance
        val linked = recurring && !completedFirst
        val ordered = (recurring || serverRecurring) && !matchingAnchor && !reminderOnly
        val file = File.createTempFile("two-saves", ".db")
        var db = openRecords(file)
        try {
            db.bindRecords()
            val friday = startOfDayLocalMillis(2026, 7, 10)
            val monday = startOfDayLocalMillis(2026, 7, 13)
            val tuesday = startOfDayLocalMillis(2026, 7, 14)
            val syncedDeadline = if (reminderOnly) friday else tuesday
            val task = testTask(
                priority = if (starOnly) TaskPriority.HIGH else TaskPriority.LOW,
                deadline = localToUtc(friday),
                recurrenceType = if (recurring) RecurrenceType.DAILY else RecurrenceType.NONE,
                recurrenceInterval = if (recurring) 1 else 0,
            )
            val category = testCategory(id = task.categoryId)
            db.categoryDao().insert(category)
            db.receiveTask(task.toTaskRecord("open"), 1)
            val writer = db.taskWriter()
            val coordinator = TaskWriteCoordinator(writer)
            val moved = TaskFormData(
                task.title, task.content, priority = task.priority, deadline = monday, recurrence = task.recurrenceType,
                categoryId = task.categoryId, openingTask = assertNotNull(writer.getTaskById(task.id)),
            )
            val firstIntent = when {
                !completedFirst -> TaskWriteIntent.FormUpdate(moved)
                advance -> TaskWriteIntent.CompleteOccurrence(friday)
                recurring -> TaskWriteIntent.CompleteSeries(friday)
                else -> TaskWriteIntent.SetStatus(TaskStatus.DONE)
            }
            coordinator.write(task.id, firstIntent)
            suspend fun state() = assertNotNull(db.syncStateDao().record(recordOwner, "tasks", task.id))
            val first = state()
            if (interrupted) assertTrue(db.syncStateDao().replaceRecord(first, first.attempt()))
            val laterTitle = if (completedFirst && advance) "After advance" else task.title
            if (completedFirst) {
                if (reopen) coordinator.write(task.id, TaskWriteIntent.Reopen)
                if (advance) coordinator.write(task.id, TaskWriteIntent.SetShortlisted(true))
                coordinator.write(task.id, TaskWriteIntent.SetStarred(true))
                if (!starOnly) {
                    writer.mutateExisting(task.id) { it.copy(priority = TaskPriority.HIGH, title = laterTitle) }
                }
            } else {
                val done = moved.copy(
                    title = if (recurring) "Local" else task.title, priority = TaskPriority.HIGH, status = TaskStatus.DONE,
                    openingTask = assertNotNull(writer.getTaskById(task.id)),
                )
                val intent = if (scope != null) TaskWriteIntent.ApplyFormAndComplete(done, monday, scope)
                    else TaskWriteIntent.FormUpdate(done)
                coordinator.write(task.id, intent)
            }
            val event = db.taskCompletionDao().getUnsynced().single()
            val occurrence = if (reminderOnly) friday else monday
            assertEquals(if (recurring) localToUtc(occurrence) else null, event.occurrenceAt)
            val reopened = if (reopen) {
                val queued = state()
                assertNull(queued.uncertainOperationId)
                val step = assertNotNull(queued.taskEdit()).following.single()
                assertEquals(event.id, step.base.lifecycleId)
                assertNotEquals(event.id, step.nextLifecycle)
                assertTrue(ConflictField.STARRED in step.fields)
                step
            } else null
            if (interrupted) {
                val retry = TaskSyncJournal(db).proposal(state())
                assertEquals(task.title, event.title)
                assertEquals(task.priority, retry.record.priority)
                assertEquals(task.title, retry.record.title)
                assertFalse(retry.record.isStarred)
                assertFalse(retry.record.isShortlisted)
                assertEquals(if (completedFirst && !advance) TaskStatus.DONE else TaskStatus.TODO, retry.record.status)
                assertEquals(if (completedFirst) event.toTaskCompletionRecord() else null, retry.historyRecord)
            }

            lateinit var pass: SyncPassContext
            lateinit var current: JsonObject
            val writes = mutableListOf<TaskRecord>()
            val events = mutableListOf<TaskCompletionRecord>()
            firebaseTestClient { request ->
                when (request.url.encodedPath.substringAfterLast(':')) {
                    "runQuery" -> respond(pageOf(current))
                    "beginTransaction" -> respond("""{"transaction":"tx"}""")
                    "batchGet" -> {
                        val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                        if ("transaction" !in body) throw IOException("lost verification")
                        val parent = pass.document("categories", category.toCategoryRecord().fields(CategoryRecord.serializer()))
                        val readsCredit = body.getValue("documents").jsonArray.any {
                            "/task_completions/" in it.jsonPrimitive.content
                        }
                        val history = if (readsCredit)
                            """,{"missing":"$recordRoot/task_completions/${event.id}","readTime":"$recordTime"}""" else ""
                        respond("""[${readyRow()},{"found":$current,"readTime":"$recordTime"},
                            {"found":$parent,"readTime":"$recordTime"}$history]""")
                    }
                    "commit" -> {
                        val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                        val updates = committedDocuments(body)
                        current = updates.first()
                        val row = pass.gateway.decode(current, "$recordRoot/tasks/${task.id}")
                        writes += row.decode(TaskRecord.serializer())
                        for (update in updates.drop(1)) {
                            val credit = pass.gateway.decode(update, "$recordRoot/task_completions/${event.id}")
                            assertEquals(row.operationId, credit.operationId)
                            events += credit.decode(TaskCompletionRecord.serializer())
                        }
                        if (overtaken && writes.size == 2) throw IOException("lost prerequisite reply")
                        respond(commitResult(updates.size))
                    }
                    else -> {
                        assertTrue(request.url.encodedPath.endsWith("/tasks/${task.id}"))
                        respond(current.toString())
                    }
                }
            }.use { client ->
                pass = SyncPassContext(client.testSession(epoch = recordOwner.epoch), recordOwner)
                val server = task.copy(
                    title = if (linked) "Server" else task.title, deadline = localToUtc(syncedDeadline),
                    notifyBeforeUnit = if (reminderOnly) NotifyBeforeUnit.DAYS else task.notifyBeforeUnit,
                    notifyBeforeValue = if (reminderOnly) 1 else task.notifyBeforeValue,
                    recurrenceType = if (serverRecurring) RecurrenceType.DAILY else RecurrenceType.NONE,
                    recurrenceInterval = if (serverRecurring) 1 else 0,
                ).toTaskRecord("open")
                val visibleTitle = if (linked) server.title else laterTitle
                current = pass.document("tasks", server.fields(TaskRecord.serializer()), 2)
                TaskSyncAdapter(db).pull(pass)
                suspend fun assertOpen(deadline: Long) {
                    val visible = assertNotNull(db.taskWriter().getTaskById(task.id))
                    assertEquals(visibleTitle, visible.title)
                    assertEquals(deadline, visible.deadline)
                    if (reminderOnly) {
                        assertEquals(NotifyBeforeUnit.DAYS, visible.notifyBeforeUnit)
                        assertEquals(1, visible.notifyBeforeValue)
                        assertTrue(visible.isStarred)
                        assertFalse(visible.isShortlisted)
                    }
                    assertEquals(server.recurrenceType, visible.recurrenceType)
                    assertEquals(TaskStatus.TODO, visible.status)
                    assertNull(visible.completedAt)
                    assertEquals(TaskPriority.HIGH, visible.priority)
                }
                assertOpen(syncedDeadline)
                TaskSyncAdapter(db).push(pass)
                db.close()
                db = openRecords(file)
                TaskSyncAdapter(db).push(pass)
                TaskCompletionSyncAdapter(db).push(pass)
                assertOpen(syncedDeadline)
                val high = writes.single()
                assertEquals(
                    server.copy(
                        title = visibleTitle, priority = TaskPriority.HIGH, isStarred = completedFirst,
                        updatedAt = high.updatedAt,
                    ), high,
                )
                assertEquals(high, state().taskHead())
                assertTrue(events.isEmpty())
                assertEquals(event, db.taskCompletionDao().getUnsynced().single())
                suspend fun currentReview() = db.syncStateDao().conflicts(recordOwner, task.id).single().review()
                val deferred = currentReview()
                if (completedFirst) {
                    assertEquals(setOf(ConflictField.SCHEDULE), deferred.conflict.fields)
                    assertTrue(deferred.choices.isEmpty())
                    val following = assertNotNull(state().taskEdit()).following
                    when {
                        reopened != null -> {
                            val step = following.single()
                            assertEquals(reopened.nextLifecycle, step.nextLifecycle)
                            assertEquals(setOf(ConflictField.SCHEDULE), step.fields)
                        }
                        advance -> assertEquals(setOf(ConflictField.SHORTLISTED), following.single().fields)
                        else -> assertTrue(following.isEmpty())
                    }
                    assertTrue(assertNotNull(db.taskDao().getTaskById(task.id)).isStarred)
                    TaskWriteCoordinator(db.taskWriter()).write(task.id, TaskWriteIntent.SetStarred(false))
                    assertFalse(assertNotNull(db.taskDao().getTaskById(task.id)).isStarred)
                }
                if (shortlist) {
                    val actions = TaskWriteCoordinator(db.taskWriter())
                    actions.write(task.id, TaskWriteIntent.SetShortlisted(true))
                    assertTrue(assertNotNull(db.taskDao().getTaskById(task.id)).isShortlisted)
                    if (recurring) {
                        actions.write(task.id, TaskWriteIntent.SetStarred(true))
                        TaskSyncAdapter(db).push(pass)
                        val independent = writes.last()
                        assertEquals(
                            high.copy(isStarred = true, isShortlisted = true, updatedAt = independent.updatedAt), independent,
                        )
                        assertTrue(events.isEmpty())
                    }
                    db.close()
                    db = openRecords(file)
                    assertOpen(tuesday)
                    assertTrue(assertNotNull(db.taskDao().getTaskById(task.id)).isShortlisted)
                    assertEquals(event, db.taskCompletionDao().getUnsynced().single())
                }
                if (matchingAnchor) {
                    val open = high.copy(deadline = localToUtc(monday))
                    current = pass.document("tasks", open.fields(TaskRecord.serializer()), 4)
                    TaskSyncAdapter(db).pull(pass)
                    db.close()
                    db = openRecords(file)
                    TaskSyncAdapter(db).push(pass)
                    TaskCompletionSyncAdapter(db).push(pass)
                    assertOpen(monday)
                    assertEquals(open, state().taskHead())
                    assertEquals(event, db.taskCompletionDao().getUnsynced().single())
                    assertEquals(listOf(high), writes)
                    assertTrue(events.isEmpty())
                }
                var review = currentReview()
                val fields = setOf(ConflictField.SCHEDULE)
                assertEquals(if (linked) fields + ConflictField.TITLE else fields, review.conflict.fields)
                assertTrue(review.choices.isEmpty())
                assertEquals(friday, review.conflict.original.deadline)
                assertEquals(if (linked) monday else null, review.conflict.pendingOccurrence)
                if (advance && completedFirst) {
                    assertEquals(startOfDayLocalMillis(2026, 7, 11), review.conflict.mine.deadline)
                    assertEquals(TaskStatus.TODO, review.conflict.mine.status)
                } else if (advance) {
                    assertTrue(review.conflict.mine.sameField(review.conflict.synced, ConflictField.SCHEDULE))
                } else {
                    assertEquals(if (completedFirst) friday else monday, review.conflict.mine.deadline)
                    assertEquals(TaskStatus.DONE, review.conflict.mine.status)
                    assertEquals(RecurrenceType.NONE, review.conflict.mine.recurrenceType)
                    assertNotNull(review.conflict.mine.completedAt)
                }
                assertEquals(TaskPriority.HIGH, review.conflict.mine.priority)
                assertEquals(if (matchingAnchor) monday else syncedDeadline, review.conflict.synced.deadline)
                assertEquals(server.recurrenceType, review.conflict.synced.recurrenceType)
                assertEquals(TaskStatus.TODO, review.conflict.synced.status)
                assertEquals(TaskPriority.HIGH, review.conflict.synced.priority)
                val reviews = ConflictRepositoryImpl(
                    db, RoomAccountStateStore(db), MutexAccountMutationGate(), RecordTrigger,
                    FakeAttachmentFileStorage(), AttachmentFileLeaseRecorder(db.attachmentDao(), db.syncStateDao()),
                )
                if (matchingAnchor) {
                    val stale = ConflictDecision(deferred.conflict, ConflictField.SCHEDULE, choice)
                    assertFalse(reviews.decide(deferred, stale))
                    if (choice == ConflictChoice.SYNCED) {
                        val mine = ConflictDecision(review.conflict, ConflictField.SCHEDULE, ConflictChoice.MINE)
                        assertTrue(reviews.decide(review, mine))
                        val refreshed = high.copy(deadline = localToUtc(monday), updatedAt = high.updatedAt + 1)
                        current = pass.document("tasks", refreshed.fields(TaskRecord.serializer()), 5)
                        TaskSyncAdapter(db).push(pass)
                        review = currentReview()
                        assertEquals(5L, review.conflict.revision)
                        assertTrue(review.choices.isEmpty())
                        assertTrue(events.isEmpty())
                    }
                }
                if (linked) {
                    val anchor = assertNotNull(state().taskEdit()).mine
                    assertEquals(TaskStatus.TODO, anchor.status)
                    assertEquals(RecurrenceType.DAILY, anchor.recurrenceType)
                    val incomplete = review.conflict.copy(mine = anchor)
                    assertFalse(reviews.decide(review, ConflictDecision(incomplete, ConflictField.SCHEDULE, choice)))
                    val title = ConflictDecision(review.conflict, ConflictField.TITLE, ConflictChoice.SYNCED)
                    assertTrue(reviews.decide(review, title))
                }
                assertTrue(reviews.decide(currentReview(), ConflictDecision(review.conflict, ConflictField.SCHEDULE, choice)))
                if (overtaken) {
                    val failure = assertFailsWith<FirebaseException> { TaskSyncAdapter(db).push(pass) }
                    assertEquals(FirebaseFailure.UNCERTAIN, failure.failure)
                    db.close()
                    db = openRecords(file)
                    val retry = TaskSyncJournal(db).proposal(state())
                    assertEquals(writes.last(), retry.record)
                    assertNull(retry.historyRecord)
                    assertEquals(choice, currentReview().choices[ConflictField.SCHEDULE])
                    assertEquals(event, db.taskCompletionDao().getUnsynced().single())
                    val newer = retry.record.copy(isStarred = true)
                    current = pass.document("tasks", newer.fields(TaskRecord.serializer()), 5)
                }
                TaskSyncAdapter(db).push(pass)
                db.close()
                db = openRecords(file)
                TaskSyncAdapter(db).push(pass)
                val mine = choice == ConflictChoice.MINE
                if (ordered && mine) {
                    assertEquals(localToUtc(monday), writes[1].deadline)
                    assertEquals(TaskStatus.TODO, writes[1].status)
                    assertEquals(task.recurrenceType, writes[1].recurrenceType)
                    assertNull(writes[1].completedAt)
                    assertEquals("open", writes[1].lifecycleId)
                    assertNull(writes[1].completionId)
                }
                val expectedWrites = if (mine && ordered) 3 else if (mine || shortlist || completedFirst) 2 else 1
                assertEquals(expectedWrites, writes.size)
                val accepted = pass.gateway.decode(current, "$recordRoot/tasks/${task.id}").decode(TaskRecord.serializer())
                if (completedFirst) assertEquals(high.copy(isStarred = false, updatedAt = accepted.updatedAt), accepted)
                val credit = event.takeIf { mine }?.copy(title = server.title, isSynced = true)
                assertEquals(visibleTitle, accepted.title)
                assertEquals(overtaken || shortlist && recurring, accepted.isStarred)
                assertEquals(shortlist && !mine, accepted.isShortlisted)
                val doneOnServer = mine && !advance
                assertEquals(if (doneOnServer) RecurrenceType.NONE else server.recurrenceType, accepted.recurrenceType)
                assertEquals(localToUtc(if (doneOnServer || matchingAnchor) monday else syncedDeadline), accepted.deadline)
                assertEquals(if (doneOnServer) TaskStatus.DONE else TaskStatus.TODO, accepted.status)
                assertEquals(if (mine && advance) event.occurrenceAt else null, accepted.advanceFrom)
                assertEquals(TaskPriority.HIGH, accepted.priority)
                assertEquals(credit?.id, accepted.completionId)
                assertEquals(credit?.id ?: "open", accepted.lifecycleId)
                assertEquals(accepted, state().taskHead())
                assertEquals(accepted.toTask(), db.taskDao().getTaskById(task.id))
                assertEquals(listOfNotNull(credit?.toTaskCompletionRecord()), events)
                assertEquals(listOfNotNull(credit), db.taskCompletionDao().getAllTaskCompletionsOnce())
                assertNull(state().taskEdit())
                assertEquals(0, db.syncStateDao().pendingCount(recordOwner))
                assertEquals(0, db.syncStateDao().reviewCount(recordOwner))
            }
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun uncertainTitleRebasesTheLaterPriorityAndKeepsOnlyTheTitleForReview() = runTest {
        checkUncertainTitle()
    }

    @Test
    fun uncertainTitleAllowsALaterDeadlineAndPriorityToSyncWhileReviewWaits() = runTest {
        checkUncertainTitle(reschedule = true)
        checkUncertainTitle(reschedule = true, recurrence = RecurrenceType.DAILY)
    }

    @Test
    fun deferredTitleAllowsTheFollowingFormCompletionAndIndependentFieldsToSyncOnce() = runTest {
        checkUncertainTitle(reschedule = true, complete = true)
        checkUncertainTitle(reschedule = true, complete = true, recurrence = RecurrenceType.DAILY)
    }

    @Test
    fun rejectedCompletionRechecksTitleAndListOnAgreementAndContinuedCompetition() = runTest {
        checkUncertainTitle(reschedule = true, complete = true, intervening = "B")
        checkUncertainTitle(reschedule = true, complete = true, intervening = "D", lostReply = true)
    }

    @Test
    fun choosingMineBeforeCompletionCommitsTheOriginalLabelsOnce() = runTest {
        checkUncertainTitle(reschedule = true, complete = true, chooseMine = true)
    }

    @Test
    fun acknowledgedLabelsSurviveScheduleReviewAndCompletionRestart() = runTest {
        checkUncertainTitle(reschedule = true, complete = true, firstChoice = FirstChoice.SYNCED_LABELS, lostReply = true)
        checkUncertainTitle(reschedule = true, complete = true, firstChoice = FirstChoice.MY_LABELS)
        checkUncertainTitle(reschedule = true, complete = true, firstChoice = FirstChoice.MY_SCHEDULE)
    }

    private enum class FirstChoice { SYNCED_LABELS, MY_LABELS, MY_SCHEDULE }

    private suspend fun checkUncertainTitle(
        reschedule: Boolean = false, recurrence: RecurrenceType = RecurrenceType.NONE, complete: Boolean = false,
        intervening: String? = null, chooseMine: Boolean = false, lostReply: Boolean = false,
        firstChoice: FirstChoice? = null,
    ) {
        val file = File.createTempFile("priority", ".db")
        var db = openRecords(file)
        try {
            db.bindRecords()
            val friday = startOfDayLocalMillis(2026, 7, 10)
            val monday = startOfDayLocalMillis(2026, 7, 13)
            val advance = complete && recurrence == RecurrenceType.DAILY
            val tuesday = startOfDayLocalMillis(2026, 7, 14)
            val expectedDeadline = if (advance) tuesday else monday
            val expectedStatus = if (complete && !advance) TaskStatus.DONE else TaskStatus.TODO
            val scheduleDisputed = firstChoice != null
            val labelWrites = if (firstChoice == FirstChoice.MY_LABELS) 1 else 0
            val task = testTask(
                title = "A", priority = if (scheduleDisputed) TaskPriority.HIGH else TaskPriority.LOW, recurrenceType = recurrence,
                recurrenceInterval = if (recurrence == RecurrenceType.DAILY) 1 else 0,
                deadline = if (reschedule) localToUtc(friday) else null,
                endDeadline = if (reschedule) localToUtc(friday + MILLIS_PER_HOUR) else null,
            )
            val moveList = intervening != null || chooseMine || scheduleDisputed
            fun list(title: String) = testCategory(id = if (moveList && title != "A") "list-$title" else task.categoryId)
            val finalTitle = if (chooseMine || firstChoice == FirstChoice.MY_LABELS) "B" else intervening ?: "C"
            val finalList = list(finalTitle)
            val revision = if (intervening == null) 3L + labelWrites else 4L
            val disputed = if (moveList) setOf(ConflictField.TITLE, ConflictField.CATEGORY) else setOf(ConflictField.TITLE)
            for (item in listOf(list("A"), list("B"), list("C"), finalList).distinct()) db.categoryDao().insert(item)
            db.receiveTask(task.toTaskRecord("open"), 1)
            val writer = db.taskWriter()
            val states = db.syncStateDao()
            val attempted = if (scheduleDisputed) null else {
                writer.mutateExisting(task.id) { it.copy(title = "B", categoryId = list("B").id) }
                val first = assertNotNull(states.record(recordOwner, "tasks", task.id))
                first.attempt().also { assertTrue(states.replaceRecord(first, it)) }
            }
            if (reschedule) {
                val opening = assertNotNull(writer.getTaskById(task.id))
                val form = TaskFormData(
                    "B", opening.content, priority = TaskPriority.HIGH, recurrence = recurrence,
                    deadline = monday, endDeadline = monday + MILLIS_PER_HOUR,
                    openingTask = opening, categoryId = list("B").id,
                    status = if (complete) TaskStatus.DONE else TaskStatus.TODO,
                )
                val intent = if (advance) TaskWriteIntent.ApplyFormAndComplete(form, friday, FormCompletionScope.OCCURRENCE)
                    else TaskWriteIntent.FormUpdate(form)
                TaskWriteCoordinator(writer).write(task.id, intent)
            } else writer.mutateExisting(task.id) { it.copy(priority = TaskPriority.HIGH) }
            val event = db.taskCompletionDao().getUnsynced().singleOrNull()
            assertEquals(complete, event != null)
            val expectedEvent = event?.copy(
                title = finalTitle, categoryId = finalList.id, categoryName = finalList.name, isSynced = true,
            )
            if (attempted != null) {
                val queued = assertNotNull(states.record(recordOwner, "tasks", task.id))
                assertEquals(attempted.uncertainOperationId, queued.uncertainOperationId)
                val retry = TaskSyncJournal(db).proposal(queued).record
                assertEquals(TaskPriority.LOW, retry.priority)
                assertEquals(task.deadline, retry.deadline)
                assertNull(retry.completionId)
            }
            suspend fun decide(choice: ConflictChoice, fields: Set<ConflictField> = disputed) {
                val reviews = ConflictRepositoryImpl(
                    db, RoomAccountStateStore(db), MutexAccountMutationGate(), RecordTrigger,
                    FakeAttachmentFileStorage(), AttachmentFileLeaseRecorder(db.attachmentDao(), db.syncStateDao()),
                )
                for (field in fields) {
                    val review = db.syncStateDao().conflicts(recordOwner, task.id).single().review()
                    assertTrue(reviews.decide(review, ConflictDecision(review.conflict, field, choice)))
                }
            }
            val newer = task.copy(
                title = "C", categoryId = list("C").id,
                deadline = if (scheduleDisputed) localToUtc(tuesday) else task.deadline,
                endDeadline = if (scheduleDisputed) localToUtc(tuesday + MILLIS_PER_HOUR) else task.endDeadline,
            ).toTaskRecord("open")
            val labelsFirst = scheduleDisputed && firstChoice != FirstChoice.MY_SCHEDULE
            var held = labelsFirst
            lateinit var pass: SyncPassContext
            lateinit var current: JsonObject
            var commits = 0
            var rejected = false
            var operation: String? = null
            firebaseTestClient { request ->
                when (request.url.encodedPath.substringAfterLast(':')) {
                    "runQuery" -> respond(pageOf(current))
                    "beginTransaction" -> respond("""{"transaction":"tx"}""")
                    "rollback" -> respond("{}")
                    "batchGet" -> {
                        if (lostReply && commits > 0) throw IOException("lost verification")
                        val reject = intervening != null && !rejected
                        if (reject) {
                            rejected = true
                            val changed = newer.copy(title = finalTitle, categoryId = finalList.id)
                            current = pass.document("tasks", changed.fields(TaskRecord.serializer()), 3)
                        }
                        val parent = if (reject) list("C") else finalList
                        val category = pass.document("categories", parent.toCategoryRecord().fields(CategoryRecord.serializer()))
                        val missing = if (event == null || held) "" else
                            """,{"missing":"$recordRoot/task_completions/${event.id}","readTime":"$recordTime"}"""
                        respond("""[${readyRow()},{"found":$current,"readTime":"$recordTime"},
                            {"found":$category,"readTime":"$recordTime"}$missing]""")
                    }
                    "commit" -> {
                        commits++
                        val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                        val writes = body.getValue("writes").jsonArray.map { it.jsonObject.getValue("update").jsonObject }
                        assertEquals(if (complete && !held) 2 else 1, writes.size)
                        val fields = writes.first().getValue("fields").jsonObject
                        operation = fields.getValue("operationId").jsonObject.getValue("stringValue").jsonPrimitive.content
                        assertEquals(JsonPrimitive(finalTitle), fields.getValue("title").jsonObject["stringValue"])
                        assertEquals(JsonPrimitive(finalList.id), fields.getValue("categoryId").jsonObject["stringValue"])
                        assertEquals(JsonPrimitive("HIGH"), fields.getValue("priority").jsonObject["stringValue"])
                        if (held) {
                            assertEquals(JsonPrimitive("TODO"), fields.getValue("status").jsonObject["stringValue"])
                            assertEquals(JsonPrimitive("open"), fields.getValue("lifecycleId").jsonObject["stringValue"])
                            return@firebaseTestClient respond(commitResult(1))
                        }
                        assertEquals(JsonPrimitive(expectedStatus.name), fields.getValue("status").jsonObject["stringValue"])
                        if (reschedule) {
                            val start = localToUtc(expectedDeadline)
                            val end = localToUtc(expectedDeadline + MILLIS_PER_HOUR)
                            assertEquals(JsonPrimitive(start.toString()), fields.getValue("deadline").jsonObject["integerValue"])
                            assertEquals(JsonPrimitive(end.toString()), fields.getValue("endDeadline").jsonObject["integerValue"])
                            assertEquals(JsonPrimitive(event?.id ?: "open"), fields.getValue("lifecycleId").jsonObject["stringValue"])
                        }
                        if (event != null) {
                            val history = writes.last().getValue("fields").jsonObject
                            assertEquals(JsonPrimitive(event.id), fields.getValue("completionId").jsonObject["stringValue"])
                            assertEquals(JsonPrimitive("$recordRoot/task_completions/${event.id}"), writes.last()["name"])
                            assertEquals(fields["operationId"], history["operationId"])
                            assertEquals(fields["title"], history["title"])
                            assertEquals(fields["categoryId"], history["categoryId"])
                            assertEquals(JsonPrimitive(finalList.name), history.getValue("categoryName").jsonObject["stringValue"])
                            if (advance) {
                                assertEquals(localToUtc(friday), event.occurrenceAt)
                                val advanceFrom = fields.getValue("advanceFrom").jsonObject.getValue("integerValue")
                                assertEquals(localToUtc(monday), advanceFrom.jsonPrimitive.long)
                            }
                        }
                        if (lostReply) throw IOException("lost reply")
                        respond(commitResult(writes.size))
                    }
                    else -> {
                        assertTrue(request.url.encodedPath.endsWith("/tasks/${task.id}"))
                        respond(current.toString())
                    }
                }
            }.use { client ->
                pass = SyncPassContext(client.testSession(epoch = recordOwner.epoch), recordOwner)
                current = pass.document("tasks", newer.fields(TaskRecord.serializer()), 2)
                TaskSyncAdapter(db).pull(pass)
                val visible = assertNotNull(writer.getTaskById(task.id))
                assertEquals("C", visible.title)
                assertEquals(TaskPriority.HIGH, visible.priority)
                assertEquals(if (scheduleDisputed) TaskStatus.TODO else expectedStatus, visible.status)
                if (reschedule) assertEquals(if (scheduleDisputed) tuesday else expectedDeadline, visible.deadline)
                if (scheduleDisputed) {
                    val review = states.conflicts(recordOwner, task.id).single().review()
                    assertEquals(disputed + ConflictField.SCHEDULE, review.conflict.fields)
                    assertEquals("B", event?.title)
                    assertEquals(list("B").name, event?.categoryName)
                }
                if (labelsFirst) {
                    decide(if (firstChoice == FirstChoice.MY_LABELS) ConflictChoice.MINE else ConflictChoice.SYNCED)
                    TaskSyncAdapter(db).push(pass)
                    assertEquals(labelWrites, commits)
                    db.close()
                    db = openRecords(file)
                    val pending = assertNotNull(db.syncStateDao().record(recordOwner, "tasks", task.id))
                    val edit = assertNotNull(pending.taskEdit())
                    val remaining = db.syncStateDao().conflicts(recordOwner, task.id).single().review()
                    assertEquals(2L + labelWrites, pending.acknowledgedRevision)
                    assertEquals(setOf(ConflictField.SCHEDULE), edit.underReview)
                    assertEquals(edit.underReview, remaining.conflict.fields)
                    assertTrue(remaining.choices.isEmpty())
                    assertNull(pending.uncertainOperationId)
                    assertEquals(event, db.taskCompletionDao().getUnsynced().single())
                    assertEquals(finalTitle, edit.completion?.title)
                    assertEquals(finalList.id, edit.completion?.categoryId)
                    assertEquals(finalList.name, edit.completion?.categoryName)
                    val head = assertNotNull(pending.taskHead())
                    assertEquals(finalTitle, head.title)
                    assertEquals(finalList.id, head.categoryId)
                    assertEquals(TaskStatus.TODO, head.status)
                    assertEquals(localToUtc(tuesday), head.deadline)
                    current = pass.document("tasks", head.fields(TaskRecord.serializer()), pending.acknowledgedRevision)
                    held = false
                }
                if (scheduleDisputed) {
                    decide(ConflictChoice.MINE, setOf(ConflictField.SCHEDULE))
                } else if (moveList) {
                    val pending = assertNotNull(states.record(recordOwner, "tasks", task.id))
                    val initial = assertNotNull(TaskSyncJournal(db).proposal(pending).historyRecord)
                    assertEquals("C", initial.title)
                    assertEquals(list("C").name, initial.categoryName)
                    assertEquals(event, db.taskCompletionDao().getUnsynced().single())
                }
                if (chooseMine) decide(ConflictChoice.MINE)
                if (lostReply) {
                    val failure = assertFailsWith<FirebaseException> { TaskSyncAdapter(db).push(pass) }
                    assertEquals(FirebaseFailure.UNCERTAIN, failure.failure)
                    db.categoryDao().update(finalList.copy(name = "Renamed after commit"))
                    db.close()
                    db = openRecords(file)
                    val pending = assertNotNull(db.syncStateDao().record(recordOwner, "tasks", task.id))
                    val replay = TaskSyncJournal(db).proposal(pending)
                    assertEquals(operation, pending.uncertainOperationId)
                    assertEquals(assertNotNull(expectedEvent).toTaskCompletionRecord(), replay.historyRecord)
                    assertEquals(event, db.taskCompletionDao().getUnsynced().single())
                    current = pass.document(
                        "tasks", replay.record.fields(TaskRecord.serializer()), revision, assertNotNull(operation),
                    )
                }
                TaskSyncAdapter(db).push(pass)
                db.close()
                db = openRecords(file)
                TaskSyncAdapter(db).push(pass)
                assertEquals(1 + labelWrites, commits)
                val saved = assertNotNull(db.syncStateDao().record(recordOwner, "tasks", task.id))
                assertNull(saved.uncertainOperationId)
                assertEquals(intervening != null, rejected)
                assertEquals(revision, saved.acknowledgedRevision)
                assertEquals(finalTitle, db.taskDao().getTaskById(task.id)?.title)
                assertEquals(finalList.id, db.taskDao().getTaskById(task.id)?.categoryId)
                assertEquals(TaskPriority.HIGH, db.taskDao().getTaskById(task.id)?.priority)
                if (reschedule) {
                    val head = assertNotNull(saved.taskHead())
                    assertEquals(finalTitle, head.title)
                    assertEquals(finalList.id, head.categoryId)
                    assertEquals(TaskPriority.HIGH, head.priority)
                    assertEquals(recurrence, head.recurrenceType)
                    assertEquals(expectedStatus, head.status)
                    assertEquals(localToUtc(expectedDeadline), head.deadline)
                    assertEquals(localToUtc(expectedDeadline + MILLIS_PER_HOUR), head.endDeadline)
                    assertEquals(expectedDeadline, db.taskWriter().getTaskById(task.id)?.deadline)
                    assertEquals(expectedStatus, db.taskWriter().getTaskById(task.id)?.status)
                    assertEquals(event?.id, head.completionId)
                }
                val history = listOfNotNull(expectedEvent)
                assertEquals(history, db.taskCompletionDao().getAllTaskCompletionsOnce())
                if (finalTitle == "B" || labelsFirst) {
                    assertNull(saved.taskEdit())
                    assertEquals(0, db.syncStateDao().reviewCount(recordOwner))
                    assertEquals(0, db.syncStateDao().pendingCount(recordOwner))
                    return@use
                }
                val remaining = assertNotNull(saved.taskEdit())
                assertEquals(disputed, remaining.fields)
                assertTrue(remaining.following.isEmpty())
                val review = db.syncStateDao().conflicts(recordOwner, task.id).single().review()
                assertTrue(review.choices.isEmpty())
                assertEquals(disputed, review.conflict.fields)
                assertEquals("A", review.conflict.original.title)
                assertEquals("B", review.conflict.mine.title)
                assertEquals(finalTitle, review.conflict.synced.title)
                assertEquals(list("B").id, review.conflict.mine.categoryId)
                assertEquals(finalList.id, review.conflict.synced.categoryId)
                if (complete) {
                    current = pass.document("tasks", assertNotNull(saved.taskHead()).fields(TaskRecord.serializer()), revision)
                    decide(ConflictChoice.SYNCED)
                    TaskSyncAdapter(db).push(pass)
                    TaskCompletionSyncAdapter(db).push(pass)
                    assertEquals(1, commits)
                    assertEquals(0, db.syncStateDao().reviewCount(recordOwner))
                    assertEquals(0, db.syncStateDao().pendingCount(recordOwner))
                    assertEquals(history, db.taskCompletionDao().getAllTaskCompletionsOnce())
                }
            }
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun sameLifecycleDoesNotConfirmAnUncertainRenameBeforeDeletion() = runTest {
        withRecords { db ->
            val task = testTask(title = "A")
            db.receiveTask(task.toTaskRecord("open"), 1)
            val writer = db.taskWriter()
            writer.mutateExisting(task.id) { it.copy(title = "B") }
            val states = db.syncStateDao()
            val edit = assertNotNull(states.record(recordOwner, "tasks", task.id))
            assertTrue(states.replaceRecord(edit, edit.attempt()))
            writer.deleteGraph(task.id)
            db.receiveTask(task.copy(title = "C").toTaskRecord("open"), 3)
            val journal = TaskSyncJournal(db)
            val queued = assertNotNull(states.record(recordOwner, "tasks", task.id))
            val deletion = journal.proposal(queued)
            assertTrue(deletion.record.isDeleted)
            db.recordTransaction { journal.accepted(queued, deletion, deletion.record, 4) }
            assertEquals(0, states.pendingCount(recordOwner))
            val drafts = states.conflicts(recordOwner, task.id).map { it.review().conflict }
            assertEquals(listOf("B", "C"), drafts.map { it.mine.title })
            assertTrue(drafts.all { it.deleted && it.original.title == "A" })
            assertTrue(db.taskCompletionDao().getAllTaskCompletionsOnce().isEmpty())
        }
    }

    @Test
    fun deletionQueuedAfterAnUncertainCompletionCannotChangeTheAttempt() = runTest {
        withRecords { db ->
            val task = testTask()
            db.receiveTask(task.toTaskRecord("open"), 1)
            val writer = db.taskWriter()
            TaskWriteCoordinator(writer).write(task.id, TaskWriteIntent.SetStatus(TaskStatus.DONE))
            val journal = TaskSyncJournal(db)
            val states = db.syncStateDao()
            val old = assertNotNull(states.record(recordOwner, "tasks", task.id))
            val attempt = old.attempt()
            val sent = journal.proposal(attempt)
            assertTrue(states.replaceRecord(old, attempt))
            writer.deleteGraph(task.id)
            val queued = assertNotNull(states.record(recordOwner, "tasks", task.id))
            assertEquals(queued, journal.preparePush(queued, assertNotNull(queued.taskEdit())))
            val retry = journal.proposal(queued)
            assertEquals(sent.record, retry.record)
            assertEquals(sent.historyRecord, retry.historyRecord)
            db.receiveTask(sent.record, 2, assertNotNull(attempt.uncertainOperationId))
            val next = assertNotNull(states.record(recordOwner, "tasks", task.id))
            val deletion = journal.proposal(next)
            assertTrue(deletion.record.isDeleted)
            assertEquals(sent.record.lifecycleId, deletion.record.lifecycleId)
            assertNull(deletion.event)
            db.recordTransaction { journal.accepted(next, deletion, deletion.record, 3) }
            assertTrue(db.taskCompletionDao().getAllTaskCompletionsOnce().single().isSynced)
            assertEquals(0, states.pendingCount(recordOwner))
            assertEquals(0, states.reviewCount(recordOwner))
        }
    }

    @Test
    fun lostAcknowledgementWithANewerLocalWriteAdvancesOnlyTheSentGeneration() = runTest {
        withRecords { db ->
            val task = testTask()
            db.receiveTask(task.toTaskRecord(), 1)
            val tasks = db.taskWriter()
            val coordinator = TaskWriteCoordinator(tasks)
            coordinator.write(task.id, TaskWriteIntent.SetStatus(TaskStatus.DONE))
            val states = db.syncStateDao()
            val old = checkNotNull(states.record(recordOwner, "tasks", task.id))
            val attempt = old.attempt()
            assertTrue(states.replaceRecord(old, attempt))
            val sent = TaskSyncJournal(db).proposal(attempt)
            tasks.mutateExisting(task.id) { it.copy(title = "later") }
            assertFalse(states.acknowledge(attempt, checkNotNull(attempt.pendingOperationId), 2, "stale"))
            db.receiveTask(sent.record, 2, checkNotNull(attempt.pendingOperationId))
            assertEquals("later", db.taskDao().getUnsynced().single().title)
            assertTrue(db.taskCompletionDao().getAllTaskCompletionsOnce().single().isSynced)
            val next = checkNotNull(states.record(recordOwner, "tasks", task.id))
            assertNull(next.taskEdit()?.completion)
            assertEquals(2L, next.acknowledgedRevision)
            assertNotEquals(attempt.pendingOperationId, next.pendingOperationId)
        }
    }
}
