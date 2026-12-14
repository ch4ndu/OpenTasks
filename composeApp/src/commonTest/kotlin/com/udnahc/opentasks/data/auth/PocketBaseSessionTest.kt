package com.udnahc.opentasks.data.auth

import com.udnahc.opentasks.data.sync.FirebaseNamespaceState
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal val pocketBaseConfig = BackendConfig.PocketBase("https://cloud.example.test:8443", "a".repeat(32))

internal fun pocketBaseHttp(handler: MockRequestHandler) = HttpClient(MockEngine) {
    followRedirects = false
    expectSuccess = false
    engine { addHandler(handler) }
}

internal fun pocketBaseResponse(extra: String, sequence: Long = 10, user: String = "owner") =
    """{"instance":"${pocketBaseConfig.instanceId}","userId":"$user","sequence":"$sequence",$extra}"""

internal fun capability(instance: String = pocketBaseConfig.instanceId) =
    """{"target":"0.40.6","protocol":1,"instance":"$instance"}"""

private fun passwordReply(uid: String = "owner") =
    """{"token":"new-token","record":{"collectionName":"users","id":"$uid"}}"""

private const val ready = """"phase":"ready","importId":"","digest":"""""
private const val empty = """"phase":"empty","importId":"","digest":"""""

class PocketBaseSessionTest {
    private val config = pocketBaseConfig
    private val binding = config.binding("owner", 2)
    private val active = PocketBaseToken("old-token", 9).encode(binding)

    @Test
    fun onlyVerifiedLocalHttpOriginsReachSignInAndSync() = runTest {
        val origin = "http://192.168.1.10:8090"
        val calls = mutableListOf<String>()
        val factory = PocketBaseSessionFactory(FakeAccountStateStore(), TestFirebaseTokenStore(), MutexAccountMutationGate()) {
            pocketBaseHttp { request ->
                val path = request.url.encodedPath
                assertEquals(origin + path, request.url.toString())
                calls.add(path)
                when (path) {
                    "/api/opentasks/v1/capabilities" -> {
                        assertNull(request.headers[HttpHeaders.Authorization])
                        respond(capability())
                    }
                    "/api/collections/users/auth-with-password" -> respond(passwordReply())
                    "/api/opentasks/v1/sync" -> {
                        assertEquals("new-token", request.headers[HttpHeaders.Authorization])
                        respond(pocketBaseResponse(ready))
                    }
                    else -> error("Unexpected request")
                }
            }
        }
        for (invalid in listOf("http://tasks.example", "http://203.0.113.1")) {
            assertEquals(AccountFailure.UNSUPPORTED, assertFailsWith<AccountProblem> {
                factory.testConnection(invalid)
            }.reason)
        }
        assertTrue(calls.isEmpty())
        val tested = factory.testConnection("$origin/")
        assertEquals(config.copy(origin = origin), tested)
        factory.open(tested, 2, BackendSlot.PENDING, null, null, null).use {
            it.signIn("a@example.test", "pass")
            assertEquals(tested.binding("owner", 2), it.session.binding)
        }
        assertEquals(listOf(
            "/api/opentasks/v1/capabilities", "/api/opentasks/v1/capabilities",
            "/api/collections/users/auth-with-password", "/api/opentasks/v1/sync",
        ), calls)
    }

    @Test
    fun setupAndSignInRejectChangedCapabilitiesBeforeSendingCredentials() = runTest {
        var result = capability()
        val factory = PocketBaseSessionFactory(FakeAccountStateStore(), TestFirebaseTokenStore(), MutexAccountMutationGate()) {
            pocketBaseHttp { request ->
                assertEquals(HttpMethod.Get, request.method)
                assertEquals("${config.origin}/api/opentasks/v1/capabilities", request.url.toString())
                assertNull(request.headers[HttpHeaders.Authorization])
                respond(result)
            }
        }
        assertEquals(config, factory.testConnection("${config.origin}/"))
        for (bad in listOf(
            "{}", capability("short"), capability().replace("0.40.6", "0.40.5"),
            capability().replace(":1,", ":\"1\","),
        )) {
            result = bad
            assertEquals(AccountFailure.UNSUPPORTED, assertFailsWith<AccountProblem> {
                factory.testConnection(config.origin)
            }.reason)
        }
        result = capability("b".repeat(32))
        factory.open(config, 2, BackendSlot.PENDING, null, null, null).use {
            assertEquals(BackendFailure.DENIED, assertFailsWith<BackendException> {
                it.signIn("a@example.test", "password")
            }.failure)
        }
    }

