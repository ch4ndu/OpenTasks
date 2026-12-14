package com.udnahc.opentasks.domain.action.task

import com.udnahc.opentasks.data.model.AppConstants
import com.udnahc.opentasks.data.model.AttachmentSyncState
import com.udnahc.opentasks.data.model.SubtaskItem
import com.udnahc.opentasks.data.model.TaskPriority
import com.udnahc.opentasks.data.model.TaskStatus
import com.udnahc.opentasks.data.model.toSubtaskItems
import com.udnahc.opentasks.data.model.toSubtasksJson
import com.udnahc.opentasks.testutil.testAttachment
import com.udnahc.opentasks.testutil.testTask
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TaskConflictTest {
    private val task = testTask()
    private val base = TaskVersion("project/user", 1, task, "open")
    private val head = base.copy(revision = 2, task = task.copy(title = "remote", deadline = 10))
    private val mine = task.copy(title = "local", deadline = 20)
    private val edit = TaskEdit(base, 3, mine)
    private val review = assertNotNull(edit.merge(head).conflict)
    private val decision = ConflictDecision(review, ConflictField.TITLE, ConflictChoice.MINE)

    @Test
    fun offlineSelectionWaitsForExactReadAndNeverMutatesReplacement() {
        val waiting = assertNotNull(edit.resolve(review, decision, null))
        assertEquals(decision, waiting.deferred)
        assertEquals(review, waiting.conflict)
        assertNull(edit.acknowledge(waiting, head))
        assertNull(edit.resolve(review, decision, head.copy(ownerId = "other/user")))
        assertNull(edit.resolve(review.copy(generation = 4), decision, head))
        assertNull(edit.resolve(review, decision, head.copy(task = task.copy(id = "other"))))
        val newer = head.copy(revision = 3, task = head.task.copy(title = "third", isStarred = true))
        val refreshed = assertNotNull(edit.resolve(review, decision, newer))
        assertEquals(newer.task, refreshed.task)
        assertEquals(3L, refreshed.conflict?.revision)
        assertEquals("local", refreshed.conflict?.mine?.title)
        assertNull(edit.resolve(refreshed.conflict, decision, newer))
        val equal = newer.copy(task = mine)
        assertNull(assertNotNull(edit.resolve(review, decision, equal)).conflict)
    }

    @Test
    fun resolveOneFieldThenUseSyncedDateWithoutReplayingTitle() {
        assertNull(edit.coalesce(edit, head, head.task.copy(title = "replace pending")))
        val independent = assertNotNull(edit.coalesce(edit, head, head.task.copy(priority = TaskPriority.HIGH)))
        assertEquals(mine.title, independent.merge(head).conflict?.mine?.title)
        val first = assertNotNull(edit.resolve(review, decision, head))
        assertEquals(head.task.copy(title = mine.title), first.task)
        val accepted = head.copy(revision = 3, task = first.task)
        val ack = assertNotNull(edit.acknowledge(first, accepted))
        val remaining = assertNotNull(ack.review)
        val pending = assertNotNull(ack.pending)
        assertEquals(setOf(ConflictField.SCHEDULE), remaining.fields)
        assertNull(pending.acknowledge(first, accepted))
        val synced = ConflictDecision(remaining, ConflictField.SCHEDULE, ConflictChoice.SYNCED)
        val resolved = assertNotNull(pending.resolve(remaining, synced, accepted))
        assertNull(resolved.conflict)
        assertEquals(first.task, resolved.task)
        assertEquals(CompletionDisposition.NONE, resolved.completion)
    }

    @Test
    fun deletionDuringReviewRetainsOpenProposalAndIndependentCloudEdit() {
        val latest = head.copy(task = head.task.copy(priority = TaskPriority.HIGH))
        val open = assertNotNull(edit.merge(latest).conflict)
        val deleted = latest.copy(revision = 3, task = latest.task.copy(isDeleted = true))
        val result = assertNotNull(edit.resolve(open, decision.copy(conflict = open), deleted))
        assertEquals(deleted.task, result.task)
        val draft = assertNotNull(result.conflict)
        assertTrue(draft.deleted)
        assertEquals(mine.copy(priority = TaskPriority.HIGH), draft.mine)
    }

    @Test
    fun deletionWinsInBothOrdersAndOnlyDurableFreshCopyConsumesRecovery() {
        val edited = mine.copy(
            categoryId = "old", section = "old section", sourceNoteId = "note", sourceExternalId = "import",
            status = TaskStatus.DONE, completedAt = 100, pbId = "old-id", isSynced = true,
            subtasks = listOf(SubtaskItem("child", "keep", true)).toSubtasksJson(),
        )
        val image = testAttachment(remoteFileName = "remote", pbId = "old-image", syncState = AttachmentSyncState.SYNCED)
        val tags = setOf("keep", "gone")
        val tombstone = task.copy(isDeleted = true)
        val localEdit = TaskEdit(base, 3, edited, tags, listOf(image))
        val localDelete = TaskEdit(base, 3, tombstone)
        val results = listOf(
            localEdit.merge(head.copy(task = tombstone)),
            localDelete.merge(head.copy(task = edited, tagIds = tags, attachments = listOf(image))),
        )
        for (result in results) {
            assertTrue(result.task.isDeleted)
            val draft = assertNotNull(result.conflict)
            assertTrue(draft.deleted)
            assertEquals(edited, draft.mine)
            assertEquals(tags, draft.tagIds)
            assertEquals(image, draft.attachments.single())
            val copy = draft.prepareCopy(base.ownerId, setOf(AppConstants.DEFAULT_INBOX_ID), setOf("keep"), setOf("note"))
            assertNotEquals(task.id, copy.task.id)
            assertEquals(AppConstants.DEFAULT_INBOX_ID, copy.task.categoryId)
            assertNull(copy.task.section)
            assertNull(copy.task.sourceExternalId)
            assertEquals("note", copy.task.sourceNoteId)
            assertNull(copy.task.pbId)
            assertNull(copy.task.completedAt)
            assertEquals(TaskStatus.TODO, copy.task.status)
            assertEquals(setOf("keep"), copy.tagIds)
            assertNotEquals("child", copy.task.subtasks.toSubtaskItems().single().id)
            val recovered = copy.attachments.single()
            assertNotEquals(image.id, recovered.id)
            assertEquals(copy.task.id, recovered.ownerId)
            assertEquals(image.localPath, recovered.localPath)
            assertNull(recovered.remoteFileName)
            assertFalse(draft.canConsume(copy, null, false))
            assertFalse(draft.canConsume(copy, copy.task.id, false))
            assertFalse(draft.copy(generation = 4).canConsume(copy, copy.task.id, true))
            assertTrue(draft.canConsume(copy, copy.task.id, true))
        }
    }
}
