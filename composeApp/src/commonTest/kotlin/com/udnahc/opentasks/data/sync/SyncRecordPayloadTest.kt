package com.udnahc.opentasks.data.sync

import com.udnahc.opentasks.data.auth.FirebaseException
import com.udnahc.opentasks.data.auth.FirebaseFailure
import com.udnahc.opentasks.data.sync.records.CategoryRecord
import com.udnahc.opentasks.data.sync.records.CountdownRecord
import com.udnahc.opentasks.data.sync.records.NoteRecord
import com.udnahc.opentasks.data.sync.records.TaskCompletionRecord
import com.udnahc.opentasks.data.sync.records.TaskRecord
import com.udnahc.opentasks.data.sync.records.TagRecord
import com.udnahc.opentasks.data.sync.records.toCategoryRecord
import com.udnahc.opentasks.data.sync.records.toCountdownRecord
import com.udnahc.opentasks.data.sync.records.toNoteRecord
import com.udnahc.opentasks.data.sync.records.toTagRecord
import com.udnahc.opentasks.data.sync.records.toTaskRecord
import com.udnahc.opentasks.data.sync.records.toTaskTagRecord
import com.udnahc.opentasks.data.sync.records.toTask
import com.udnahc.opentasks.testutil.testCategory
import com.udnahc.opentasks.testutil.testCountdown
import com.udnahc.opentasks.testutil.testNote
import com.udnahc.opentasks.testutil.testTag
import com.udnahc.opentasks.testutil.testTask
import com.udnahc.opentasks.testutil.testTaskTag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

class SyncRecordPayloadTest {
    @Test
    fun noteWriteLimitCountsUtf8BytesWithoutTruncatingTheSource() {
        val text = "é".repeat(520_001)
        val record = testNote().copy(content = text).toNoteRecord()
        val error = assertFailsWith<FirebaseException> { record.writeFields(NoteRecord.serializer()) }
        assertEquals(FirebaseFailure.TOO_LARGE, error.failure)
        assertEquals(JsonPrimitive(text), record.fields(NoteRecord.serializer())["content"])
    }

    @Test
    fun escapedNoteCanRetryAsACompactPocketBaseTombstoneWithoutChangingFirebase() {
        val serializer = NoteRecord.serializer()
        val content = "\\".repeat(600_000)
        val live = testNote("large", content = content).toNoteRecord()
        assertEquals(JsonPrimitive(content), live.writeFields(serializer)["content"])
        assertTrue(live.exceedsWriteLimit(serializer, pocketBase = true))
        val failure = assertFailsWith<FirebaseException> { live.writeFields(serializer, pocketBase = true) }
        assertEquals(FirebaseFailure.TOO_LARGE, failure.failure)

        val deleted = live.copy(isDeleted = true)
        val firebase = deleted.writeFields(serializer)
        assertEquals(JsonPrimitive(content), firebase["content"])
        assertTrue(JsonObject(firebase).toString().length > POCKETBASE_SERIALIZED_LIMIT)
        assertEquals(deleted, FirebaseRecord(deleted.id, "time", 1, "op", "time", firebase).decode(serializer))

        assertFalse(deleted.exceedsWriteLimit(serializer, pocketBase = true))
        val wire = deleted.writeFields(serializer, pocketBase = true)
        val snapshot = JsonObject(wire).toString()
        assertTrue(snapshot.length <= POCKETBASE_SERIALIZED_LIMIT)
        assertEquals(snapshot, syncRecordJson.encodeToString(serializer, deleted, pocketBase = true))
        assertEquals(snapshot, syncRecordJson.encodeToString(deleted, pocketBase = true))
        val recovered = syncRecordJson.decodeFromString<NoteRecord>(snapshot)
        assertEquals(deleted.copy(title = "…", content = ""), recovered)
        assertEquals(wire, recovered.writeFields(serializer, pocketBase = true))
    }

    @Test
    fun oversizedDeletionsKeepAValidBoundedWireSnapshotAndOrdinaryTombstonesStayIntact() {
        val large = "x".repeat(1_050_000)
        fun <R : SyncRecord> checkDeleted(row: R, serializer: KSerializer<R>) {
            val wire = row.writeFields(serializer)
            val decoded = FirebaseRecord(row.id, "time", 1, "op", "time", wire).decode(serializer)
            assertTrue(decoded.isDeleted)
            assertEquals(row.updatedAt, decoded.updatedAt)
            assertTrue(JsonObject(wire).toString().length < 4096)
            assertEquals(syncRecordJson.encodeToString(serializer, decoded), syncRecordJson.encodeToString(serializer, row))
        }
        checkDeleted(testNote(isDeleted = true).copy(title = large).toNoteRecord(), NoteRecord.serializer())
        checkDeleted(testTask().copy(content = large, isDeleted = true).toTaskRecord(), TaskRecord.serializer())
        checkDeleted(testCountdown().copy(title = large, isDeleted = true).toCountdownRecord(), CountdownRecord.serializer())
        checkDeleted(testCategory(id = "other").copy(name = large, isDeleted = true).toCategoryRecord(), CategoryRecord.serializer())
        checkDeleted(testTag().copy(name = large, isDeleted = true).toTagRecord(), TagRecord.serializer())
        val event = TaskCompletionRecord("event", "task", large, "category", "name", 2, null, true, 1, 3)
        checkDeleted(event, TaskCompletionRecord.serializer())
        assertTrue("advanceFrom" !in event.writeFields(TaskCompletionRecord.serializer()))
        val small = testNote(content = "keep", isDeleted = true).toNoteRecord()
        assertEquals(JsonPrimitive("keep"), small.writeFields(NoteRecord.serializer())["content"])
    }

