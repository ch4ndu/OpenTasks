package com.udnahc.opentasks.data.auth

import com.udnahc.opentasks.data.model.SyncOwner
import com.udnahc.opentasks.data.sync.ServerSeedExecutor
import com.udnahc.opentasks.data.sync.SyncBackend
import com.udnahc.opentasks.data.sync.SyncNamespace
import com.udnahc.opentasks.data.sync.SyncPassContext
import com.udnahc.opentasks.data.sync.SyncService
import com.udnahc.opentasks.data.sync.firebaseCollections
import com.udnahc.opentasks.data.sync.testAdapters
import com.udnahc.opentasks.data.sync.testMarker
import io.ktor.client.engine.config
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class AccountFixture(remembered: BackendConfig? = testFirebaseConfig) : AutoCloseable {
    val store = FakeAccountStateStore(settings = BackendSettings(remembered = remembered))
    val tokens = TestFirebaseTokenStore()
    val calls = mutableListOf<String>()
    val adapters = testAdapters { operation, pass ->
        calls += operation
        assertEquals(pass.session.epoch, pass.owner.epoch)
        if (operation == failOperation) throw IllegalStateException("interruption")
    }
    var snapshot = LegacyCacheSnapshot(0, true)
    var uid = "owner"
    var offline = false
    var reject = false
    var unavailable = false
    var failOperation: String? = null
    var resetFailure: String? = null
    var onFirestore: MockRequestHandler = { request -> respond(testMarker(request.url.encodedPath.substringAfterLast('/'))) }
    private val clients = mutableListOf<FirebaseClient>()
    private val tokenOwners = mutableMapOf<String, String>()

    private val resetter = object : AccountCacheResetterContract {
        override suspend fun replaceCacheWithinMutation(
            binding: CacheBinding?, transition: AccountTransition, clearInstallationSettings: Boolean,
        ) {
            assertEquals(AccountTransitionPhase.PRE_RESET, store.transition?.phase)
            calls += "reset"
            if (resetFailure == "reset") error("interrupted")
            store.persistBindingAndTransition(binding, transition)
        }

        override suspend fun clearAttachmentFilesWithinMutation() {
            assertEquals(AccountTransitionPhase.FILES_PENDING, store.transition?.phase)
            calls += "files"
            if (resetFailure == "files") error("interrupted")
        }
    }

    fun repository(
        seedExecutor: ServerSeedExecutor = ServerSeedExecutor(adapters),
        factory: BackendSessionFactory? = null,
        setup: BackendSetup = BackendSetup { error("Unexpected connection test") },
        tokenStoreOverride: AuthTokenStore = tokens,
    ): AccountRepositoryImpl {
        val gate = MutexAccountMutationGate()
        lateinit var repository: AccountRepositoryImpl
        val sync = SyncService(adapters, gate, { repository.activePass() }, { snapshot.isPristineInboxOnly },
            { repository.onAuthenticationRejected(it) },
            { pass, changed -> repository.onDestinationChanged(pass, changed) })
        repository = AccountRepositoryImpl(
            tokenStoreOverride, store, AccountCacheInspectorContract { snapshot }, resetter, gate, sync,
            seedExecutor, { calls += "reminders" },
            factory ?: FirebaseSessionFactory(store, tokenStoreOverride, gate, ::client), setup,
        )
        return repository
    }

    private fun client(options: FirebaseClientOptions) =
        FirebaseClient(options, MockEngine.config { addHandler(handler) }).also { clients += it }

    private fun idToken(uid: String) = firebaseTestIdToken(uid).also { tokenOwners[it] = uid }

    private val handler: MockRequestHandler = handler@ { request ->
        val path = request.url.encodedPath
        if (offline) throw IOException("offline")
        if (unavailable) return@handler respond("{}", HttpStatusCode.ServiceUnavailable)
        if (request.headers["X-Goog-Api-Key"] == "expired-key") {
            return@handler respond("""{"error":{"message":"API_KEY_INVALID"}}""", HttpStatusCode.BadRequest)
        }
        when {
            path.endsWith("signInWithPassword") ->
                respond("""{"localId":"$uid","refreshToken":"initial-$uid","idToken":"${idToken(uid)}","expiresIn":"3600"}""")
            path.endsWith("lookup") -> {
                val submitted = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                val owner = tokenOwners.getValue(submitted.requiredString("idToken"))
                respond("""{"users":[{"localId":"$owner"}]}""")
            }
            path.endsWith("/token") -> {
                calls += "refresh"
                val owner = request.body.toByteArray().decodeToString().substringAfterLast('-')
                if (reject) respond("""{"error":{"message":"INVALID_REFRESH_TOKEN"}}""", HttpStatusCode.BadRequest)
                else respond("""{"user_id":"$owner","refresh_token":"renewed-$owner","id_token":"${idToken(owner)}","expires_in":"3600"}""")
            }
            else -> onFirestore.invoke(this, request)
        }
    }

    val clientCount get() = clients.size
    override fun close() = clients.forEach { it.close() }
}