    @Test
    fun authenticatedStatePrecedesStagingAndOnlyThePromotedSessionMayRefresh() = runTest {
        val state = FakeAccountStateStore()
        val store = TestFirebaseTokenStore()
        var checks = 0
        val gate = MutexAccountMutationGate()
        val factory = PocketBaseSessionFactory(state, store, gate) {
            pocketBaseHttp { request ->
                assertFalse('?' in request.url.toString())
                val token = request.headers[HttpHeaders.Authorization]
                when (request.url.encodedPath) {
                    "/api/opentasks/v1/capabilities" -> {
                        checks++
                        assertNull(token)
                        respond(capability())
                    }
                    "/api/collections/users/auth-with-password" -> {
                        assertNull(token)
                        assertEquals(1, checks)
                        assertEquals(Json.parseToJsonElement("""{"identity":"a@example.test","password":"pass"}"""),
                            Json.parseToJsonElement(request.body.toByteArray().decodeToString()))
                        respond(passwordReply())
                    }
                    "/api/collections/users/auth-refresh" -> {
                        assertEquals(2, checks)
                        assertEquals("new-token", token)
                        respond(passwordReply().replace("new-token", "renewed"))
                    }
                    else -> {
                        assertEquals("/api/opentasks/v1/sync", request.url.encodedPath)
                        val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                        assertEquals("state", body.requiredString("action"))
                        assertEquals("owner", body.requiredString("userId"))
                        assertEquals(config.instanceId, body.requiredString("instance"))
                        assertEquals(if (checks == 1) "0" else "10", body.requiredString("minSequence"))
                        assertNull(store.pending)
                        assertEquals(if (checks == 1) "new-token" else "renewed", token)
                        respond(pocketBaseResponse(ready))
                    }
                }
            }
        }
        val provider = factory.open(config, 2, BackendSlot.PENDING, null, null, null)
        val pass = provider.use {
            it.signIn("a@example.test", "pass")
            val candidate = it.session
            assertTrue(it.ownsPending(store.pending))
            assertFalse(it.ownsPending(active))
            assertNull(store.active)
            store.promotePendingToken()
            state.writeCacheBinding(binding)
            val activated = it.activate(binding)
            assertEquals(BackendFailure.STALE, assertFailsWith<BackendException> { candidate.refresh() }.failure)
            gate.withExclusive { activated.session.refresh() }
            assertTrue(activated.session.ownsCredential(store.active))
            assertEquals("renewed", PocketBaseToken.read(binding, requireNotNull(store.active)).token)
            activated
        }
        assertEquals(binding.syncOwner(), pass.owner)
        assertEquals(BackendFailure.STALE, assertFailsWith<BackendException> { pass.session.refresh() }.failure)
    }

    @Test
    fun warmSessionChecksTheInstanceBeforeSendingAnotherAuthenticatedRequest() = runTest {
        val state = FakeAccountStateStore()
        val tokens = TestFirebaseTokenStore()
        var replaced = false
        var authenticatedAfterReplacement = 0
        val factory = PocketBaseSessionFactory(state, tokens, MutexAccountMutationGate()) {
            pocketBaseHttp { request ->
                val token = request.headers[HttpHeaders.Authorization]
                if (replaced && token != null) authenticatedAfterReplacement++
                when (request.url.encodedPath) {
                    "/api/opentasks/v1/capabilities" -> {
                        assertNull(token)
                        respond(if (replaced) capability("b".repeat(32)) else capability())
                    }
                    "/api/collections/users/auth-with-password" -> respond(passwordReply())
                    "/api/opentasks/v1/sync" -> {
                        assertEquals("new-token", token)
                        respond(pocketBaseResponse(ready))
                    }
                    else -> error("Unexpected request")
                }
            }
        }
        factory.open(config, 2, BackendSlot.PENDING, null, null, null).use { provider ->
            provider.signIn("a@example.test", "pass")
            tokens.promotePendingToken()
            state.writeCacheBinding(binding)
            val pass = provider.activate(binding)
            assertEquals(FirebaseNamespaceState.READY, pass.namespace.read()?.state)
            val original = requireNotNull(tokens.active)
            replaced = true
            val error = assertFailsWith<BackendException> { pass.namespace.read() }
            assertEquals(BackendFailure.DENIED, error.failure)
            assertTrue(error.destinationChanged)
            assertEquals(0, authenticatedAfterReplacement)
            assertEquals(binding, state.binding)
            assertTrue(tokens.active == original)
            assertTrue(pass.session.ownsCredential(tokens.active))
        }
    }

