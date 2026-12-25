package com.udnahc.opentasks.data.sync

import com.udnahc.opentasks.data.auth.AccountFixture
import com.udnahc.opentasks.data.auth.AccountSessionState
import com.udnahc.opentasks.data.auth.AccountTransition
import com.udnahc.opentasks.data.auth.AccountTransitionPhase
import com.udnahc.opentasks.data.auth.AccountTransitionPurpose
import com.udnahc.opentasks.data.auth.BackendException
import com.udnahc.opentasks.data.auth.BackendFailure
import com.udnahc.opentasks.data.auth.BackendSession
import com.udnahc.opentasks.data.auth.CacheMode
import com.udnahc.opentasks.data.auth.FirebaseAccountFailure
import com.udnahc.opentasks.data.auth.FirebaseAccountProblem
import com.udnahc.opentasks.data.auth.FirebaseCredential
import com.udnahc.opentasks.data.auth.firebaseTestClient
import com.udnahc.opentasks.data.auth.pocketBaseResponse
import com.udnahc.opentasks.data.auth.requiredString
import com.udnahc.opentasks.data.auth.syncOwner
import com.udnahc.opentasks.data.auth.testSession
import com.udnahc.opentasks.data.settings.RoomAccountStateStore
import com.udnahc.opentasks.data.sync.adapters.NoteSyncAdapter
import com.udnahc.opentasks.data.sync.adapters.document
import com.udnahc.opentasks.data.sync.adapters.pageOf
import com.udnahc.opentasks.data.sync.adapters.recordOwner
import com.udnahc.opentasks.data.sync.adapters.withRecords
import com.udnahc.opentasks.data.sync.records.NoteRecord
import com.udnahc.opentasks.data.sync.records.toNoteRecord
import com.udnahc.opentasks.testutil.testNote
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ServerSeedExecutorTest {
    @Test
    fun finishUsesTheExactImportObservedBetweenLastSeedAndFirstVerification() = runTest {
        firebaseTestClient { error("Unexpected request") }.use { client ->
            val session = client.testSession()
            val importing = FirebaseMarker(FirebaseNamespaceState.IMPORTING, "seed", "8")
            val markers = listOf(
                importing, importing.copy(importId = "other"), importing.copy(state = FirebaseNamespaceState.READY),
            )
            for (afterSeed in markers) {
                val calls = mutableListOf<String>()
                var marker = importing.copy(updateTime = "0")
                val reservation = object : SyncNamespace by session.namespace {
                    override suspend fun read(): FirebaseMarker {
                        calls += "read:${marker.updateTime}"
                        return marker
                    }

                    override suspend fun finish(importId: String) {
                        calls += "finish:$importId"
                        marker = importing.copy(state = FirebaseNamespaceState.READY, updateTime = "9")
                    }
                }
                val pass = SyncPassContext(object : BackendSession by session {
                    override val namespace = reservation
                }, importId = "seed")
                val executor = ServerSeedExecutor(testAdapters { operation, _ ->
                    calls += operation
                    if (operation == "seed:${firebaseCollections.last()}") marker = afterSeed
                })
                val digest = executor.inventory().digest
                val seeded = listOf("read:0") + firebaseCollections.map { "seed:$it" } + "read:8"
                if (afterSeed == importing) {
                    executor.resume(pass, digest) { calls += "verified" }
                    val verify = firebaseCollections.map { "verify:$it" }
                    assertEquals(seeded + verify + "verified" + "finish:seed" + "read:9", calls)
                    calls.clear()
                    executor.resume(pass, digest)
                    assertEquals(listOf("read:9") + verify + "read:9", calls)
                } else {
                    val failure = assertFailsWith<FirebaseAccountProblem> { executor.resume(pass, digest) }
                    assertEquals(FirebaseAccountFailure.SETUP_IN_PROGRESS, failure.reason)
                    assertEquals(seeded, calls)
                }
            }
        }
    }

    @Test
    fun oversizedNoteBlocksPreviewAndConfirmationWithoutFreezingLocalWork() = runTest {
        withRecords { db ->
            AccountFixture().use { f ->
                val namespace = Namespace(f)
                val notes = NoteSyncAdapter(db)
                val adapters = f.adapters.map { if (it.collectionName == "notes") notes else it }
                val executor = ServerSeedExecutor(adapters)
                val repository = f.repository(seedExecutor = executor)
                val local = assertIs<AccountSessionState.LocalOnly>(repository.startLocalOnly())
                RoomAccountStateStore(db).writeCacheBinding(local.binding)
                val original = executor.inventory(CacheMode.POCKETBASE_V1)
                val escaped = testNote("large", content = "\\".repeat(600_000))
                db.noteDao().insert(escaped)
                assertEquals(1, executor.inventory(CacheMode.FIREBASE).counts["notes"])
                val escapedPreview = assertFailsWith<FirebaseAccountProblem> {
                    executor.inventory(CacheMode.POCKETBASE_V1)
                }
                val escapedConfirm = assertFailsWith<FirebaseAccountProblem> {
                    executor.requireSource(original.digest, CacheMode.POCKETBASE_V1)
                }
                assertEquals(FirebaseAccountFailure.TOO_LARGE, escapedPreview.reason)
                assertEquals(FirebaseAccountFailure.TOO_LARGE, escapedConfirm.reason)
                assertEquals(escaped, db.noteDao().getUnsynced().single())
                assertEquals(0, namespace.commits)
                assertNull(f.store.transition)
                assertEquals(local, repository.sessionState.value)

                val removed = escaped.copy(isDeleted = true, updatedAt = escaped.updatedAt + 1)
                db.noteDao().upsert(removed)
                val previewAfterDelete = executor.inventory(CacheMode.POCKETBASE_V1)
                assertEquals(1, previewAfterDelete.counts["notes"])
                val digest = previewAfterDelete.digest
                executor.requireSource(digest, CacheMode.POCKETBASE_V1)
                assertTrue(notes.localInventory().getValue(removed.id).length > POCKETBASE_SERIALIZED_LIMIT)
                val wire = removed.toNoteRecord().writeFields(NoteRecord.serializer(), pocketBase = true)
                val payload = JsonObject(wire).toString()
                assertEquals(JsonPrimitive(""), wire["content"])
                assertEquals(payload, notes.localInventory(pocketBase = true)[removed.id])
                var remote: JsonObject? = null
                var phase = "importing"
                withPocketBase({ request ->
                    val body = request.pocketBaseBody()
                    val action = body.requiredString("action")
                    val sequence = if (remote == null) 8L else 9L
                    when (action) {
                        "state", "ready" -> {
                            if (action == "ready") phase = "ready"
                            val marker = """"phase":"$phase","importId":"seed","digest":"$digest""""
                            respond(pocketBaseResponse(marker, sequence))
                        }
                        "page" -> {
                            val rows = JsonArray(listOfNotNull(remote))
                            respond(pocketBaseResponse(""""records":$rows,"hasMore":false""", sequence))
                        }
                        "get" -> respond(pocketBaseResponse(""""record":$remote""", sequence))
                        "write" -> {
                            assertNull(remote)
                            val write = body.getValue("writes").jsonArray.single().jsonObject
                            assertEquals(payload, write.requiredString("payload"))
                            val operation = body.requiredString("operationId")
                            remote = JsonObject(pocketBaseRow("notes", wire, importId = "seed") +
                                ("operationId" to JsonPrimitive(operation)))
                            respond(pocketBaseResponse(""""receipt":{"operationId":"$operation","importId":"seed","changes":[
                                {"collection":"notes","id":"large","revision":"1","changedAt":"9"}]}""", 9))
                        }
                        else -> error("Unexpected seed action")
                    }
                }) { session ->
                    val binding = session.binding
                    session.advance(AccountTransition(
                        local.binding.accountId, binding.accountId, binding.canonicalEndpoint, binding.serverInstanceId,
                        binding.capabilityVersion, binding.boundaryEpoch, AccountTransitionPhase.EXACT_SEED_PENDING,
                        AccountTransitionPurpose.LOCAL_UPLOAD, sourceEpoch = local.binding.boundaryEpoch,
                        importId = "seed", sourceDigest = digest, mode = binding.mode,
                    ))
                    val pass = SyncPassContext(session, importId = "seed")
                    executor.resume(pass, digest)
                    assertEquals("ready", phase)
                    assertEquals(payload, db.syncStateDao().record(pass.owner, "notes", removed.id)?.acknowledgedSnapshot)
                    assertEquals(removed.copy(isSynced = true), db.noteDao().findNoteByIdAnyState(removed.id))
                }

                db.noteDao().upsert(escaped.copy(content = "Editable"))
                repository.prepareLocalUpload("a@example.test", "example")
                val note = testNote("large").copy(content = "x".repeat(1_050_000))
                db.noteDao().upsert(note)

                val confirm = assertFailsWith<FirebaseAccountProblem> { repository.confirmLocalUpload() }
                assertEquals(FirebaseAccountFailure.TOO_LARGE, confirm.reason)
                val preview = assertFailsWith<FirebaseAccountProblem> {
                    repository.prepareLocalUpload("a@example.test", "example")
                }
                assertEquals(FirebaseAccountFailure.TOO_LARGE, preview.reason)
                assertEquals(0, namespace.commits)
                assertNull(f.store.transition)
                assertNull(f.tokens.pending)
                assertEquals(local, repository.sessionState.value)
                assertEquals(local, f.repository().restoreSession())
                assertEquals(note, db.noteDao().getUnsynced().single())

                val deleted = note.copy(isDeleted = true, updatedAt = note.updatedAt + 1)
                db.noteDao().upsert(deleted)
                val retry = repository.prepareLocalUpload("a@example.test", "example")
                assertEquals(1, retry.counts["notes"])
                repository.cancelLocalUpload()
                assertEquals(0, namespace.commits)
                assertEquals(deleted, db.noteDao().getUnsynced().single())
            }
        }
    }

    @Test
    fun populatedReservedAndCancelledPreviewsKeepLocalAndMakeNoWrites() = runTest {
        for (marker in listOf(testMarker(), testMarker(state = "importing", operation = "other"), null)) {
            AccountFixture().use { f ->
                val namespace = Namespace(f)
                namespace.marker = marker
                val repository = f.repository()
                val local = repository.startLocalOnly()
                val preview = repository.prepareLocalUpload("a@example.test", "example")
                assertEquals(marker != null, preview.populated)
                assertEquals(firebaseCollections.associateWith { 2 }, preview.counts)
                assertFalse(preview.toString().contains("private-value"))
                repository.cancelLocalUpload()
                assertFailsWith<FirebaseAccountProblem> { repository.confirmLocalUpload() }
                assertEquals(local, repository.sessionState.value)
                assertNull(f.tokens.pending)
                assertNull(f.tokens.active)
                assertEquals(0, namespace.commits)
            }
        }
    }

    @Test
    fun previewRechecksContentIncludingTombstonesWithoutDependingOnRowOrder() = runTest {
        AccountFixture().use { f ->
            val namespace = Namespace(f)
            val repository = f.repository()
            val local = repository.startLocalOnly()
            repository.prepareLocalUpload("a@example.test", "example")
            val executor = ServerSeedExecutor(f.adapters)
            val original = executor.inventory()
            f.adapters.first().inventory = f.adapters.first().inventory.toList().reversed().toMap()
            assertEquals(original, executor.inventory())
            f.adapters.first().inventory += "deleted" to "changed"
            val failure = assertFailsWith<FirebaseAccountProblem> { repository.confirmLocalUpload() }
            assertEquals(FirebaseAccountFailure.SOURCE_CHANGED, failure.reason)
            assertEquals(0, namespace.commits)
            assertEquals(local, repository.sessionState.value)
            assertNull(f.store.transition)
        }
    }

    @Test
    fun missingSourceImageAtConfirmationCannotReserveOrWrite() = runTest {
        AccountFixture().use { f ->
            val namespace = Namespace(f)
            val repository = f.repository()
            val local = repository.startLocalOnly()
            repository.prepareLocalUpload("a@example.test", "example")
            f.adapters.single { it.collectionName == "attachments" }.inventoryFailure = IOException("missing")
            val failure = assertFailsWith<FirebaseAccountProblem> { repository.confirmLocalUpload() }
            assertEquals(FirebaseAccountFailure.INVALID_FILE, failure.reason)
            assertEquals(0, namespace.commits)
            assertEquals(local, repository.sessionState.value)
            assertNull(f.store.transition)
            assertNull(f.tokens.pending)
        }
    }

    @Test
    fun anotherClaimBetweenPreflightAndTransactionWinsWithoutLocalAdoption() = runTest {
        AccountFixture().use { f ->
            val namespace = Namespace(f)
            val repository = f.repository()
            val local = repository.startLocalOnly()
            repository.prepareLocalUpload("a@example.test", "example")
            namespace.race = true
            val failure = assertFailsWith<FirebaseAccountProblem> { repository.confirmLocalUpload() }
            assertEquals(FirebaseAccountFailure.POPULATED, failure.reason)
            assertEquals(0, namespace.commits)
            assertTrue(namespace.queries >= firebaseCollections.size * 2)
            assertEquals(local, repository.sessionState.value)
            assertEquals(local, f.repository().restoreSession())
            assertNull(f.store.transition)
            assertNull(f.tokens.pending)
            assertTrue(f.calls.none { it.startsWith("seed:") })
        }
    }

    @Test
    fun interruptedReservationAndLostReadyResponseResumeOnlyTheOriginalImport() = runTest {
        for (interrupted in listOf(1, 2)) {
            AccountFixture().use { f ->
                val namespace = Namespace(f)
                namespace.loseReply = interrupted
                val repository = f.repository()
                repository.startLocalOnly()
                repository.prepareLocalUpload("a@example.test", "example")
                assertFailsWith<FirebaseAccountProblem> { repository.confirmLocalUpload() }
                assertIs<AccountSessionState.Transitioning>(repository.sessionState.value)
                val operation = assertNotNull(f.store.transition?.importId)
                assertTrue(namespace.marker.orEmpty().contains(operation))
                assertEquals(operation.takeIf { interrupted == 2 }, f.store.readBackendSettings().verifiedImportId)
                namespace.loseReply = null
                val restored = assertIs<AccountSessionState.Authenticated>(f.repository().restoreSession())
                assertEquals(restored.binding.syncOwner(), FirebaseCredential.decode(f.tokens.active)?.owner)
                assertNull(f.store.transition)
                assertNull(f.store.readBackendSettings().verifiedImportId)
                assertEquals(2, namespace.commits)
                assertEquals(firebaseCollections.map { "seed:$it" }, f.calls.filter { it.startsWith("seed:") })
                val verification = firebaseCollections.map { "verify:$it" }
                assertEquals(verification, f.calls.filter { it.startsWith("verify:") })
            }
        }
    }

    @Test
    fun verifiedReadyRecoveryLeavesACompetingEditForOrdinaryPull() = runTest {
        withRecords { db ->
            val note = testNote("seeded")
            db.noteDao().insert(note)
            val notes = NoteSyncAdapter(db)
            val executor = ServerSeedExecutor(testAdapters().map { if (it.collectionName == "notes") notes else it })
            val digest = executor.inventory(CacheMode.FIREBASE).digest
            var page = ""
            var reads = 0
            firebaseTestClient { request ->
                assertTrue(request.url.encodedPath.endsWith(":runQuery"))
                reads++
                respond(page)
            }.use { client ->
                val session = client.testSession(epoch = recordOwner.epoch)
                var proof: String? = null
                var marker = FirebaseMarker(FirebaseNamespaceState.IMPORTING, "seed", "1")
                val reservation = object : SyncNamespace by session.namespace {
                    override suspend fun read() = marker
                    override suspend fun finish(importId: String) {
                        assertEquals("seed", importId)
                        assertEquals(importId, proof)
                        marker = marker.copy(state = FirebaseNamespaceState.READY, updateTime = "2")
                        throw IOException("lost finish response")
                    }
                }
                val pass = SyncPassContext(object : BackendSession by session {
                    override val namespace = reservation
                }, importId = "seed")
                page = pageOf(pass.document("notes", note.toNoteRecord().fields(NoteRecord.serializer())))
                assertFailsWith<IOException> {
                    executor.resume(pass, digest) { throw IOException("proof persistence failed") }
                }
                assertEquals(FirebaseNamespaceState.IMPORTING, marker.state)
                assertFailsWith<IOException> {
                    executor.resume(pass, digest) {
                        assertEquals(1L, db.syncStateDao().record(recordOwner, "notes", note.id)?.acknowledgedRevision)
                        proof = pass.importId
                    }
                }
                val normal = SyncPassContext(session)
                val edited = note.copy(title = "Edited after ready", updatedAt = note.updatedAt + 1)
                page = pageOf(normal.document("notes", edited.toNoteRecord().fields(NoteRecord.serializer()), 2))
                val unverified = assertFailsWith<BackendException> { executor.resume(pass, digest) }
                assertEquals(BackendFailure.STALE, unverified.failure)
                val wrong = assertFailsWith<FirebaseAccountProblem> { executor.resume(pass, digest, "another") }
                assertEquals(FirebaseAccountFailure.SETUP_IN_PROGRESS, wrong.reason)
                val changed = assertFailsWith<FirebaseAccountProblem> { executor.resume(pass, "wrong-digest", proof) }
                assertEquals(FirebaseAccountFailure.SOURCE_CHANGED, changed.reason)
                val before = reads
                executor.resume(pass, digest, proof)
                assertEquals(before, reads)
                assertEquals(note.copy(isSynced = true), db.noteDao().getNoteById(note.id))
                notes.pull(normal)
                assertEquals(edited.copy(isSynced = true), db.noteDao().getNoteById(note.id))
                assertEquals(2L, db.syncStateDao().record(recordOwner, "notes", note.id)?.acknowledgedRevision)
            }
        }
    }

    @Test
    fun interruptedSeedKeepsItsSourceFrozenAndRejectsAChangedReservation() = runTest {
        AccountFixture().use { f ->
            val namespace = Namespace(f)
            val repository = f.repository()
            val source = assertIs<AccountSessionState.LocalOnly>(repository.startLocalOnly())
            repository.prepareLocalUpload("a@example.test", "example")
            f.failOperation = "seed:attachments"
            assertFailsWith<FirebaseAccountProblem> { repository.confirmLocalUpload() }
            assertEquals(AccountTransitionPhase.EXACT_SEED_PENDING, f.store.transition?.phase)
            assertEquals(source.binding, f.store.binding)
            assertFailsWith<FirebaseAccountProblem> { repository.cancelLocalUpload() }
            assertFailsWith<FirebaseAccountProblem> { repository.clearLocalData() }
            val original = namespace.marker
            f.failOperation = null
            namespace.marker = testMarker(state = "importing", operation = "another")
            assertFailsWith<FirebaseAccountProblem> { f.repository().restoreSession() }
            assertEquals(1, namespace.commits)
            namespace.marker = original
            f.failOperation = "verify:notes"
            assertFailsWith<FirebaseAccountProblem> { f.repository().restoreSession() }
            assertEquals(1, namespace.commits)
            assertNull(f.store.readBackendSettings().verifiedImportId)
            f.failOperation = null
            assertIs<AccountSessionState.Authenticated>(f.repository().restoreSession())
            assertEquals(2, namespace.commits)
        }
    }

    private class Namespace(f: AccountFixture) {
        var marker: String? = null
        var race = false
        var loseReply: Int? = null
        var commits = 0
        var queries = 0

        init {
            f.adapters.forEach { it.inventory = mapOf("active" to "private-value", "deleted" to "tombstone") }
            f.onFirestore = { request ->
                val path = request.url.encodedPath
                when {
                    path.endsWith(":runQuery") -> {
                        queries++
                        respond("""[{"readTime":"$TEST_READ_TIME"}]""")
                    }
                    path.endsWith(":beginTransaction") -> respond("""{"transaction":"tx"}""")
                    path.endsWith(":rollback") -> respond("{}")
                    path.endsWith(":batchGet") -> {
                        if (race) marker = testMarker(state = "importing", operation = "other")
                        val owner = "projects/test-project/databases/(default)/documents/users/owner"
                        val row = marker?.let { """"found":$it""" } ?: """"missing":"$owner""""
                        respond("""[{"readTime":"$TEST_READ_TIME",$row}]""")
                    }
                    path.endsWith(":commit") -> {
                        val body = request.body.toByteArray().decodeToString()
                        val operation = assertNotNull(f.store.transition?.importId)
                        assertTrue(operation in body)
                        val state = if (commits == 0) "importing" else "ready"
                        assertTrue(state in body)
                        marker = testMarker(state = state, operation = operation)
                        commits++
                        if (loseReply == commits) throw IOException("lost reply")
                        respond("""{"writeResults":[{"updateTime":"$TEST_READ_TIME"}]}""")
                    }
                    path.endsWith("/users/owner") -> {
                        if (loseReply == commits) throw IOException("temporarily offline")
                        val current = marker
                        if (current == null) respond("""{"error":{"status":"NOT_FOUND"}}""", HttpStatusCode.NotFound)
                        else respond(current)
                    }
                    else -> error("Unexpected Firestore request")
                }
            }
        }
    }
}
