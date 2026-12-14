package com.udnahc.opentasks.data.sync

import com.udnahc.opentasks.data.auth.BackendException
import com.udnahc.opentasks.data.auth.BackendFailure
import com.udnahc.opentasks.data.auth.BackendSession
import com.udnahc.opentasks.data.auth.FirebaseClient
import com.udnahc.opentasks.data.auth.FirebaseException
import com.udnahc.opentasks.data.auth.FirebaseFailure
import com.udnahc.opentasks.data.auth.MutexAccountMutationGate
import com.udnahc.opentasks.data.auth.firebaseTestClient
import com.udnahc.opentasks.data.auth.testSession
import com.udnahc.opentasks.data.model.SyncOwner
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

internal class RecordingAdapter(
    override val collectionName: String,
    private val call: suspend (String, SyncPassContext) -> Unit,
) : FirebaseSyncAdapter {
    var inventory = emptyMap<String, String>()
    var inventoryFailure: Exception? = null
    override suspend fun localInventory(): Map<String, String> {
        inventoryFailure?.let { throw it }
        return inventory
    }
    override suspend fun pull(pass: SyncPassContext) = call("pull:$collectionName", pass)
    override suspend fun push(pass: SyncPassContext) = call("push:$collectionName", pass)
    override suspend fun seed(pass: SyncPassContext) = call("seed:$collectionName", pass)
    override suspend fun verifySeed(pass: SyncPassContext) = call("verify:$collectionName", pass)
}

internal fun testAdapters(call: suspend (String, SyncPassContext) -> Unit = { _, _ -> }) =
    firebaseCollections.reversed().map { RecordingAdapter(it, call) }

internal fun FirebaseClient.testPass(importId: String? = null) =
    SyncPassContext(testSession(), SyncOwner(options.projectId, "owner", 1L), importId)

internal const val TEST_READ_TIME = "2026-01-02T00:00:00.000000001Z"

internal fun testMarker(uid: String = "owner", state: String = "ready", operation: String? = null): String {
    val importField = if (operation == null) "" else ""","importId":{"stringValue":"$operation"}"""
    return """{"name":"projects/test-project/databases/(default)/documents/users/$uid","updateTime":"$TEST_READ_TIME",
        "fields":{"schemaVersion":{"integerValue":"1"},"state":{"stringValue":"$state"}$importField}}"""
}

internal fun testSyncService(
    pass: () -> SyncPassContext?,
    adapters: List<FirebaseSyncAdapter> = testAdapters(),
    pristine: Boolean = false,
    rejected: suspend (SyncPassContext) -> Boolean = { false },
) = SyncService(adapters, MutexAccountMutationGate(), pass, { pristine }, rejected)

class SyncServiceTest {
    @Test
    fun unclaimedPassWithholdsACompetingImportUntilReadyIncludingAttachmentPages() = runTest {
        for (collection in listOf("categories", "attachments")) {
            var reads = 0
            var marker: String? = null
            val path = "projects/test-project/databases/(default)/documents/users/owner/$collection/a"
            firebaseTestClient { request ->
                if (request.url.encodedPath.endsWith(":runQuery")) {
                    if (marker == null) marker = testMarker(state = "importing", operation = "other")
                    respond(
                        """[{"readTime":"$TEST_READ_TIME","document":{"name":"$path","updateTime":"$TEST_READ_TIME",
                            "fields":{"id":{"stringValue":"a"},"revision":{"integerValue":"1"},
                            "operationId":{"stringValue":"seed"},"importId":{"stringValue":"other"},
                            "changedAt":{"timestampValue":"$TEST_READ_TIME"}}}}]"""
                    )
                } else {
                    reads++
                    val current = marker
                    if (current == null) respond("""{"error":{"status":"NOT_FOUND"}}""", HttpStatusCode.NotFound)
                    else respond(current)
                }
            }.use { client ->
                val pass = client.testPass()
                val accepted = mutableListOf<String>()
                val service = testSyncService({ pass }, testAdapters { operation, actual ->
                    if (operation == "pull:$collection") {
                        val page = actual.gateway.page(collection)
                        accepted += page.records.single().id
                    }
                })
                val race = assertFailsWith<FirebaseException> { service.syncAll() }
                assertEquals(FirebaseFailure.STALE, race.failure)
                assertTrue(accepted.isEmpty())
                assertEquals(2, reads)
                assertTrue(marker != null)
                marker = testMarker(state = "ready", operation = "other")
                service.syncAll()
                assertEquals(listOf("a"), accepted)
                assertEquals(3, reads)
            }
        }
    }