class AccountRepositoryImplTest {
    @Test
    fun pristineUnconfiguredLocalModeAndAbortedCandidateNeverStartAClient() = runTest {
        AccountFixture(remembered = null).use { f ->
            val repository = f.repository()
            f.tokens.pending = FirebaseCredential(SyncOwner("test-project", "owner", 1), "candidate").encode()
            assertEquals(AccountSessionState.SignedOut, repository.restoreSession())
            assertNull(f.tokens.pending)
            val error = assertFailsWith<FirebaseAccountProblem> { repository.login("test@example.test", "example") }
            assertEquals(FirebaseAccountFailure.UNCONFIGURED, error.reason)
            val local = assertIs<AccountSessionState.LocalOnly>(repository.startLocalOnly())
            f.snapshot = LegacyCacheSnapshot(3, false)
            assertEquals(local, f.repository().restoreSession())
            assertEquals(0, f.clientCount)
        }
    }

    @Test
    fun unboundRowsLegacyTokensAndOldTransitionsCannotBeAdoptedOrCleaned() = runTest {
        repeat(4) { variant ->
            AccountFixture().use { f ->
                when (variant) {
                    0 -> f.snapshot = LegacyCacheSnapshot(0, false)
                    1 -> f.tokens.active = "previous"
                    2 -> f.tokens.pending = "previous"
                    else -> f.store.writeTransition(AccountTransition(
                        "old", "other", "legacy", "legacy", 2, 4, AccountTransitionPhase.NEEDS_ACTIVATION,
                    ))
                }
                val before = f.store.transition
                val repository = f.repository()
                assertIs<AccountSessionState.LegacyBlocked>(repository.restoreSession())
                assertFailsWith<FirebaseAccountProblem> { repository.login("test@example.test", "example") }
                assertFailsWith<FirebaseAccountProblem> { repository.startLocalOnly() }
                assertEquals(before, f.store.transition)
                assertEquals(0, f.clientCount)
                assertTrue(f.calls.isEmpty())
                if (variant == 1) assertEquals("previous", f.tokens.active)
                if (variant == 2) assertEquals("previous", f.tokens.pending)
            }
        }
    }

    @Test
    fun localClearAndConfirmedLegacyResetResumeOnlyTheUnfinishedPhase() = runTest {
        for (legacy in listOf(true, false)) for (phase in listOf("reset", "files")) {
            AccountFixture().use { f ->
                val repository = f.repository()
                if (legacy) {
                    f.tokens.active = "previous"
                    repository.restoreSession()
                } else repository.startLocalOnly()
                f.resetFailure = phase
                assertFailsWith<FirebaseAccountProblem> {
                    if (legacy) repository.resetLegacyCache() else repository.clearLocalData()
                }
                assertIs<AccountSessionState.Transitioning>(repository.sessionState.value)
                f.resetFailure = null
                assertEquals(AccountSessionState.SignedOut, f.repository().restoreSession())
                assertEquals(if (phase == "reset") 2 else 1, f.calls.count { it == "reset" })
                assertNull(f.tokens.active)
                assertNull(f.store.transition)
                assertNull(f.store.binding)
            }
        }
    }