    @Test
    fun ordinarySerializersEmitTheCompleteApplicationKeySet() {
        assertComplete(
            syncRecordJson.encodeToString(testCategory().toCategoryRecord()),
            setOf("id", "name", "icon", "sortOrder", "isDeleted", "createdAt", "updatedAt"),
        )
        assertComplete(
            syncRecordJson.encodeToString(testTag(color = null).toTagRecord()),
            setOf("id", "name", "color", "isDeleted", "createdAt", "updatedAt"),
        )
        assertComplete(
            syncRecordJson.encodeToString(testTask().toTaskRecord()),
            setOf(
                "id", "title", "content", "subtasks", "priority", "deadline", "endDeadline",
                "notifyBeforeValue", "notifyBeforeUnit", "recurrenceType", "recurrenceInterval",
                "recurrenceAnchorDay", "status", "completedAt", "isStarred", "isShortlisted", "section", "isUrgent",
                "isImportant", "categoryId", "isAllDay", "sourceExternalId", "sourceNoteId", "location", "url",
                "organizer", "eventStatus", "attendees", "durationReminders", "dateReminders", "isDeleted", "lifecycleId", "completionId",
                "advanceFrom", "createdAt", "updatedAt",
            ),
        )
        assertComplete(
            syncRecordJson.encodeToString(testTaskTag().toTaskTagRecord()),
            setOf("id", "taskId", "tagId", "isDeleted", "createdAt", "updatedAt"),
        )
        assertComplete(
            syncRecordJson.encodeToString(testNote().toNoteRecord()),
            setOf("id", "title", "content", "isPinned", "isArchived", "tagIds", "linkedNoteIds", "isDeleted", "createdAt", "updatedAt"),
        )
        assertComplete(
            syncRecordJson.encodeToString(testCountdown().toCountdownRecord()),
            setOf(
                "id", "title", "targetDate", "countdownType", "countingMode", "reminders",
                "recurrenceType", "recurrenceInterval", "recurrenceDaysOfWeek", "smartListVisibility",
                "isCompleted", "isDeleted", "createdAt", "updatedAt",
            ),
        )
    }

    @Test
    fun clearedValuesAndTheEpochRoundTripWithoutSentinels() {
        val task = testTask(deadline = -9, endDeadline = 0).copy(completedAt = null)
        val record = task.toTaskRecord()
        val fields = record.fields(TaskRecord.serializer())
        assertEquals(JsonPrimitive(-9), fields["deadline"])
        assertEquals(JsonPrimitive(0), fields["endDeadline"])
        for (name in listOf("completedAt", "recurrenceAnchorDay", "section", "sourceExternalId", "completionId", "advanceFrom")) {
            assertEquals(JsonNull, fields.getValue(name))
        }
        assertEquals(task.copy(isSynced = true), record.toTask())
        assertEquals(JsonNull, testTag(color = null).toTagRecord().fields(TagRecord.serializer())["color"])
    }

    @Test
    fun wrongTypesUnknownEnumsMalformedArraysAndMissingIdentityFailBeforeMutation() {
        val task = testTask()
        val fields = task.toTaskRecord().fields(TaskRecord.serializer())
        val invalid = listOf(
            fields - "title", fields - "deadline", fields - "id",
            fields + ("title" to JsonPrimitive(7)), fields + ("priority" to JsonPrimitive("UNKNOWN")),
            fields + ("createdAt" to JsonPrimitive("1")), fields + ("isDeleted" to JsonPrimitive("false")),
            fields + ("subtasks" to JsonNull), fields + ("subtasks" to JsonPrimitive("""[{"text":"missing"}]""")),
            fields + ("id" to JsonPrimitive("other")), fields + ("pbId" to JsonNull),
            fields + ("categoryId" to JsonPrimitive("bad/id")),
        )
        invalid.forEach { body ->
            assertFailsWith<FirebaseException> {
                FirebaseRecord(task.id, "time", 1, "op", "time", body).decode(TaskRecord.serializer())
            }
        }
        assertFailsWith<IllegalArgumentException> { testTaskTag(taskId = "a:b").toTaskTagRecord() }
    }

    private fun assertComplete(encoded: String, expectedKeys: Set<String>) {
        assertEquals(expectedKeys, Json.parseToJsonElement(encoded).jsonObject.keys)
    }
}