    @Test
    fun emptyPageLeavesFirstClaimToTheWriteTransaction() = runTest {
        var markerReads = 0
        firebaseTestClient { request ->
            if (request.url.encodedPath.endsWith(":runQuery")) {
                respond("""[{"readTime":"$TEST_READ_TIME"}]""")
            } else {
                markerReads++
                respond("""{"error":{"status":"NOT_FOUND"}}""", HttpStatusCode.NotFound)
            }
        }.use { client ->
            val pass = client.testPass()
            var pushed = false
            val service = testSyncService({ pass }, testAdapters { operation, actual ->
                if (operation == "pull:notes") assertTrue(actual.gateway.page("notes").records.isEmpty())
                if (operation == "push:notes") pushed = true
            })
            service.syncAll()
            assertTrue(pushed)
            assertEquals(1, markerReads)
        }
    }

    @Test
    fun oversizedNoteInALaterWrappedCollectionFailureKeepsItsOutcome() = runTest {
        firebaseTestClient { respond(testMarker()) }.use { client ->
            val pass = client.testPass()
            val service = testSyncService({ pass }, testAdapters { operation, _ ->
                if (operation == "pull:tags") error("first failure")
                if (operation == "push:notes") {
                    throw SyncAdapterException("write", FirebaseException(FirebaseFailure.TOO_LARGE))
                }
            })
            val error = assertFailsWith<SyncException> { service.syncAll() }
            assertEquals(listOf("tags", "notes"), error.failures.map { it.collectionName })
            assertEquals(SyncOutcome.TooLarge, service.outcome.value)
        }
    }

    @Test
    fun orderedInitialPullAndNormalPassUseTheExactSessionAndSkipPristineInboxPush() = runTest {
        firebaseTestClient { respond(testMarker()) }.use { client ->
            val pass = client.testPass()
            val calls = mutableListOf<String>()
            val service = testSyncService({ pass }, testAdapters { operation, actual ->
                assertSame(pass, actual)
                calls += operation
            }, pristine = true)
            service.initialPullWithinMutation(pass)
            assertEquals(firebaseCollections.map { "pull:$it" }, calls)
            calls.clear()
            service.syncAll()
            assertEquals(firebaseCollections.flatMap { listOf("pull:$it", "push:$it") } - "push:categories", calls)
            assertEquals(SyncOutcome.Success, service.outcome.value)
        }
    }

    @Test
    fun failedParentStopsDependentWritesAndIndependentCollectionsStillRun() = runTest {
        firebaseTestClient { respond(testMarker()) }.use { client ->
            val pass = client.testPass()
            val calls = mutableListOf<String>()
            val service = testSyncService({ pass }, testAdapters { operation, _ ->
                calls += operation
                if (operation == "pull:categories") error("private detail")
            })
            val failure = assertFailsWith<SyncException> { service.syncAll() }
            assertEquals("categories", failure.failures.single().collectionName)
            assertEquals(1L, failure.boundary?.boundaryEpoch)
            assertFalse(failure.message.orEmpty().contains("private detail"))
            assertFalse(calls.any { it == "push:categories" || it.endsWith(":tasks") || it.endsWith(":attachments") ||
                it.endsWith(":task_tags") || it.endsWith(":task_completions") })
            assertTrue("push:notes" in calls && "push:countdowns" in calls)
            assertEquals(SyncOutcome.Failed, service.outcome.value)
        }
    }

    @Test
    fun confirmedReplacementOnFirstReadIsReportedOnlyForAnActiveSyncAndClearedBySuccess() = runTest {
        firebaseTestClient { respond(testMarker()) }.use { client ->
            val session = client.testSession()
            val replacement = BackendException(BackendFailure.DENIED, destinationChanged = true)
            var failure: BackendException? = replacement
            val pass = SyncPassContext(object : BackendSession by session {
                override val namespace = object : SyncNamespace by session.namespace {
                    override suspend fun read(): FirebaseMarker? {
                        failure?.let { throw it }
                        return session.namespace.read()
                    }
                }
            })
            val changes = mutableListOf<Boolean>()
            val service = SyncService(
                testAdapters(), MutexAccountMutationGate(), { pass }, { false },
                onAuthenticationRejected = { fail("Unexpected credential rejection") },
                onDestinationChanged = { actual, changed ->
                    assertSame(pass, actual)
                    changes += changed
                },
            )
            assertSame(replacement, assertFailsWith<BackendException> { service.initialPullWithinMutation(pass) })
            assertTrue(changes.isEmpty())
            assertSame(replacement, assertFailsWith<BackendException> { service.syncAll() })
            assertEquals(SyncOutcome.Failed, service.outcome.value)
            assertEquals(listOf(true), changes)

            failure = BackendException(BackendFailure.DENIED)
            assertFailsWith<BackendException> { service.syncAll() }
            assertEquals(SyncOutcome.Failed, service.outcome.value)
            failure = null
            service.initialPullWithinMutation(pass)
            assertEquals(listOf(true), changes)
            service.syncAll()
            assertEquals(listOf(true, false), changes)
            assertEquals(SyncOutcome.Success, service.outcome.value)
        }
    }

