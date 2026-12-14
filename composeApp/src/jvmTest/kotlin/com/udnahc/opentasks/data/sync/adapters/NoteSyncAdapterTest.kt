package com.udnahc.opentasks.data.sync.adapters

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.udnahc.opentasks.data.auth.*
import com.udnahc.opentasks.data.database.AppDatabase
import com.udnahc.opentasks.data.model.SyncOwner
import com.udnahc.opentasks.data.settings.RoomAccountStateStore
import com.udnahc.opentasks.data.sync.*
import com.udnahc.opentasks.data.sync.records.*
import com.udnahc.opentasks.testutil.testNote
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import java.io.File
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlinx.serialization.json.*
import kotlin.test.*

internal val recordOwner = SyncOwner("test-project", "owner", 7)
internal const val recordTime = "2026-12-12T12:34:56.000123Z"
internal const val recordRoot = "projects/test-project/databases/(default)/documents/users/owner"

internal fun openRecords(file: File) = Room.databaseBuilder<AppDatabase>(name = file.absolutePath)
    .setDriver(BundledSQLiteDriver()).build()

internal suspend fun AppDatabase.bindRecords(epoch: Long = recordOwner.epoch) {
    RoomAccountStateStore(this).writeCacheBinding(CacheBinding(
        recordOwner.projectId, recordOwner.projectId, recordOwner.uid, 1, epoch, CacheMode.FIREBASE,
    ))
}

internal suspend fun withRecords(block: suspend (AppDatabase) -> Unit) {
    val file = File.createTempFile("records", ".db")
    val db = openRecords(file)
    try {
        db.bindRecords()
        block(db)
    } finally {
        db.close()
        file.delete()
    }
}

internal fun SyncPassContext.document(
    collection: String, fields: Map<String, JsonPrimitive>, revision: Long = 1, operation: String = "other",
): JsonObject {
    val key = FirebaseKey(collection, fields.getValue("id").content)
    val firebase = assertIs<FirebaseRecordGateway>(gateway)
    val write = firebase.writeJson(firebase.name(key), null, revision, operation, fields, importId)
    val update = write.getValue("update").jsonObject
    val timestamp = buildJsonObject { put("timestampValue", recordTime) }
    return buildJsonObject {
        put("name", update.getValue("name"))
        put("updateTime", recordTime)
        put("fields", JsonObject(update.getValue("fields").jsonObject + ("changedAt" to timestamp)))
    }
}

internal fun pageOf(vararg documents: JsonObject) = documents.joinToString(",", "[", "]") {
    """{"document":$it,"readTime":"$recordTime"}"""
}

internal fun readyRow() = """{"found":{"name":"$recordRoot","updateTime":"$recordTime",
    "fields":{"state":{"stringValue":"ready"},"schemaVersion":{"integerValue":"1"}}},"readTime":"$recordTime"}"""

internal fun commitResult(count: Int) = List(count) {
    """{"updateTime":"$recordTime","transformResults":[{"timestampValue":"$recordTime"}]}"""
}.joinToString(",", """{"writeResults":[""", "]}")

class NoteSyncAdapterTest {
    @Test
    fun pocketBaseAdapterCommitsOnlyValidatedPages() = runTest {
        withRecords { db -> verifyPocketBaseAdapter(db, RoomAccountStateStore(db)) }
    }

