package com.udnahc.opentasks.data.database

import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import app.cash.turbine.test
import com.udnahc.opentasks.data.attachment.AttachmentImageDecodeException
import com.udnahc.opentasks.data.attachment.AttachmentFileStorage
import com.udnahc.opentasks.data.auth.MutexAccountMutationGate
import com.udnahc.opentasks.data.auth.AccountCacheResetter
import com.udnahc.opentasks.data.auth.AccountTransition
import com.udnahc.opentasks.data.auth.AccountTransitionPhase
import com.udnahc.opentasks.data.auth.AccountTransitionPurpose
import com.udnahc.opentasks.data.auth.LOCAL_CACHE_OWNER_ID
import com.udnahc.opentasks.data.auth.CacheBinding
import com.udnahc.opentasks.data.extensions.MILLIS_PER_DAY
import com.udnahc.opentasks.data.extensions.localNow
import com.udnahc.opentasks.data.extensions.localToUtc
import com.udnahc.opentasks.data.extensions.utcToLocal
import com.udnahc.opentasks.data.model.AttachmentSyncState
import com.udnahc.opentasks.data.model.AppSettings
import com.udnahc.opentasks.data.model.ATTACHMENT_OWNER_TASK
import com.udnahc.opentasks.data.model.Countdown
import com.udnahc.opentasks.data.model.TaskCompletion
import com.udnahc.opentasks.data.model.TaskStatus
import com.udnahc.opentasks.data.dao.AttachmentDownloadInstallBasis
import com.udnahc.opentasks.data.dao.AttachmentDownloadInstallResult
import com.udnahc.opentasks.data.repository.AttachmentRepositoryImpl
import com.udnahc.opentasks.data.repository.AppSettingsRepositoryImpl
import com.udnahc.opentasks.data.repository.CategoryRepositoryImpl
import com.udnahc.opentasks.data.repository.CountdownRepositoryImpl
import com.udnahc.opentasks.data.repository.NoteRepositoryImpl
import com.udnahc.opentasks.data.repository.PostCommitWarningPhase
import com.udnahc.opentasks.data.repository.TagRepositoryImpl
import com.udnahc.opentasks.data.repository.TaskRepositoryImpl
import com.udnahc.opentasks.data.sync.SyncTrigger
import com.udnahc.opentasks.data.sync.SyncAdapterException
import com.udnahc.opentasks.data.sync.SyncDegradedException
import com.udnahc.opentasks.data.sync.PocketBaseClientProvider
import com.udnahc.opentasks.data.sync.SyncService
import com.udnahc.opentasks.data.sync.ServerMigrationCoordinator
import com.udnahc.opentasks.data.sync.SyncMode
import com.udnahc.opentasks.data.sync.SyncPassContextFactory
import com.udnahc.opentasks.data.sync.SyncPassContext
import com.udnahc.opentasks.data.sync.SyncSettingsKeys
import com.udnahc.opentasks.data.sync.SyncWriterTransactionRunner
import com.udnahc.opentasks.data.sync.adapters.AttachmentFileDownloadException
import com.udnahc.opentasks.data.sync.adapters.AttachmentLocalFileMissingException
import com.udnahc.opentasks.data.sync.adapters.AttachmentSyncAdapter
import com.udnahc.opentasks.data.sync.adapters.TaskSyncAdapter
import com.udnahc.opentasks.data.sync.records.AttachmentRecord
import com.udnahc.opentasks.data.sync.records.toAttachment
import com.udnahc.opentasks.data.settings.RoomAccountStateStore
import com.udnahc.opentasks.domain.action.settings.TriggerSyncAction
import com.udnahc.opentasks.domain.action.task.DeleteTaskAction
import com.udnahc.opentasks.domain.action.task.ScheduleTaskRemindersAction
import com.udnahc.opentasks.data.notification.NotificationScheduler
import com.udnahc.opentasks.testutil.FakeAttachmentFileStorage
import com.udnahc.opentasks.testutil.testAttachment
import com.udnahc.opentasks.testutil.testCategory
import com.udnahc.opentasks.testutil.testCountdown
import com.udnahc.opentasks.testutil.testNote
import com.udnahc.opentasks.testutil.testTag
import com.udnahc.opentasks.testutil.testTask
import com.udnahc.opentasks.testutil.testTaskTag
import com.udnahc.opentasks.data.calendar.CsvParser
import com.udnahc.opentasks.data.calendar.IcsParser
import com.udnahc.opentasks.domain.action.tag.AddTagAction
import com.udnahc.opentasks.domain.action.task.ImportCalendarEventsAction
import com.udnahc.opentasks.domain.action.task.ImportCsvTasksAction
import com.udnahc.opentasks.testutil.testCalendarEvent
import java.io.File
import com.udnahc.opentasks.domain.action.task.TaskWriteCoordinator
import com.udnahc.opentasks.domain.action.task.TaskWriteIntent
import com.udnahc.opentasks.domain.action.task.TaskWriteResult
import com.udnahc.opentasks.domain.usecase.task.ObserveTaskByIdUseCase
import com.udnahc.opentasks.domain.usecase.task.TaskReminderEligibilityUseCase
import com.udnahc.opentasks.ui.screens.tapTaskFormDone
import com.udnahc.opentasks.ui.screens.toTaskFormData
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.coroutines.cancellation.CancellationException

class PersistenceTest {
    private lateinit var databaseFile: File
    private lateinit var database: AppDatabase
    private lateinit var mutationGate: MutexAccountMutationGate

    private object NoOpSyncTrigger : SyncTrigger {
        override suspend fun triggerSync() = Unit
    }

    private object FailingSyncTrigger : SyncTrigger {
        override suspend fun triggerSync() = error("sync trigger failed")
    }

    private object CancellingSyncTrigger : SyncTrigger {
        override suspend fun triggerSync(): Unit = throw CancellationException("cancelled")
    }

    @BeforeTest
    fun createDatabase() {
        mutationGate = MutexAccountMutationGate()
        databaseFile = File.createTempFile("opentasks-test", ".db")
        database = Room.databaseBuilder<AppDatabase>(name = databaseFile.absolutePath)
            .setDriver(BundledSQLiteDriver())
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .build()
    }

    @AfterTest
    fun closeDatabase() {
        database.close()
        databaseFile.delete()
    }

    @Test
    fun importsKeepSourceInstantsAcrossTheFoldAndNormalizeRecurrenceInCivilTime() = runTest {
        val previousZone = java.util.TimeZone.getDefault()
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/Chicago"))
        try {
            fun utc(text: String) = java.time.Instant.parse(text).toEpochMilli()
            val start = "2026-11-01T06:45:00Z"
            val end = "2026-11-01T07:15:00Z"
            val created = "2026-11-01T07:05:00Z"
            val anchor = "2026-11-01T04:30:00Z" // October 31 at 23:30 in Chicago
            val tasks = TaskRepositoryImpl(database.taskDao(), NoOpSyncTrigger, database, mutationGate = mutationGate)
            val categories = CategoryRepositoryImpl(database.categoryDao(), NoOpSyncTrigger, mutationGate = mutationGate)
            val reminders = ScheduleTaskRemindersAction(NotificationScheduler(), tasks)
            val csv = ImportCsvTasksAction(tasks, categories, reminders)
            val rows = CsvParser.parse(
                """
                Title,Start Date,Due Date,Status,Completed Time,Created Time,Repeat
                Fold,$start,$end,2,$end,$created,
                Monthly,,$anchor,0,,,FREQ=MONTHLY
                Yearly,,$anchor,0,,,FREQ=YEARLY
                Ordinary,,2026-11-09T15:00:00Z,0,,,
                Defaults,,,2,,,
                """.trimIndent()
            )
            assertEquals(5, csv(rows))
            val byTitle = tasks.getAllTasksOnceUtc().associateBy { it.title }
            val fold = byTitle.getValue("Fold")
            assertEquals(utc(start), fold.deadline)
            assertEquals(utc(end), fold.endDeadline)
            assertEquals(utc(end), fold.completedAt)
            assertEquals(utc(created), fold.createdAt)
            val completions = database.taskCompletionDao().getAllTaskCompletionsOnce().associateBy { it.taskId }
            val history = completions.getValue(fold.id)
            assertEquals(utc(end), history.completedAt)
            assertEquals(utc(end), history.createdAt)
            assertEquals(utc(end), history.updatedAt)
            for (title in listOf("Monthly", "Yearly")) {
                assertEquals(31, byTitle.getValue(title).recurrenceAnchorDay)
                assertEquals(utc(anchor), byTitle.getValue(title).deadline)
                assertNull(byTitle.getValue(title).endDeadline)
            }
            assertEquals(utc("2026-11-09T15:00:00Z"), byTitle.getValue("Ordinary").deadline)
            val defaults = byTitle.getValue("Defaults")
            assertNull(defaults.deadline)
            assertTrue(defaults.createdAt > 0)
            assertEquals(defaults.createdAt, defaults.completedAt)
            assertEquals(defaults.completedAt, completions.getValue(defaults.id).completedAt)

            val tags = TagRepositoryImpl(database.tagDao(), NoOpSyncTrigger, mutationGate = mutationGate)
            val calendar = ImportCalendarEventsAction(tasks, categories, tags, AddTagAction(tags), reminders)
            val timed = testCalendarEvent(calendarName = "", startTimeUtcMillis = utc(start), endTimeUtcMillis = utc(end))
            val allDay = IcsParser.parse(
                "BEGIN:VEVENT\nSUMMARY:All day\nDTSTART;VALUE=DATE:20261101\nDTEND;VALUE=DATE:20261102\nEND:VEVENT"
            ).single()
            assertEquals(2, calendar(listOf(timed, allDay)))
            val calendarTasks = tasks.getAllTasksOnceUtc().associateBy { it.title }
            assertEquals(utc(start), calendarTasks.getValue(timed.title).deadline)
            assertEquals(utc(end), calendarTasks.getValue(timed.title).endDeadline)
            assertEquals(utc("2026-11-01T05:00:00Z"), calendarTasks.getValue("All day").deadline)
            assertEquals(utc("2026-11-02T06:00:00Z") - 1, calendarTasks.getValue("All day").endDeadline)
        } finally {
            java.util.TimeZone.setDefault(previousZone)
        }
    }