    @Test
    fun cancelledPopulatedAndReplacedPreviewsReleaseOnlyTheCandidateCredential() = runTest {
        for (scenario in listOf("cancel", "populated", "replaced")) {
            AccountFixture().use { fixture ->
                var replaced = false
                val factory = PocketBaseSessionFactory(fixture.store, fixture.tokens, MutexAccountMutationGate()) {
                    pocketBaseHttp { request ->
                        val token = request.headers[HttpHeaders.Authorization]
                        when (request.url.encodedPath) {
                            "/api/opentasks/v1/capabilities" -> {
                                assertNull(token)
                                respond(if (replaced) capability("b".repeat(32)) else capability())
                            }
                            "/api/collections/users/auth-with-password" -> respond(passwordReply())
                            "/api/opentasks/v1/sync" -> {
                                assertFalse(replaced)
                                assertEquals("new-token", token)
                                val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                                assertEquals("state", body.requiredString("action"))
                                respond(if (scenario == "populated") pocketBaseResponse(ready) else pocketBaseResponse(empty, 0))
                            }
                            else -> error("Unexpected request")
                        }
                    }
                }
                val repository = fixture.repository(factory = factory)
                val local = repository.startLocalOnly()
                val preview = repository.prepareLocalUpload(config, "a@example.test", "pass")
                assertEquals(scenario == "populated", preview.populated)
                if (!preview.populated) {
                    assertTrue(fixture.tokens.pending != null)
                    if (scenario == "cancel") repository.cancelLocalUpload() else {
                        replaced = true
                        assertEquals(AccountFailure.UNSUPPORTED, assertFailsWith<AccountProblem> {
                            repository.confirmLocalUpload()
                        }.reason)
                    }
                }
                assertEquals(local, repository.sessionState.value)
                assertNull(fixture.store.transition)
                assertNull(fixture.tokens.pending)
                assertNull(fixture.tokens.active)
            }
        }
    }