    @Test
    fun refreshRotatesOnceAndOnlyAProvenBindingCanRestoreOffline() = runTest {
        AccountFixture().use { f ->
            val repository = f.repository()
            val signedIn = assertIs<AccountSessionState.Authenticated>(repository.login("a@example.test", "example"))
            assertEquals(firebaseCollections.map { "pull:$it" }, f.calls)
            assertEquals(signedIn.binding.syncOwner(), FirebaseCredential.decode(f.tokens.active)?.owner)
            assertNull(f.tokens.pending)
            val restart = f.repository()
            repeat(2) { assertEquals(signedIn, restart.restoreSession()) }
            assertEquals(1, f.calls.count { it == "refresh" })
            assertEquals("renewed-owner", FirebaseCredential.decode(f.tokens.active)?.refreshToken)
            f.offline = true
            val offline = assertIs<AccountSessionState.Authenticated>(f.repository().restoreSession())
            assertEquals(AccountSessionFreshness.OFFLINE, offline.freshness)
            f.store.writeCacheBinding(signedIn.binding.copy(boundaryEpoch = 2))
            val stale = f.repository()
            assertIs<AccountSessionState.LegacyBlocked>(stale.restoreSession())
            assertFailsWith<AccountProblem> { stale.resetLegacyCache() }
            assertFalse("reset" in f.calls)
        }
    }

    @Test
    fun missingSettingsAndRotatedKeyRepairOnlyTheBoundAccountWithoutPullingOverEdits() = runTest {
        for (saved in listOf(null, testFirebaseConfig.copy(apiKey = "expired-key"))) {
            AccountFixture(remembered = null).use { f ->
                val binding = testFirebaseConfig.binding("owner", 7)
                f.store.persistBindingAndTransition(binding, null, BackendSettings(active = saved))
                val original = BackendCredential(binding.syncOwner(), "original-owner").encode()
                f.tokens.active = original
                f.snapshot = LegacyCacheSnapshot(2, false, pendingFiles = 1, reviews = 1, pendingOperations = 1)
                val repository = f.repository()
                val prompt = assertIs<AccountSessionState.ReauthenticationRequired>(repository.restoreSession())
                assertEquals(binding, prompt.binding)
                assertEquals(AccountReauthenticationReason.CAPABILITY_MISMATCH, prompt.reason)
                assertEquals(saved, repository.getBackendConfig())
                val clients = f.clientCount
                val other = BackendConfig.Firebase("other-project", "key", "other-project.appspot.com")
                assertFailsWith<AccountProblem> { repository.reauthenticate(other, "a@example.test", "example") }
                if (saved != null) {
                    val changedBucket = testFirebaseConfig.copy(storageBucket = "test-project.appspot.com")
                    assertFailsWith<AccountProblem> { repository.reauthenticate(changedBucket, "a@example.test", "example") }
                }
                assertEquals(clients, f.clientCount)
                f.uid = "other"
                assertFailsWith<AccountProblem> { repository.reauthenticate(testFirebaseConfig, "b@example.test", "example") }
                assertEquals(original, f.tokens.active)
                assertNull(f.tokens.pending)
                assertEquals(saved, f.store.settings.active)
                f.uid = "owner"
                val repaired = repository.reauthenticate(testFirebaseConfig, "a@example.test", "example")
                assertEquals(binding, assertIs<AccountSessionState.Authenticated>(repaired).binding)
                assertEquals(BackendSettings(active = testFirebaseConfig), f.store.settings)
                assertEquals(binding.syncOwner(), BackendCredential.decode(f.tokens.active)?.owner)
                assertTrue(f.calls.isEmpty())
            }
        }
    }

    @Test
    fun preReleaseInterruptedPullPinsRepairAndKeepsTheTransitionUntilSuccess() = runTest {
        AccountFixture(remembered = null).use { f ->
            val target = testFirebaseConfig.binding("owner", 4)
            val marker = AccountTransition(
                "", "owner", "test-project", "test-project", 1, 4,
                AccountTransitionPhase.NEEDS_ACTIVATION, AccountTransitionPurpose.FIREBASE_CHANGE,
            )
            f.store.persistBindingAndTransition(target, marker)
            val pending = BackendCredential(target.syncOwner(), "old-owner").encode()
            f.tokens.pending = pending
            val repository = f.repository()
            assertEquals(target, assertIs<AccountSessionState.ReauthenticationRequired>(repository.restoreSession()).binding)
            f.uid = "other"
            assertFailsWith<AccountProblem> { repository.reauthenticate(testFirebaseConfig, "b@example.test", "example") }
            assertEquals(pending, f.tokens.pending)
            assertEquals(marker, f.store.transition)
            f.uid = "owner"
            f.failOperation = "pull:tasks"
            assertFailsWith<AccountProblem> { repository.reauthenticate(testFirebaseConfig, "a@example.test", "example") }
            assertEquals(marker, f.store.transition)
            assertEquals(BackendSettings(pending = testFirebaseConfig), f.store.settings)
            assertNull(repository.activePass())
            assertNull(f.tokens.active)
            f.failOperation = null
            assertEquals(target, assertIs<AccountSessionState.Authenticated>(f.repository().restoreSession()).binding)
            assertEquals(BackendSettings(active = testFirebaseConfig), f.store.settings)
            assertNull(f.store.transition)
        }
    }

