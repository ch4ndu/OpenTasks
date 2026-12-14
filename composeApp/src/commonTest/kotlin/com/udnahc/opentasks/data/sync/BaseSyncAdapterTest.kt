package com.udnahc.opentasks.data.sync

import com.udnahc.opentasks.data.auth.FirebaseException
import com.udnahc.opentasks.data.auth.FirebaseFailure
import com.udnahc.opentasks.data.model.RecordSyncState
import com.udnahc.opentasks.data.model.SyncOwner
import com.udnahc.opentasks.data.sync.records.*
import com.udnahc.opentasks.testutil.testNote
import com.udnahc.opentasks.testutil.testTask
import kotlin.test.*

class BaseSyncAdapterTest {
    private val owner = SyncOwner("project", "user", 1)

    @Test
    fun attemptsBindTheExactPredecessorAndGenerationUntilObservation() {
        val before = RecordSyncState(owner, "notes", "note", 6, "before", 3, "before", "op")
        val sent = before.attempt()
        assertEquals(7L, sent.uncertainRevision)
        assertEquals(3L, sent.uncertainGeneration)
        assertEquals("op", sent.uncertainOperationId)
        assertEquals(sent, sent.attempt())
        val confirmed = sent.observed(7, "after")
        assertEquals(RecordSyncState(owner, "notes", "note", 7, "after", 3), confirmed)
        assertNotEquals(sent.pendingOperationId, confirmed.attempt().pendingOperationId)
    }

    @Test
    fun missingOrTombstonedDependenciesCannotAuthorizeChildCreation() {
        val task = testTask()
        val key = FirebaseKey("tasks", task.id)
        val parents = setOf(key)
        val remote = FirebaseRecord(task.id, "time", 1, "op", "time",
            task.copy(isDeleted = true).toTaskRecord().fields(TaskRecord.serializer()))
        for (record in listOf(null, remote)) {
            assertEquals(FirebaseFailure.STALE, assertFailsWith<FirebaseException> {
                checkParents(mapOf(key to record), parents)
            }.failure)
        }
    }

    @Test
    fun seededParentMustBeTheFirstRevisionFromThisImport() {
        val task = testTask().toTaskRecord()
        val key = FirebaseKey("tasks", task.id)
        fun parent(importId: String, revision: Long) = FirebaseRecord(
            task.id, "time", revision, "op", "time", task.fields(TaskRecord.serializer()), importId,
        )
        checkParents(mapOf(key to parent("seed", 1)), setOf(key), "seed")
        for (record in listOf(parent("other", 1), parent("seed", 2))) {
            assertEquals(FirebaseFailure.STALE, assertFailsWith<FirebaseException> {
                checkParents(mapOf(key to record), setOf(key), "seed")
            }.failure)
        }
    }

    @Test
    fun oversizedWritesAreRejectedWithoutClippingTheSource() {
        val note = testNote(content = "é".repeat(530_000)).toNoteRecord()
        assertEquals(FirebaseFailure.TOO_LARGE, assertFailsWith<FirebaseException> {
            note.writeFields(NoteRecord.serializer())
        }.failure)
        assertEquals(530_000, note.content.length)
    }
}
