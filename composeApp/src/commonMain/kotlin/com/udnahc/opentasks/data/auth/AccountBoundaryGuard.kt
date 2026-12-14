package com.udnahc.opentasks.data.auth

import com.udnahc.opentasks.data.settings.AccountStateStore

/** Fail-closed validation for callbacks that can outlive the foreground session. */
class AccountBoundaryGuard(
    private val stateStore: AccountStateStore,
) {
    suspend fun activeBoundary(): AccountBoundary? {
        if (stateStore.readTransition() != null) return null
        val binding = stateStore.readCacheBinding()?.takeIf { it.isValidActiveBinding() } ?: return null
        if (stateStore.readLegacyCacheIdentity().blocks(binding)) return null
        val last = stateStore.readLastBoundaryEpoch()
        if (binding.boundaryEpoch > last) return null
        if (binding.mode.isRemote) {
            val settings = stateStore.readBackendSettings()
            if (binding.boundaryEpoch != last || settings.pending != null ||
                settings.active?.matches(binding) != true) return null
        }
        return binding.asAccountBoundary()
    }

    suspend fun matches(accountId: String?, boundaryEpoch: Long): Boolean {
        if (accountId.isNullOrBlank() || boundaryEpoch <= 0L) return false
        val active = activeBoundary() ?: return false
        return active.accountId == accountId && active.boundaryEpoch == boundaryEpoch
    }
}