    @Test
    fun editorDonePreservesStoredFoldRangeAndPermissionUsesItsLaterInstant() = runTest {
        val previousZone = java.util.TimeZone.getDefault()
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/Chicago"))
        try {
            val start = java.time.Instant.parse("2026-11-01T06:45:00Z").toEpochMilli()
            val end = java.time.Instant.parse("2026-11-01T07:15:00Z").toEpochMilli()
            val repository = TaskRepositoryImpl(database.taskDao(), NoOpSyncTrigger, database, mutationGate = mutationGate)
            val raw = testTask(deadline = start, endDeadline = end, durationReminders = "-1")
            database.taskDao().insert(raw)
            val snapshot = assertNotNull(ObserveTaskByIdUseCase(repository).forEditor(raw.id).first())
            val draft = snapshot.task.toTaskFormData().copy(title = "Renamed")
            assertTrue(utcToLocal(end) < utcToLocal(start))

            val invalidEdit = draft.copy(endDeadline = utcToLocal(end) - 60_000)
            assertNull(tapTaskFormDone(snapshot.task, invalidEdit, snapshot.storedRange))
            val submitted = assertNotNull(tapTaskFormDone(snapshot.task, draft, snapshot.storedRange))
            val result = TaskWriteCoordinator(repository).write(raw.id, TaskWriteIntent.FormUpdate(submitted))
            val committed = assertIs<TaskWriteResult.Updated>(result.value).task
            val stored = assertNotNull(repository.getTaskByIdUtc(committed.id))
            assertEquals("Renamed", stored.title)
            assertEquals(start, stored.deadline)
            assertEquals(end, stored.endDeadline)

            val scheduler = ScheduleTaskRemindersAction(NotificationScheduler(), repository, nowUtcMillisProvider = { start })
            val eligible = TaskReminderEligibilityUseCase(repository, scheduler)
            assertTrue(eligible(committed.id))
            database.taskDao().update(stored.copy(deadline = end, endDeadline = null, dateReminders = "0", durationReminders = ""))
            assertTrue(eligible(committed.id))
            database.taskDao().update(stored.copy(deadline = end, endDeadline = null, durationReminders = ""))
            assertFalse(eligible(committed.id))
        } finally {
            java.util.TimeZone.setDefault(previousZone)
        }
    }

    @Test
    fun calendarLinkFailureRollsBackAndOnlyTheTaggedCommitTriggersSync() = runTest {
        val observedLinks = mutableListOf<Pair<String?, String?>>()
        val sync = object : SyncTrigger {
            override suspend fun triggerSync() {
                val task = database.taskDao().getActiveTasksOnce().singleOrNull()
                val link = database.tagDao().getAllTaskTagsOnce().singleOrNull()
                observedLinks.add(task?.id to link?.taskId)
            }
        }
        val tasks = TaskRepositoryImpl(database.taskDao(), sync, database, mutationGate = mutationGate)
        val tags = TagRepositoryImpl(database.tagDao(), NoOpSyncTrigger, mutationGate = mutationGate)
        val categories = CategoryRepositoryImpl(database.categoryDao(), NoOpSyncTrigger, mutationGate = mutationGate)
        val calendar = ImportCalendarEventsAction(
            tasks, categories, tags, AddTagAction(tags), ScheduleTaskRemindersAction(NotificationScheduler(), tasks)
        )
        val events = listOf(testCalendarEvent(calendarName = ""))
        database.useWriterConnection { connection ->
            connection.usePrepared(
                "CREATE TRIGGER reject_link BEFORE INSERT ON task_tags BEGIN SELECT RAISE(ABORT, 'rejected link'); END"
            ) { it.step() }
        }
        assertFailsWith<Exception> { calendar(events) }
        assertTrue(database.taskDao().getAllTasksOnce().isEmpty())
        assertTrue(database.tagDao().getAllTaskTagsOnce().isEmpty())
        assertTrue(observedLinks.isEmpty())

        database.useWriterConnection { connection ->
            connection.usePrepared("DROP TRIGGER reject_link") { it.step() }
        }
        assertEquals(1, calendar(events))
        val task = database.taskDao().getActiveTasksOnce().single()
        val link = database.tagDao().getAllTaskTagsOnce().single()
        assertEquals(task.id, link.taskId)
        assertEquals(ImportCalendarEventsAction.TAG_NAME, database.tagDao().getTagById(link.tagId)?.name)
        val (observedTaskId, observedLinkTaskId) = observedLinks.single()
        assertEquals(task.id, observedTaskId)
        assertEquals(task.id, observedLinkTaskId)

        tags.deleteTaskTag(link)
        assertEquals(0, calendar(events))
        assertTrue(database.tagDao().getTaskTagsForTaskAnyState(task.id).single().isDeleted)
        assertEquals(1, observedLinks.size)
    }

    @Test
    fun migrationOneToTwoAddsMissingSyncColumns() {
        val migrationFile = File.createTempFile("opentasks-migration-1-2", ".db")
        val connection = BundledSQLiteDriver().open(migrationFile.absolutePath)
        try {
            connection.execSQL("CREATE TABLE IF NOT EXISTS tasks (id TEXT NOT NULL PRIMARY KEY)")
            connection.execSQL(
                """
                CREATE TABLE IF NOT EXISTS categories (
                    id TEXT NOT NULL PRIMARY KEY,
                    name TEXT NOT NULL,
                    icon TEXT NOT NULL,
                    sortOrder INTEGER NOT NULL,
                    isSynced INTEGER NOT NULL,
                    isDeleted INTEGER NOT NULL,
                    createdAt INTEGER NOT NULL
                )
                """.trimIndent()
            )
            connection.execSQL("CREATE TABLE IF NOT EXISTS notes (id TEXT NOT NULL PRIMARY KEY)")
            connection.execSQL(
                """
                INSERT INTO categories (
                    id, name, icon, sortOrder, isSynced, isDeleted, createdAt
                ) VALUES ('cat', 'Inbox', 'inbox', 0, 0, 0, 1234)
                """.trimIndent()
            )

            MIGRATION_1_2.migrate(connection)

            connection.prepare("SELECT pbId FROM tasks").use { statement ->
                assertFalse(statement.step())
            }
            connection.prepare("SELECT pbId, updatedAt FROM categories WHERE id = 'cat'").use { statement ->
                assertTrue(statement.step())
                assertTrue(statement.isNull(0))
                assertEquals(1234L, statement.getLong(1))
            }
            connection.prepare("SELECT pbId FROM notes").use { statement ->
                assertFalse(statement.step())
            }
        } finally {
            connection.close()
            migrationFile.delete()
        }
    }

    @Test
    fun migrationElevenToTwelvePreservesExistingTaskRowsAndAddsNullableFields() {
        val migrationFile = File.createTempFile("opentasks-migration-11-12", ".db")
        val connection = BundledSQLiteDriver().open(migrationFile.absolutePath)
        try {
            connection.execSQL(
                """
                CREATE TABLE tasks (
                    id TEXT NOT NULL PRIMARY KEY,
                    title TEXT NOT NULL,
                    content TEXT NOT NULL,
                    subtasks TEXT NOT NULL,
                    priority TEXT NOT NULL,
                    deadline INTEGER,
                    endDeadline INTEGER,
                    notifyBeforeValue INTEGER NOT NULL,
                    notifyBeforeUnit TEXT NOT NULL,
                    recurrenceType TEXT NOT NULL,
                    recurrenceInterval INTEGER NOT NULL,
                    status TEXT NOT NULL,
                    isStarred INTEGER NOT NULL,
                    section TEXT,
                    isUrgent INTEGER NOT NULL,
                    isImportant INTEGER NOT NULL,
                    categoryId TEXT NOT NULL,
                    isAllDay INTEGER NOT NULL,
                    sourceExternalId TEXT,
                    location TEXT NOT NULL,
                    url TEXT NOT NULL,
                    organizer TEXT NOT NULL,
                    eventStatus TEXT NOT NULL,
                    attendees TEXT NOT NULL,
                    durationReminders TEXT NOT NULL,
                    dateReminders TEXT NOT NULL,
                    pbId TEXT,
                    isSynced INTEGER NOT NULL,
                    isDeleted INTEGER NOT NULL,
                    createdAt INTEGER NOT NULL,
                    updatedAt INTEGER NOT NULL
                )
                """.trimIndent(),
            )
            connection.execSQL("CREATE INDEX index_tasks_isDeleted_updatedAt ON tasks(isDeleted, updatedAt)")
            connection.execSQL(
                """
                INSERT INTO tasks (
                    id, title, content, subtasks, priority, deadline, endDeadline,
                    notifyBeforeValue, notifyBeforeUnit, recurrenceType, recurrenceInterval,
                    status, isStarred, section, isUrgent, isImportant, categoryId, isAllDay,
                    sourceExternalId, location, url, organizer, eventStatus, attendees,
                    durationReminders, dateReminders, pbId, isSynced, isDeleted, createdAt, updatedAt
                ) VALUES (
                    'task', 'Saved', 'body', '[]', 'HIGH', 100, 200,
                    5, 'DAYS', 'MONTHLY', 2,
                    'DONE', 1, 'Next', 1, 0, 'inbox', 0,
                    'external', 'office', 'https://example.com', 'ops', 'CONFIRMED', 'a@example.com',
                    '30,0', '60,0', 'pb-task', 1, 0, 1234, 5678
                )
                """.trimIndent(),
            )

            MIGRATION_11_12.migrate(connection)

            connection.prepare(
                "SELECT title, content, deadline, recurrenceType, recurrenceInterval, status, pbId, updatedAt, recurrenceAnchorDay, completedAt FROM tasks WHERE id = 'task'"
            ).use { statement ->
                assertTrue(statement.step())
                assertEquals("Saved", statement.getText(0))
                assertEquals("body", statement.getText(1))
                assertEquals(100L, statement.getLong(2))
                assertEquals("MONTHLY", statement.getText(3))
                assertEquals(2L, statement.getLong(4))
                assertEquals("DONE", statement.getText(5))
                assertEquals("pb-task", statement.getText(6))
                assertEquals(5678L, statement.getLong(7))
                assertTrue(statement.isNull(8))
                assertTrue(statement.isNull(9))
            }
            connection.prepare("PRAGMA index_list(tasks)").use { statement ->
                var foundExistingIndex = false
                while (statement.step()) {
                    if (statement.getText(1) == "index_tasks_isDeleted_updatedAt") foundExistingIndex = true
                }
                assertTrue(foundExistingIndex)
            }
        } finally {
            connection.close()
            migrationFile.delete()
        }
    }