    @Test
    fun anotherInstanceWithTheSameUidCannotRestoreOrResetTheBoundCache() = runTest {
        AccountFixture().use { f ->
            val server = BackendConfig.PocketBase("https://tasks.example", "original")
            val binding = server.binding("owner", 3)
            f.store.persistBindingAndTransition(binding, null, BackendSettings(active = server))
            val other = server.copy(instanceId = "new").binding("owner", 3)
            f.tokens.active = BackendCredential(other.syncOwner(), "foreign").encode()
            val repository = f.repository()
            val prompt = assertIs<AccountSessionState.ReauthenticationRequired>(repository.restoreSession())
            assertEquals(binding, prompt.binding)
            assertEquals(server, repository.getBackendConfig())
            assertEquals(0, f.clientCount)
            assertFailsWith<AccountProblem> { repository.resetLegacyCache() }
            assertEquals(binding, f.store.binding)
            assertTrue(f.calls.isEmpty())
            assertNull(repository.activePass())
        }
    }

    @Test
    fun pocketBasePreviewAndInterruptedClaimKeepTheVerifiedInstanceAndImportIdentity() = runTest {
        AccountFixture().use { f ->
            val server = BackendConfig.PocketBase("https://tasks.example", "one")
            val destination = server.binding("owner", 2)
            val credential = BackendCredential(destination.syncOwner(), "pending").encode()
            val factory = BackendSessionFactory { config, epoch, slot, _, transition, _ ->
                assertEquals(server, config)
                assertEquals(destination.boundaryEpoch, epoch)
                assertEquals(BackendSlot.PENDING, slot)
                object : BackendSessionProvider, BackendSession, SyncNamespace {
                    private var current = transition
                    override val binding = destination
                    override val session: BackendSession get() = this
                    override val namespace: SyncNamespace get() {
                        assertEquals(f.store.transition, current)
                        return this
                    }
                    override suspend fun signIn(email: String, password: String) = f.tokens.writePendingToken(credential)
                    override fun ownsCredential(raw: String?) = raw == credential
                    override fun ownsPending(raw: String?) = ownsCredential(raw)
                    override fun advance(binding: CacheBinding?, transition: AccountTransition?) { current = transition }
                    override suspend fun isEmpty() = true
                    override suspend fun read() = null
                    override suspend fun reserve(importId: String) {
                        assertEquals(importId, current?.importId)
                        assertNotNull(current?.sourceDigest)
                        throw BackendException(BackendFailure.CONNECTIVITY)
                    }
                    override fun restore(): Unit = error("Missing token")
                    override fun activate(destination: CacheBinding): SyncPassContext = error("Claim incomplete")
                    override suspend fun refresh(): Unit = error("Unused")
                    override suspend fun finish(importId: String): Unit = error("Claim incomplete")
                    override fun stores(importId: String?, unclaimed: Boolean): SyncBackend = error("Claim incomplete")
                    override fun close() = Unit
                }
            }
            val repository = f.repository(factory = factory, setup = BackendSetup { server })
            val local = repository.startLocalOnly()
            val tested = repository.testBackend("https://TASKS.example:443/")
            assertEquals(server, tested)
            val preview = repository.prepareLocalUpload(tested, "a@example.test", "example")
            assertEquals(destination, preview.destination)
            assertFalse(preview.populated)
            assertEquals(BackendSettings(remembered = testFirebaseConfig), f.store.settings)
            assertEquals(AccountFailure.UNAVAILABLE, assertFailsWith<AccountProblem> { repository.confirmLocalUpload() }.reason)
            val marker = assertNotNull(f.store.transition)
            assertEquals(CacheMode.POCKETBASE_V1, marker.mode)
            assertEquals(AccountTransitionPhase.CLAIM_PENDING, marker.phase)
            assertEquals(local.activeBindingOrNull(), f.store.binding)
            assertEquals(server, f.store.settings.pending)
            assertEquals(credential, f.tokens.pending)
            f.tokens.clearPendingToken()
            val changed = server.copy(instanceId = "two")
            val restarted = f.repository(factory = factory, setup = BackendSetup { changed })
            assertEquals(destination, assertIs<AccountSessionState.ReauthenticationRequired>(restarted.restoreSession()).binding)
            assertEquals(server, restarted.getBackendConfig())
            assertFailsWith<AccountProblem> { restarted.testBackend(server.origin) }
            for (wrong in listOf(changed, server.copy(origin = "https://other.example"), testFirebaseConfig)) {
                assertEquals(AccountFailure.UNSUPPORTED,
                    assertFailsWith<AccountProblem> { restarted.reauthenticate(wrong, "a@example.test", "example") }.reason)
            }
            assertNull(restarted.activePass())
            assertEquals(marker, f.store.transition)
            assertEquals(local.activeBindingOrNull(), f.store.binding)
        }
    }