    @Test
    fun malformedSecondRowRollsBackTheWholePageThenTiedRowsConvergeAndAnEmptyPageDoesNothing() = runTest {
        withRecords { db ->
            val adapter = NoteSyncAdapter(db)
            val first = testNote("a", title = "remote").copy(isPinned = true)
            val second = testNote("b", isDeleted = true)
            db.noteDao().insert(first.copy(title = "local"))
            var page = ""
            firebaseTestClient { respond(page) }.use { client ->
                val pass = SyncPassContext(client.testSession(epoch = recordOwner.epoch), recordOwner)
                val a = pass.document("notes", first.toNoteRecord().fields(NoteRecord.serializer()))
                val b = second.toNoteRecord().fields(NoteRecord.serializer())
                page = pageOf(a, pass.document("notes", b - "title"))
                assertFailsWith<FirebaseException> { adapter.pull(pass) }
                assertEquals("local", db.noteDao().getNoteById("a")?.title)
                assertNull(db.syncStateDao().checkpoint(recordOwner, "notes"))
                assertNull(db.syncStateDao().record(recordOwner, "notes", "a"))
                page = pageOf(a, pass.document("notes", b))
                adapter.pull(pass)
                adapter.pull(pass)
                assertEquals(recordTime, db.syncStateDao().checkpoint(recordOwner, "notes")?.changedAt)
                page = """[{"readTime":"$recordTime"}]"""
                adapter.pull(pass)
                assertEquals(first.copy(isSynced = true), db.noteDao().getNoteById("a"))
                assertEquals(second.copy(isSynced = true), db.noteDao().findNoteByIdAnyState("b"))
                db.bindRecords(epoch = 8)
                assertEquals(FirebaseFailure.STALE, assertFailsWith<FirebaseException> { adapter.pull(pass) }.failure)
            }
        }
    }

    @Test
    fun laterOfflineNoteEditReplacesAnOlderTombstoneButANewerDeletionWins() = runTest {
        withRecords { db ->
            val adapter = NoteSyncAdapter(db)
            val edited = testNote("a", title = "Offline", updatedAt = 300)
            val deleted = testNote("b", isDeleted = true, updatedAt = 300)
            db.noteDao().insert(edited)
            db.noteDao().insert(testNote("b", updatedAt = 200))
            lateinit var olderDeletion: JsonObject
            var page = ""
            var commits = 0
            firebaseTestClient { request ->
                when (request.url.encodedPath.substringAfterLast(':')) {
                    "runQuery" -> respond(page)
                    "beginTransaction" -> respond("""{"transaction":"tx"}""")
                    "batchGet" -> respond("""[${readyRow()},{"found":$olderDeletion,"readTime":"$recordTime"}]""")
                    "commit" -> {
                        commits++
                        val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                        val write = body.getValue("writes").jsonArray.single().jsonObject
                        val update = write.getValue("update").jsonObject
                        assertEquals(JsonPrimitive("$recordRoot/notes/a"), update["name"])
                        val fields = update.getValue("fields").jsonObject
                        assertEquals(JsonPrimitive("3"), fields.getValue("revision").jsonObject["integerValue"])
                        assertEquals(JsonPrimitive(false), fields.getValue("isDeleted").jsonObject["booleanValue"])
                        assertEquals(JsonPrimitive(edited.title), fields.getValue("title").jsonObject["stringValue"])
                        respond(commitResult(1))
                    }
                    else -> error("Unexpected request")
                }
            }.use { client ->
                val pass = SyncPassContext(client.testSession(epoch = recordOwner.epoch), recordOwner)
                val older = testNote("a", isDeleted = true, updatedAt = 200)
                olderDeletion = pass.document("notes", older.toNoteRecord().fields(NoteRecord.serializer()), 2)
                page = pageOf(olderDeletion, pass.document("notes", deleted.toNoteRecord().fields(NoteRecord.serializer()), 2))
                adapter.pull(pass)
                assertEquals(edited, db.noteDao().getUnsynced().single())
                assertEquals(deleted.copy(isSynced = true), db.noteDao().findNoteByIdAnyState("b"))
                adapter.push(pass)
                assertEquals(1, commits)
                assertEquals(edited.copy(isSynced = true), db.noteDao().getNoteById("a"))
                assertEquals(3L, db.syncStateDao().record(recordOwner, "notes", "a")?.acknowledgedRevision)
                assertEquals(0, db.syncStateDao().pendingCount(recordOwner))
            }
        }
    }