    @Test
    fun refreshPinsOriginOwnerAndSequenceAndClearsOnlyTheRejectedCredential() = runTest {
        val state = FakeAccountStateStore(binding)
        val store = TestFirebaseTokenStore(active, "pending")
        var mode = "changed"
        val factory = PocketBaseSessionFactory(state, store, MutexAccountMutationGate()) {
            pocketBaseHttp { request ->
                if (request.method == HttpMethod.Get) {
                    assertNull(request.headers[HttpHeaders.Authorization])
                    if (mode == "redirect") respond("", HttpStatusCode.TemporaryRedirect,
                        headersOf(HttpHeaders.Location, "https://elsewhere.test"))
                    else respond(if (mode == "changed") capability("b".repeat(32)) else capability())
                } else if (request.url.encodedPath.endsWith("auth-refresh")) {
                    assertTrue(mode != "changed" && mode != "redirect")
                    assertEquals("old-token", request.headers[HttpHeaders.Authorization])
                    when (mode) {
                        "replaced", "rejected" -> {
                            if (mode == "replaced") store.active = "replacement"
                            respond("untrusted", HttpStatusCode.Unauthorized)
                        }
                        "other" -> respond(passwordReply("different"))
                        else -> respond(passwordReply())
                    }
                } else {
                    if (mode == "late") state.binding = null
                    when (mode) {
                        "failed" -> respond(pocketBaseResponse(ready), HttpStatusCode.BadGateway)
                        "malformed" -> respond("{}")
                        "instance" -> respond(pocketBaseResponse(ready).replace(config.instanceId, "b".repeat(32)))
                        "conflict" -> respond("""{"error":"instance"}""", HttpStatusCode.Conflict)
                        "owner" -> respond(pocketBaseResponse(ready, user = "other"))
                        "rollback" -> respond(pocketBaseResponse(ready, 8))
                        else -> respond(pocketBaseResponse(ready))
                    }
                }
            }
        }
        for ((scenario, expected) in mapOf(
            "changed" to BackendFailure.DENIED, "redirect" to BackendFailure.DENIED,
            "instance" to BackendFailure.DENIED, "conflict" to BackendFailure.DENIED,
            "other" to BackendFailure.STALE, "rollback" to BackendFailure.STALE,
            "owner" to BackendFailure.STALE, "malformed" to BackendFailure.MALFORMED,
            "failed" to BackendFailure.TEMPORARY, "late" to BackendFailure.STALE,
            "replaced" to BackendFailure.STALE, "rejected" to BackendFailure.REJECTED,
        )) {
            mode = scenario
            state.binding = binding
            store.active = active
            factory.open(config, 2, BackendSlot.ACTIVE, binding, null, "owner").use {
                it.restore()
                val error = assertFailsWith<BackendException> { it.session.refresh() }
                assertEquals(expected, error.failure, scenario)
                assertNull(error.cause)
                assertEquals(when (scenario) {
                    "rejected" -> null
                    "replaced" -> "replacement"
                    else -> active
                }, store.active)
                assertEquals("pending", store.pending)
                assertEquals(if (scenario == "rejected") binding else null, state.settings.rejectedBinding)
                assertEquals(if (scenario == "rejected") 9L else 0L, state.settings.rejectedSequence)
            }
        }
    }

    @Test
    fun rejectedActiveAndExpiredPendingTokensRetainTheVerifiedSequenceThroughRepair() = runTest {
        val local = CacheBinding("", "", LOCAL_CACHE_OWNER_ID, 0, 1, CacheMode.LOCAL_ONLY)
        val seed = AccountTransition(
            LOCAL_CACHE_OWNER_ID, "owner", config.origin, config.instanceId, 1, 2,
            AccountTransitionPhase.EXACT_SEED_PENDING, AccountTransitionPurpose.LOCAL_UPLOAD,
            sourceEpoch = 1, importId = "seed", sourceDigest = "frozen", mode = config.mode,
        )
        for (pending in listOf(false, true)) {
            val marker = if (pending) seed else null
            val source = if (pending) local else binding
            val settings = if (pending) {
                BackendSettings(pending = config, verifiedImportId = "seed")
            } else BackendSettings(active = config)
            val state = FakeAccountStateStore(source, marker, settings)
            val tokens = if (pending) TestFirebaseTokenStore(pending = active) else TestFirebaseTokenStore(active)
            val floor = if (pending) 9L else 10L
            var expired = pending
            var repair = false
            var sequence = 10L
            val factory = PocketBaseSessionFactory(state, tokens, MutexAccountMutationGate()) {
                pocketBaseHttp { request ->
                    val token = request.headers[HttpHeaders.Authorization]
                    when (request.url.encodedPath) {
                        "/api/opentasks/v1/capabilities" -> {
                            assertNull(token)
                            respond(capability())
                        }
                        "/api/collections/users/auth-refresh" -> {
                            assertEquals("old-token", token)
                            if (expired) respond("expired", HttpStatusCode.Unauthorized) else respond(passwordReply())
                        }
                        "/api/collections/users/auth-with-password" -> {
                            assertTrue(repair)
                            assertNull(token)
                            respond(passwordReply())
                        }
                        "/api/opentasks/v1/sync" -> {
                            assertEquals("new-token", token)
                            val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                            assertEquals("state", body.requiredString("action"))
                            assertEquals(marker?.importId.orEmpty(), body.wireString("importId"))
                            assertEquals(if (repair || expired) floor.toString() else "9", body.requiredString("minSequence"))
                            if (expired) return@pocketBaseHttp respond("expired", HttpStatusCode.Unauthorized)
                            val fields = if (pending) """"phase":"ready","importId":"seed","digest":"frozen"""" else ready
                            respond(pocketBaseResponse(fields, sequence))
                        }
                        else -> error("Unexpected request")
                    }
                }
            }
            val slot = if (pending) BackendSlot.PENDING else BackendSlot.ACTIVE
            factory.open(config, 2, slot, source, marker, "owner").use { provider ->
                provider.restore()
                if (!pending) provider.session.refresh()
                expired = true
                assertEquals(BackendFailure.REJECTED, assertFailsWith<BackendException> {
                    provider.session.namespace.read()
                }.failure)
            }
            assertNull(tokens.active)
            assertNull(tokens.pending)
            assertEquals(source, state.binding)
            assertEquals(marker, state.transition)
            assertEquals(settings.copy(rejectedBinding = binding, rejectedSequence = floor), state.settings)

            expired = false
            repair = true
            sequence = floor - 1
            factory.open(config, 2, BackendSlot.PENDING, source, marker, "owner").use { provider ->
                assertEquals(BackendFailure.STALE, assertFailsWith<BackendException> {
                    provider.signIn("a@example.test", "pass")
                }.failure)
                assertNull(tokens.pending)
                sequence = floor + 1
                provider.signIn("a@example.test", "pass")
                assertEquals(sequence, PocketBaseToken.read(binding, requireNotNull(tokens.pending)).sequence)
            }
        }
    }