    @Test
    fun migrationTwelveToThirteenPreservesTaskAndCreatesCalendarIndex() {
        val migrationFile = File.createTempFile("opentasks-migration-12-13", ".db")
        val connection = BundledSQLiteDriver().open(migrationFile.absolutePath)
        try {
            connection.execSQL(
                "CREATE TABLE tasks (id TEXT NOT NULL PRIMARY KEY, isDeleted INTEGER NOT NULL, deadline INTEGER)",
            )
            connection.execSQL("INSERT INTO tasks (id, isDeleted, deadline) VALUES ('task', 0, 1234)")

            MIGRATION_12_13.migrate(connection)

            connection.prepare("SELECT id, isDeleted, deadline FROM tasks WHERE id = 'task'").use { statement ->
                assertTrue(statement.step())
                assertEquals("task", statement.getText(0))
                assertEquals(0L, statement.getLong(1))
                assertEquals(1234L, statement.getLong(2))
            }
            connection.prepare("PRAGMA index_list(tasks)").use { statement ->
                var found = false
                while (statement.step()) {
                    if (statement.getText(1) == "index_tasks_isDeleted_deadline") {
                        found = true
                        assertEquals(0L, statement.getLong(2))
                    }
                }
                assertTrue(found)
            }
            connection.prepare("PRAGMA index_info(index_tasks_isDeleted_deadline)").use { statement ->
                val columns = mutableListOf<String>()
                while (statement.step()) {
                    columns += statement.getText(2)
                }
                assertEquals(listOf("isDeleted", "deadline"), columns)
            }
        } finally {
            connection.close()
            migrationFile.delete()
        }
    }

