package com.udnahc.opentasks.data.sync

import com.udnahc.opentasks.data.auth.FirebaseException
import com.udnahc.opentasks.data.model.TaskCompletion
import com.udnahc.opentasks.data.sync.records.*
import com.udnahc.opentasks.testutil.testTask
import kotlinx.serialization.json.*
import kotlin.test.*

class CompletionRecordTest {
    @Test
    fun completionWirePayloadPreservesSnapshotAndExplicitEmptyOccurrence() {
        val event = TaskCompletion("entry", "deleted-task", "Original title", "deleted-list", "Original list",
            42L, createdAt = 42L, updatedAt = 42L)
        val body = event.toTaskCompletionRecord().fields(TaskCompletionRecord.serializer())
        assertEquals(JsonNull, body.getValue("occurrenceAt"))
        val row = FirebaseRecord(event.id, "time", 1, "op", "time", body)
        assertEquals(event.copy(isSynced = true), row.decode(TaskCompletionRecord.serializer()).toTaskCompletion())
        assertFailsWith<FirebaseException> {
            FirebaseRecord(event.id, "time", 1, "op", "time", body - "taskId").decode(TaskCompletionRecord.serializer())
        }
        assertFailsWith<IllegalArgumentException> { event.copy(occurrenceAt = 1).toTaskCompletionRecord() }
        val recurring = event.copy(id = "deleted-task:0", occurrenceAt = 0)
        assertEquals(recurring.copy(isSynced = true), recurring.toTaskCompletionRecord().toTaskCompletion())
    }

    @Test
    fun taskNoteLinkRoundTripsAndClearsExplicitlyOnWire() {
        val linked = testTask().copy(sourceNoteId = "note-id")
        assertEquals("note-id", linked.toTaskRecord().toTask().sourceNoteId)
        val cleared = linked.copy(sourceNoteId = null).toTaskRecord().fields(TaskRecord.serializer())
        assertEquals(JsonNull, cleared.getValue("sourceNoteId"))
    }
}