    @Test
    fun temporaryServiceFailureKeepsCredentialAndRejectedRefreshRequiresSameAccount() = runTest {
        AccountFixture().use { f ->
            f.repository().login("test@example.test", "example")
            val previous = f.tokens.active
            val repository = f.repository()
            f.unavailable = true
            assertFailsWith<FirebaseAccountProblem> { repository.restoreSession() }
            assertEquals(previous, f.tokens.active)
            f.unavailable = false
            f.reject = true
            val rejected = assertIs<AccountSessionState.ReauthenticationRequired>(repository.restoreSession())
            assertEquals(AccountReauthenticationReason.AUTHENTICATION_REJECTED, rejected.reason)
            assertNull(f.tokens.active)
            f.uid = "other"
            assertFailsWith<FirebaseAccountProblem> { repository.reauthenticate("other@example.test", "example") }
            assertNull(f.tokens.pending)
            f.uid = "owner"
            assertIs<AccountSessionState.Authenticated>(repository.reauthenticate("test@example.test", "example"))
        }
    }

    @Test
    fun rejectedAndCancelledCandidatesDoNotReplaceActiveSession() = runTest {
        AccountFixture().use { f ->
            val repository = f.repository()
            repository.login("a@example.test", "example")
            val old = f.tokens.active
            val prior = repository.activePass()
            f.uid = "other"
            f.onFirestore = { respond(testMarker("other", "importing", "unrelated")) }
            val problem = assertFailsWith<FirebaseAccountProblem> { repository.switchAccount("b@example.test", "example") }
            assertEquals(FirebaseAccountFailure.SETUP_IN_PROGRESS, problem.reason)
            f.onFirestore = { throw CancellationException("cancelled") }
            assertFailsWith<CancellationException> { repository.switchAccount("b@example.test", "example") }
            assertEquals(prior, repository.activePass())
            assertEquals(old, f.tokens.active)
            assertNull(f.tokens.pending)
            assertNull(f.store.transition)
        }
    }

    @Test
    fun interruptedSwitchRechecksThePendingAccountBeforeClearingTheSource() = runTest {
        AccountFixture(remembered = null).use { f ->
            val repository = f.repository()
            val source = repository.login(testFirebaseConfig, "a@example.test", "example").activeBindingOrNull()
            f.uid = "other"
            f.resetFailure = "reset"
            assertFailsWith<AccountProblem> { repository.switchAccount("b@example.test", "example") }
            val marker = assertNotNull(f.store.transition)
            assertEquals(AccountTransitionPhase.PRE_RESET, marker.phase)
            assertEquals(CacheMode.FIREBASE, marker.mode)
            val staged = BackendSettings(active = testFirebaseConfig, pending = testFirebaseConfig)
            assertEquals(staged, f.store.settings)
            val restarted = f.repository()
            f.resetFailure = null
            f.offline = true
            assertEquals(AccountFailure.UNAVAILABLE, assertFailsWith<AccountProblem> { restarted.restoreSession() }.reason)
            assertEquals(source, f.store.binding)
            assertEquals(marker, f.store.transition)
            assertEquals(staged, f.store.settings)
            assertEquals(1, f.calls.count { it == "reset" })
            assertFalse("files" in f.calls)
            assertNull(restarted.activePass())
            f.offline = false
            val switched = assertIs<AccountSessionState.Authenticated>(restarted.restoreSession())
            assertEquals(testFirebaseConfig.binding("other", 2), switched.binding)
            assertEquals(BackendSettings(active = testFirebaseConfig), f.store.settings)
        }
    }