    @Test
    fun unrelatedPreviewWithTheSameUidCannotUseOrOverwriteTheRejectedBinding() = runTest {
        val local = CacheBinding("", "", LOCAL_CACHE_OWNER_ID, 0, 1, CacheMode.LOCAL_ONLY)
        val other = binding.copy(serverInstanceId = "b".repeat(32))
        val settings = BackendSettings(rejectedBinding = other, rejectedSequence = 50)
        val state = FakeAccountStateStore(local, settings = settings)
        val tokens = TestFirebaseTokenStore()
        val factory = PocketBaseSessionFactory(state, tokens, MutexAccountMutationGate()) {
            pocketBaseHttp { request ->
                when (request.url.encodedPath) {
                    "/api/opentasks/v1/capabilities" -> respond(capability())
                    "/api/collections/users/auth-with-password" -> respond(passwordReply())
                    "/api/opentasks/v1/sync" -> {
                        val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                        if (tokens.pending == null) {
                            assertEquals("0", body.requiredString("minSequence"))
                            respond(pocketBaseResponse(ready))
                        } else respond("expired", HttpStatusCode.Unauthorized)
                    }
                    else -> error("Unexpected request")
                }
            }
        }
        factory.open(config, 2, BackendSlot.PENDING, local, null, null).use { provider ->
            provider.signIn("a@example.test", "pass")
            assertEquals(BackendFailure.REJECTED, assertFailsWith<BackendException> {
                provider.session.namespace.read()
            }.failure)
            assertNull(tokens.pending)
            assertEquals(settings, state.settings)
        }
    }

