package com.udnahc.opentasks.data.database

import androidx.room.Room
import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.udnahc.opentasks.data.attachment.AttachmentFileLeaseRecorder
import com.udnahc.opentasks.data.model.RecordSyncState
import com.udnahc.opentasks.data.model.SyncCheckpoint
import com.udnahc.opentasks.data.model.SyncOwner
import com.udnahc.opentasks.data.model.TaskReview
import com.udnahc.opentasks.domain.action.task.ConflictChoice
import com.udnahc.opentasks.domain.action.task.ConflictField
import com.udnahc.opentasks.domain.action.task.TaskEdit
import com.udnahc.opentasks.domain.action.task.TaskVersion
import com.udnahc.opentasks.domain.action.task.merge
import com.udnahc.opentasks.domain.action.task.prepareCopy
import com.udnahc.opentasks.testutil.testAttachment
import com.udnahc.opentasks.testutil.testTask
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SyncStatePersistenceTest {
    private val owner = SyncOwner("project", "user", 7)
    private val task = testTask()
    private val base = TaskVersion(owner.ownerId, 1, task, "open")
    private val image = testAttachment(localPath = "images/one_%", thumbnailPath = "thumbs/one")
    private val edit = TaskEdit(base, 2, task.copy(title = "mine"), attachments = listOf(image))

    private fun createVersion17(file: File) {
        val path = "schemas/com.udnahc.opentasks.data.database.AppDatabase/17.json"
        val schema = listOf(File(path), File("composeApp/$path")).first { it.isFile }
        val database = Json.parseToJsonElement(schema.readText()).jsonObject.getValue("database").jsonObject
        val connection = BundledSQLiteDriver().open(file.absolutePath)
        try {
            for (element in database.getValue("entities").jsonArray) {
                val entity = element.jsonObject
                val table = entity.getValue("tableName").jsonPrimitive.content
                for (definition in listOf(element) + entity["indices"]?.jsonArray.orEmpty()) {
                    val sql = definition.jsonObject.getValue("createSql").jsonPrimitive.content
                    connection.execSQL(sql.replace("\${TABLE_NAME}", table))
                }
            }
            database.getValue("setupQueries").jsonArray.forEach { connection.execSQL(it.jsonPrimitive.content) }
            connection.execSQL("INSERT INTO categories VALUES ('old', 'Legacy', 'icon', 1, 'legacy-id', 0, 0, 1, 2)")
            connection.execSQL("INSERT INTO attachment_file_cleanup VALUES ('legacy-file')")
            connection.execSQL("PRAGMA user_version = 17")
        } finally {
            connection.close()
        }
    }

    private fun open(file: File) = Room.databaseBuilder<AppDatabase>(name = file.absolutePath)
        .setDriver(BundledSQLiteDriver()).addMigrations(MIGRATION_17_18, MIGRATION_18_19).build()

    @Test
    fun migratedRowsStayUnclaimedAndOnlyTheExactPendingAttemptCanBeAcknowledgedAfterRestart() = runTest {
        val file = File.createTempFile("sync-state", ".db")
        val state = RecordSyncState(
            owner, "tasks", task.id, acknowledgedRevision = 1, acknowledgedSnapshot = "base",
            pendingOperationId = "operation", pendingRevision = 2,
        ).withEdit(edit).copy(uncertainOperationId = "operation", uncertainRevision = 2, uncertainGeneration = 2)
        val checkpoint = SyncCheckpoint(owner, "tasks", "2026-12-12T12:00:00.123456Z")
        try {
            createVersion17(file)
            val first = open(file)
            try {
                val dao = first.syncStateDao()
                assertEquals("legacy-id", first.categoryDao().getCategoryById("old")?.pbId)
                assertEquals(listOf("legacy-file"), first.attachmentDao().getAttachmentFileCleanupPaths())
                assertEquals(0, dao.pendingCount(owner))
                assertNull(dao.record(owner, "categories", "old"))
                assertTrue(dao.replaceRecord(null, state))
                dao.putCheckpoint(checkpoint)
            } finally {
                first.close()
            }

            val reopened = open(file)
            try {
                val dao = reopened.syncStateDao()
                assertEquals(checkpoint, dao.checkpoint(owner, "tasks"))
                assertEquals(edit, dao.record(owner, "tasks", task.id)?.taskEdit())
                assertEquals(1, dao.pendingCount(owner))
                for (other in listOf(owner.copy(uid = "other"), owner.copy(epoch = 8), owner.copy(projectId = "other"))) {
                    assertNull(dao.checkpoint(other, "tasks"))
                    assertFalse(dao.acknowledge(state.copy(owner = other), "operation", 2, "accepted"))
                }
                assertFalse(dao.acknowledge(state, "other", 2, "accepted"))
                assertFalse(dao.acknowledge(state, "operation", 3, "accepted"))
                val newer = state.withEdit(edit.copy(generation = 3)).copy(pendingOperationId = "next")
                assertTrue(dao.replaceRecord(state, newer))
                assertFalse(dao.acknowledge(state, "operation", 2, "accepted"))
                assertEquals(newer, dao.record(owner, "tasks", task.id))
                val reconciled = newer.copy(uncertainOperationId = null, uncertainRevision = null, uncertainGeneration = null)
                assertTrue(dao.replaceRecord(newer, reconciled))
                assertTrue(dao.acknowledge(reconciled, "next", 2, "accepted"))
                assertEquals(0, dao.pendingCount(owner))
                assertEquals("accepted", dao.record(owner, "tasks", task.id)?.acknowledgedSnapshot)
                dao.clearAll()
                assertNull(dao.checkpoint(owner, "tasks"))
                assertNull(dao.record(owner, "tasks", task.id))
                assertEquals("legacy-id", reopened.categoryDao().getCategoryById("old")?.pbId)
            } finally {
                reopened.close()
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun decisionsSurviveRestartAndRecoveryConsumesOnlyTheExactDraftWithDurableChildren() = runTest {
        val file = File.createTempFile("sync-review", ".db")
        val head = base.copy(revision = 2, task = task.copy(title = "remote"))
        val comparison = TaskReview(owner, assertNotNull(edit.merge(head).conflict))
        val waiting = comparison.copy(choices = mapOf(ConflictField.TITLE to ConflictChoice.MINE))
        val deleted = head.copy(revision = 3, task = task.copy(isDeleted = true))
        val draft = TaskReview(owner, assertNotNull(edit.merge(deleted).conflict))
        try {
            val first = open(file)
            try {
                val dao = first.syncStateDao()
                assertTrue(dao.replaceConflict(null, comparison.row()))
                assertTrue(dao.replaceConflict(comparison.row(), waiting.row()))
                assertFalse(dao.replaceConflict(comparison.row(), draft.row()))
            } finally {
                first.close()
            }
            val reopened = open(file)
            try {
                val dao = reopened.syncStateDao()
                val observed = dao.observeConflicts(owner).first().single().review()
                assertEquals(waiting, observed)
                assertEquals(ConflictChoice.MINE, observed.decisions().single().choice)
                assertTrue(dao.replaceConflict(observed.row(), draft.row()))
                assertFalse(dao.removeConflict(observed.row()))
                assertFalse(dao.removeConflict(draft.row().copy(owner = owner.copy(epoch = 8))))
                assertEquals(0, dao.reviewCount(owner.copy(uid = "other")))
                assertTrue(dao.isPathHeld(image.localPath))
                assertTrue(dao.isPathHeld(image.thumbnailPath))
                assertFalse(dao.isPathHeld("images/one_2"))
                val leases = AttachmentFileLeaseRecorder(reopened.attachmentDao(), dao)
                assertTrue(leases.isReferenced(image.localPath))
                val copy = draft.conflict.prepareCopy(owner.ownerId, emptySet(), emptySet(), emptySet())
                assertFalse(dao.consumeDraft(draft.row(), copy, copy.task.id, true))
                reopened.useWriterConnection { writer ->
                    writer.immediateTransaction {
                        reopened.taskDao().insert(copy.task)
                        assertFalse(dao.consumeDraft(draft.row(), copy, copy.task.id, true))
                        reopened.attachmentDao().insert(copy.attachments.single())
                        leases.lease(listOf(image.localPath, image.thumbnailPath))
                        leases.transfer(copy.task.id, copy.attachments)
                        assertFalse(dao.consumeDraft(draft.row(), copy, "different", true))
                        assertFalse(dao.consumeDraft(draft.row(), copy, copy.task.id, false))
                        assertTrue(dao.consumeDraft(draft.row(), copy, copy.task.id, true))
                    }
                }
                assertFalse(dao.consumeDraft(draft.row(), copy, copy.task.id, true))
                assertEquals(0, dao.reviewCount(owner))
                assertFalse(dao.isPathHeld(image.localPath))
                assertTrue(reopened.attachmentDao().getAttachmentFileCleanupPaths().isEmpty())
                assertTrue(reopened.attachmentDao().isAttachmentFilePathReferenced(image.localPath))
            } finally {
                reopened.close()
            }
        } finally {
            file.delete()
        }
    }
}