    @Test
    fun interruptedSwitchDoesNotClearFilesAgainOrMountUntilPullSucceeds() = runTest {
        AccountFixture().use { f ->
            val repository = f.repository()
            repository.login("a@example.test", "example")
            val prior = assertNotNull(repository.activePass())
            f.uid = "other"
            f.failOperation = "pull:notes"
            f.snapshot = LegacyCacheSnapshot(0, true)
            // The destination pull fails after the source pass and cache reset.
            f.onFirestore = { request ->
                val uid = request.url.encodedPath.substringAfterLast('/')
                f.failOperation = if (uid == "owner") null else "pull:notes"
                respond(testMarker(uid))
            }
            assertFailsWith<FirebaseAccountProblem> { repository.switchAccount("b@example.test", "example") }
            assertEquals(AccountTransitionPhase.NEEDS_ACTIVATION, f.store.transition?.phase)
            assertNull(repository.activePass())
            assertFalse(repository.onAuthenticationRejected(prior))
            assertEquals("other", f.store.binding?.accountId)
            assertTrue(f.calls.indexOf("refresh") < f.calls.indexOf("reset"))
            f.failOperation = null
            f.onFirestore = { respond(testMarker("other")) }
            val restarted = f.repository()
            val result = assertIs<AccountSessionState.Authenticated>(restarted.restoreSession())
            assertEquals("other", result.account.accountId)
            assertEquals(2L, result.binding.boundaryEpoch)
            assertEquals(1, f.calls.count { it == "files" })
            assertNull(f.store.transition)
            assertNull(f.tokens.pending)
        }
    }

    @Test
    fun interruptedInitialPullWithAlreadyPromotedTokenCannotMountOffline() = runTest {
        AccountFixture().use { f ->
            f.failOperation = "pull:attachments"
            val first = f.repository()
            assertFailsWith<FirebaseAccountProblem> { first.login("a@example.test", "example") }
            assertNull(first.activePass())
            val marker = assertNotNull(f.store.transition)
            assertEquals(AccountTransitionPhase.NEEDS_ACTIVATION, marker.phase)
            f.tokens.promotePendingToken()
            f.offline = true
            val restarted = f.repository()
            assertFailsWith<FirebaseAccountProblem> { restarted.restoreSession() }
            assertEquals(AccountSessionState.Transitioning(marker), restarted.sessionState.value)
            assertNull(restarted.activePass())
            f.failOperation = null
            f.offline = false
            assertIs<AccountSessionState.Authenticated>(restarted.restoreSession())
            assertNull(f.store.transition)
            assertFalse("files" in f.calls)
            assertTrue(f.calls.none { it.startsWith("push:") })
        }
    }

    @Test
    fun onlyTheCurrentPassCanSetAndClearTheLiveDestinationWarning() = runTest {
        AccountFixture().use { f ->
            val repository = f.repository()
            repository.login("a@example.test", "example")
            val previous = assertNotNull(repository.activePass())
            val live = assertIs<AccountSessionState.Authenticated>(repository.reauthenticate("a@example.test", "example"))
            val current = assertNotNull(repository.activePass())
            assertEquals(previous.boundary, current.boundary)
            val credential = assertNotNull(f.tokens.active)
            val warning = live.copy(account = live.account.copy(destinationChanged = true))

            repository.onDestinationChanged(previous, true)
            assertEquals(live, repository.sessionState.value)
            repository.onDestinationChanged(current, true)
            assertEquals(warning, repository.sessionState.value)
            repository.onDestinationChanged(previous, false)
            assertEquals(warning, repository.sessionState.value)
            repository.onDestinationChanged(current, false)
            assertEquals(live, repository.sessionState.value)
            assertEquals(current, repository.activePass())
            assertEquals(live.binding, f.store.binding)
            assertEquals(credential, f.tokens.active)
            assertNull(f.store.transition)
        }
    }

