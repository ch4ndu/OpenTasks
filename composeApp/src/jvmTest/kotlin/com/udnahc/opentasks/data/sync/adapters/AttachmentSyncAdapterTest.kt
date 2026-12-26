package com.udnahc.opentasks.data.sync.adapters

import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.udnahc.opentasks.data.attachment.AttachmentFileLeaseRecorder
import com.udnahc.opentasks.data.attachment.AttachmentFilePolicy
import com.udnahc.opentasks.data.attachment.AttachmentFileStorage
import com.udnahc.opentasks.data.attachment.AttachmentFileTooLargeException
import com.udnahc.opentasks.data.attachment.AttachmentImageDecodeException
import com.udnahc.opentasks.data.attachment.AttachmentTombstoneFileCleanup
import com.udnahc.opentasks.data.attachment.StoredAttachmentFile
import com.udnahc.opentasks.data.auth.CacheMode
import com.udnahc.opentasks.data.auth.FirebaseAccountFailure
import com.udnahc.opentasks.data.auth.FirebaseAccountProblem
import com.udnahc.opentasks.data.auth.FirebaseException
import com.udnahc.opentasks.data.auth.FirebaseFailure
import com.udnahc.opentasks.data.auth.firebaseTestClient
import com.udnahc.opentasks.data.auth.testSession
import com.udnahc.opentasks.data.database.AppDatabase
import com.udnahc.opentasks.data.model.AttachmentSyncState
import com.udnahc.opentasks.data.model.SyncOwner
import com.udnahc.opentasks.data.model.TaskReview
import com.udnahc.opentasks.data.sync.ServerSeedExecutor
import com.udnahc.opentasks.data.sync.SyncPassContext
import com.udnahc.opentasks.data.sync.TaskSyncJournal
import com.udnahc.opentasks.data.sync.markerDocument
import com.udnahc.opentasks.data.sync.recordTransaction
import com.udnahc.opentasks.data.sync.records.toAttachmentRecord
import com.udnahc.opentasks.data.sync.testAdapters
import com.udnahc.opentasks.domain.action.task.TaskConflict
import com.udnahc.opentasks.domain.action.task.prepareCopy
import com.udnahc.opentasks.testutil.FakeAttachmentFileStorage
import com.udnahc.opentasks.testutil.testAttachment
import com.udnahc.opentasks.testutil.testTask
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AttachmentSyncAdapterTest {
    private lateinit var databaseFile: File
    private lateinit var database: AppDatabase
    private val dao get() = database.attachmentDao()
    private val states get() = database.syncStateDao()
    private val files = FakeAttachmentFileStorage()
    private val adapter get() = AttachmentSyncAdapter(database, files)
    private val owner = SyncOwner("test-project", "owner", 1)
    private val root = "projects/test-project/databases/(default)/documents/users/owner"
    private val time = "2026-12-12T16:00:00.123456Z"
    private val bytes = byteArrayOf(-1, -40, -1, 1)
    private val headers = headersOf(HttpHeaders.ContentType, "image/jpeg")
    private val image = testAttachment(id = "image", ownerId = "task", fileSizeBytes = bytes.size.toLong())
    private val task = testTask(id = "task")
    private val missing = """{"error":{"code":404,"status":"NOT_FOUND"}}"""

    @BeforeTest
    fun createDatabase() = runTest {
        databaseFile = File.createTempFile("attachment-sync-test", ".db")
        database = Room.databaseBuilder<AppDatabase>(name = databaseFile.absolutePath)
            .setDriver(BundledSQLiteDriver())
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .build()
        database.bindRecords(epoch = owner.epoch)
    }

    @AfterTest
    fun closeDatabase() {
        database.close()
        databaseFile.delete()
    }

    private fun metadata(version: String, importId: String? = null, generation: String = "123"): String {
        val reservation = importId?.let { ""","importId":"$it"""" }.orEmpty()
        return """{"bucket":"test-project.firebasestorage.app","name":"users/owner/attachments/image/$version",
            "contentType":"image/jpeg","size":"4","generation":"$generation","metadata":{"taskId":"task"$reservation}}"""
    }

    private fun parent(deleted: Boolean = false, importId: String? = null): String {
        val reservation = importId?.let { ""","importId":{"stringValue":"$it"}""" }.orEmpty()
        return """{"name":"$root/tasks/task","updateTime":"$time","fields":{
            "id":{"stringValue":"task"},"isDeleted":{"booleanValue":$deleted},"revision":{"integerValue":"1"},
            "operationId":{"stringValue":"task-op"},"changedAt":{"timestampValue":"$time"}$reservation}}"""
    }

    private fun document(deleted: Boolean = false, revision: Int = 1, version: String = "v1") = buildJsonObject {
        put("name", "$root/attachments/image")
        put("updateTime", time)
        putJsonObject("fields") {
            val record = image.copy(isDeleted = deleted, fileName = "new.jpg").toAttachmentRecord(version, "123")
            for ((key, scalar) in record.fields()) putJsonObject(key) {
                when {
                    scalar == JsonNull -> put("nullValue", JsonNull)
                    scalar.isString -> put("stringValue", scalar)
                    scalar.booleanOrNull != null -> put("booleanValue", scalar)
                    else -> put("integerValue", scalar.content)
                }
            }
            putJsonObject("changedAt") { put("timestampValue", time) }
            putJsonObject("revision") { put("integerValue", revision.toString()) }
            putJsonObject("operationId") { put("stringValue", "operation") }
        }
    }.toString()

    private fun committedDocument(update: JsonObject) = buildJsonObject {
        put("name", update.getValue("name"))
        put("updateTime", time)
        putJsonObject("fields") {
            for ((key, value) in update.getValue("fields").jsonObject) put(key, value)
            putJsonObject("changedAt") { put("timestampValue", time) }
        }
    }

    private fun page(document: String) = """[{"document":$document,"readTime":"$time"}]"""

    private suspend fun localImage() {
        database.taskDao().insert(task)
        dao.insert(image)
        files.addFile(image.localPath, bytes)
        files.addFile(image.thumbnailPath)
    }

    @Test
    fun pocketBasePreflightChecksTheSerializedImagePointerWithoutChangingTheSourceDigest() = runTest {
        localImage()
        val executor = ServerSeedExecutor(testAdapters().map { if (it.collectionName == "attachments") adapter else it })
        assertEquals(executor.inventory(CacheMode.FIREBASE), executor.inventory(CacheMode.POCKETBASE_V1))
        val oversized = image.copy(fileName = "\"".repeat(530_000))
        dao.update(oversized)
        val failure = assertFailsWith<FirebaseAccountProblem> { executor.inventory(CacheMode.POCKETBASE_V1) }
        assertEquals(FirebaseAccountFailure.TOO_LARGE, failure.reason)
        assertEquals(oversized, dao.findByIdAnyState(image.id))
    }

    @Test
    fun inventoryIncludesTombstonesAndActualBytesButIgnoresSyncFlagsAndPaths() = runTest {
        localImage()
        val deleted = image.copy(id = "deleted", ownerId = "removed", localPath = "", thumbnailPath = "", isDeleted = true)
        dao.insert(deleted)
        val before = adapter.localInventory()
        assertEquals(listOf("deleted", "image"), before.keys.toList())
        val moved = image.copy(
            localPath = "/other", thumbnailPath = "/other-thumb", isSynced = true,
            syncState = AttachmentSyncState.SYNCED, remoteFileName = "v1",
        )
        files.addFile(moved.localPath, bytes)
        dao.update(moved)
        assertEquals(before, adapter.localInventory())
        files.addFile(moved.localPath, byteArrayOf(-1, -40, -1, 2))
        assertNotEquals(before, adapter.localInventory())
        assertEquals(deleted, dao.findByIdAnyState(deleted.id))
    }

    @Test
    fun invalidSeedFilesOrParentFailBeforeSourceMutation() = runTest {
        localImage()
        for (invalid in listOf(
            image.copy(ownerId = "missing"), image.copy(ownerType = "note"), image.copy(kind = "other"),
            image.copy(mimeType = "image/png"), image.copy(fileSizeBytes = 2), image.copy(localPath = "/missing"),
            image.copy(syncState = AttachmentSyncState.BLOCKED), image.copy(syncState = AttachmentSyncState.NEEDS_DOWNLOAD),
            image.copy(syncState = AttachmentSyncState.FAILED, lastSyncError = "download_failed"),
        )) {
            dao.update(invalid)
            val error = assertFailsWith<FirebaseAccountProblem> { adapter.localInventory() }
            assertEquals(FirebaseAccountFailure.INVALID_FILE, error.reason)
            assertEquals(invalid, dao.findByIdAnyState(invalid.id))
        }
    }

    @Test
    fun missingAndOversizeFilesNeverStartTransferAndTheExactLimitIsAccepted() = runTest {
        localImage()
        val limit = AttachmentFilePolicy.MAX_UPLOAD_BYTES.toInt()
        files.delete(image.localPath)
        firebaseTestClient { error("Unexpected network request") }.use { client ->
            val pass = SyncPassContext(client.testSession(), owner)
            assertFailsWith<AttachmentLocalFileMissingException> { adapter.push(pass) }
            assertEquals("local_file_missing", dao.findByIdAnyState(image.id)?.lastSyncError)
            files.addFile(image.localPath, ByteArray(limit + 1))
            assertFailsWith<AttachmentFileTooLargeException> { adapter.push(pass) }
            assertEquals(AttachmentSyncState.BLOCKED, dao.findByIdAnyState(image.id)?.syncState)
            dao.update(image.copy(fileSizeBytes = limit.toLong()))
            files.addFile(image.localPath, bytes.copyOf(limit))
            assertEquals(1, adapter.localInventory().size)
        }
    }

    @Test
    fun staleAttachmentPassCannotReadOrUploadAnotherEpochsFiles() = runTest {
        localImage()
        database.bindRecords(epoch = owner.epoch + 1)
        firebaseTestClient { error("A stale pass cannot access the network") }.use { client ->
            val pass = SyncPassContext(client.testSession(), owner)
            assertEquals(FirebaseFailure.STALE, assertFailsWith<FirebaseException> { adapter.pull(pass) }.failure)
            assertEquals(FirebaseFailure.STALE, assertFailsWith<FirebaseException> { adapter.push(pass) }.failure)
        }
        assertNull(states.record(owner, "attachments", image.id))
        assertEquals(image, dao.findByIdAnyState(image.id))
        assertTrue(files.exists(image.localPath))
    }

    @Test
    fun interruptedUploadResumesSameVersionAndCommitsVerifiedPointerOnlyOnce() = runTest {
        localImage()
        exerciseUpload(importId = null)
        assertEquals(0, states.pendingCount(owner))
        assertEquals(1L, states.record(owner, "attachments", image.id)?.acknowledgedRevision)
        assertTrue(assertNotNull(dao.findByIdAnyState(image.id)).isSynced)
    }

    @Test
    fun reservedSeedResumesAndVerifiesBytesAndFullInventoryBeforeAcknowledging() = runTest {
        localImage()
        val before = adapter.localInventory()
        firebaseTestClient { request ->
            assertTrue(request.url.encodedPath.endsWith("/users/owner"))
            respond(markerDocument(root, time, "importing", "other"))
        }.use { client ->
            val wrong = SyncPassContext(client.testSession(), owner, "seed")
            assertEquals(FirebaseFailure.STALE, assertFailsWith<FirebaseException> { adapter.seed(wrong) }.failure)
            assertEquals(0, states.pendingCount(owner))
        }
        exerciseUpload(importId = "seed")
        assertEquals(before, adapter.localInventory())
        assertEquals(0, states.pendingCount(owner))
        assertNull(states.record(owner.copy(epoch = 2), "attachments", image.id))
    }

    private suspend fun exerciseUpload(importId: String?, interruptOnly: Boolean = false): JsonObject? {
        var uploads = 0
        var commits = 0
        var version: String? = null
        var pointer: JsonObject? = null
        var omitRecord = false
        var verifying = false
        val marker = markerDocument(root, time, if (importId == null) "ready" else "importing", importId)
        firebaseTestClient { request ->
            val path = request.url.encodedPath
            when {
                path.endsWith(":runQuery") -> respond(if (omitRecord) """[{"readTime":"$time"}]""" else page(pointer.toString()))
                path.endsWith(":beginTransaction") -> respond("""{"transaction":"tx"}""")
                path.endsWith(":batchGet") -> {
                    assertTrue("$root/tasks/task" in request.body.toByteArray().decodeToString())
                    respond("""[
                        {"found":$marker,"readTime":"$time"},
                        {"found":${parent(importId = importId)},"readTime":"$time"},
                        {"missing":"$root/attachments/image","readTime":"$time"}]""")
                }
                path.endsWith(":commit") -> {
                    commits++
                    val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                    val update = body.getValue("writes").jsonArray.single().jsonObject.getValue("update").jsonObject
                    val fields = update.getValue("fields").jsonObject
                    assertEquals(version, fields.getValue("version").jsonObject.getValue("stringValue").jsonPrimitive.content)
                    assertEquals(JsonPrimitive("123"), fields.getValue("generation").jsonObject["stringValue"])
                    assertEquals(importId, fields["importId"]?.jsonObject?.get("stringValue")?.jsonPrimitive?.content)
                    assertFalse(fields.keys.any { it in setOf("localPath", "thumbnailPath", "isSynced", "pbId") })
                    pointer = committedDocument(update)
                    respond("""{"writeResults":[{"updateTime":"$time","transformResults":[{"timestampValue":"$time"}]}]}""")
                }
                path.endsWith("/attachments/image") -> pointer?.let { respond(it.toString()) }
                    ?: respond(missing, HttpStatusCode.NotFound)
                path.endsWith("/tasks/task") -> respond(parent(importId = importId))
                path.endsWith("/users/owner") -> {
                    assertFalse(verifying, "Verification must preserve the executor's namespace observation")
                    respond(marker)
                }
                request.method == HttpMethod.Post -> {
                    uploads++
                    version = requireNotNull(request.url.parameters["name"]).substringAfterLast('/')
                    val body = request.body.toByteArray().decodeToString()
                    assertTrue(body.contains(""""taskId":"task""""))
                    assertEquals(importId != null, body.contains(""""importId":"seed""""))
                    throw CancellationException("Interrupted after Storage accepted bytes")
                }
                request.url.parameters["alt"] == "media" -> respond(bytes, headers = headers)
                version != null -> respond(metadata(requireNotNull(version), importId))
                else -> respond(missing, HttpStatusCode.NotFound)
            }
        }.use { client ->
            val pass = SyncPassContext(client.testSession(), owner, importId)
            suspend fun transfer() = if (importId == null) adapter.push(pass) else adapter.seed(pass)
            assertFailsWith<CancellationException> { transfer() }
            assertEquals(version, states.record(owner, "attachments", image.id)?.uploadVersion)
            assertFalse(assertNotNull(dao.findByIdAnyState(image.id)).isSynced)
            if (interruptOnly) return@use
            transfer()
            if (importId != null) {
                transfer()
                assertEquals(image, dao.findByIdAnyState(image.id))
                verifying = true
                omitRecord = true
                assertFailsWith<FirebaseException> { adapter.verifySeed(pass) }
                assertEquals(image, dao.findByIdAnyState(image.id))
                omitRecord = false
                adapter.verifySeed(pass)
            }
            assertEquals(1, uploads)
            assertEquals(1, commits)
            assertEquals(version, dao.findByIdAnyState(image.id)?.remoteFileName)
        }
        return pointer
    }

    @Test
    fun staleParentAfterStorageUploadRejectsPointerWithoutLosingTheIntentOrLocalFiles() = runTest {
        localImage()
        val marker = markerDocument(root, time, "ready")
        var uploaded: String? = null
        var commits = 0
        firebaseTestClient { request ->
            val path = request.url.encodedPath
            when {
                path.endsWith(":beginTransaction") -> respond("""{"transaction":"tx"}""")
                path.endsWith(":batchGet") -> respond("""[
                    {"found":$marker,"readTime":"$time"},
                    {"found":${parent(deleted = true)},"readTime":"$time"},
                    {"missing":"$root/attachments/image","readTime":"$time"}]""")
                path.endsWith(":rollback") -> respond("{}")
                uploaded != null && request.url.host == "firebasestorage.googleapis.com" ->
                    respond(metadata(requireNotNull(uploaded)))
                path.endsWith(":commit") -> {
                    commits++
                    respond("{}")
                }
                path.endsWith("/users/owner") -> respond(marker)
                path.endsWith("/tasks/task") -> respond(parent())
                request.method == HttpMethod.Post -> {
                    uploaded = requireNotNull(request.url.parameters["name"]).substringAfterLast('/')
                    respond(metadata(requireNotNull(uploaded)))
                }
                else -> respond(missing, HttpStatusCode.NotFound)
            }
        }.use { client ->
            val failure = assertFailsWith<FirebaseException> { adapter.push(SyncPassContext(client.testSession(), owner)) }
            assertEquals(FirebaseFailure.STALE, failure.failure)
            assertEquals(0, commits)
            assertEquals(assertNotNull(uploaded), states.record(owner, "attachments", image.id)?.uploadVersion)
            assertEquals(image, dao.findByIdAnyState(image.id))
            assertTrue(files.exists(image.localPath))
        }
    }

    @Test
    fun deniedDownloadRetainsLocalPairAndRetriesOffTheJournalAfterTheCursorMoves() = runTest {
        localImage()
        dao.update(image.copy(isSynced = true, syncState = AttachmentSyncState.SYNCED))
        var queries = 0
        var downloads = 0
        firebaseTestClient { request ->
            val path = request.url.encodedPath
            when {
                path.endsWith("/users/owner") -> respond(markerDocument(root, time, "ready"))
                path.endsWith(":runQuery") -> respond(if (++queries == 1) page(document()) else """[{"readTime":"$time"}]""")
                path.endsWith("/attachments/image") -> respond(document())
                path.endsWith("/tasks/task") -> respond(parent())
                request.url.parameters["alt"] == "media" -> {
                    if (++downloads == 1) respond("", HttpStatusCode.Forbidden) else respond(bytes, headers = headers)
                }
                else -> respond(metadata("v1"))
            }
        }.use { client ->
            val pass = SyncPassContext(client.testSession(), owner)
            assertEquals(FirebaseFailure.DENIED, assertFailsWith<FirebaseException> { adapter.pull(pass) }.failure)
            val failed = assertNotNull(dao.findByIdAnyState(image.id))
            assertEquals(AttachmentSyncState.FAILED, failed.syncState)
            assertEquals(image.localPath, failed.localPath)
            assertEquals(image.thumbnailPath, failed.thumbnailPath)
            assertEquals(image.fileName, failed.fileName)
            assertTrue(files.exists(image.localPath) && files.exists(image.thumbnailPath))
            assertEquals(time, states.checkpoint(owner, "attachments")?.changedAt)
            assertEquals("v1", states.record(owner, "attachments", image.id)?.downloadVersion)
            adapter.push(pass)
            files.storeRemoteImageError = AttachmentImageDecodeException()
            assertFailsWith<AttachmentImageDecodeException> { adapter.pull(pass) }
            assertEquals(AttachmentSyncState.BLOCKED, dao.findByIdAnyState(image.id)?.syncState)
            files.storeRemoteImageError = null
            adapter.pull(pass)
            val saved = assertNotNull(dao.findByIdAnyState(image.id))
            assertTrue(saved.isSynced)
            assertTrue(files.exists(saved.localPath) && files.exists(saved.thumbnailPath))
            assertFalse(files.exists(image.localPath) || files.exists(image.thumbnailPath))
            assertEquals(0, states.pendingCount(owner))
            files.delete(saved.thumbnailPath)
            adapter.pull(pass)
            assertTrue(files.exists(saved.thumbnailPath))
            adapter.pull(pass)
            assertEquals(4, downloads)
        }
    }

    @Test
    fun concurrentLocalTombstoneRejectsDownloadedPairAndDoesNotRequeueUpload() = runTest {
        database.taskDao().insert(task)
        val storage = object : AttachmentFileStorage by files {
            override suspend fun storeRemoteImage(fileName: String, bytes: ByteArray): StoredAttachmentFile {
                val current = assertNotNull(dao.findByIdAnyState(image.id))
                dao.update(current.copy(isDeleted = true, syncState = AttachmentSyncState.LOCAL_ONLY))
                return files.storeRemoteImage(fileName, bytes)
            }
        }
        firebaseTestClient { request ->
            when {
                request.url.encodedPath.endsWith("/users/owner") -> respond(markerDocument(root, time, "ready"))
                request.url.encodedPath.endsWith(":runQuery") -> respond(page(document()))
                request.url.encodedPath.endsWith("/tasks/task") -> respond(parent())
                request.url.encodedPath.endsWith("/attachments/image") -> respond(document())
                request.url.parameters["alt"] == "media" -> respond(bytes, headers = headers)
                else -> respond(metadata("v1"))
            }
        }.use { client ->
            assertFailsWith<FirebaseException> {
                AttachmentSyncAdapter(database, storage).pull(SyncPassContext(client.testSession(), owner))
            }
        }
        val saved = assertNotNull(dao.findByIdAnyState(image.id))
        assertTrue(saved.isDeleted)
        assertFalse(saved.isSynced)
        assertFalse(files.exists("/tmp/new.jpg") || files.exists("/tmp/thumb_new.jpg"))
        assertTrue(dao.getAttachmentFileCleanupPaths().isEmpty())
    }

    @Test
    fun delayedChildUnderDeletedParentBecomesPendingTombstoneWithoutDownloading() = runTest {
        database.taskDao().insert(task.copy(isDeleted = true))
        firebaseTestClient { request ->
            if (request.url.encodedPath.endsWith("/users/owner")) respond(markerDocument(root, time, "ready"))
            else {
                assertTrue(request.url.encodedPath.endsWith(":runQuery"))
                respond(page(document()))
            }
        }.use { client ->
            adapter.pull(SyncPassContext(client.testSession(), owner))
        }
        val saved = assertNotNull(dao.findByIdAnyState(image.id))
        assertTrue(saved.isDeleted)
        assertFalse(saved.isSynced)
        assertNull(states.record(owner, "attachments", image.id)?.downloadVersion)
    }

    @Test
    fun malformedPointerAndMissingParentLeaveCheckpointAndRowsUntouched() = runTest {
        for (invalid in listOf(
            document().replace("image/jpeg", "image/gif"),
            document().replace(""""stringValue":"v1"""", """"stringValue":"../bad""""),
            document().replace(""""stringValue":"123"""", """"integerValue":"123""""),
            document().replace(""""stringValue":"task"""", """"stringValue":"note""""),
            document(),
        )) {
            firebaseTestClient { request ->
                if (request.url.encodedPath.endsWith("/users/owner")) respond(markerDocument(root, time, "ready"))
                else respond(page(invalid))
            }.use { client ->
                assertFailsWith<FirebaseException> { adapter.pull(SyncPassContext(client.testSession(), owner)) }
            }
            assertNull(states.checkpoint(owner, "attachments"))
            assertTrue(dao.getAllOnce().isEmpty())
        }
    }

    @Test
    fun confirmedTombstoneRetainsExactCleanupUntilAbsenceAndRejectsAChangedGeneration() = runTest {
        localImage()
        val deleted = document(deleted = true, revision = 2)
        var generation = "456"
        var deletes = 0
        var present = true
        firebaseTestClient { request ->
            when {
                request.url.encodedPath.endsWith("/users/owner") -> respond(markerDocument(root, time, "ready"))
                request.url.encodedPath.endsWith(":runQuery") -> respond(page(deleted))
                request.url.encodedPath.endsWith("/attachments/image") -> respond(deleted)
                request.method == HttpMethod.Delete -> {
                    assertEquals("123", request.url.parameters["ifGenerationMatch"])
                    if (++deletes == 1) respond("", HttpStatusCode.Forbidden) else {
                        present = false
                        respond("", HttpStatusCode.NoContent)
                    }
                }
                present -> respond(metadata("v1").replace("123", generation))
                else -> respond(missing, HttpStatusCode.NotFound)
            }
        }.use { client ->
            val pass = SyncPassContext(client.testSession(), owner)
            adapter.pull(pass)
            assertFalse(files.exists(image.localPath) || files.exists(image.thumbnailPath))
            assertTrue(assertNotNull(dao.findByIdAnyState(image.id)).isDeleted)
            assertFailsWith<FirebaseException> { adapter.push(pass) }
            assertEquals(0, deletes)
            generation = "123"
            assertFailsWith<FirebaseException> { adapter.push(pass) }
            assertEquals(1, states.pendingCount(owner))
            adapter.push(pass)
            assertEquals(0, states.pendingCount(owner))
            adapter.pull(pass)
            adapter.push(pass)
            assertEquals(2, deletes)
        }
    }

    @Test
    fun interruptedUploadIsDeletedOnlyAfterTombstoneAndPinnedGenerationSurvivesRetry() = runTest {
        deleteGraphWithImage(interrupted = true)
    }

    @Test
    fun graphDeletionUsesTheAcknowledgedPointerAndCleansItsExactGeneration() = runTest {
        deleteGraphWithImage(interrupted = false)
    }

    private suspend fun deleteGraphWithImage(interrupted: Boolean) {
        localImage()
        val pointer = exerciseUpload(importId = null, interruptOnly = interrupted)
        val before = assertNotNull(states.record(owner, "attachments", image.id))
        val version = assertNotNull(before.uploadVersion ?: dao.findByIdAnyState(image.id)?.remoteFileName)
        assertEquals(interrupted, pointer == null)
        database.taskWriter().deleteGraph(task.id)
        val pending = assertNotNull(states.record(owner, "attachments", image.id))
        assertEquals(before.original, pending.original)
        assertEquals(before.acknowledgedSnapshot, pending.acknowledgedSnapshot)
        assertEquals(before.uploadVersion, pending.uploadVersion)
        AttachmentTombstoneFileCleanup(dao, files).retryAllRetainingRows()
        assertTrue(files.exists(image.localPath) && files.exists(image.thumbnailPath))
        database.close()
        database = openRecords(databaseFile)
        AttachmentTombstoneFileCleanup(dao, files).retryAllRetainingRows()
        assertTrue(files.exists(image.localPath) && files.exists(image.thumbnailPath))
        val journal = TaskSyncJournal(database)
        val deletion = assertNotNull(states.record(owner, "tasks", task.id))
        val sent = journal.proposal(deletion)
        assertTrue(sent.record.isDeleted)
        database.recordTransaction { journal.accepted(deletion, sent, sent.record, 1) }
        AttachmentTombstoneFileCleanup(dao, files).retryAllRetainingRows()
        assertFalse(files.exists(image.localPath) || files.exists(image.thumbnailPath))
        var tombstone: JsonObject? = null
        var generation = "123"
        var deletes = 0
        var present = true
        val marker = markerDocument(root, time, "ready")
        val previous = if (pointer != null) """{"found":$pointer,"readTime":"$time"}"""
            else """{"missing":"$root/attachments/image","readTime":"$time"}"""
        firebaseTestClient { request ->
            val path = request.url.encodedPath
            when {
                path.endsWith("/attachments/image") -> (tombstone ?: pointer)?.let { respond(it.toString()) }
                    ?: respond(missing, HttpStatusCode.NotFound)
                path.endsWith("/users/owner") -> respond(marker)
                path.endsWith(":beginTransaction") -> respond("""{"transaction":"tx"}""")
                path.endsWith(":batchGet") -> respond("""[{"found":$marker,"readTime":"$time"},$previous]""")
                path.endsWith(":commit") -> {
                    val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                    val update = body.getValue("writes").jsonArray.single().jsonObject.getValue("update").jsonObject
                    val fields = update.getValue("fields").jsonObject
                    assertEquals(JsonPrimitive(true), fields.getValue("isDeleted").jsonObject["booleanValue"])
                    val storedVersion = fields.getValue("version").jsonObject["stringValue"]
                    assertEquals(JsonPrimitive(if (interrupted) "" else version), storedVersion)
                    val storedGeneration = fields.getValue("generation").jsonObject
                    if (interrupted) assertEquals(JsonNull, storedGeneration["nullValue"])
                    else assertEquals(JsonPrimitive("123"), storedGeneration["stringValue"])
                    tombstone = committedDocument(update)
                    respond("""{"writeResults":[{"updateTime":"$time","transformResults":[{"timestampValue":"$time"}]}]}""")
                }
                request.method == HttpMethod.Delete -> {
                    assertNotNull(tombstone)
                    assertEquals("123", request.url.parameters["ifGenerationMatch"])
                    if (++deletes == 1) respond("", HttpStatusCode.Forbidden) else {
                        present = false
                        respond("", HttpStatusCode.NoContent)
                    }
                }
                present -> respond(metadata(version, generation = generation))
                else -> respond(missing, HttpStatusCode.NotFound)
            }
        }.use { client ->
            val pass = SyncPassContext(client.testSession(), owner)
            assertEquals(FirebaseFailure.DENIED, assertFailsWith<FirebaseException> { adapter.push(pass) }.failure)
            assertEquals(listOf("$version/123"), states.record(owner, "attachments", image.id)?.cleanupVersions)
            generation = "456"
            assertEquals(FirebaseFailure.STALE, assertFailsWith<FirebaseException> { adapter.push(pass) }.failure)
            assertEquals(1, deletes)
            assertEquals(1, states.pendingCount(owner))
            generation = "123"
            adapter.push(pass)
            assertEquals(2, deletes)
            assertEquals(0, states.pendingCount(owner))
        }
    }

    private suspend fun holdDraft() = TaskReview(
        owner, TaskConflict(
            owner.ownerId, 1, 2, task, task, task.copy(isDeleted = true), emptySet(),
            deleted = true, attachments = listOf(image),
        ),
    ).row().also {
        assertTrue(states.replaceConflict(null, it))
        dao.update(image.copy(isDeleted = true))
    }

    @Test
    fun draftSurvivesBothCleanupPathsUntilConfirmedDiscard() = runTest {
        localImage()
        val draft = holdDraft()
        val leases = AttachmentFileLeaseRecorder(dao)
        val cleanup = AttachmentTombstoneFileCleanup(dao, files, leases)
        leases.lease(listOf(image.localPath, image.thumbnailPath))
        cleanup.retryAllRetainingRows()
        assertEquals("", dao.findByIdAnyState(image.id)?.localPath)
        assertTrue(files.exists(image.localPath) && files.exists(image.thumbnailPath))
        assertTrue(states.removeConflict(draft))
        cleanup.retryAllRetainingRows()
        assertFalse(files.exists(image.localPath) || files.exists(image.thumbnailPath))
        assertTrue(leases.listedPaths().isEmpty())
    }

    @Test
    fun releasingOldTombstoneCannotDeleteTheRecoveredImagesBytes() = runTest {
        localImage()
        val draft = holdDraft()
        val leases = AttachmentFileLeaseRecorder(dao, states)
        val cleanup = AttachmentTombstoneFileCleanup(dao, files, leases)
        val copy = draft.review().conflict.prepareCopy(owner.ownerId, setOf(task.categoryId), emptySet(), emptySet())
        val fresh = copy.attachments.single()
        leases.lease(listOf(image.localPath, image.thumbnailPath))
        database.useWriterConnection { connection ->
            connection.immediateTransaction {
                database.taskDao().insert(copy.task)
                dao.insert(fresh)
                leases.transfer(copy.task.id, copy.attachments)
                assertTrue(states.consumeDraft(draft, copy, copy.task.id, childrenRecorded = true))
            }
        }
        cleanup.retryAllRetainingRows()
        assertEquals("", dao.findByIdAnyState(image.id)?.localPath)
        assertTrue(files.exists(fresh.localPath) && files.exists(fresh.thumbnailPath))
        assertTrue(leases.listedPaths().isEmpty())
        assertEquals(0, states.reviewCount(owner))
    }
}
