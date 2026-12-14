package com.udnahc.opentasks.data.sync.adapters

import com.udnahc.opentasks.data.auth.*
import com.udnahc.opentasks.data.sync.*
import com.udnahc.opentasks.data.sync.records.*
import com.udnahc.opentasks.testutil.*
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class TaskTagDeletionSyncTest {
    @Test
    fun activeSeedLinkRequiresBothParentsInTheReservedWrite() = runTest {
        withRecords { db ->
            val task = testTask()
            val tag = testTag()
            val link = testTaskTag()
            db.taskDao().insert(task)
            db.tagDao().insertTag(tag)
            db.tagDao().insertTaskTag(link)
            val adapter = TaskTagSyncAdapter(db)
            lateinit var pass: SyncPassContext
            var deleted = true
            var commits = 0
            firebaseTestClient { request ->
                when (request.url.encodedPath.substringAfterLast(':')) {
                    "runQuery" -> respond("""[{"readTime":"$recordTime"}]""")
                    "beginTransaction" -> respond("""{"transaction":"tx"}""")
                    "batchGet" -> {
                        val body = request.body.toByteArray().decodeToString()
                        assertTrue("$recordRoot/tasks/${task.id}" in body)
                        assertTrue("$recordRoot/tags/${tag.id}" in body)
                        val marker = markerDocument(recordRoot, recordTime, "importing", "seed")
                        val parent = pass.document("tasks", task.toTaskRecord().fields(TaskRecord.serializer()))
                        val label = pass.document(
                            "tags", tag.copy(isDeleted = deleted).toTagRecord().fields(TagRecord.serializer()),
                        )
                        respond("""[
                            {"found":$marker,"readTime":"$recordTime"},
                            {"found":$parent,"readTime":"$recordTime"},
                            {"found":$label,"readTime":"$recordTime"},
                            {"missing":"$recordRoot/task_tags/${task.id}:${tag.id}","readTime":"$recordTime"}]""")
                    }
                    "rollback" -> respond("{}")
                    "commit" -> {
                        commits++
                        respond(commitResult(1))
                    }
                    else -> error("Unexpected request")
                }
            }.use { client ->
                pass = SyncPassContext(client.testSession(epoch = recordOwner.epoch), recordOwner, "seed")
                assertEquals(BackendFailure.STALE, assertFailsWith<BackendException> { adapter.seed(pass) }.failure)
                assertEquals(0, commits)
                deleted = false
                adapter.seed(pass)
                assertEquals(1, commits)
                assertEquals(link, db.tagDao().getUnsyncedTaskTags().single())
            }
        }
    }

    @Test
    fun activeOrphansCannotAdvanceTheCursorAndDeletedParentsQueueTheLinkTombstone() = runTest {
        withRecords { db ->
            val task = testTask(isDeleted = true)
            val link = testTaskTag()
            val adapter = TaskTagSyncAdapter(db)
            var page = ""
            firebaseTestClient { respond(page) }.use { client ->
                val pass = SyncPassContext(client.testSession(epoch = recordOwner.epoch), recordOwner)
                page = pageOf(pass.document("task_tags", link.toTaskTagRecord().fields(TaskTagRecord.serializer())))
                assertFailsWith<FirebaseException> { adapter.pull(pass) }
                assertNull(db.syncStateDao().checkpoint(recordOwner, "task_tags"))
                db.taskDao().insert(task)
                db.tagDao().insertTag(testTag())
                adapter.pull(pass)
                val tombstone = db.tagDao().getUnsyncedTaskTags().single()
                assertTrue(tombstone.isDeleted)
                assertFailsWith<IllegalArgumentException> { db.tagDao().restoreTaskTagPreservingCreatedAt(link) }
                page = pageOf(pass.document("task_tags",
                    tombstone.toTaskTagRecord().fields(TaskTagRecord.serializer()), revision = 2))
                adapter.pull(pass)
                assertTrue(db.tagDao().getUnsyncedTaskTags().isEmpty())
                assertTrue(db.tagDao().getAllTaskTagsOnce().single().isDeleted)
            }
        }
    }

    @Test
    fun remoteTagDeletionTombstonesActiveLinksAndProtectsTheTask() = runTest {
        withRecords { db ->
            val task = testTask()
            db.taskDao().insert(task)
            db.tagDao().insertTag(testTag())
            db.tagDao().insertTaskTag(testTaskTag(isSynced = true))
            var page = ""
            firebaseTestClient { respond(page) }.use { client ->
                val pass = SyncPassContext(client.testSession(epoch = recordOwner.epoch), recordOwner)
                val tag = testTag(isDeleted = true)
                page = pageOf(pass.document("tags", tag.toTagRecord().fields(TagRecord.serializer())))
                TagSyncAdapter(db).pull(pass)
                assertTrue(db.tagDao().getUnsyncedTaskTags().single().isDeleted)
                assertEquals(task, db.taskDao().getTaskById(task.id))
                assertEquals(1, db.syncStateDao().pendingCount(recordOwner))
            }
        }
    }
}