    @Test
    fun occupiedReservationAndRestartBothReturnToTheOriginalLocalLibrary() = runTest {
        for (restart in listOf(false, true)) {
            AccountFixture().use { fixture ->
                var phase = "empty"
                var reservations = 0
                var rechecks = 0
                val factory = PocketBaseSessionFactory(fixture.store, fixture.tokens, MutexAccountMutationGate()) {
                    pocketBaseHttp { request ->
                        when (request.url.encodedPath) {
                            "/api/opentasks/v1/capabilities" -> respond(capability())
                            "/api/collections/users/auth-with-password" -> respond(passwordReply())
                            "/api/collections/users/auth-refresh" -> {
                                assertTrue(restart)
                                respond(passwordReply())
                            }
                            else -> {
                                val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                                val transition = fixture.store.transition
                                assertEquals(transition?.importId.orEmpty(), body.wireString("importId"))
                                when (body.requiredString("action")) {
                                    "state" -> {
                                        if (phase != "empty") rechecks++
                                        respond(pocketBaseResponse(
                                            """"phase":"$phase","importId":"","digest":""""",
                                            sequence = if (phase == "empty") 0 else 10,
                                        ))
                                    }
                                    "reserve" -> {
                                        reservations++
                                        assertEquals(AccountTransitionPhase.CLAIM_PENDING, transition?.phase)
                                        assertEquals(transition?.sourceDigest, body.requiredString("digest"))
                                        phase = if (restart) "ready" else "importing"
                                        if (restart) throw IOException("interrupted")
                                        respond("""{"error":"occupied"}""", HttpStatusCode.Conflict)
                                    }
                                    else -> error("A competing claim cannot seed or promote")
                                }
                            }
                        }
                    }
                }
                var repository = fixture.repository(factory = factory)
                val local = repository.startLocalOnly()
                val settings = fixture.store.settings
                assertFalse(repository.prepareLocalUpload(config, "a@example.test", "pass").populated)
                if (restart) {
                    assertEquals(AccountFailure.UNAVAILABLE, assertFailsWith<AccountProblem> {
                        repository.confirmLocalUpload()
                    }.reason)
                    assertEquals(AccountTransitionPhase.CLAIM_PENDING, fixture.store.transition?.phase)
                    assertTrue(fixture.tokens.pending != null)
                    repository = fixture.repository(factory = factory)
                }
                assertEquals(AccountFailure.POPULATED, assertFailsWith<AccountProblem> {
                    if (restart) repository.restoreSession() else repository.confirmLocalUpload()
                }.reason)
                assertEquals(1, reservations)
                assertEquals(if (restart) 2 else 1, rechecks)
                assertEquals(local, repository.sessionState.value)
                assertEquals(local.activeBindingOrNull(), fixture.store.binding)
                assertEquals(settings, fixture.store.settings)
                assertNull(fixture.store.transition)
                assertNull(fixture.tokens.pending)
                assertNull(fixture.tokens.active)
                assertNull(repository.activePass())
            }
        }
    }

    @Test
    fun hiddenStateCannotAuthorizeDataAndHiddenMutationRepliesCannotConfirmOwnership() = runTest {
        val transition = AccountTransition(
            LOCAL_CACHE_OWNER_ID, "owner", config.origin, config.instanceId, 1, 2,
            AccountTransitionPhase.CLAIM_PENDING, AccountTransitionPurpose.LOCAL_UPLOAD,
            sourceEpoch = 1, importId = "seed", sourceDigest = "frozen", mode = config.mode,
        )
        val state = FakeAccountStateStore(transition = transition)
        val store = TestFirebaseTokenStore(pending = PocketBaseToken("old", 0).encode(binding))
        var fields = """"phase":"empty","importId":"","digest":"""""
        var mutations = 0
        val factory = PocketBaseSessionFactory(state, store, MutexAccountMutationGate()) {
            pocketBaseHttp { request ->
                when {
                    request.method == HttpMethod.Get -> respond(capability())
                    request.url.encodedPath.endsWith("auth-refresh") -> respond(passwordReply())
                    else -> {
                        val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                        when (body.requiredString("action")) {
                            "state" -> respond(pocketBaseResponse(fields, if (mutations == 0) 0 else 10))
                            "reserve", "ready" -> {
                                mutations++
                                respond(pocketBaseResponse(ready))
                            }
                            else -> error("No data access")
                        }
                    }
                }
            }
        }
        factory.open(config, 2, BackendSlot.PENDING, null, transition, "owner").use { provider ->
            provider.restore()
            val session = provider.session
            val namespace = session.namespace
            assertNull(namespace.read())
            assertEquals(BackendFailure.STALE, assertFailsWith<BackendException> { namespace.reserve("seed") }.failure)
            fields = """"phase":"importing","importId":"seed","digest":"frozen""""
            assertEquals("seed", namespace.read()?.importId)
            assertEquals(BackendFailure.STALE, assertFailsWith<BackendException> { namespace.finish("seed") }.failure)
            fields = ready
            session.refresh()
            val gateway = session.stores("seed", false).gateway
            assertEquals(BackendFailure.STALE, assertFailsWith<BackendException> { gateway.page("tags") }.failure)
            assertEquals(BackendFailure.STALE, assertFailsWith<BackendException> { namespace.finish("seed") }.failure)
            val hidden = requireNotNull(namespace.read())
            assertEquals(FirebaseNamespaceState.READY, hidden.state)
            assertNull(hidden.importId)
            assertEquals(BackendFailure.STALE, assertFailsWith<BackendException> { namespace.reserve("seed") }.failure)
            assertEquals(BackendFailure.STALE, assertFailsWith<BackendException> { namespace.finish("seed") }.failure)
            assertEquals(BackendFailure.STALE, assertFailsWith<BackendException> { provider.activate(binding) }.failure)
            assertEquals(2, mutations)
            for (invalid in listOf(
                """"importId":"seed","digest":""""", """"importId":"","digest":"frozen"""",
                """"importId":"other","digest":"frozen"""",
            )) {
                fields = """"phase":"ready",$invalid"""
                assertEquals(BackendFailure.STALE, assertFailsWith<BackendException> { namespace.read() }.failure)
            }
        }
    }