    @Test
    fun onlyTheCurrentSessionCanInvalidateItsCredentialEvenOnTheSameEpoch() = runTest {
        AccountFixture().use { f ->
            val repository = f.repository()
            repository.login("a@example.test", "example")
            val previous = assertNotNull(repository.activePass())
            repository.reauthenticate("a@example.test", "example")
            val current = assertNotNull(repository.activePass())
            assertEquals(previous.owner, current.owner)
            assertFalse(repository.onAuthenticationRejected(previous))
            assertNotNull(f.tokens.active)
            assertTrue(repository.onAuthenticationRejected(current))
            assertNull(f.tokens.active)
            assertIs<AccountSessionState.ReauthenticationRequired>(repository.sessionState.value)
        }
    }

    @Test
    fun pendingWorkAndFailedFinalSyncBlockLogoutAndSwitch() = runTest {
        AccountFixture().use { f ->
            val repository = f.repository()
            repository.login("a@example.test", "example")
            val source = f.store.binding
            for (snapshot in listOf(LegacyCacheSnapshot(0, false, reviews = 1),
                LegacyCacheSnapshot(1, false, pendingFiles = 1), LegacyCacheSnapshot(0, false, pendingOperations = 1),
                LegacyCacheSnapshot(1, false))) {
                f.snapshot = snapshot
                f.uid = "other"
                assertEquals(FirebaseAccountFailure.PENDING_CHANGES,
                    assertFailsWith<FirebaseAccountProblem> { repository.logout() }.reason)
                assertFailsWith<FirebaseAccountProblem> { repository.switchAccount("b@example.test", "example") }
                assertEquals(source, f.store.binding)
                assertNull(f.tokens.pending)
                assertFalse("reset" in f.calls)
            }
            f.snapshot = LegacyCacheSnapshot(0, true)
            f.failOperation = "pull:tasks"
            assertFailsWith<FirebaseAccountProblem> { repository.logout() }
            assertEquals(source, f.store.binding)
            f.failOperation = null
            assertEquals(AccountSessionState.SignedOut, repository.logout())
            assertNull(f.store.binding)
            assertNull(f.tokens.active)
            assertEquals(BackendSettings(remembered = testFirebaseConfig), f.store.settings)
            val restarted = f.repository()
            assertEquals(testFirebaseConfig, restarted.getBackendConfig())
            restarted.startLocalOnly()
            restarted.clearLocalData()
            assertNull(restarted.getBackendConfig())
        }
    }

    @Test
    fun accountBoundarySerializationRoundTripsWithoutSecrets() {
        val binding = CacheBinding("test-project", "test-project", "account-a", 1, 1L, CacheMode.FIREBASE)
        val transition = AccountTransition(
            sourceAccountId = "account-a",
            destinationAccountId = "account-b",
            canonicalEndpoint = binding.canonicalEndpoint,
            serverInstanceId = binding.serverInstanceId,
            capabilityVersion = binding.capabilityVersion,
            boundaryEpoch = 2L,
            phase = AccountTransitionPhase.NEEDS_ACTIVATION,
        )
        val json = Json { explicitNulls = false }
        val bindingRaw = json.encodeToString(CacheBinding.serializer(), binding)
        val transitionRaw = json.encodeToString(AccountTransition.serializer(), transition)

        assertEquals(binding, json.decodeFromString<CacheBinding>(bindingRaw))
        assertEquals(transition, json.decodeFromString<AccountTransition>(transitionRaw))
        assertFalse(bindingRaw.contains("password"))
        assertFalse(transitionRaw.contains("token"))
    }

    @Test
    fun accountMutationGateSerializesConcurrentCriticalSections() = runTest {
        val gate = MutexAccountMutationGate()
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()

        val first = async {
            gate.withExclusive {
                events += "first-start"
                firstEntered.complete(Unit)
                releaseFirst.await()
                events += "first-end"
            }
        }
        firstEntered.await()
        val second = async {
            gate.withExclusive { events += "second" }
        }

        assertEquals(listOf("first-start"), events)
        releaseFirst.complete(Unit)
        first.await()
        second.await()
        assertEquals(listOf("first-start", "first-end", "second"), events)
    }