    @Test
    fun taskDaoFiltersDeletedRowsAndOrdersByUpdatedAt() = runTest {
        database.taskDao().insert(testTask(id = "old", updatedAt = 10L))
        database.taskDao().insert(testTask(id = "new", updatedAt = 30L))
        database.taskDao().insert(testTask(id = "deleted", updatedAt = 40L, isDeleted = true))

        database.taskDao().getAllTasks().test {
            assertEquals(listOf("new", "old"), awaitItem().map { it.id })
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun titleEditAndRecurringCompletionPreserveSecondOccurrenceOfRepeatedHour() = runTest {
        val zone = java.util.TimeZone.getDefault()
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/New_York"))
            val second = java.time.Instant.parse("2026-11-01T06:30:00Z").toEpochMilli()
            val stored = testTask(id = "overlap", deadline = second, createdAt = second, updatedAt = 4_102_444_800_000L,
                recurrenceType = com.udnahc.opentasks.data.model.RecurrenceType.DAILY)
                .copy(pbId = "remote", endDeadline = second + 1, completedAt = second + 2)
            val dao = database.taskDao()
            dao.insert(stored)
            val repository = TaskRepositoryImpl(
                taskDao = dao, syncTrigger = NoOpSyncTrigger, database = database, mutationGate = mutationGate,
            )
            repository.mutateExisting(stored.id) { it.copy(title = "edited") }
            val edited = assertNotNull(dao.getTaskById(stored.id))
            assertTrue(edited.updatedAt > stored.updatedAt)
            assertEquals(stored.copy(title = "edited", updatedAt = edited.updatedAt, isSynced = false), edited)

            val coordinator = com.udnahc.opentasks.domain.action.task.TaskWriteCoordinator(repository)
            coordinator.write(stored.id, com.udnahc.opentasks.domain.action.task.TaskWriteIntent.CompleteOccurrence(utcToLocal(second)))
            val completion = database.taskCompletionDao().getAllTaskCompletionsOnce().single()
            assertEquals(second, completion.occurrenceAt)
            assertEquals("${stored.id}:$second", completion.id)
        } finally {
            java.util.TimeZone.setDefault(zone)
        }
    }

    @Test
    fun taskRepositoryConvertsLocalTimestampsAndSoftDeletes() = runTest {
        val repository = TaskRepositoryImpl(
            taskDao = database.taskDao(),
            syncTrigger = NoOpSyncTrigger,
            database = database,
            mutationGate = mutationGate,
        )
        val localDeadline = 1_778_000_000_000L
        val task = testTask(id = "task", deadline = localDeadline, createdAt = localDeadline, updatedAt = localDeadline)
            .copy(completedAt = localDeadline)

        repository.insert(task)
        val raw = database.taskDao().getTaskById("task")
        assertEquals(localToUtc(localDeadline), raw?.deadline)
        assertEquals(localToUtc(localDeadline), raw?.completedAt)
        assertEquals(localToUtc(localDeadline), raw?.createdAt)

        val read = repository.getTaskById("task")
        assertEquals(localDeadline, read?.deadline)
        assertEquals(localDeadline, read?.completedAt)
        assertEquals(localDeadline, read?.createdAt)

        repository.deleteGraph(task.id)
        val deletedRaw = database.taskDao().findTaskByIdAnyState("task")
        assertTrue(deletedRaw?.isDeleted == true)
        assertFalse(deletedRaw.isSynced)
        assertEquals(null, repository.getTaskById("task"))
    }

    @Test
    fun taskRepositoryReturnsCommittedTruthWhenSyncTriggerFailsAfterRoomCommit() = runTest {
        val repository = TaskRepositoryImpl(
            taskDao = database.taskDao(),
            syncTrigger = FailingSyncTrigger,
            database = database,
            mutationGate = mutationGate,
        )

        val result = repository.insert(testTask(id = "sync-warning"))

        assertNotNull(database.taskDao().getTaskById("sync-warning"))
        assertEquals(PostCommitWarningPhase.SYNC, result.postCommitWarning?.phase)
        assertTrue(result.postCommitWarning?.cause is IllegalStateException)
    }

    @Test
    fun taskRepositoryPreservesCancellationAfterRoomCommit() = runTest {
        val repository = TaskRepositoryImpl(
            taskDao = database.taskDao(),
            syncTrigger = CancellingSyncTrigger,
            database = database,
            mutationGate = mutationGate,
        )

        assertFailsWith<CancellationException> {
            repository.insert(testTask(id = "cancelled-sync"))
        }
        assertNotNull(database.taskDao().getTaskById("cancelled-sync"))
    }

    @Test
    fun countdownRepositoryReturnsCommittedTruthWhenSyncTriggerFailsAfterRoomCommit() = runTest {
        val repository = CountdownRepositoryImpl(
            countdownDao = database.countdownDao(),
            syncTrigger = FailingSyncTrigger,
            mutationGate = mutationGate,
        )

        val result = repository.insert(testCountdown(id = "countdown-sync-warning"))

        assertNotNull(database.countdownDao().getCountdownById("countdown-sync-warning"))
        assertEquals(PostCommitWarningPhase.SYNC, result.postCommitWarning?.phase)
        assertTrue(result.postCommitWarning?.cause is IllegalStateException)
    }

    @Test
    fun countdownRepositoryPreservesCancellationAfterRoomCommit() = runTest {
        val repository = CountdownRepositoryImpl(
            countdownDao = database.countdownDao(),
            syncTrigger = CancellingSyncTrigger,
            mutationGate = mutationGate,
        )

        assertFailsWith<CancellationException> {
            repository.insert(testCountdown(id = "countdown-cancelled-sync"))
        }
        assertNotNull(database.countdownDao().getCountdownById("countdown-cancelled-sync"))
    }

    @Test
    fun noteWritesAndCategoryDaoTombstonesPreserveFutureUtcTimestamps() = runTest {
        val noteRepository = NoteRepositoryImpl(
            noteDao = database.noteDao(),
            syncTrigger = NoOpSyncTrigger,
            mutationGate = mutationGate,
        )
        val categoryRepository = CategoryRepositoryImpl(
            categoryDao = database.categoryDao(),
            syncTrigger = NoOpSyncTrigger,
            mutationGate = mutationGate,
        )
        val note = testNote(id = "timestamp-note", isSynced = true, updatedAt = 1L)
        val category = testCategory(id = "timestamp-category", isSynced = true, updatedAt = 1L)

        noteRepository.insert(note)
        categoryRepository.insert(category)
        val updateStartedAt = localNow()
        noteRepository.update(note)
        database.categoryDao().update(category.copy(isSynced = false, updatedAt = localToUtc(updateStartedAt)))

        val updatedNote = assertNotNull(database.noteDao().findNoteByIdAnyState(note.id))
        val updatedCategory = assertNotNull(database.categoryDao().findCategoryByIdAnyState(category.id))
        assertTrue(utcToLocal(updatedNote.updatedAt) >= updateStartedAt)
        assertTrue(utcToLocal(updatedCategory.updatedAt) >= updateStartedAt)
        assertFalse(updatedNote.isSynced)
        assertFalse(updatedCategory.isSynced)

        val noteFuture = localNow() + MILLIS_PER_DAY
        val categoryFuture = noteFuture + MILLIS_PER_DAY
        noteRepository.delete(note.copy(updatedAt = noteFuture, isSynced = true))
        database.categoryDao().update(updatedCategory.copy(isDeleted = true, updatedAt = localToUtc(categoryFuture)))

        val deletedNote = assertNotNull(database.noteDao().findNoteByIdAnyState(note.id))
        val deletedCategory = assertNotNull(database.categoryDao().findCategoryByIdAnyState(category.id))
        assertTrue(deletedNote.isDeleted)
        assertTrue(deletedCategory.isDeleted)
        assertFalse(deletedNote.isSynced)
        assertFalse(deletedCategory.isSynced)
        assertEquals(localToUtc(noteFuture), deletedNote.updatedAt)
        assertEquals(localToUtc(categoryFuture), deletedCategory.updatedAt)
        assertNull(noteRepository.getNoteById(note.id))
        assertNull(categoryRepository.getCategoryById(category.id))
    }

    @Test
    fun countdownRepositoryCommitsLocalCandidatesAndExposesItsPersistedTombstone() = runTest {
        val repository = CountdownRepositoryImpl(
            countdownDao = database.countdownDao(),
            syncTrigger = NoOpSyncTrigger,
            mutationGate = mutationGate,
        )
        val countdown = testCountdown(
            id = "timestamp-countdown",
            targetDate = localNow() + MILLIS_PER_DAY,
            isSynced = true,
            updatedAt = 1L,
        )

        repository.insert(countdown)
        val updateStartedAt = localNow()
        val updated = repository.update(countdown)
        val updatedRaw = assertNotNull(database.countdownDao().getCountdownByIdUtc(countdown.id))
        assertTrue(updated.value.updatedAt >= updateStartedAt)
        assertFalse(updated.value.isSynced)
        assertEquals(updated.value, updatedRaw.toLocalTimestamps())

        val future = localNow() + MILLIS_PER_DAY
        val deleted = repository.delete(countdown.copy(updatedAt = future, isSynced = true))
        val deletedRaw = assertNotNull(database.countdownDao().getCountdownByIdUtc(countdown.id))
        assertEquals(future, deleted.value.updatedAt)
        assertTrue(deleted.value.isDeleted)
        assertFalse(deleted.value.isSynced)
        assertEquals(localToUtc(future), deletedRaw.updatedAt)
        assertEquals(deleted.value, deletedRaw.toLocalTimestamps())
        assertNull(database.countdownDao().getCountdownById(countdown.id))
        assertTrue(repository.getAllCountdownsForReminderReconciliationUtc().any { it.id == countdown.id && it.isDeleted })
    }

    @Test
    fun staleCountdownDeleteUsesStoredRowAndTriggersSyncOnlyOnce() = runTest {
        var syncCalls = 0
        val dao = database.countdownDao()
        val repository = CountdownRepositoryImpl(dao, object : SyncTrigger {
            override suspend fun triggerSync() { syncCalls++ }
        }, mutationGate = mutationGate)
        val stale = testCountdown()
        val stored = stale.copy(pbId = "remote", targetDate = 7_000L, createdAt = 4_000L, updatedAt = 4_102_444_800_000L)
        dao.insert(stored)
        repository.delete(stale)
        val expected = stored.copy(isDeleted = true, isSynced = false, updatedAt = stored.updatedAt + 1)
        assertEquals(expected, dao.getCountdownByIdUtc(stored.id))
        assertEquals(expected.toLocalTimestamps(), repository.delete(stale).value)
        assertEquals(expected, dao.getCountdownByIdUtc(stored.id))
        assertFailsWith<IllegalStateException> { repository.delete(stale.copy(id = "missing")) }
        assertEquals(1, syncCalls)
    }

    @Test
    fun countdownStaleUpdateRejectsTombstoneAndMissingRowWithoutSync() = runTest {
        var syncCalls = 0
        val repository = CountdownRepositoryImpl(
            countdownDao = database.countdownDao(),
            syncTrigger = object : SyncTrigger {
                override suspend fun triggerSync() { syncCalls++ }
            },
            mutationGate = mutationGate,
        )
        val stale = testCountdown(id = "stale-countdown")
        database.countdownDao().insert(stale)
        val tombstone = stale.copy(isDeleted = true, isSynced = true, updatedAt = 9_000L)
        database.countdownDao().update(tombstone)

        assertFailsWith<IllegalStateException> { repository.update(stale.copy(title = "Resurrected")) }
        assertEquals(tombstone, database.countdownDao().getCountdownByIdUtc(stale.id))
        assertFailsWith<IllegalStateException> { repository.update(stale.copy(id = "missing-countdown")) }
        assertNull(database.countdownDao().getCountdownByIdUtc("missing-countdown"))
        assertEquals(0, syncCalls)
    }

    @Test
    fun countdownEditPreservesRawMetadataAndAdvancesUtcAcrossDstOverlap() = runTest {
        val previousZone = java.util.TimeZone.getDefault()
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/Chicago"))
        try {
            val firstOccurrence = java.time.Instant.parse("2030-11-03T06:30:00Z").toEpochMilli()
            val secondOccurrence = java.time.Instant.parse("2030-11-03T07:30:00Z").toEpochMilli()
            assertEquals(utcToLocal(firstOccurrence), utcToLocal(secondOccurrence))
            var syncCalls = 0
            val repository = CountdownRepositoryImpl(
                countdownDao = database.countdownDao(),
                syncTrigger = object : SyncTrigger {
                    override suspend fun triggerSync() { syncCalls++ }
                },
                mutationGate = mutationGate,
            )
            val stale = testCountdown(id = "overlap-countdown", createdAt = firstOccurrence, updatedAt = firstOccurrence)
                .copy(recurrenceInterval = 2, recurrenceDaysOfWeek = "1,3")
            database.countdownDao().insert(stale)
            val stored = stale.copy(
                pbId = "remote-countdown",
                isCompleted = true,
                isSynced = true,
                createdAt = secondOccurrence,
                updatedAt = secondOccurrence,
                recurrenceInterval = 3,
                recurrenceDaysOfWeek = "2,4",
            )
            database.countdownDao().update(stored)
            val submitted = stale.toLocalTimestamps().copy(title = "Edited", reminders = "on_day")

            val result = repository.update(submitted)
            val raw = assertNotNull(database.countdownDao().getCountdownByIdUtc(stale.id))

            assertEquals(stored.copy(
                title = submitted.title,
                targetDate = localToUtc(submitted.targetDate),
                reminders = submitted.reminders,
                isSynced = false,
                updatedAt = secondOccurrence + 1,
            ), raw)
            assertTrue(raw.updatedAt > stored.updatedAt)
            assertEquals(raw.toLocalTimestamps(), result.value)
            assertEquals(1, syncCalls)
        } finally {
            java.util.TimeZone.setDefault(previousZone)
        }
    }

    @Test
    fun countdownRepositoryUpdateReturnsWarningAndDeleteRethrowsCancellationAfterCommit() = runTest {
        val warningRepository = CountdownRepositoryImpl(
            countdownDao = database.countdownDao(),
            syncTrigger = FailingSyncTrigger,
            mutationGate = mutationGate,
        )
        val countdown = testCountdown(id = "countdown-update-warning")
        database.countdownDao().insert(countdown)

        val warning = warningRepository.update(countdown)

        assertEquals(PostCommitWarningPhase.SYNC, warning.postCommitWarning?.phase)
        assertTrue(warning.postCommitWarning?.cause is IllegalStateException)
        assertEquals(warning.value, database.countdownDao().getCountdownByIdUtc(countdown.id)?.toLocalTimestamps())

        val cancellingRepository = CountdownRepositoryImpl(
            countdownDao = database.countdownDao(),
            syncTrigger = CancellingSyncTrigger,
            mutationGate = mutationGate,
        )
        val cancellationCountdown = testCountdown(id = "countdown-delete-cancelled")
        database.countdownDao().insert(cancellationCountdown)

        assertFailsWith<CancellationException> {
            cancellingRepository.delete(cancellationCountdown)
        }
        val tombstone = assertNotNull(database.countdownDao().getCountdownByIdUtc(cancellationCountdown.id))
        assertTrue(tombstone.isDeleted)
        assertFalse(tombstone.isSynced)
    }

    @Test
    fun taskGraphDeleteCommitsParentAndChildTombstonesAtOneWriterBoundary() = runTest {
        val task = testTask(id = "task-graph", pbId = "pb-task", isSynced = true, updatedAt = 10L)
        val tag = testTag(id = "tag-graph")
        val attachment = testAttachment(
            id = "attachment-graph",
            ownerId = task.id,
            localPath = "/tmp/task-graph.jpg",
            thumbnailPath = "/tmp/task-graph-thumb.jpg",
            updatedAt = 30L,
        )
        database.taskDao().insert(task)
        database.tagDao().insertTag(tag)
        database.tagDao().insertTaskTag(testTaskTag(taskId = task.id, tagId = tag.id, pbId = "pb-task-tag", updatedAt = 20L))
        database.attachmentDao().insert(attachment)
        val repository = TaskRepositoryImpl(database.taskDao(), NoOpSyncTrigger, database, mutationGate = mutationGate)

        val result = repository.deleteGraph(task.id)

        assertTrue(result.value is com.udnahc.opentasks.data.repository.TaskGraphDeletionResult.Deleted)
        assertNull(database.taskDao().getTaskById(task.id))
        assertTrue(database.taskDao().findTaskByIdAnyState(task.id)?.isDeleted == true)
        assertTrue(database.tagDao().getTaskTagsForTaskAnyState(task.id).single().isDeleted)
        assertTrue(database.attachmentDao().getForOwnerAnyState(ATTACHMENT_OWNER_TASK, task.id).single().isDeleted)
        assertFalse(database.taskDao().findTaskByIdAnyState(task.id)?.isSynced ?: true)
        assertFalse(database.tagDao().getTaskTagsForTaskAnyState(task.id).single().isSynced)
        assertFalse(database.attachmentDao().getForOwnerAnyState(ATTACHMENT_OWNER_TASK, task.id).single().isSynced)
    }

    @Test
    fun taskGraphDeleteFailureRollsBackChildTombstonesAndLeavesFilesForRetry() = runTest {
        val task = testTask(id = "task-rollback", updatedAt = 10L)
        val tag = testTag(id = "tag-rollback")
        val attachment = testAttachment(id = "attachment-rollback", ownerId = task.id, updatedAt = 20L)
        database.taskDao().insert(task)
        database.tagDao().insertTag(tag)
        database.tagDao().insertTaskTag(testTaskTag(taskId = task.id, tagId = tag.id))
        database.attachmentDao().insert(attachment)
        val repository = TaskRepositoryImpl(
            database.taskDao(),
            NoOpSyncTrigger,
            database,
            beforeTaskGraphParentTombstone = { error("simulated transaction failure") },
            mutationGate = mutationGate,
        )

        assertFailsWith<IllegalStateException> { repository.deleteGraph(task.id) }

        assertFalse(database.taskDao().getTaskById(task.id)?.isDeleted ?: true)
        assertFalse(database.tagDao().getTaskTagsForTaskAnyState(task.id).single().isDeleted)
        assertFalse(database.attachmentDao().getForOwnerAnyState(ATTACHMENT_OWNER_TASK, task.id).single().isDeleted)
    }

    @Test
    fun postCommitTaskFileCleanupFailureKeepsDurableTombstones() = runTest {
        val task = testTask(id = "task-file-failure")
        val attachment = testAttachment(
            id = "attachment-file-failure",
            ownerId = task.id,
            localPath = "/tmp/task-file-failure.jpg",
            thumbnailPath = "/tmp/task-file-failure-thumb.jpg",
        )
        database.taskDao().insert(task)
        database.attachmentDao().insert(attachment)
        val repository = TaskRepositoryImpl(database.taskDao(), NoOpSyncTrigger, database, mutationGate = mutationGate)
        val storage = object : AttachmentFileStorage by FakeAttachmentFileStorage() {
            override suspend fun delete(path: String) = error("simulated file cleanup failure")
        }

        DeleteTaskAction(
            repository,
            storage,
            ScheduleTaskRemindersAction(NotificationScheduler(), repository),
            mutationGate = MutexAccountMutationGate(),
        )(task.id)

        assertTrue(database.taskDao().findTaskByIdAnyState(task.id)?.isDeleted == true)
        assertTrue(database.attachmentDao().getForOwnerAnyState(ATTACHMENT_OWNER_TASK, task.id).single().isDeleted)
    }

    @Test
    fun taskDaoDeadlineQueriesExcludeDoneDeletedAndUndatedRows() = runTest {
        database.taskDao().insert(testTask(id = "included", deadline = 20L, status = TaskStatus.TODO))
        database.taskDao().insert(testTask(id = "done", deadline = 20L, status = TaskStatus.DONE))
        database.taskDao().insert(testTask(id = "deleted", deadline = 20L, isDeleted = true))
        database.taskDao().insert(testTask(id = "undated", deadline = null))

        assertEquals(listOf("included"), database.taskDao().getTasksWithDeadlines().map { it.id })
        assertEquals(listOf("included"), database.taskDao().getTasksInDateRange(10L, 30L).map { it.id })
        assertEquals(
            listOf("included", "done"),
            database.taskDao().getTasksInDateRangeIncludingCompleted(10L, 30L).map { it.id },
        )
    }

    @Test
    fun oneShotTaskQueriesKeepTombstonesOutAndSeparateWidgetDoneSemantics() = runTest {
        database.taskDao().insert(testTask(id = "active", deadline = 20L))
        database.taskDao().insert(testTask(id = "done", deadline = 30L, status = TaskStatus.DONE))
        database.taskDao().insert(testTask(id = "deleted", deadline = 10L, isDeleted = true))

        assertEquals(listOf("active", "done"), database.taskDao().getActiveTasksOnce().map { it.id }.sorted())
        assertEquals(listOf("active"), database.taskDao().getIncompleteTasksOnce().map { it.id })
    }

    @Test
    fun countdownReminderReconciliationQueryIncludesTombstones() = runTest {
        database.countdownDao().insert(testCountdown(id = "active", isDeleted = false))
        database.countdownDao().insert(testCountdown(id = "deleted", isDeleted = true))

        assertEquals(
            setOf("active", "deleted"),
            database.countdownDao().getAllCountdownsForReminderReconciliationUtc().map { it.id }.toSet(),
        )
    }

    @Test
    fun taskTagRestorePreservesCreatedAtAtTheDaoBoundary() = runTest {
        val task = testTask(id = "task-tag-created")
        val tag = testTag(id = "tag-tag-created")
        database.taskDao().insert(task)
        database.tagDao().insertTag(tag)
        database.tagDao().insertTaskTag(
            testTaskTag(taskId = task.id, tagId = tag.id, createdAt = 100L, updatedAt = 4_102_444_800_000L),
        )
        val repository = TagRepositoryImpl(database.tagDao(), NoOpSyncTrigger, mutationGate = mutationGate)

        repository.insertTaskTag(
            testTaskTag(taskId = task.id, tagId = tag.id, createdAt = 500L, updatedAt = 500L),
        )

        val restored = assertNotNull(database.tagDao().findTaskTagByIdAnyState(task.id, tag.id))
        assertEquals(100L, restored.createdAt)
        assertEquals(4_102_444_800_001L, restored.updatedAt)
        repository.deleteTaskTag(testTaskTag(taskId = task.id, tagId = tag.id))
        val deleted = assertNotNull(database.tagDao().findTaskTagByIdAnyState(task.id, tag.id))
        assertEquals(restored.createdAt, deleted.createdAt)
        assertEquals(restored.updatedAt + 1, deleted.updatedAt)
    }

    @Test
    fun neverSyncedTagTombstoneRetainsRemoteTaskTagAndOnlyDeletesFullyLocalCascade() = runTest {
        val task = testTask(id = "tag-cascade-task")
        val protectedTag = testTag(id = "protected-tag").copy(
            isDeleted = true,
            isSynced = false,
            pbId = null,
        )
        val localOnlyTag = testTag(id = "local-only-tag").copy(
            isDeleted = true,
            isSynced = false,
            pbId = null,
        )
        database.taskDao().insert(task)
        database.tagDao().insertTag(protectedTag)
        database.tagDao().insertTag(localOnlyTag)
        database.tagDao().insertTaskTag(
            testTaskTag(taskId = task.id, tagId = protectedTag.id, pbId = "remote-task-tag"),
        )
        database.tagDao().insertTaskTag(testTaskTag(taskId = task.id, tagId = localOnlyTag.id))

        assertTrue(database.tagDao().hasRemoteIdentityTaskTagForTag(protectedTag.id))
        assertFalse(database.tagDao().deleteTagIfNoRemoteTaskTags(protectedTag))
        assertNotNull(database.tagDao().findTagByIdAnyState(protectedTag.id))
        assertNotNull(database.tagDao().findTaskTagByIdAnyState(task.id, protectedTag.id))

        assertTrue(database.tagDao().deleteTagIfNoRemoteTaskTags(localOnlyTag))
        assertNull(database.tagDao().findTagByIdAnyState(localOnlyTag.id))
        assertNull(database.tagDao().findTaskTagByIdAnyState(task.id, localOnlyTag.id))
    }

    @Test
    fun neverSyncedTaskTombstoneRetainsAChildWithRemoteIdentity() = runTest {
        val task = testTask(
            id = "protected-task",
            isDeleted = true,
            isSynced = false,
            pbId = null,
        )
        val attachment = testAttachment(
            id = "remote-attachment",
            ownerId = task.id,
            pbId = "remote-attachment-id",
        )
        database.taskDao().insert(task)
        database.attachmentDao().insert(attachment)
        val adapter = TaskSyncAdapter(
            database.taskDao(),
            database.attachmentDao(),
            database.tagDao(),
        )

        assertFalse(adapter.shouldHardDeleteLocalNeverSynced(task))

        adapter.hardDeleteLocalNeverSynced(task)

        assertEquals(task, database.taskDao().findTaskByIdAnyState(task.id))
        assertEquals(attachment, database.attachmentDao().findByIdAnyState(attachment.id))
    }

    @Test
    fun observingOneSettingDoesNotReemitForAnUnrelatedSettingWrite() = runTest {
        val repository = AppSettingsRepositoryImpl(database.appSettingsDao())

        repository.observeValue("observed").test {
            assertNull(awaitItem())
            database.appSettingsDao().setValue(AppSettings("other", "value"))
            expectNoEvents()
            repository.setValue("observed", "updated")
            assertEquals("updated", awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun categoryRepositoryOrdersActiveCategoriesAndHidesDaoTombstones() = runTest {
        val repository = CategoryRepositoryImpl(
            categoryDao = database.categoryDao(),
            syncTrigger = NoOpSyncTrigger,
            mutationGate = mutationGate,
        )
        val first = testCategory(id = "first", name = "First", sortOrder = 2, createdAt = 1_000L, updatedAt = 1_000L)
        val second = testCategory(id = "second", name = "Second", sortOrder = 1, createdAt = 2_000L, updatedAt = 2_000L)

        repository.insert(first)
        repository.insert(second)

        repository.getAllCategories().test {
            val categories = awaitItem()
            assertEquals(listOf("second", "first"), categories.map { it.id })
            assertEquals(utcToLocal(localToUtc(2_000L)), categories.first().createdAt)
            cancelAndIgnoreRemainingEvents()
        }

        val stored = assertNotNull(database.categoryDao().findCategoryByIdAnyState(second.id))
        database.categoryDao().update(stored.copy(isDeleted = true))
        assertEquals(null, repository.getCategoryById("second"))
        assertTrue(database.categoryDao().findCategoryByIdAnyState("second")?.isDeleted == true)
    }

    @Test
    fun attachmentTombstonePreservesStoredIdentityAndRetainsAcknowledgedTombstone() = runTest {
        val dao = database.attachmentDao()
        val repository = AttachmentRepositoryImpl(dao, NoOpSyncTrigger, mutationGate = mutationGate)
        val stored = testAttachment(pbId = "remote", createdAt = 3_000L, updatedAt = 4_102_444_800_000L,
            syncState = AttachmentSyncState.SYNCED, isSynced = true)
        dao.insert(stored)
        val committed = assertNotNull(repository.tombstone(stored.id))
        val expected = stored.copy(isDeleted = true, updatedAt = stored.updatedAt + 1,
            isSynced = false, syncState = AttachmentSyncState.LOCAL_ONLY)
        assertEquals(expected, dao.findByIdAnyState(stored.id))
        assertEquals(utcToLocal(expected.updatedAt), committed.updatedAt)
        val acknowledged = expected.copy(isSynced = true, syncState = AttachmentSyncState.SYNCED)
        dao.update(acknowledged)
        assertEquals(AttachmentSyncState.SYNCED, repository.tombstone(stored.id)?.syncState)
        assertEquals(acknowledged, dao.findByIdAnyState(stored.id))
        assertNull(repository.tombstone("missing"))
    }

    @Test
    fun attachmentRepositorySummaryUsesSortOrderAndWorstSyncState() = runTest {
        val repository = AttachmentRepositoryImpl(
            dao = database.attachmentDao(),
            syncTrigger = NoOpSyncTrigger,
            mutationGate = mutationGate,
        )
        database.attachmentDao().insert(
            testAttachment(
                id = "late",
                ownerId = "task",
                thumbnailPath = "/thumb/late.jpg",
                sortOrder = 2,
                createdAt = 20L,
                syncState = AttachmentSyncState.SYNCED,
                isSynced = true,
            )
        )
        database.attachmentDao().insert(
            testAttachment(
                id = "first",
                ownerId = "task",
                thumbnailPath = "/thumb/first.jpg",
                sortOrder = 1,
                createdAt = 30L,
                syncState = AttachmentSyncState.FAILED,
            )
        )
        database.attachmentDao().insert(
            testAttachment(
                id = "deleted",
                ownerId = "task",
                thumbnailPath = "/thumb/deleted.jpg",
                sortOrder = 0,
                isDeleted = true,
            )
        )

        database.attachmentDao().insert(
            testAttachment(
                id = "note-image",
                ownerType = "note",
                ownerId = "note",
                thumbnailPath = "/thumb/note.jpg",
            )
        )

        repository.observeTaskImageSummaries().test {
            val summary = awaitItem().single()
            assertEquals(2, summary.imageCount)
            assertEquals("/thumb/first.jpg", summary.firstThumbnailPath)
            assertEquals(AttachmentSyncState.FAILED, summary.worstSyncState)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun equalTimestampDownloadRetryCannotRestoreDeletedAttachment() = runTest {
        val dao = database.attachmentDao()
        val local = testAttachment(isDeleted = true, syncState = AttachmentSyncState.FAILED,
            lastSyncError = "download_failed", updatedAt = 200L)
        dao.insert(local)
        val remote = local.copy(isDeleted = false, syncState = AttachmentSyncState.SYNCED)
        assertEquals(AttachmentDownloadInstallResult.KeptLocal, dao.installDownloadedRemoteIfNewer(remote))
        assertEquals(local, dao.findByIdAnyState(local.id))
    }

    @Test
    fun equalTimestampMissingFileInstallRejectsADifferentRemoteRecordIdentity() = runTest {
        val local = testAttachment(
            id = "identity-attachment",
            localPath = "/tmp/identity-local.jpg",
            thumbnailPath = "/tmp/identity-local-thumb.jpg",
            remoteFileName = "identity.jpg",
            pbId = "captured-record-id",
            syncState = AttachmentSyncState.SYNCED,
            isSynced = true,
            updatedAt = 200L,
        )
        database.attachmentDao().insert(local)
        val remote = local.copy(
            localPath = "/tmp/identity-remote.jpg",
            thumbnailPath = "/tmp/identity-remote-thumb.jpg",
            pbId = "different-record-id",
        )

        val result = database.attachmentDao().installDownloadedRemoteIfNewer(
            remote = remote,
            basis = AttachmentDownloadInstallBasis(local, allowsEqualTimestampRepair = true),
        )

        assertEquals(AttachmentDownloadInstallResult.KeptLocal, result)
        assertEquals(local, database.attachmentDao().findByIdAnyState(local.id))
    }

    @Test
    fun clearLocalDataDeletesEveryEntityAndStoredFileThenRecreatesInbox() = runTest {
        database.taskCompletionDao().insert(TaskCompletion("completion", "task", "Finished", "list", completedAt = 10L, createdAt = 10L, updatedAt = 10L))
        database.categoryDao().insert(testCategory(id = "category-clear"))
        database.taskDao().insert(testTask(id = "task-clear", categoryId = "category-clear"))
        database.noteDao().insert(testNote(id = "note-clear"))
        database.tagDao().insertTag(testTag(id = "tag-clear"))
        database.tagDao().insertTaskTag(testTaskTag(taskId = "task-clear", tagId = "tag-clear"))
        database.attachmentDao().insert(testAttachment(id = "attachment-clear", ownerId = "task-clear"))
        database.countdownDao().insert(testCountdown(id = "countdown-clear"))
        database.appSettingsDao().setValue(AppSettings("pocketbase_url", "http://localhost:8090"))
        val storage = FakeAttachmentFileStorage().apply {
            addFile("/tmp/attachment-clear.jpg")
            addFile("/tmp/attachment-clear_thumb.jpg")
        }
        val provider = PocketBaseClientProvider().apply { configure("http://localhost:8090") }
        val service = SyncService(provider, emptyList(), accountMutationGate = mutationGate)
        val trigger = TriggerSyncAction(provider, service)
        clearLocalData(storage, service, trigger)

        assertTrue(database.taskCompletionDao().getAllTaskCompletionsOnce().isEmpty())
        assertTrue(storage.clearAllCalled)
        assertFalse(provider.isConfigured)
        assertTrue(database.attachmentDao().getAllOnce().isEmpty())
        assertTrue(database.taskDao().getAllTasksOnce().isEmpty())
        assertTrue(database.noteDao().getAllNotesOnce().isEmpty())
        assertTrue(database.tagDao().getAllTagsOnce().isEmpty())
        assertTrue(database.tagDao().getAllTaskTagsOnce().isEmpty())
        assertTrue(database.countdownDao().getAllCountdownsOnce().isEmpty())
        assertNull(database.appSettingsDao().getValue("pocketbase_url"))
        val inbox = database.categoryDao().getAllCategoriesOnce().single()
        assertEquals("00000000-0000-0000-0000-000000000001", inbox.id)
        assertEquals("Inbox", inbox.name)
    }

    @Test
    fun authoritativeSeedResetRetainsCompleteGraphAndLocalAttachmentPathsWhileClearingAllSyncMetadata() = runTest {
        database.taskCompletionDao().insert(TaskCompletion("completion", "task", "Finished", "list", completedAt = 10L, createdAt = 10L, updatedAt = 10L, pbId = "remote", isSynced = true))
        database.categoryDao().insert(testCategory(id = "category-replace", pbId = "pb-category", isSynced = true))
        database.taskDao().insert(
            testTask(
                id = "task-replace",
                categoryId = "category-replace",
                pbId = "pb-task",
                isSynced = true,
            )
        )
        database.tagDao().insertTag(testTag(id = "tag-replace", pbId = "pb-tag", isSynced = true))
        database.tagDao().insertTaskTag(
            testTaskTag(
                taskId = "task-replace",
                tagId = "tag-replace",
                pbId = "pb-task-tag",
                isSynced = true,
            )
        )
        database.attachmentDao().insert(
            testAttachment(
                id = "attachment-replace",
                ownerId = "task-replace",
                localPath = "/local/original.jpg",
                thumbnailPath = "/local/original-thumb.jpg",
                remoteFileName = "old-server.jpg",
                syncState = AttachmentSyncState.SYNCED,
                pbId = "pb-attachment",
                isSynced = true,
            )
        )
        database.noteDao().insert(testNote(id = "note-replace", pbId = "pb-note", isSynced = true))
        database.countdownDao().insert(
            testCountdown(id = "countdown-replace", pbId = "pb-countdown", isSynced = true),
        )
        val binding = CacheBinding(
            canonicalEndpoint = "https://tasks.example.com:443",
            serverInstanceId = "server",
            accountId = "account-a",
            capabilityVersion = 2,
            boundaryEpoch = 8,
        )
        val transition = AccountTransition(
            sourceAccountId = LOCAL_CACHE_OWNER_ID,
            destinationAccountId = binding.accountId,
            canonicalEndpoint = binding.canonicalEndpoint,
            serverInstanceId = binding.serverInstanceId,
            capabilityVersion = binding.capabilityVersion,
            boundaryEpoch = binding.boundaryEpoch,
            phase = AccountTransitionPhase.EXACT_SEED_PENDING,
            purpose = AccountTransitionPurpose.LOCAL_AUTHORITATIVE_REPLACEMENT,
        )
        val stateStore = RoomAccountStateStore(database)

        ServerMigrationCoordinator(database, stateStore).resetForAuthoritativeSeed(binding, transition)

        val history = database.taskCompletionDao().getAllTaskCompletionsOnce().single()
        assertEquals("Finished", history.title)
        assertNull(history.pbId)
        assertFalse(history.isSynced)
        assertEquals("task-replace", database.taskDao().getAllTasksOnce().single().id)
        assertNull(database.taskDao().getAllTasksOnce().single().pbId)
        assertFalse(database.taskDao().getAllTasksOnce().single().isSynced)
        assertNull(database.categoryDao().getAllCategoriesOnce().single().pbId)
        assertNull(database.tagDao().getAllTagsOnce().single().pbId)
        assertNull(database.tagDao().getAllTaskTagsOnce().single().pbId)
        assertNull(database.noteDao().getAllNotesOnce().single().pbId)
        assertNull(database.countdownDao().getAllCountdownsOnce().single().pbId)
        val attachment = database.attachmentDao().getAllOnce().single()
        assertEquals("/local/original.jpg", attachment.localPath)
        assertEquals("/local/original-thumb.jpg", attachment.thumbnailPath)
        assertNull(attachment.pbId)
        assertNull(attachment.remoteFileName)
        assertFalse(attachment.isSynced)
        assertEquals(AttachmentSyncState.LOCAL_ONLY, attachment.syncState)
        assertEquals(
            SyncMode.AUTHORITATIVE_REPLACE_PENDING.name,
            database.appSettingsDao().getValue(SyncSettingsKeys.MODE),
        )
        assertEquals(binding, stateStore.readCacheBinding())
        assertEquals(transition, stateStore.readTransition())
    }

    @Test
    fun clearLocalDataFailureLeavesPocketBaseDisconnected() = runTest {
        val provider = PocketBaseClientProvider().apply { configure("http://localhost:8090") }
        val service = SyncService(provider, emptyList(), accountMutationGate = mutationGate)
        val trigger = TriggerSyncAction(provider, service)
        val failingStorage = object : AttachmentFileStorage by FakeAttachmentFileStorage() {
            override suspend fun clearAll() {
                error("storage cleanup failed")
            }
        }

        assertFailsWith<IllegalStateException> {
            clearLocalData(failingStorage, service, trigger)
        }

        assertFalse(provider.isConfigured)
    }

    @Test
    fun repositoryWriteAfterResetDoesNotReconnectPocketBase() = runTest {
        val provider = PocketBaseClientProvider().apply { configure("http://localhost:8090") }
        val service = SyncService(provider, emptyList(), accountMutationGate = mutationGate)
        val trigger = TriggerSyncAction(provider, service)
        clearLocalData(FakeAttachmentFileStorage(), service, trigger)
        val repository = TaskRepositoryImpl(database.taskDao(), trigger, database, mutationGate = mutationGate)

        repository.insert(testTask(id = "post-reset"))

        assertNotNull(database.taskDao().getTaskById("post-reset"))
        assertFalse(provider.isConfigured)
    }

    private fun Countdown.toLocalTimestamps(): Countdown = copy(
        targetDate = utcToLocal(targetDate),
        createdAt = utcToLocal(createdAt),
        updatedAt = utcToLocal(updatedAt),
    )


    @Test
    fun completionSnapshotsSurviveReopenRenameAndDeletion() = runTest {
        database.categoryDao().insert(testCategory(id = "work", name = "Work"))
        val repository = TaskRepositoryImpl(database.taskDao(), NoOpSyncTrigger, database, mutationGate = mutationGate)
        val coordinator = com.udnahc.opentasks.domain.action.task.TaskWriteCoordinator(repository)
        coordinator.create(testTask(id = "history", title = "Original title", categoryId = "work"))
        coordinator.write("history", com.udnahc.opentasks.domain.action.task.TaskWriteIntent.SetStatus(TaskStatus.DONE))
        coordinator.write("history", com.udnahc.opentasks.domain.action.task.TaskWriteIntent.SetStatus(TaskStatus.DONE))
        assertEquals(1, database.taskCompletionDao().getAllTaskCompletionsOnce().size)
        coordinator.write("history", com.udnahc.opentasks.domain.action.task.TaskWriteIntent.SetStatus(TaskStatus.TODO))
        repository.mutateExisting("history") { it.copy(title = "Renamed", categoryId = "other") }
        coordinator.write("history", com.udnahc.opentasks.domain.action.task.TaskWriteIntent.SetStatus(TaskStatus.DONE))
        coordinator.deleteGraph("history")
        val history = database.taskCompletionDao().getAllTaskCompletionsOnce()
        assertEquals(2, history.size)
        assertTrue(history.any { it.title == "Original title" && it.categoryName == "Work" })
        assertTrue(history.any { it.title == "Renamed" })
        assertTrue(history.all { !it.isDeleted && !it.isSynced })
        assertNull(repository.getTaskById("history"))
    }

    @Test
    fun recurringCompletionKeepsEachOccurrenceAndIgnoresStaleDelivery() = runTest {
        val repository = TaskRepositoryImpl(database.taskDao(), NoOpSyncTrigger, database, mutationGate = mutationGate)
        val coordinator = com.udnahc.opentasks.domain.action.task.TaskWriteCoordinator(repository)
        val first = com.udnahc.opentasks.data.extensions.startOfDayLocalMillis(2026, 10, 2)
        coordinator.create(testTask(id = "repeat", deadline = first,
            recurrenceType = com.udnahc.opentasks.data.model.RecurrenceType.DAILY, recurrenceInterval = 1))
        coordinator.write("repeat", com.udnahc.opentasks.domain.action.task.TaskWriteIntent.CompleteOccurrence(first))
        coordinator.write("repeat", com.udnahc.opentasks.domain.action.task.TaskWriteIntent.CompleteOccurrence(first))
        val second = assertNotNull(repository.getTaskById("repeat")?.deadline)
        coordinator.write("repeat", com.udnahc.opentasks.domain.action.task.TaskWriteIntent.NotificationMarkDone(second))
        val history = database.taskCompletionDao().getAllTaskCompletionsOnce()
        assertEquals(setOf(localToUtc(first), localToUtc(second)), history.map { it.occurrenceAt }.toSet())
        assertEquals(2, history.size)
        assertEquals(TaskStatus.TODO, repository.getTaskById("repeat")?.status)
    }

    @Test
    fun completionFailureRollsBackTheTaskWrite() = runTest {
        val repository = TaskRepositoryImpl(database.taskDao(), NoOpSyncTrigger, database, mutationGate = mutationGate)
        repository.insert(testTask(id = "atomic"))
        assertFailsWith<IllegalStateException> {
            repository.mutateExisting("atomic", completion = { _, _ -> error("history failure") }) { it.copy(status = TaskStatus.DONE) }
        }
        assertEquals(TaskStatus.TODO, repository.getTaskById("atomic")?.status)
        assertTrue(database.taskCompletionDao().getAllTaskCompletionsOnce().isEmpty())
    }

    @Test
    fun linkedTaskRequiresLiveNoteAtCreationAndKeepsLinkAfterEditsAndNoteDeletion() = runTest {
        val repository = TaskRepositoryImpl(database.taskDao(), NoOpSyncTrigger, database, mutationGate = mutationGate)
        assertFailsWith<IllegalArgumentException> { repository.insert(testTask(id = "missing").copy(sourceNoteId = "note")) }
        database.noteDao().insert(testNote(id = "note"))
        repository.insert(testTask(id = "linked").copy(sourceNoteId = "note"))
        val coordinator = com.udnahc.opentasks.domain.action.task.TaskWriteCoordinator(repository)
        coordinator.write("linked", com.udnahc.opentasks.domain.action.task.TaskWriteIntent.SetPriority(com.udnahc.opentasks.data.model.TaskPriority.MEDIUM))
        database.noteDao().update(testNote(id = "note").copy(isDeleted = true))
        assertEquals("note", repository.getTaskById("linked")?.sourceNoteId)
    }

    @Test
    fun migrationFifteenToSixteenKeepsKnownCompletionsAndAddsNoteLink() {
        val file = File.createTempFile("opentasks-migration-15-16", ".db")
        val connection = BundledSQLiteDriver().open(file.absolutePath)
        try {
            connection.execSQL("CREATE TABLE tasks (id TEXT PRIMARY KEY, title TEXT, categoryId TEXT, status TEXT, completedAt INTEGER, isDeleted INTEGER)")
            connection.execSQL("CREATE TABLE categories (id TEXT PRIMARY KEY, name TEXT)")
            connection.execSQL("INSERT INTO categories VALUES ('work', 'Work')")
            connection.execSQL("INSERT INTO tasks VALUES ('done', 'Known', 'work', 'DONE', 1234, 0), ('unknown', 'Unknown', 'work', 'DONE', NULL, 0), ('open', 'Open', 'work', 'TODO', NULL, 0)")
            MIGRATION_15_16.migrate(connection)
            connection.prepare("SELECT id, categoryName, completedAt FROM task_completions").use { query ->
                assertTrue(query.step())
                assertEquals("legacy:done", query.getText(0))
                assertEquals("Work", query.getText(1))
                assertEquals(1234L, query.getLong(2))
                assertFalse(query.step())
            }
            connection.prepare("SELECT sourceNoteId FROM tasks WHERE id = 'done'").use { query ->
                assertTrue(query.step())
                assertTrue(query.isNull(0))
            }
        } finally { connection.close(); file.delete() }
    }

    private suspend fun clearLocalData(
        storage: AttachmentFileStorage,
        service: SyncService,
        trigger: TriggerSyncAction,
    ) {
        val stateStore = RoomAccountStateStore(database)
        val resetter = AccountCacheResetter(
            database = database,
            attachmentFileStorage = storage,
            syncService = service,
            mutationGate = mutationGate,
            stateStore = stateStore,
            cancelPendingSync = trigger::cancelPendingSync,
        )
        val filesPending = AccountTransition(
            sourceAccountId = LOCAL_CACHE_OWNER_ID,
            destinationAccountId = "",
            canonicalEndpoint = "",
            serverInstanceId = "",
            capabilityVersion = 0,
            boundaryEpoch = 1L,
            phase = AccountTransitionPhase.FILES_PENDING,
            purpose = AccountTransitionPurpose.LOCAL_CLEAR,
        )
        resetter.replaceCacheWithinMutation(
            binding = null,
            transition = filesPending,
            clearInstallationSettings = true,
        )
        resetter.clearAttachmentFilesWithinMutation()
        stateStore.clearTransition()
    }

    @Test
    fun attachmentPushRetainsNeverSyncedTombstoneWhenRemoteAbsenceCannotBeProven() = runTest {
        database.attachmentDao().insert(
            testAttachment(
                id = "deleted-local-only",
                ownerId = "missing-parent",
                isDeleted = true,
                isSynced = false,
                syncState = AttachmentSyncState.LOCAL_ONLY,
                pbId = null,
            )
        )
        val adapter = AttachmentSyncAdapter(
            dao = database.attachmentDao(),
            taskDao = database.taskDao(),
            fileStorage = FakeAttachmentFileStorage(),
        )

        assertFailsWith<SyncAdapterException> {
            adapter.pushAll(PocketBaseClientProvider().createClient("http://localhost:8090"))
        }

        assertNotNull(database.attachmentDao().findByIdAnyState("deleted-local-only"))
    }

    @Test
    fun attachmentPushSkipsRemoteOriginDownloadAndBlockedRows() = runTest {
        database.attachmentDao().insert(
            testAttachment(
                id = "blocked",
                syncState = AttachmentSyncState.BLOCKED,
                lastSyncError = "blocked_policy",
                isSynced = false,
                pbId = "pb-blocked",
            )
        )
        database.attachmentDao().insert(
            testAttachment(
                id = "needs-download",
                syncState = AttachmentSyncState.NEEDS_DOWNLOAD,
                isSynced = false,
                pbId = "pb-needs-download",
            )
        )
        database.attachmentDao().insert(
            testAttachment(
                id = "download-failed",
                syncState = AttachmentSyncState.FAILED,
                lastSyncError = "download_failed",
                isSynced = false,
                pbId = "pb-download-failed",
            )
        )
        database.attachmentDao().insert(
            testAttachment(
                id = "download-http-failed",
                syncState = AttachmentSyncState.FAILED,
                lastSyncError = "download_http_4xx",
                isSynced = false,
                pbId = "pb-download-http-failed",
            )
        )
        val adapter = AttachmentSyncAdapter(
            dao = database.attachmentDao(),
            taskDao = database.taskDao(),
            fileStorage = FakeAttachmentFileStorage(),
        )

        adapter.pushAll(PocketBaseClientProvider().createClient("http://localhost:8090"))

        val blocked = database.attachmentDao().findByIdAnyState("blocked")
        val needsDownload = database.attachmentDao().findByIdAnyState("needs-download")
        val downloadFailed = database.attachmentDao().findByIdAnyState("download-failed")
        val downloadHttpFailed = database.attachmentDao().findByIdAnyState("download-http-failed")
        assertEquals(AttachmentSyncState.BLOCKED, blocked?.syncState)
        assertEquals("blocked_policy", blocked?.lastSyncError)
        assertEquals(AttachmentSyncState.NEEDS_DOWNLOAD, needsDownload?.syncState)
        assertNull(needsDownload?.lastSyncError)
        assertEquals(AttachmentSyncState.FAILED, downloadFailed?.syncState)
        assertEquals("download_failed", downloadFailed?.lastSyncError)
        assertEquals(AttachmentSyncState.FAILED, downloadHttpFailed?.syncState)
        assertEquals("download_http_4xx", downloadHttpFailed?.lastSyncError)
    }

    @Test
    fun attachmentPushMarksLocalOriginMissingFileFailed() = runTest {
        database.taskDao().insert(testTask(id = "task-1", pbId = "pb-task", isSynced = true))
        database.attachmentDao().insert(
            testAttachment(
                id = "missing-local-file",
                ownerId = "task-1",
                localPath = "/tmp/missing-local-file.jpg",
                syncState = AttachmentSyncState.LOCAL_ONLY,
                isSynced = false,
                pbId = null,
            )
        )
        val adapter = AttachmentSyncAdapter(
            dao = database.attachmentDao(),
            taskDao = database.taskDao(),
            fileStorage = FakeAttachmentFileStorage(),
        )

        val failure = assertFailsWith<SyncAdapterException> {
            adapter.pushAll(PocketBaseClientProvider().createClient("http://localhost:8090"))
        }
        assertIs<AttachmentLocalFileMissingException>(failure.cause)

        val attachment = assertNotNull(database.attachmentDao().findByIdAnyState("missing-local-file"))
        assertEquals(AttachmentSyncState.FAILED, attachment.syncState)
        assertEquals("local_file_missing", attachment.lastSyncError)
        assertFalse(attachment.isSynced)
        assertFalse(attachment.isDeleted)
        assertNull(attachment.pbId)
    }

    @Test
    fun attachmentRemoteDecodeFailureIsBlocked() = runTest {
        val adapter = AttachmentSyncAdapter(
            dao = database.attachmentDao(),
            taskDao = database.taskDao(),
            fileStorage = FakeAttachmentFileStorage(),
        )
        val incoming = testAttachment(
            id = "remote-corrupt-image",
            syncState = AttachmentSyncState.NEEDS_DOWNLOAD,
            isSynced = false,
            pbId = "pb-remote-corrupt-image",
        )

        adapter.upsertRemoteDownloadFailure(incoming, AttachmentImageDecodeException())

        val attachment = assertNotNull(database.attachmentDao().findByIdAnyState(incoming.id))
        assertEquals(AttachmentSyncState.BLOCKED, attachment.syncState)
        assertEquals("blocked_decode_failed", attachment.lastSyncError)
        assertFalse(attachment.isSynced)
    }

    @Test
    fun attachmentRemoteHttpFailureIsRetryableFailed() = runTest {
        val adapter = AttachmentSyncAdapter(
            dao = database.attachmentDao(),
            taskDao = database.taskDao(),
            fileStorage = FakeAttachmentFileStorage(),
        )
        val incoming = testAttachment(
            id = "remote-http-failure",
            syncState = AttachmentSyncState.NEEDS_DOWNLOAD,
            isSynced = false,
            pbId = "pb-remote-http-failure",
        )

        adapter.upsertRemoteDownloadFailure(incoming, AttachmentFileDownloadException(404))

        val attachment = assertNotNull(database.attachmentDao().findByIdAnyState(incoming.id))
        assertEquals(AttachmentSyncState.FAILED, attachment.syncState)
        assertEquals("download_http_4xx", attachment.lastSyncError)
        assertFalse(attachment.isSynced)
    }

    @Test
    fun attachmentPullDoesNotTreatDeletedLocalRowsAsMissingActiveFiles() = runTest {
        val adapter = AttachmentSyncAdapter(
            dao = database.attachmentDao(),
            taskDao = database.taskDao(),
            fileStorage = FakeAttachmentFileStorage(),
        )
        val localTombstone = testAttachment(
            id = "deleted-local",
            localPath = "/tmp/deleted-local.jpg",
            isDeleted = true,
            updatedAt = 200L,
        )
        val olderRemoteActive = AttachmentRecord(
            localId = localTombstone.id,
            file = "remote.jpg",
            isDeleted = false,
            updatedAtUtc = 100L,
        )

        assertTrue(adapter.shouldSkipIncomingRecord(olderRemoteActive, localTombstone))
    }

    @Test
    fun attachmentRemoteTombstoneDeletesExistingLocalFilesBeforeUpsert() = runTest {
        val local = testAttachment(
            id = "remote-deleted",
            localPath = "/tmp/remote-deleted.jpg",
            thumbnailPath = "/tmp/remote-deleted-thumb.jpg",
            syncState = AttachmentSyncState.SYNCED,
            isSynced = true,
            pbId = "pb-remote-deleted",
        )
        database.attachmentDao().insert(local)
        val storage = FakeAttachmentFileStorage().apply {
            addFile(local.localPath)
            addFile(local.thumbnailPath)
        }
        val adapter = AttachmentSyncAdapter(
            dao = database.attachmentDao(),
            taskDao = database.taskDao(),
            fileStorage = storage,
        )
        val remoteTombstone = AttachmentRecord(
            localId = local.id,
            isDeleted = true,
            updatedAtUtc = local.updatedAt + 100L,
        )

        adapter.upsertRemoteTombstone(remoteTombstone.toAttachment(), local)

        val stored = assertNotNull(database.attachmentDao().findByIdAnyState(local.id))
        assertFalse(storage.exists(local.localPath))
        assertFalse(storage.exists(local.thumbnailPath))
        assertTrue(stored.isDeleted)
        assertEquals(AttachmentSyncState.SYNCED, stored.syncState)
    }

    @Test
    fun attachmentMissingRowRecoveryMarksSyncedActiveRowsUnsynced() = runTest {
        database.attachmentDao().insert(
            testAttachment(
                id = "local-missing-remotely",
                isSynced = true,
                syncState = AttachmentSyncState.SYNCED,
                pbId = "pb-local",
            )
        )
        val adapter = AttachmentSyncAdapter(
            dao = database.attachmentDao(),
            taskDao = database.taskDao(),
            fileStorage = FakeAttachmentFileStorage(),
        )
        val provider = PocketBaseClientProvider()
        val client = provider.activate(
            CacheBinding(
                canonicalEndpoint = "http://localhost:8090",
                serverInstanceId = "server",
                accountId = "account-a",
                capabilityVersion = 2,
                boundaryEpoch = 1L,
            ),
            "token",
        )

        adapter.recoverMissingRemoteRows(
            remoteRecords = listOf(AttachmentRecord(localId = "other", createdAtUtc = 1L, updatedAtUtc = 1L)),
            localSnapshot = database.attachmentDao().getAllOnce(),
            pass = SyncPassContextFactory(database).create(client),
        )

        val attachment = assertNotNull(database.attachmentDao().findByIdAnyState("local-missing-remotely"))
        assertFalse(attachment.isSynced)
        assertEquals(AttachmentSyncState.LOCAL_ONLY, attachment.syncState)
        assertEquals("pb-local", attachment.pbId)
    }

    @Test
    fun attachmentMissingRowsUseOneWriterTransactionAndRollbackTogetherWhenSecondMutationFails() = runTest {
        database.attachmentDao().insert(
            testAttachment(
                id = "missing-a",
                isSynced = true,
                syncState = AttachmentSyncState.SYNCED,
                pbId = "pb-a",
            ),
        )
        database.attachmentDao().insert(
            testAttachment(
                id = "missing-b",
                isSynced = true,
                syncState = AttachmentSyncState.SYNCED,
                pbId = "pb-b",
            ),
        )
        database.useWriterConnection { connection ->
            connection.usePrepared(
                """
                CREATE TRIGGER fail_second_attachment_missing_recovery
                BEFORE UPDATE OF isSynced ON attachments
                WHEN NEW.id = 'missing-b'
                BEGIN
                    SELECT RAISE(ABORT, 'second recovery failed');
                END
                """.trimIndent(),
            ) { statement ->
                statement.step()
            }
        }
        var writerTransactionCalls = 0
        val pass = SyncPassContext(
            client = PocketBaseClientProvider().createClient("http://localhost:8090"),
            gateway = null,
            writerTransactionRunner = SyncWriterTransactionRunner { block ->
                writerTransactionCalls += 1
                database.useWriterConnection { connection ->
                    connection.immediateTransaction { block() }
                }
            },
        )
        val adapter = AttachmentSyncAdapter(
            dao = database.attachmentDao(),
            taskDao = database.taskDao(),
            fileStorage = FakeAttachmentFileStorage(),
        )

        assertFailsWith<Exception> {
            adapter.recoverMissingRemoteRows(
                remoteRecords = listOf(AttachmentRecord(localId = "remote", createdAtUtc = 1L, updatedAtUtc = 1L)),
                localSnapshot = database.attachmentDao().getAllOnce(),
                pass = pass,
            )
        }

        assertEquals(1, writerTransactionCalls)
        assertTrue(database.attachmentDao().findByIdAnyState("missing-a")?.isSynced == true)
        assertTrue(database.attachmentDao().findByIdAnyState("missing-b")?.isSynced == true)
    }

    @Test
    fun attachmentMissingRowRecoveryTreatsEmptyRemotePullAsDegraded() = runTest {
        database.attachmentDao().insert(
            testAttachment(
                id = "local-synced",
                isSynced = true,
                syncState = AttachmentSyncState.SYNCED,
                pbId = "pb-local",
            )
        )
        val adapter = AttachmentSyncAdapter(
            dao = database.attachmentDao(),
            taskDao = database.taskDao(),
            fileStorage = FakeAttachmentFileStorage(),
        )

        assertFailsWith<SyncDegradedException> {
            adapter.recoverMissingRemoteRows(
                remoteRecords = emptyList(),
                localSnapshot = database.attachmentDao().getAllOnce(),
            )
        }

        assertTrue(database.attachmentDao().findByIdAnyState("local-synced")?.isSynced == true)
    }
}
