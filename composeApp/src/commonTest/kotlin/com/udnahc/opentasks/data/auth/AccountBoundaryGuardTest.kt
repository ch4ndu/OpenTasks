package com.udnahc.opentasks.data.auth

import com.udnahc.opentasks.data.settings.AccountStateStore
import com.udnahc.opentasks.data.settings.LegacyCacheIdentity
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AccountBoundaryGuardTest {
    private val binding = CacheBinding(
        canonicalEndpoint = "test-project",
        serverInstanceId = "test-project",
        accountId = "account-a",
        capabilityVersion = 1,
        mode = CacheMode.FIREBASE,
        boundaryEpoch = 7,
    )

    @Test
    fun activeBindingAcceptsOnlyMatchingAccountAndEpoch() = runTest {
        val guard = AccountBoundaryGuard(FakeAccountStateStore(binding = binding))

        assertEquals(binding.asAccountBoundary(), guard.activeBoundary())
        assertTrue(guard.matches("account-a", 7))
        assertFalse(guard.matches("account-b", 7))
        assertFalse(guard.matches("account-a", 6))
        assertFalse(guard.matches(null, 7))
        assertFalse(guard.matches("account-a", 0))
    }

    @Test
    fun transitionAndMissingBindingFailClosed() = runTest {
        val transition = AccountTransition(
            sourceAccountId = "account-a",
            destinationAccountId = "account-b",
            canonicalEndpoint = binding.canonicalEndpoint,
            serverInstanceId = binding.serverInstanceId,
            capabilityVersion = binding.capabilityVersion,
            boundaryEpoch = 8,
            phase = AccountTransitionPhase.PREPARED,
        )

        assertNull(AccountBoundaryGuard(FakeAccountStateStore()).activeBoundary())
        assertNull(AccountBoundaryGuard(FakeAccountStateStore(binding, transition)).activeBoundary())
        assertFalse(AccountBoundaryGuard(FakeAccountStateStore(binding, transition)).matches("account-a", 7))
    }

    @Test
    fun legacyModeAndMismatchedProjectNeverAuthorizeACallback() = runTest {
        val store = FakeAccountStateStore(binding, settings = BackendSettings())
        val guard = AccountBoundaryGuard(store)
        assertNull(guard.activeBoundary())
        store.settings = BackendSettings(active = BackendConfig.Firebase("another", "key", "another.appspot.com"))
        assertNull(guard.activeBoundary())
        for (invalid in listOf(binding.copy(mode = CacheMode.POCKETBASE), binding.copy(serverInstanceId = "another"))) {
            assertNull(AccountBoundaryGuard(FakeAccountStateStore(invalid)).activeBoundary())
        }
    }

    @Test
    fun matchingUidAndEpochNeverAuthorizeAnotherServerOrInstance() = runTest {
        val config = BackendConfig.PocketBase("https://tasks.example", "one")
        val remote = config.binding(binding.accountId, binding.boundaryEpoch)
        val store = FakeAccountStateStore(remote)
        val guard = AccountBoundaryGuard(store)
        assertEquals(remote.asAccountBoundary(), guard.activeBoundary())
        for (other in listOf(config.copy(instanceId = "two"), config.copy(origin = "https://other.example"), testFirebaseConfig)) {
            store.settings = BackendSettings(active = other)
            assertFalse(guard.matches(binding.accountId, binding.boundaryEpoch))
        }
    }

    @Test
    fun localBindingUsesTheSameOwnerEpochBoundaryWithoutRemoteIdentity() = runTest {
        val local = CacheBinding(
            canonicalEndpoint = "",
            serverInstanceId = "",
            accountId = LOCAL_CACHE_OWNER_ID,
            capabilityVersion = 0,
            boundaryEpoch = 9L,
            mode = CacheMode.LOCAL_ONLY,
        )
        val guard = AccountBoundaryGuard(FakeAccountStateStore(binding = local))

        assertEquals(local.asAccountBoundary(), guard.activeBoundary())
        assertTrue(guard.matches(LOCAL_CACHE_OWNER_ID, 9L))
        assertFalse(guard.matches(LOCAL_CACHE_OWNER_ID, 8L))
    }
}

internal val testFirebaseConfig = BackendConfig.Firebase("test-project", "test-api-key", "test-project.firebasestorage.app")

internal fun testBackendSettings(binding: CacheBinding?) = BackendSettings(active = when {
    binding?.isValidPocketBaseBinding() == true -> BackendConfig.PocketBase(binding.canonicalEndpoint, binding.serverInstanceId)
    binding?.mode == CacheMode.FIREBASE -> testFirebaseConfig
    else -> null
})

internal class FakeAccountStateStore(
    var binding: CacheBinding? = null,
    var transition: AccountTransition? = null,
    var settings: BackendSettings = testBackendSettings(binding),
) : AccountStateStore {
    private var epoch = maxOf(binding?.boundaryEpoch ?: 0L, transition?.boundaryEpoch ?: 0L)
    override suspend fun readCacheBinding(): CacheBinding? = binding
    override suspend fun writeCacheBinding(binding: CacheBinding) = persistBindingAndTransition(binding, transition)
    override suspend fun clearCacheBinding() { binding = null }
    override suspend fun readTransition(): AccountTransition? = transition
    override suspend fun writeTransition(transition: AccountTransition) = persistBindingAndTransition(binding, transition)
    override suspend fun clearTransition() { transition = null }
    override suspend fun readBackendSettings() = settings

    override suspend fun persistBindingAndTransition(
        binding: CacheBinding?,
        transition: AccountTransition?,
        backendSettings: BackendSettings?,
    ) {
        this.binding = binding
        this.transition = transition
        if (backendSettings != null) settings = backendSettings
        epoch = maxOf(epoch, binding?.boundaryEpoch ?: 0L, transition?.boundaryEpoch ?: 0L)
    }

    override suspend fun <T> replaceCacheAndPersist(
        binding: CacheBinding?,
        transition: AccountTransition?,
        clearCache: suspend () -> T,
    ): T {
        val result = clearCache()
        persistBindingAndTransition(binding, transition)
        return result
    }

    override suspend fun readLegacyCacheIdentity(): LegacyCacheIdentity = LegacyCacheIdentity(null, null)
    override suspend fun readLastBoundaryEpoch(): Long = epoch
}
