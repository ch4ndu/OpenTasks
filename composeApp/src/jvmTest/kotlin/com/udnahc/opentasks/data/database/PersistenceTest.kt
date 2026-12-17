package com.udnahc.opentasks.data.database

import com.udnahc.opentasks.data.sync.testSyncService
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.useWriterConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import app.cash.turbine.test
import com.udnahc.opentasks.data.attachment.AttachmentFileStorage
import com.udnahc.opentasks.data.auth.MutexAccountMutationGate
import com.udnahc.opentasks.data.auth.AccountCacheResetter
import com.udnahc.opentasks.data.auth.AccountTransition
import com.udnahc.opentasks.data.auth.AccountTransitionPhase
import com.udnahc.opentasks.data.auth.AccountTransitionPurpose
import com.udnahc.opentasks.data.auth.LOCAL_CACHE_OWNER_ID
import com.udnahc.opentasks.data.extensions.MILLIS_PER_DAY
import com.udnahc.opentasks.data.extensions.computeLocalMillis
import com.udnahc.opentasks.data.extensions.dayKey
import com.udnahc.opentasks.data.extensions.localNow
import com.udnahc.opentasks.data.extensions.localToUtc
import com.udnahc.opentasks.data.extensions.utcToLocal
import com.udnahc.opentasks.data.model.AttachmentSyncState
import com.udnahc.opentasks.data.model.AppSettings
import com.udnahc.opentasks.data.model.ATTACHMENT_OWNER_TASK
import com.udnahc.opentasks.data.model.CalendarTaskSpan
import com.udnahc.opentasks.data.model.Countdown
import com.udnahc.opentasks.data.model.LinkedTaskRow
import com.udnahc.opentasks.data.model.NoteTaskLink
import com.udnahc.opentasks.data.model.RecurrenceType
import com.udnahc.opentasks.data.model.TaskCompletion
import com.udnahc.opentasks.data.model.TaskListFilter
import com.udnahc.opentasks.data.model.TaskPriority
import com.udnahc.opentasks.data.model.TaskStatus
import com.udnahc.opentasks.data.repository.AttachmentRepository
import com.udnahc.opentasks.data.repository.AttachmentRepositoryImpl
import com.udnahc.opentasks.data.repository.AppSettingsRepositoryImpl
import com.udnahc.opentasks.data.repository.CategoryRepositoryImpl
import com.udnahc.opentasks.data.repository.CountdownRepositoryImpl
import com.udnahc.opentasks.data.repository.NoteRepositoryImpl
import com.udnahc.opentasks.data.repository.PostCommitWarningPhase
import com.udnahc.opentasks.data.repository.TagRepositoryImpl
import com.udnahc.opentasks.data.repository.TaskRepositoryImpl
import com.udnahc.opentasks.data.repository.withUtcTimestamps
import com.udnahc.opentasks.data.sync.SyncTrigger
import com.udnahc.opentasks.data.settings.RoomAccountStateStore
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
import com.udnahc.opentasks.domain.time.LocalDaySignal
import com.udnahc.opentasks.domain.usecase.attachment.ObserveTaskImageSummariesUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveActiveTaskIdsUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveAllTasksUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveLinkedTasksUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveNoteTaskLinksUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveShortlistUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveTaskByIdUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveTaskOverviewCountsUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveTasksByDayUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveTasksByPriorityUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveTasksForFilterUseCase
import com.udnahc.opentasks.domain.usecase.task.TaskReminderEligibilityUseCase
import com.udnahc.opentasks.ui.screens.tapTaskFormDone
import com.udnahc.opentasks.ui.screens.toTaskFormData
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertIs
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
            val categories = CategoryRepositoryImpl(database.categoryDao(), NoOpSyncTrigger, mutationGate = mutationGate, database = database)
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

            val tags = TagRepositoryImpl(database.tagDao(), NoOpSyncTrigger, mutationGate = mutationGate, database = database)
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
        val tags = TagRepositoryImpl(database.tagDao(), NoOpSyncTrigger, mutationGate = mutationGate, database = database)
        val categories = CategoryRepositoryImpl(database.categoryDao(), NoOpSyncTrigger, mutationGate = mutationGate, database = database)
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
    fun overviewAndDisplayRowsKeepFilterBoundariesOrderAndOnlyRequestedFields() = runTest {
        val dao = database.taskDao()
        val repository = TaskRepositoryImpl(dao, NoOpSyncTrigger, database, mutationGate = mutationGate)
        val signal = LocalDaySignal(currentDate = { LocalDate(2026, 5, 4) })
        val today = computeLocalMillis(2026, 5, 4, hour = 0)
        val category = TaskListFilter.Category("work")
        val overdue = testTask(
            id = "overdue", categoryId = category.id, deadline = today - 1, priority = TaskPriority.HIGH,
            isStarred = true, recurrenceType = RecurrenceType.DAILY, isSynced = true, pbId = "remote",
            updatedAt = today,
        ).copy(isShortlisted = true)
        val done = testTask(
            id = "completed", categoryId = category.id, status = TaskStatus.DONE, priority = TaskPriority.HIGH,
            deadline = today + MILLIS_PER_DAY, isStarred = true, updatedAt = today + 4,
        ).copy(completedAt = today)
        val due = testTask(id = "today", categoryId = category.id, deadline = today, updatedAt = today + 3)
        val later = testTask(id = "next-week", categoryId = category.id, deadline = today + 7 * MILLIS_PER_DAY, updatedAt = today + 2)
        val undated = testTask(id = "undated", categoryId = category.id, updatedAt = today + 1)
        val deleted = overdue.copy(id = "deleted", isDeleted = true)
        for (task in listOf(overdue, done, deleted, undated, due, later)) dao.insert(task.withUtcTimestamps())

        val full = repository.getAllTasks().first()
        assertEquals(listOf(done, due, later, undated, overdue), full)
        val counts = ObserveTaskOverviewCountsUseCase(repository, signal)().first()
        assertEquals(
            mapOf(
                category to 4, TaskListFilter.Today to 2, TaskListFilter.Overdue to 1,
                TaskListFilter.Starred to 1, TaskListFilter.HighPriority to 1, TaskListFilter.NoDate to 1,
                TaskListFilter.Shortlist to 1, TaskListFilter.DueThisWeek to 1,
            ),
            counts,
        )
        val filtered = ObserveTasksForFilterUseCase(repository, signal)
        val list = full.map { it.copy(pbId = null, isSynced = false) }
        val shortlist = ObserveShortlistUseCase(repository, signal)().first()
        assertEquals(listOf(overdue.copy(content = "", isStarred = false, pbId = null, isSynced = false)), shortlist.shortlisted)
        assertEquals(listOf(due, later, undated).map { it.copy(content = "") }, shortlist.candidates)
        assertEquals(1, shortlist.dueOutsideCount)
        assertEquals(setOf(overdue.id), shortlist.overdueIds)
        assertEquals(list, filtered.displayRows(category, includeContent = true).first())
        val board = list.map { it.copy(content = "") }
        assertEquals(board, ObserveAllTasksUseCase(repository).displayRows().first())
        assertEquals(
            board.filter { it.id in setOf(done.id, due.id, overdue.id) },
            filtered.displayRows(TaskListFilter.Today, includeContent = false).first(),
        )
        val matrix = ObserveTasksByPriorityUseCase(repository)
        val groups = matrix().first()
        assertEquals(listOf(overdue, done), groups[TaskPriority.HIGH])
        assertEquals(groups, matrix.displayRows(includeContent = true).first())
        assertEquals(listOf(overdue, done), matrix.quadrantRows(TaskPriority.HIGH, includeContent = true).first())
        assertEquals(
            groups.mapValues { (_, tasks) -> tasks.map { it.copy(content = "") } },
            matrix.displayRows(includeContent = false).first(),
        )
    }

    @Test
    fun weekReadKeepsNewLocalMidnightAfterZoneChangeOnSameSubscription() = runTest {
        val previousZone = java.util.TimeZone.getDefault()
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("GMT-12:00"))
            val dao = database.taskDao()
            val repository = TaskRepositoryImpl(dao, NoOpSyncTrigger, database, mutationGate = mutationGate)
            val day = LocalDaySignal(currentDate = { LocalDate(2026, 5, 4) })
            val filtered = ObserveTasksForFilterUseCase(repository, day)
            val late = testTask(id = "late", deadline = computeLocalMillis(2026, 5, 10, 23, 30))
            dao.insert(late.withUtcTimestamps())

            filtered.displayRows(TaskListFilter.DueThisWeek, includeContent = true).test {
                assertEquals(listOf(late), awaitItem())
                // The new midnight is 26 hours earlier. The previously visible deadline moves past week end.
                java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("GMT+14:00"))
                val early = testTask(id = "early", deadline = computeLocalMillis(2026, 5, 4, 0, 30))
                dao.insert(early.withUtcTimestamps())
                assertEquals(listOf(early), awaitItem())
                cancelAndIgnoreRemainingEvents()
            }
        } finally {
            java.util.TimeZone.setDefault(previousZone)
        }
    }

    @Test
    fun filteredRowsMatchLocalPredicatesAcrossDstAndUnknownStoredEnums() = runTest {
        val previousZone = java.util.TimeZone.getDefault()
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/Chicago"))
            val dao = database.taskDao()
            val repository = TaskRepositoryImpl(dao, NoOpSyncTrigger, database, mutationGate = mutationGate)
            val category = TaskListFilter.Category("work")
            val filters = listOf(
                category, TaskListFilter.Starred, TaskListFilter.Shortlist, TaskListFilter.HighPriority,
                TaskListFilter.NoDate, TaskListFilter.Today, TaskListFilter.Overdue, TaskListFilter.DueThisWeek,
            )
            for (date in listOf(LocalDate(2026, 3, 8), LocalDate(2026, 11, 1))) {
                dao.deleteAll()
                val start = computeLocalMillis(date.year, date.monthNumber, date.dayOfMonth, hour = 0)
                val tomorrow = start + MILLIS_PER_DAY
                val weekEnd = start + 7 * MILLIS_PER_DAY
                val work = testTask(categoryId = category.id, priority = TaskPriority.HIGH, isStarred = true)
                val done = work.copy(status = TaskStatus.DONE, deadline = null)
                val tasks = listOf(
                    work.copy(id = "overdue", deadline = start - 1, isShortlisted = true),
                    work.copy(id = "unknown", deadline = start),
                    work.copy(id = "late", deadline = tomorrow - 1, status = TaskStatus.IN_PROGRESS),
                    work.copy(id = "tomorrow", deadline = tomorrow),
                    work.copy(id = "week", deadline = weekEnd - 1),
                    work.copy(id = "next-week", deadline = weekEnd),
                    testTask(id = "distant", deadline = weekEnd + 3 * MILLIS_PER_DAY),
                    testTask(id = "undated"),
                    done.copy(id = "before", completedAt = start - 1),
                    done.copy(id = "today", completedAt = start),
                    done.copy(id = "after", completedAt = tomorrow),
                    done.copy(id = "missing", deadline = start),
                    work.copy(id = "deleted", deadline = start, isDeleted = true),
                )
                for (task in tasks) dao.insert(task.withUtcTimestamps())
                database.useWriterConnection { connection ->
                    connection.usePrepared("UPDATE tasks SET status = 'future', priority = 'future' WHERE id = 'unknown'") {
                        it.step()
                    }
                }
                val filtered = ObserveTasksForFilterUseCase(repository, LocalDaySignal(currentDate = { date }))
                for (filter in filters) {
                    val expected = filtered(filter).first()
                    assertEquals(expected, filtered.displayRows(filter, includeContent = true).first(), "$date $filter")
                    val candidates = repository.observeFilterCandidates(filter, date, includeContent = false).first()
                    assertTrue(candidates.all { it.content.isEmpty() && it.id != "distant" }, "$date $filter")
                    val ids = candidates.map { it.id }
                    when (filter) {
                        TaskListFilter.Today -> assertTrue("before" in ids && "after" in ids && "tomorrow" in ids)
                        TaskListFilter.Overdue -> assertTrue("late" in ids)
                        TaskListFilter.DueThisWeek -> assertTrue("overdue" in ids && "next-week" in ids)
                        else -> assertEquals(expected.map { it.id }, ids, "$date $filter")
                    }
                }
                val none = ObserveTasksByPriorityUseCase(repository).quadrantRows(TaskPriority.NONE, false).first()
                assertEquals(setOf("unknown", "distant", "undated"), none.map { it.id }.toSet())
                assertEquals(TaskStatus.TODO, none.single { it.id == "unknown" }.status)
                assertTrue(none.all { it.content.isEmpty() })
            }
        } finally {
            java.util.TimeZone.setDefault(previousZone)
        }
    }

    @Test
    fun calendarRowsKeepOriginalOccurrencesCompletedSpansAndStartDayGrouping() = runTest {
        val dao = database.taskDao()
        val repository = TaskRepositoryImpl(dao, NoOpSyncTrigger, database, mutationGate = mutationGate)
        val start = computeLocalMillis(2026, 5, 4, 23, 30)
        val event = testTask(
            id = "overnight", deadline = start, endDeadline = start + MILLIS_PER_DAY,
            recurrenceType = RecurrenceType.WEEKLY, categoryId = "work", priority = TaskPriority.HIGH,
            isSynced = true, pbId = "remote", updatedAt = start,
        ).copy(notifyBeforeValue = 15)
        val done = testTask(
            id = "done", deadline = start - 1, isAllDay = true, status = TaskStatus.DONE, updatedAt = start + 1,
        )
        for (task in listOf(event, done, event.copy(id = "deleted", isDeleted = true), testTask(id = "undated"))) {
            dao.insert(task.withUtcTimestamps())
        }
        val calendar = ObserveTasksByDayUseCase(repository)
        val expected = calendar().first().mapValues { (_, tasks) -> tasks.map { it.copy(content = "", createdAt = 0L) } }
        assertEquals(setOf(dayKey(start)), expected.keys)
        assertEquals(listOf("done", "overnight"), expected.getValue(dayKey(start)).map { it.id })
        assertEquals(expected, calendar.displayRows().first())
        assertEquals(
            listOf(CalendarTaskSpan(start - 1, null), CalendarTaskSpan(start, event.endDeadline)),
            calendar.occupancy().first().sortedBy { it.deadline },
        )
    }

    @Test
    fun activeIdsAndNoteLinksKeepCompletedRowsAndExcludeTombstones() = runTest {
        val dao = database.taskDao()
        val repository = TaskRepositoryImpl(dao, NoOpSyncTrigger, database, mutationGate = mutationGate)
        val start = computeLocalMillis(2026, 5, 4)
        val open = testTask(
            id = "open", deadline = start, recurrenceType = RecurrenceType.DAILY, updatedAt = start,
            status = TaskStatus.IN_PROGRESS, categoryId = "work",
        ).copy(sourceNoteId = "mixed")
        val done = testTask(id = "done", status = TaskStatus.DONE, updatedAt = start + 1).copy(sourceNoteId = "mixed")
        val closed = done.copy(id = "closed", sourceNoteId = "finished")
        val deleted = open.copy(id = "deleted", sourceNoteId = "finished", isDeleted = true)
        for (task in listOf(open, done, closed, deleted, testTask(id = "unlinked"))) dao.insert(task.withUtcTimestamps())

        val links = ObserveNoteTaskLinksUseCase(repository)
        assertEquals(
            listOf(NoteTaskLink("finished", 1, false), NoteTaskLink("mixed", 2, true)),
            links().first().sortedBy { it.sourceNoteId },
        )
        val linked = ObserveLinkedTasksUseCase(repository)
        val expected = repository.getAllTasks().first().filter { it.sourceNoteId == "mixed" }.map {
            LinkedTaskRow(it.id, "mixed", it.title, it.categoryId, it.status, it.recurrenceType, it.deadline, it.updatedAt)
        }
        assertEquals(listOf("done", "open"), expected.map { it.id })
        assertEquals(expected, linked("mixed").first())
        assertEquals(emptyList(), linked("missing").first())
        ObserveActiveTaskIdsUseCase(repository)().test {
            assertEquals(setOf("open", "done", "closed", "unlinked"), awaitItem())
            dao.update(open.copy(title = "Renamed").withUtcTimestamps())
            dao.update(done.copy(isDeleted = true).withUtcTimestamps())
            assertEquals(setOf("open", "closed", "unlinked"), awaitItem())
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
            countdownDao = database.countdownDao(), database = database,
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
            countdownDao = database.countdownDao(), database = database,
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
            noteDao = database.noteDao(), database = database,
            syncTrigger = NoOpSyncTrigger,
            mutationGate = mutationGate,
        )
        val categoryRepository = CategoryRepositoryImpl(
            categoryDao = database.categoryDao(), database = database,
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
            countdownDao = database.countdownDao(), database = database,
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
        }, mutationGate = mutationGate, database = database)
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
            countdownDao = database.countdownDao(), database = database,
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
                countdownDao = database.countdownDao(), database = database,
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
            countdownDao = database.countdownDao(), database = database,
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
            countdownDao = database.countdownDao(), database = database,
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
        val repository = TagRepositoryImpl(database.tagDao(), NoOpSyncTrigger, mutationGate = mutationGate, database = database)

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
            categoryDao = database.categoryDao(), database = database,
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
        val dao = database.attachmentDao()
        dao.insert(testAttachment(id = "other", ownerId = "outside", syncState = AttachmentSyncState.BLOCKED))
        dao.insert(testAttachment(id = "file", ownerId = "task", kind = "file"))
        val initial = repository.observeTaskImageSummaries().first()
        val original = initial.single { it.ownerId == "task" }
        assertEquals(2, original.imageCount)
        assertEquals(AttachmentSyncState.FAILED, original.worstSyncState)
        dao.insert(testAttachment(id = "unrelated", ownerId = "outside"))
        val unrelated = repository.observeTaskImageSummaries().first()
        assertEquals(2, unrelated.single { it.ownerId == "outside" }.imageCount)
        dao.insert(testAttachment(id = "blocked", ownerId = "task", sortOrder = 3, syncState = AttachmentSyncState.BLOCKED))
        val changed = repository.observeTaskImageSummaries().first()

        // Replay each Room snapshot so invalidation coalescing cannot hide an unrelated emission.
        val snapshots = object : AttachmentRepository by repository {
            override fun observeTaskImageSummaries() = flowOf(initial, unrelated, changed)
        }
        val summaries = ObserveTaskImageSummariesUseCase(snapshots)
        val blocked = original.copy(imageCount = 3, worstSyncState = AttachmentSyncState.BLOCKED)
        assertEquals(
            listOf(mapOf("task" to original), mapOf("task" to blocked)),
            summaries(setOf("task", "missing")).toList(),
        )
        assertEquals(emptyMap(), summaries(emptySet()).toList().single())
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
        clearLocalData(storage)

        assertTrue(database.taskCompletionDao().getAllTaskCompletionsOnce().isEmpty())
        assertTrue(storage.clearAllCalled)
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
    fun clearLocalDataFailureRetainsTheFileCleanupMarker() = runTest {
        val failingStorage = object : AttachmentFileStorage by FakeAttachmentFileStorage() {
            override suspend fun clearAll() {
                error("storage cleanup failed")
            }
        }

        assertFailsWith<IllegalStateException> {
            clearLocalData(failingStorage)
        }

        assertEquals(AccountTransitionPhase.FILES_PENDING, RoomAccountStateStore(database).readTransition()?.phase)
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
    ) {
        val stateStore = RoomAccountStateStore(database)
        val resetter = AccountCacheResetter(
            database = database,
            attachmentFileStorage = storage,
            syncService = testSyncService({ null }),
            stateStore = stateStore,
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
        stateStore.writeTransition(filesPending.copy(phase = AccountTransitionPhase.PRE_RESET))
        resetter.replaceCacheWithinMutation(
            binding = null,
            transition = filesPending,
            clearInstallationSettings = true,
        )
        resetter.clearAttachmentFilesWithinMutation()
        stateStore.clearTransition()
    }

    @Test
    fun localOnlyCreatesNoCloudWorkAndRetainsAllTombstonesForAnExactImport() = runTest {
        val store = RoomAccountStateStore(database)
        store.writeCacheBinding(com.udnahc.opentasks.data.auth.CacheBinding(
            "", "", LOCAL_CACHE_OWNER_ID, 0, 1, com.udnahc.opentasks.data.auth.CacheMode.LOCAL_ONLY,
        ))
        val tasks = TaskRepositoryImpl(database.taskDao(), NoOpSyncTrigger, database, mutationGate = mutationGate)
        val task = testTask()
        val tag = testTag()
        tasks.insert(task)
        database.tagDao().insertTag(tag)
        database.tagDao().insertTaskTag(testTaskTag(taskId = task.id, tagId = tag.id))
        database.attachmentDao().insert(testAttachment(ownerId = task.id))
        tasks.deleteGraph(task.id)
        assertTrue(database.taskDao().getAllTasksOnce().single().isDeleted)
        assertTrue(database.tagDao().getAllTaskTagsOnce().single().isDeleted)
        assertTrue(database.attachmentDao().getAllOnce().single().isDeleted)
        assertEquals(0, database.syncStateDao().pendingCount(com.udnahc.opentasks.data.model.SyncOwner("project", "owner", 1)))
    }
}