    @Test
    fun initialRestoreBoundarySettlesOnceAcrossRestoreForBoundaryFailureAndIgnoresStaleCalls() = runTest {
        AccountFixture().use { f ->
            val loginRepo = f.repository()
            val loggedIn = assertIs<AccountSessionState.Authenticated>(loginRepo.login("a@example.test", "example"))
            val expectedBoundary = loggedIn.binding.asAccountBoundary()

            // 1) Stale restoreForBoundary must NOT consume the initial attempt; subsequent restoreSession succeeds.
            val repo1 = f.repository()
            val captured1 = repo1.captureOrAwaitInitialRestoreBoundary()
            val staleBoundary = expectedBoundary.copy(boundaryEpoch = expectedBoundary.boundaryEpoch + 99L)
            assertNull(repo1.restoreForBoundary(staleBoundary))
            assertFalse(captured1.isCompleted)
            assertIs<AccountSessionState.Authenticated>(repo1.restoreSession())
            assertEquals(expectedBoundary, captured1.await())
            assertEquals(expectedBoundary, repo1.captureOrAwaitInitialRestoreBoundary().await())

            // 2) Failed restoreForBoundary settles the initial attempt to null so a later restoreSession retry cannot bind.
            val repo2 = f.repository()
            val captured2 = repo2.captureOrAwaitInitialRestoreBoundary()
            f.unavailable = true
            assertFailsWith<AccountProblem> { repo2.restoreForBoundary(expectedBoundary) }
            assertTrue(captured2.isCompleted)
            assertNull(captured2.await())

            f.unavailable = false
            assertIs<AccountSessionState.Authenticated>(repo2.restoreSession())
            // Original pre-failure capture stays null; new capture after success gets the active boundary.
            assertNull(captured2.await())
            assertEquals(expectedBoundary, repo2.captureOrAwaitInitialRestoreBoundary().await())

            // 3) Classification failure inside valid restoreForBoundary settles the initial attempt
            //    even when a second restoreSession() is queued behind it and later succeeds.
            val enteredClassify = CompletableDeferred<Unit>()
            val releaseClassify = CompletableDeferred<Boolean>()
            var failFirstRead = true
            val suspendingTokens = object : AuthTokenStore by f.tokens {
                override suspend fun readActiveToken(): String? {
                    if (failFirstRead) {
                        failFirstRead = false
                        enteredClassify.complete(Unit)
                        if (releaseClassify.await()) {
                            throw SecureTokenStoreException("transient keystore failure")
                        }
                    }
                    return f.tokens.readActiveToken()
                }
            }
            val repo3 = f.repository(tokenStoreOverride = suspendingTokens)
            val firstRestore = async { runCatching { repo3.restoreForBoundary(expectedBoundary) } }
            enteredClassify.await()
            val capturedDuringClassify = repo3.captureOrAwaitInitialRestoreBoundary()
            val queuedForegroundRestore = async { repo3.restoreSession() }
            releaseClassify.complete(true)
            assertIs<AccountProblem>(firstRestore.await().exceptionOrNull())
            assertIs<AccountSessionState.Authenticated>(queuedForegroundRestore.await())
            assertNull(capturedDuringClassify.await())

            // 4) Classification cancellation inside valid restoreForBoundary also settles the initial attempt to null.
            val enteredCancelClassify = CompletableDeferred<Unit>()
            val neverFinish = CompletableDeferred<Unit>()
            var blockCancelRead = true
            val cancellingTokens = object : AuthTokenStore by f.tokens {
                override suspend fun readActiveToken(): String? {
                    if (blockCancelRead) {
                        blockCancelRead = false
                        enteredCancelClassify.complete(Unit)
                        neverFinish.await()
                    }
                    return f.tokens.readActiveToken()
                }
            }
            val repo4 = f.repository(tokenStoreOverride = cancellingTokens)
            val cancelledRestore = async { repo4.restoreForBoundary(expectedBoundary) }
            enteredCancelClassify.await()
            val capturedBeforeCancel = repo4.captureOrAwaitInitialRestoreBoundary()
            val queuedAfterCancel = async { repo4.restoreSession() }
            cancelledRestore.cancel()
            assertFailsWith<CancellationException> { cancelledRestore.await() }
            assertIs<AccountSessionState.Authenticated>(queuedAfterCancel.await())
            assertNull(capturedBeforeCancel.await())
        }
    }
}
