package com.udnahc.opentasks.data.sync

import com.udnahc.opentasks.data.model.CountdownType
import com.udnahc.opentasks.data.model.RecurrenceType
import com.udnahc.opentasks.data.model.TaskPriority
import com.udnahc.opentasks.data.model.TaskStatus
import com.udnahc.opentasks.data.sync.records.taskTagLocalId
import com.udnahc.opentasks.data.sync.records.toCategory
import com.udnahc.opentasks.data.sync.records.toCategoryRecord
import com.udnahc.opentasks.data.sync.records.toCountdown
import com.udnahc.opentasks.data.sync.records.toCountdownRecord
import com.udnahc.opentasks.data.sync.records.toNote
import com.udnahc.opentasks.data.sync.records.toNoteRecord
import com.udnahc.opentasks.data.sync.records.toTag
import com.udnahc.opentasks.data.sync.records.toTagRecord
import com.udnahc.opentasks.data.sync.records.toTask
import com.udnahc.opentasks.data.sync.records.toTaskRecord
import com.udnahc.opentasks.data.sync.records.TaskRecord
import com.udnahc.opentasks.data.sync.records.toTaskTag
import com.udnahc.opentasks.data.sync.records.toTaskTagRecord
import com.udnahc.opentasks.testutil.testCategory
import com.udnahc.opentasks.testutil.testCountdown
import com.udnahc.opentasks.testutil.testNote
import com.udnahc.opentasks.testutil.testTag
import com.udnahc.opentasks.testutil.testTask
import com.udnahc.opentasks.testutil.testTaskTag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

class SyncRecordMappingTest {
    @Test
    fun advanceFromIsAnExplicitUtcScalarOnlyForForwardRecurringAdvances() {
        val task = testTask(id = "daily", deadline = 200L, recurrenceType = RecurrenceType.DAILY)
        val serializer = TaskRecord.serializer()
        for (occurrence in listOf(50L, 300L)) {
            val event = "daily:$occurrence"
            val record = task.toTaskRecord(event, event, advanceFrom = 100L)
            val values = record.writeFields(serializer)
            assertEquals(JsonPrimitive(100L), values["advanceFrom"])
            val remote = FirebaseRecord(task.id, "time", 2, "operation", "time", values)
            assertEquals(record, remote.decode(serializer))
            assertFailsWith<IllegalArgumentException> { record.copy(advanceFrom = 200L) }
            assertFailsWith<IllegalArgumentException> { record.copy(advanceFrom = 201L) }
            assertFailsWith<IllegalArgumentException> { record.copy(completionId = null) }
            assertFailsWith<IllegalArgumentException> { record.copy(status = TaskStatus.DONE) }
            assertFailsWith<IllegalArgumentException> { record.copy(recurrenceType = RecurrenceType.NONE) }
        }
        for (record in listOf(
            task.toTaskRecord(), task.copy(isDeleted = true).toTaskRecord(),
            task.copy(status = TaskStatus.DONE).toTaskRecord("event", "event"),
        )) {
            assertEquals(JsonNull, record.writeFields(serializer).getValue("advanceFrom"))
        }
    }

    @Test
    fun taskRecordRoundTripPreservesSyncedFields() {
        val task = testTask(
            id = "task-1",
            title = "Task",
            priority = TaskPriority.HIGH,
            status = TaskStatus.DONE,
            deadline = 1_000L,
            endDeadline = 2_000L,
            isStarred = true,
            section = "Doing",
            sourceExternalId = "external",
            isDeleted = true,
            createdAt = 10L,
            updatedAt = 20L,
        ).copy(
            recurrenceType = com.udnahc.opentasks.data.model.RecurrenceType.MONTHLY,
            recurrenceAnchorDay = 31,
            completedAt = 1_500L,
        )

        val record = task.toTaskRecord()
        val roundTrip = record.toTask()

        assertEquals("task-1", record.id)
        assertEquals(TaskPriority.HIGH, roundTrip.priority)
        assertEquals(TaskStatus.DONE, roundTrip.status)
        assertTrue(roundTrip.isSynced)
        assertEquals(task.isDeleted, roundTrip.isDeleted)
        assertEquals(task.updatedAt, roundTrip.updatedAt)
        assertEquals(31, record.recurrenceAnchorDay)
        assertEquals(31, roundTrip.recurrenceAnchorDay)
        assertEquals(1_500L, record.completedAt)
        assertEquals(1_500L, roundTrip.completedAt)
    }

    @Test
    fun taskRecordNormalizesSubtaskArraysAndRetainsOrdering() {
        val raw = """[{"text":"B","id":"two","isChecked":true},{"id":"one","text":"A","isChecked":false}]"""
        val encoded = syncRecordJson.encodeToString(testTask().copy(subtasks = raw).toTaskRecord())
        assertEquals("""[{"id":"two","text":"B","isChecked":true},{"id":"one","text":"A","isChecked":false}]""",
            syncRecordJson.decodeFromString<TaskRecord>(encoded).toTask().subtasks)
    }

    @Test
    fun nonTaskRecordRoundTripsPreserveLocalIdsAndSyncFlags() {
        assertTrue(testCategory(id = "cat", name = "Inbox").toCategoryRecord().toCategory().isSynced)
        assertEquals("Inbox", testCategory(id = "cat", name = "Inbox").toCategoryRecord().toCategory().name)

        assertTrue(testNote(id = "note", title = "N").toNoteRecord().toNote().isSynced)
        assertEquals("N", testNote(id = "note", title = "N").toNoteRecord().toNote().title)

        assertTrue(testTag(id = "tag", name = "T").toTagRecord().toTag().isSynced)
        assertEquals("T", testTag(id = "tag", name = "T").toTagRecord().toTag().name)

        val countdown = testCountdown(id = "count", title = "C", countdownType = CountdownType.BIRTHDAY)
        assertEquals(CountdownType.BIRTHDAY, countdown.toCountdownRecord().toCountdown().countdownType)

        val taskTag = testTaskTag(taskId = "task", tagId = "tag")
        assertEquals("task:tag", taskTag.toTaskTagRecord().id)
        assertEquals("task:tag", taskTagLocalId("task", "tag"))
        assertTrue(taskTag.toTaskTagRecord().toTaskTag().isSynced)
    }
}