    @Test
    fun interruptedTombstoneCommitReconcilesByOperationAndRevisionWithoutRepeatingTheWrite() = runTest {
        withRecords { db ->
            val adapter = NoteSyncAdapter(db)
            val deleted = testNote("gone", content = "x".repeat(1_050_000), isDeleted = true)
            db.noteDao().insert(deleted)
            var operation = ""
            var page = ""
            var commits = 0
            firebaseTestClient { request ->
                when (request.url.encodedPath.substringAfterLast(':')) {
                    "beginTransaction" -> respond("""{"transaction":"tx"}""")
                    "batchGet" -> if (commits == 0) respond(
                        """[${readyRow()},{"missing":"$recordRoot/notes/gone","readTime":"$recordTime"}]"""
                    ) else throw IOException("lost verification")
                    "commit" -> {
                        commits++
                        val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                        val fields = body.getValue("writes").jsonArray.single().jsonObject.getValue("update")
                            .jsonObject.getValue("fields").jsonObject
                        assertEquals(JsonPrimitive(""), fields.getValue("content").jsonObject["stringValue"])
                        assertEquals(JsonPrimitive(true), fields.getValue("isDeleted").jsonObject["booleanValue"])
                        operation = fields.getValue("operationId").jsonObject.getValue("stringValue").jsonPrimitive.content
                        throw IOException("lost reply")
                    }
                    "rollback" -> respond("{}")
                    "runQuery" -> respond(page)
                    else -> error("Unexpected request")
                }
            }.use { client ->
                val pass = SyncPassContext(client.testSession(epoch = recordOwner.epoch), recordOwner)
                assertEquals(FirebaseFailure.UNCERTAIN, assertFailsWith<FirebaseException> { adapter.push(pass) }.failure)
                assertEquals(operation, db.syncStateDao().record(recordOwner, "notes", deleted.id)?.uncertainOperationId)
                assertEquals(deleted, db.noteDao().getUnsynced().single())
                page = pageOf(pass.document("notes", deleted.toNoteRecord().fields(NoteRecord.serializer()), 1, operation))
                adapter.pull(pass)
                adapter.pull(pass)
                adapter.push(pass)
                assertEquals(deleted.copy(isSynced = true), db.noteDao().findNoteByIdAnyState(deleted.id))
                assertEquals(1, commits)
                assertEquals(0, db.syncStateDao().pendingCount(recordOwner))
            }
        }
    }

    @Test
    fun resumeAndVerificationRequireExactReservedSourceIncludingTombstones() = runTest {
        withRecords { db ->
            val note = testNote("a", isDeleted = true).copy(tagIds = listOf("tag"))
            val large = testNote("b", content = "é".repeat(530_000), isDeleted = true)
            db.noteDao().insert(note)
            db.noteDao().insert(large)
            val adapter = NoteSyncAdapter(db)
            val inventory = adapter.localInventory()
            val tombstone = large.toNoteRecord().writeFields(NoteRecord.serializer())
            assertEquals(JsonObject(tombstone).toString(), inventory[large.id])
            assertEquals(JsonPrimitive(""), tombstone["content"])
            var page = ""
            firebaseTestClient { request ->
                assertTrue(request.url.encodedPath.endsWith(":runQuery"))
                respond(page)
            }.use { client ->
                val pass = SyncPassContext(client.testSession(epoch = recordOwner.epoch), recordOwner, "seed")
                fun document(title: String) = pass.document("notes",
                    note.copy(title = title).toNoteRecord().fields(NoteRecord.serializer()))
                page = pageOf(document("different"))
                assertFailsWith<FirebaseException> { adapter.seed(pass) }
                assertEquals(listOf(note, large), db.noteDao().getUnsynced().sortedBy { it.id })
                page = pageOf(document(note.title), pass.document("notes", tombstone))
                adapter.seed(pass)
                adapter.verifySeed(pass)
                val normal = SyncPassContext(pass.session, recordOwner)
                adapter.pull(normal)
                adapter.push(normal)
                assertEquals(inventory, adapter.localInventory())
                assertTrue(db.noteDao().getUnsynced().isEmpty())
                assertEquals(1L, db.syncStateDao().record(recordOwner, "notes", note.id)?.acknowledgedRevision)
                val ack = db.syncStateDao().record(recordOwner, "notes", large.id)
                assertEquals(inventory[large.id], ack?.acknowledgedSnapshot)
                assertEquals(large.copy(isSynced = true), db.noteDao().findNoteByIdAnyState(large.id))
            }
        }
    }
}
