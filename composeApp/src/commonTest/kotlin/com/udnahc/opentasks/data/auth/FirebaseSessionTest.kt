package com.udnahc.opentasks.data.auth

import com.udnahc.opentasks.data.model.SyncOwner
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FirebaseSessionTest {
    private fun credential(value: String) = FirebaseCredential(SyncOwner("test-project", "owner", 1), value).encode()

    private val fresh = firebaseTestIdToken()
    private val rotated = """{"user_id":"owner","refresh_token":"rotated","id_token":"$fresh","expires_in":"3600"}"""
    private val rejected = """{"error":{"message":"INVALID_REFRESH_TOKEN"}}"""

    private suspend fun FirebaseSession.fetch() =
        request(FirebaseService.FIRESTORE, "v1/test")

    @Test
    fun factoryPinsTheVerifiedCandidateToItsDestinationAndClosesTheSession() = runTest {
        val state = FakeAccountStateStore()
        val tokens = TestFirebaseTokenStore()
        val config = BackendConfig.Firebase("test-project", "test-api-key", "test-project.firebasestorage.app")
        val target = config.binding("owner", 2)
        val factory: BackendSessionFactory = FirebaseSessionFactory(state, tokens, MutexAccountMutationGate()) {
            firebaseTestClient { request ->
                when (request.url.encodedPath) {
                    "/v1/accounts:signInWithPassword" ->
                        respond("""{"localId":"owner","idToken":"$fresh","refreshToken":"new","expiresIn":"3600"}""")
                    "/v1/accounts:lookup" -> respond("""{"users":[{"localId":"owner"}]}""")
                    else -> error("Unexpected request")
                }
            }
        }
        assertFailsWith<IllegalArgumentException> {
            factory.open(config, 2, BackendSlot.PENDING, target, null, "other")
        }
        val provider = factory.open(config, 2, BackendSlot.PENDING, null, null, null)
        val pass = provider.use {
            it.signIn("a@example.test", "password")
            assertTrue(it.ownsPending(tokens.pending))
            assertNull(tokens.active)
            assertFailsWith<IllegalArgumentException> { it.activate(target.copy(accountId = "other")) }
            tokens.promotePendingToken()
            state.writeCacheBinding(target)
            it.activate(target)
        }
        assertEquals(target.asAccountBoundary(), pass.boundary)
        assertEquals(target.syncOwner(), pass.owner)
        assertTrue(pass.session.ownsCredential(tokens.active))
        assertEquals(BackendFailure.STALE, assertFailsWith<BackendException> { pass.session.refresh() }.failure)
    }

    @Test
    fun refreshUnderHeldGateAndContenderShareOneRotation() = runTest {
        val gate = MutexAccountMutationGate()
        val store = TestFirebaseTokenStore(credential("old+/="), "candidate")
        val gateHeld = CompletableDeferred<Unit>()
        val contenderStarted = CompletableDeferred<Unit>()
        var renewals = 0
        var lookups = 0
        var reads = 0
        firebaseTestClient { request ->
            if (request.url.host == "securetoken.googleapis.com") {
                renewals++
                assertEquals("/v1/token", request.url.encodedPath)
                assertEquals("grant_type=refresh_token&refresh_token=old%2B%2F%3D", request.body.toByteArray().decodeToString())
                respond(rotated)
            } else if (request.url.host == "identitytoolkit.googleapis.com") {
                lookups++
                assertEquals("/v1/accounts:lookup", request.url.encodedPath)
                assertEquals("""{"idToken":"$fresh"}""", request.body.toByteArray().decodeToString())
                assertEquals(credential("old+/="), store.active)
                respond("""{"users":[{"localId":"owner"}]}""")
            } else {
                reads++
                assertEquals("Bearer $fresh", request.headers[HttpHeaders.Authorization])
                respond("{}")
            }
        }.use { client ->
            val auth = FirebaseAccountAuthenticator(client, store, gate) { true }
            val session = FirebaseSession(
                auth,
                FirebaseIdentity(client.options.projectId, "owner", 1, FirebaseSlot.ACTIVE),
                FirebaseTokens("expired", "old+/=", "1"),
            )
            val contender = async {
                gateHeld.await()
                contenderStarted.complete(Unit)
                session.fetch()
            }
            gate.withExclusive {
                gateHeld.complete(Unit)
                contenderStarted.await()
                session.fetch()
            }
            contender.await()
            assertEquals(1, renewals)
            assertEquals(1, lookups)
            assertEquals(2, reads)
            assertEquals(credential("rotated"), store.active)
            assertEquals("candidate", store.pending)
        }
    }

    @Test
    fun refreshCannotCacheAnotherProjectOrAnUnverifiedUid() = runTest {
        val store = TestFirebaseTokenStore(credential("old"))
        var renewals = 0
        var lookups = 0
        firebaseTestClient { request ->
            when (request.url.encodedPath) {
                "/v1/token" -> if (++renewals == 1) {
                    respond(rotated.replace(fresh, firebaseTestIdToken(projectId = "other-project")))
                } else respond(rotated)
                "/v1/accounts:lookup" -> {
                    lookups++
                    respond("""{"users":[{"localId":"other"}]}""")
                }
                else -> error("No data request may use an unverified token")
            }
        }.use { client ->
            val session = FirebaseAccountAuthenticator(client, store, MutexAccountMutationGate()) { true }
                .restore("owner", 1, FirebaseSlot.ACTIVE)
            repeat(2) {
                assertEquals(FirebaseFailure.MALFORMED, assertFailsWith<FirebaseException> { session.fetch() }.failure)
                assertEquals(credential("old"), store.active)
            }
            assertEquals(2, renewals)
            assertEquals(1, lookups)
        }
    }

    @Test
    fun invalidationDiscardsBothLateSuccessAndLateRejection() = runTest {
        for (success in listOf(true, false)) {
            var generation = 1L
            val store = TestFirebaseTokenStore(credential("old"))
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            firebaseTestClient {
                started.complete(Unit)
                release.await()
                if (success) respond(rotated) else respond(rejected, HttpStatusCode.BadRequest)
            }.use { client ->
                val auth = FirebaseAccountAuthenticator(client, store, MutexAccountMutationGate()) {
                    it.uid == "owner" && it.generation == generation
                }
                val session = auth.restore("owner", 1, FirebaseSlot.ACTIVE)
                val result = async { assertFailsWith<FirebaseException> { session.fetch() } }
                started.await()
                generation++
                store.active = "replacement"
                release.complete(Unit)
                assertEquals(FirebaseFailure.STALE, result.await().failure)
                assertEquals("replacement", store.active)
            }
        }
    }

    @Test
    fun onlyConfirmedRejectionClearsAndBlocksTheBoundSlot() = runTest {
        val store = TestFirebaseTokenStore("active", credential("candidate"))
        var requests = 0
        firebaseTestClient {
            when (++requests) {
                1 -> throw IOException("offline")
                2 -> respond(rejected, HttpStatusCode.ServiceUnavailable)
                3 -> respond(rotated.replace("owner", "other"))
                4 -> respond(rejected, HttpStatusCode.BadRequest)
                else -> error("Rejected session retried")
            }
        }.use { client ->
            val session = FirebaseAccountAuthenticator(client, store, MutexAccountMutationGate()) { true }
                .restore("owner", 1, FirebaseSlot.PENDING)
            for (failure in listOf(FirebaseFailure.CONNECTIVITY, FirebaseFailure.TEMPORARY, FirebaseFailure.MALFORMED)) {
                assertEquals(failure, assertFailsWith<FirebaseException> { session.fetch() }.failure)
                assertEquals(credential("candidate"), store.pending)
            }
            repeat(2) {
                assertEquals(FirebaseFailure.REJECTED, assertFailsWith<FirebaseException> { session.fetch() }.failure)
            }
            assertEquals(4, requests)
            assertNull(store.pending)
            assertEquals("active", store.active)
        }
    }

    @Test
    fun staleReplyCannotOverwriteOrClearAnotherCredentialInTheSameSlot() = runTest {
        for (success in listOf(true, false)) {
            val store = TestFirebaseTokenStore(credential("old"))
            firebaseTestClient {
                store.active = credential("new")
                if (success) respond(rotated) else respond(rejected, HttpStatusCode.BadRequest)
            }.use { client ->
                val session = FirebaseAccountAuthenticator(client, store, MutexAccountMutationGate()) { true }
                    .restore("owner", 1, FirebaseSlot.ACTIVE)
                assertEquals(FirebaseFailure.STALE, assertFailsWith<FirebaseException> { session.fetch() }.failure)
                assertEquals(credential("new"), store.active)
            }
        }
    }

    @Test
    fun cancellationPreservesTheRefreshCredential() = runTest {
        val store = TestFirebaseTokenStore(credential("active"))
        firebaseTestClient { throw CancellationException("cancelled") }.use { client ->
            val session = FirebaseAccountAuthenticator(client, store, MutexAccountMutationGate()) { true }
                .restore("owner", 1, FirebaseSlot.ACTIVE)
            assertFailsWith<CancellationException> { session.fetch() }
            assertEquals(credential("active"), store.active)
        }
    }
}