    @Test
    fun replacementDuringAttachmentPullStopsBeforeTaskTags() = runTest {
        firebaseTestClient { respond(testMarker()) }.use { client ->
            val pass = client.testPass()
            val replacement = BackendException(BackendFailure.DENIED, destinationChanged = true)
            val calls = mutableListOf<String>()
            val service = testSyncService({ pass }, testAdapters { operation, _ ->
                calls += operation
                if (operation == "pull:attachments") throw replacement
                if (operation == "pull:task_tags") throw BackendException(BackendFailure.REJECTED)
            }) { fail("Unexpected credential rejection") }
            val failure = assertFailsWith<SyncException> { service.syncAll() }
            assertSame(replacement, failure.failures.single().cause)
            assertEquals("pull:attachments", calls.last())
            assertEquals(SyncOutcome.Failed, service.outcome.value)
        }
    }

    @Test
    fun laterWrappedDestinationChangeCannotNotifyAReplacementPass() = runTest {
        firebaseTestClient { respond(testMarker()) }.use { client ->
            val original = client.testPass()
            var active = original
            var switchPass = false
            val changes = mutableListOf<Boolean>()
            val calls = mutableListOf<String>()
            val adapters = testAdapters { operation, _ ->
                calls += operation
                if (operation == "pull:tags") error("first failure")
                if (operation == "push:notes") {
                    if (switchPass) active = client.testPass()
                    throw SyncAdapterException("write", BackendException(BackendFailure.DENIED, destinationChanged = true))
                }
                if (operation == "pull:countdowns") throw BackendException(BackendFailure.REJECTED)
            }
            val service = SyncService(
                adapters, MutexAccountMutationGate(), { active }, { false },
                onAuthenticationRejected = { fail("Unexpected credential rejection") },
                onDestinationChanged = { actual, changed ->
                    assertSame(original, actual)
                    changes += changed
                },
            )
            val error = assertFailsWith<SyncException> { service.syncActiveClientWithinMutation() }
            assertEquals(listOf("tags", "notes"), error.failures.map { it.collectionName })
            assertEquals("push:notes", calls.last())
            assertEquals(SyncOutcome.Failed, service.outcome.value)
            assertEquals(listOf(true), changes)
            switchPass = true
            calls.clear()
            assertFailsWith<SyncException> { service.syncAll() }
            assertEquals("push:notes", calls.last())
            assertEquals(listOf(true), changes)
        }
    }

    @Test
    fun confirmedRejectionStopsThePassAndStaleRequestsDoNotRunForTheNextSession() = runTest {
        var requests = 0
        firebaseTestClient { requests++; respond(testMarker()) }.use { client ->
            val original = client.testPass()
            var active = original
            var callbacks = 0
            val service = testSyncService({ active }, testAdapters { _, _ ->
                throw FirebaseException(FirebaseFailure.REJECTED)
            }) {
                assertSame(original, it)
                callbacks++
                true
            }
            assertFailsWith<SyncAuthenticationRejectedException> { service.syncAll() }
            assertEquals(SyncOutcome.ReauthenticationRequired, service.outcome.value)
            active = client.testPass()
            service.syncAll(original)
            assertEquals(1, callbacks)
            assertEquals(1, requests)
        }
    }

    @Test
    fun onlyTheExecutingPassOwnsOutcomeAndCancellationResetsIt() = runTest {
        firebaseTestClient { respond(testMarker()) }.use { client ->
            val pass = client.testPass()
            val started = CompletableDeferred<Unit>()
            val blocked = CompletableDeferred<Unit>()
            val service = testSyncService({ pass }, testAdapters { _, _ ->
                started.complete(Unit)
                blocked.await()
            })
            val executing = async { service.syncAll() }
            started.await()
            val queued = async { service.syncAll() }
            queued.cancelAndJoin()
            assertEquals(SyncOutcome.Syncing, service.outcome.value)
            executing.cancelAndJoin()
            assertEquals(SyncOutcome.Idle, service.outcome.value)
            assertFailsWith<CancellationException> {
                service.runExclusiveReset({}) {
                    assertFalse(service.syncActiveClientWithinMutation())
                    throw CancellationException()
                }
            }
            assertEquals(SyncOutcome.Idle, service.outcome.value)
        }
    }
}
