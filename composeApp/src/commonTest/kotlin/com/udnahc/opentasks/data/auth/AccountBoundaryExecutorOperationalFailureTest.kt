package com.udnahc.opentasks.data.auth

import com.udnahc.opentasks.data.settings.AccountStateStore
import com.udnahc.opentasks.data.settings.LegacyCacheIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AccountBoundaryExecutorOperationalFailureTest {
    private val binding = CacheBinding(
        canonicalEndpoint = "test-project",
        serverInstanceId = "test-project",
        accountId = "account-a",
        capabilityVersion = 1,
        mode = CacheMode.FIREBASE,
        boundaryEpoch = 1L,
    )
    private val authenticated = AccountSessionState.Authenticated(
        account = AuthenticatedAccount("account-a"),
        binding = binding,
        freshness = AccountSessionFreshness.ONLINE,
    )

    @Test
    fun foregroundGuardOperationalFailureRejectsWithoutRunningCallback() = runTest {
        val repository = ExecutorTestAccountRepository(authenticated) { authenticated }
        val executor = AccountBoundaryExecutor(
            accountRepository = repository,
            accountBoundaryGuard = AccountBoundaryGuard(FailingBoundaryStateStore(binding, IllegalStateException("read"))),
            mutationGate = MutexAccountMutationGate(),
        )
        var callbackRuns = 0
        val expected = executor.captureForegroundBoundary() ?: error("expected foreground boundary")

        assertFailsWith<AccountBoundaryRejectedException> {
            executor.withForegroundBoundary(expected) { callbackRuns += 1 }
        }

        assertEquals(0, callbackRuns)
    }

    @Test
    fun restoreAndRestoredBoundaryOperationalFailuresReturnNullWithoutCallbacks() = runTest {
        val restoreFailure = IllegalStateException("restore")
        val restoreExecutor = AccountBoundaryExecutor(
            accountRepository = ExecutorTestAccountRepository(AccountSessionState.SignedOut) { throw restoreFailure },
            accountBoundaryGuard = AccountBoundaryGuard(FailingBoundaryStateStore(binding)),
            mutationGate = MutexAccountMutationGate(),
        )
        var restoreCallbackRuns = 0

        val restored = restoreExecutor.withActiveCacheBoundary { restoreCallbackRuns += 1 }

        assertNull(restored)
        assertEquals(0, restoreCallbackRuns)

        val validationExecutor = AccountBoundaryExecutor(
            accountRepository = ExecutorTestAccountRepository(AccountSessionState.SignedOut) { authenticated },
            accountBoundaryGuard = AccountBoundaryGuard(FailingBoundaryStateStore(binding, IllegalStateException("guard"))),
            mutationGate = MutexAccountMutationGate(),
        )
        var validationCallbackRuns = 0

        val validated = validationExecutor.withActiveCacheBoundary { validationCallbackRuns += 1 }

        assertNull(validated)
        assertEquals(0, validationCallbackRuns)
    }

    @Test
    fun operationalFailureHandlingDoesNotConvertCancellation() = runTest {
        val cancellation = CancellationException("cancelled")
        val executor = AccountBoundaryExecutor(
            accountRepository = ExecutorTestAccountRepository(AccountSessionState.SignedOut) { throw cancellation },
            accountBoundaryGuard = AccountBoundaryGuard(FailingBoundaryStateStore(binding)),
            mutationGate = MutexAccountMutationGate(),
        )

        val thrown = assertFailsWith<CancellationException> {
            executor.withActiveCacheBoundary { error("must not run") }
        }

        assertSame(cancellation, thrown)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun accountBoundaryExecutorSerializesActiveAndConfirmedInactiveAndSkipsTransientFailures() = runTest {
        val gate = MutexAccountMutationGate()
        val activeBinding = CacheBinding("", "", LOCAL_CACHE_OWNER_ID, 0, 1L, CacheMode.LOCAL_ONLY)
        val baseStore = FakeAccountStateStore(binding = activeBinding)
        var failReads = false
        val fakeRepo = FakeAccountRepository(AccountSessionState.LocalOnly(activeBinding), gate)
        val stateStore = object : AccountStateStore by baseStore {
            override suspend fun readCacheBinding(): CacheBinding? {
                if (failReads) throw IllegalStateException("transient Room failure")
                return baseStore.readCacheBinding()
            }
        }
        val executor = AccountBoundaryExecutor(fakeRepo, AccountBoundaryGuard(stateStore), gate)
        val events = mutableListOf<String>()
        val competingScope = CoroutineScope(coroutineContext)

        var activeCompetingEntered = false
        var activeCompetingJob: Deferred<Unit>? = null
        executor.withActiveCacheBoundaryOrConfirmedInactive(
            onActive = { boundary ->
                activeCompetingJob = competingScope.async { gate.withExclusive { activeCompetingEntered = true } }
                runCurrent()
                assertFalse(activeCompetingEntered)
                events += "active:${boundary.accountId}"
            },
            onConfirmedInactive = { events += "inactive" },
        )
        assertNotNull(activeCompetingJob).await()
        assertTrue(activeCompetingEntered)
        assertEquals(listOf("active:${activeBinding.accountId}"), events)

        failReads = true
        executor.withActiveCacheBoundaryOrConfirmedInactive({ events += "active-err" }, { events += "inactive-err" })
        executor.withForegroundBoundaryOrConfirmedInactive({ events += "fg-active-err" }, { events += "fg-inactive-err" })
        assertEquals(listOf("active:${activeBinding.accountId}"), events)

        failReads = false
        fakeRepo.publishState(AccountSessionState.Restoring)
        executor.withForegroundBoundaryOrConfirmedInactive({ events += "fg-restoring-active" }, { events += "fg-restoring-inactive" })
        assertEquals(listOf("active:${activeBinding.accountId}"), events)

        baseStore.binding = null
        fakeRepo.publishState(AccountSessionState.SignedOut)
        var inactiveCompetingEntered = false
        var inactiveCompetingJob: Deferred<Unit>? = null
        executor.withActiveCacheBoundaryOrConfirmedInactive(
            onActive = { events += "active-signedout" },
            onConfirmedInactive = {
                inactiveCompetingJob = competingScope.async { gate.withExclusive { inactiveCompetingEntered = true } }
                runCurrent()
                assertFalse(inactiveCompetingEntered)
                events += "inactive-held"
            },
        )
        assertNotNull(inactiveCompetingJob).await()
        assertTrue(inactiveCompetingEntered)
        assertEquals(listOf("active:${activeBinding.accountId}", "inactive-held"), events)
    }
}

private class ExecutorTestAccountRepository(
    initialState: AccountSessionState,
    private val restore: suspend () -> AccountSessionState,
) : AccountRepository {
    private val state = MutableStateFlow(initialState)

    override val sessionState: StateFlow<AccountSessionState> = state

    override suspend fun restoreSession(): AccountSessionState = restore().also { state.value = it }

    override suspend fun startLocalOnly(): AccountSessionState = error("not used")

    override suspend fun clearLocalData(): AccountSessionState = error("not used")

    override suspend fun login(email: String, password: String): AccountSessionState = error("not used")

    override suspend fun reauthenticate(email: String, password: String): AccountSessionState = error("not used")

    override suspend fun switchAccount(email: String, password: String): AccountSessionState = error("not used")

    override suspend fun logout(): AccountSessionState = error("not used")
}

private class FailingBoundaryStateStore(
    private var binding: CacheBinding?,
    private val readFailure: Throwable? = null,
) : AccountStateStore {
    override suspend fun readCacheBinding(): CacheBinding? = binding

    override suspend fun writeCacheBinding(binding: CacheBinding) {
        this.binding = binding
    }

    override suspend fun clearCacheBinding() {
        binding = null
    }

    override suspend fun readTransition(): AccountTransition? {
        readFailure?.let { throw it }
        return null
    }

    override suspend fun writeTransition(transition: AccountTransition) = Unit

    override suspend fun clearTransition() = Unit

    override suspend fun readBackendSettings() = testBackendSettings(binding)

    override suspend fun persistBindingAndTransition(
        binding: CacheBinding?, transition: AccountTransition?, backendSettings: BackendSettings?,
    ) {
        this.binding = binding
    }

    override suspend fun <T> replaceCacheAndPersist(
        binding: CacheBinding?,
        transition: AccountTransition?,
        clearCache: suspend () -> T,
    ): T = clearCache().also { this.binding = binding }

    override suspend fun readLegacyCacheIdentity(): LegacyCacheIdentity = LegacyCacheIdentity(null, null)

    override suspend fun readLastBoundaryEpoch(): Long = binding?.boundaryEpoch ?: 0L
}