    @Test
    fun advanceAndRestartUseMatchingReservationAndFenceThePreVerificationSnapshot() = runTest {
        val state = FakeAccountStateStore()
        val store = TestFirebaseTokenStore()
        val transition = AccountTransition(
            LOCAL_CACHE_OWNER_ID, "owner", config.origin, config.instanceId, 1, 2,
            AccountTransitionPhase.EXACT_SEED_PENDING, AccountTransitionPurpose.LOCAL_UPLOAD,
            sourceEpoch = 1, importId = "seed", sourceDigest = "frozen", mode = config.mode,
        )
        var phase = "empty"
        var sequence = 0L
        var wrongDigest = false
        val factory = PocketBaseSessionFactory(state, store, MutexAccountMutationGate()) {
            pocketBaseHttp { request ->
                when {
                    request.method == HttpMethod.Get -> respond(capability())
                    request.url.encodedPath.contains("/users/") -> respond(passwordReply())
                    else -> {
                        val body: JsonObject = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                        assertEquals(if (state.transition == null) "" else "seed", body.wireString("importId"))
                        when (body.requiredString("action")) {
                            "reserve" -> {
                                assertEquals("frozen", body.requiredString("digest"))
                                phase = "importing"
                                sequence = 10
                            }
                            "ready" -> {
                                assertEquals("10", body.requiredString("expectedSequence"))
                                assertEquals("frozen", body.requiredString("digest"))
                                if (sequence != 10L) return@pocketBaseHttp respond(
                                    """{"error":"stale"}""", HttpStatusCode.Conflict,
                                )
                                phase = "ready"
                            }
                            "page" -> {
                                sequence = 11
                                return@pocketBaseHttp respond(pocketBaseResponse(""""records":[],"hasMore":false""", sequence))
                            }
                            "state" -> Unit
                            else -> error("Unexpected request")
                        }
                        val id = if (phase == "empty") "" else "seed"
                        val digest = if (wrongDigest) "different" else if (id.isEmpty()) "" else "frozen"
                        respond(pocketBaseResponse(""""phase":"$phase","importId":"$id","digest":"$digest"""", sequence))
                    }
                }
            }
        }
        factory.open(config, 2, BackendSlot.PENDING, null, null, null).use {
            it.signIn("a@example.test", "pass")
            state.transition = transition
            it.advance(null, transition)
            val namespace = it.session.namespace
            assertTrue(namespace.isEmpty())
            namespace.reserve("seed")
            assertFailsWith<BackendException> { namespace.finish("seed") }
            wrongDigest = true
            assertFailsWith<BackendException> { namespace.read() }
            wrongDigest = false
        }
        factory.open(config, 2, BackendSlot.PENDING, null, transition, "owner").use {
            it.restore()
            it.session.refresh()
            val namespace = it.session.namespace
            assertEquals(FirebaseNamespaceState.IMPORTING, namespace.read()?.state)
            it.session.stores("seed", false).gateway.page("tags")
            assertEquals(BackendFailure.STALE, assertFailsWith<BackendException> { namespace.finish("seed") }.failure)
        }
    }
}
