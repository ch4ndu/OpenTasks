package com.udnahc.opentasks.data.sync

import com.udnahc.opentasks.data.auth.FirebaseException
import com.udnahc.opentasks.data.auth.FirebaseFailure
import com.udnahc.opentasks.data.model.ATTACHMENT_KIND_IMAGE
import com.udnahc.opentasks.data.model.ATTACHMENT_OWNER_TASK
import com.udnahc.opentasks.data.model.SubtaskDecodeResult
import com.udnahc.opentasks.data.model.SubtaskItem
import com.udnahc.opentasks.data.model.decodeSubtaskItems
import com.udnahc.opentasks.data.model.syncStateJson
import com.udnahc.opentasks.data.model.toSubtasksJson
import com.udnahc.opentasks.data.sync.records.AttachmentRecord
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

    @Test
    fun attachmentRecordFilenameValidationMatchesUnicodeAndControlCharPolicy() {
        fun buildRecord(fileName: String, deletedEmpty: Boolean = false) = AttachmentRecord(
            id = "att-1",
            ownerType = ATTACHMENT_OWNER_TASK,
            ownerId = "task-1",
            kind = ATTACHMENT_KIND_IMAGE,
            version = if (deletedEmpty) "" else "v1",
            generation = if (deletedEmpty) null else "1",
            mimeType = if (deletedEmpty) "" else "image/jpeg",
            fileName = fileName,
            fileSizeBytes = if (deletedEmpty) 0L else 1024L,
            width = if (deletedEmpty) 0 else 100,
            height = if (deletedEmpty) 0 else 100,
            sortOrder = 0,
            isDeleted = deletedEmpty,
            createdAt = 1L,
            updatedAt = 2L,
        )

        assertEquals("фото.jpg", buildRecord("фото.jpg").fileName)
        assertEquals("", buildRecord("", deletedEmpty = true).fileName)
        for (bad in listOf("", "   ", "\u00A0\u00A0", "\uFEFF", "bad\nname.jpg", "bad\u0000.jpg", "bad\u0085.jpg")) {
            assertFailsWith<IllegalArgumentException>("Expected '$bad' to be rejected") { buildRecord(bad) }
        }
    }

    @Test
    fun syncRecordDecodeAcceptsPreviouslyStoredValidNoncanonicalNestedJsonStrings() {
        val task = testTask(id = "task-nested", title = "Nested", createdAt = 100L, updatedAt = 200L)
            .copy(subtasks = """[{"id":"x","text":"Buy","isChecked":true}]""")
        val noncanonicalTaskFields = task.toTaskRecord(lifecycleId = task.id).fields(TaskRecord.serializer()) + (
            "subtasks" to JsonPrimitive("""[ { "text" : "Buy" , "isChecked" : true , "id" : "x" } ]""")
        )
        assertEquals(
            """[{"id":"x","text":"Buy","isChecked":true}]""",
            FirebaseRecord(task.id, "2026-04-01T00:00:00Z", 1L, "op-1", "2026-04-01T00:00:00Z", noncanonicalTaskFields)
                .decode(TaskRecord.serializer()).subtasks,
        )

        val note = NoteRecord("note-nested", "Note", "Body", false, false, listOf("tag1"), listOf("note2"), false, 100L, 200L)
        val noncanonicalNoteFields = note.fields(NoteRecord.serializer()) + mapOf(
            "tagIds" to JsonPrimitive("""[ "tag1" ]"""),
            "linkedNoteIds" to JsonPrimitive("""[ "note2" ]"""),
        )
        val decodedNote = FirebaseRecord(note.id, "2026-04-01T00:00:00Z", 1L, "op-2", "2026-04-01T00:00:00Z", noncanonicalNoteFields)
            .decode(NoteRecord.serializer())
        assertEquals(listOf("tag1"), decodedNote.tagIds)
        assertEquals(listOf("note2"), decodedNote.linkedNoteIds)
    }

    @Test
    fun syncRecordDecodeAcceptsOversizedServerTombstonesAndRejectsDuplicateNestedJsonKeys() {
        val unicodeSubtask = """[{"id":"u1","text":"${"界".repeat(347_000)}","isChecked":false}]"""
        val taskTombstone = testTask(id = "task-big-tombstone", title = "Deleted", createdAt = 100L, updatedAt = 200L)
            .copy(subtasks = unicodeSubtask, isDeleted = true)
            .toTaskRecord(lifecycleId = "task-big-tombstone")
        val rawTaskFields = syncStateJson.encodeToJsonElement(TaskRecord.serializer(), taskTombstone)
            .jsonObject.mapValues { it.value as JsonPrimitive }
        assertTrue(rawTaskFields.values.sumOf { it.content.encodeToByteArray().size.toLong() } > 1_040_000L)
        val decodedTask = FirebaseRecord(taskTombstone.id, "2026-04-01T00:00:00Z", 1L, "op-tomb-task", "2026-04-01T00:00:00Z", rawTaskFields)
            .decode(TaskRecord.serializer())
        assertTrue(decodedTask.isDeleted)
        assertEquals(unicodeSubtask, decodedTask.subtasks)

        val bigNoteBody = "n".repeat(1_041_000)
        val noteTombstone = NoteRecord("note-big-tombstone", "Deleted Note", bigNoteBody, false, false, emptyList(), emptyList(), true, 100L, 200L)
        val rawNoteFields = syncStateJson.encodeToJsonElement(NoteRecord.serializer(), noteTombstone)
            .jsonObject.mapValues { it.value as JsonPrimitive }
        val decodedNote = FirebaseRecord(noteTombstone.id, "2026-04-01T00:00:00Z", 1L, "op-tomb-note", "2026-04-01T00:00:00Z", rawNoteFields)
            .decode(NoteRecord.serializer())
        assertTrue(decodedNote.isDeleted)
        assertEquals(bigNoteBody, decodedNote.content)

        val dupSubtasks = """[{"id":"x","text":"first","text":"second","isChecked":false}]"""
        val taskWithDup = testTask(id = "task-dup-key", title = "Dup", createdAt = 100L, updatedAt = 200L)
            .toTaskRecord(lifecycleId = "task-dup-key")
            .fields(TaskRecord.serializer()) + ("subtasks" to JsonPrimitive(dupSubtasks))
        assertFailsWith<FirebaseException> {
            FirebaseRecord("task-dup-key", "2026-04-01T00:00:00Z", 1L, "op-dup", "2026-04-01T00:00:00Z", taskWithDup)
                .decode(TaskRecord.serializer())
        }
        assertTrue(dupSubtasks.decodeSubtaskItems() is SubtaskDecodeResult.Malformed)
    }

    @Test
    fun pocketBaseSubtaskParityCoversLegacyPreservationDeletionAndUnicodeWhitespace() {
        val duplicateIds = """[{"id":"dup","text":"First","isChecked":false},{"id":"dup","text":"Second","isChecked":true}]"""
        val liveLegacyTask = testTask(id = "task-legacy-dup", title = "Title Edited")
            .copy(subtasks = duplicateIds)
            .toTaskRecord(lifecycleId = "task-legacy-dup")

        assertFailsWith<FirebaseException> {
            liveLegacyTask.writeFields(TaskRecord.serializer(), pocketBase = true, allowLegacySubtasks = false)
        }
        assertEquals(
            JsonPrimitive(duplicateIds),
            liveLegacyTask.writeFields(TaskRecord.serializer(), pocketBase = true, allowLegacySubtasks = true)["subtasks"],
        )
        assertEquals(
            JsonPrimitive(duplicateIds),
            liveLegacyTask.copy(isDeleted = true).writeFields(TaskRecord.serializer(), pocketBase = true, allowLegacySubtasks = false)["subtasks"],
        )

        assertEquals("", listOf(SubtaskItem(id = "s1", text = "\uFEFF", isChecked = false)).toSubtasksJson())
        assertEquals("", listOf(SubtaskItem(id = "s1", text = "\u001C", isChecked = false)).toSubtasksJson())
        for (badSubtask in listOf(
            """[{"id":"s1","text":"\uFEFF","isChecked":false}]""",
            """[{"id":"\uFEFF","text":"Buy","isChecked":false}]""",
            """[{"id":"s1","text":"\u001C","isChecked":false}]""",
            """[{"id":"\u001F","text":"Buy","isChecked":false}]""",
        )) {
            assertTrue(badSubtask.decodeSubtaskItems() is SubtaskDecodeResult.Malformed)
            val badRecord = testTask(id = "task-bad-ws").copy(subtasks = badSubtask).toTaskRecord(lifecycleId = "task-bad-ws")
            assertFailsWith<FirebaseException> { badRecord.writeFields(TaskRecord.serializer(), pocketBase = true) }
        }
    }

    private fun assertComplete(encoded: String, expectedKeys: Set<String>) {
        assertEquals(expectedKeys, Json.parseToJsonElement(encoded).jsonObject.keys)
    }
}
