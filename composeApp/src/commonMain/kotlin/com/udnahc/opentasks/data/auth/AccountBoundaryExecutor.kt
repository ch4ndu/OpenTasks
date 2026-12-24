package com.udnahc.opentasks.data.auth

import kotlin.coroutines.cancellation.CancellationException

/**
 * Executes work that is authorized by the active local or authenticated cache boundary.
 *
 * Session restoration happens before the shared mutation gate is acquired
 * because restoration itself enters that gate. The gate then covers live
 * session/binding validation and the complete authorized operation, so an
 * account transition cannot occur between validation and account-owned work.
 */
class AccountBoundaryExecutor(
    private val accountRepository: AccountRepository,
    private val accountBoundaryGuard: AccountBoundaryGuard,
    private val mutationGate: AccountMutationGate,
) {
    /**
     * Captures only the live foreground active-cache identity before the caller
     * performs its first suspension. The full binding is revalidated after the
     * shared mutation gate is acquired.
     */
    fun captureForegroundBoundary(): AccountBoundary? {
        val binding = accountRepository.sessionState.value.activeBindingOrNull() ?: return null
        return binding.takeIf { it.isValidActiveBinding() }?.asAccountBoundary()
    }

    fun captureAuthenticatedForegroundBoundary(): AccountBoundary? {
        val authenticated = accountRepository.sessionState.value as? AccountSessionState.Authenticated
            ?: return null
        return authenticated.activeBindingOrNull()?.asAccountBoundary()
    }

    /**
     * Runs a foreground mutation and all of its account-owned side effects
     * under one held boundary. Unlike the restore-capable entrypoint below,
     * this path must reject immediately unless the live session already owns
     * an active local or remote cache.
     */
    suspend fun <T> withForegroundBoundary(
        block: suspend (AccountBoundary) -> T,
    ): T {
        val expected = captureForegroundBoundary()
            ?: throw AccountBoundaryRejectedException()

        return withForegroundBoundary(expected, block)
    }

    /**
     * Runs work only if the exact boundary captured by a synchronous caller is
     * still active after the shared mutation gate is acquired.
     */
    suspend fun <T> withForegroundBoundary(
        expected: AccountBoundary,
        block: suspend (AccountBoundary) -> T,
    ): T {

        return mutationGate.withExclusive {
            val boundary = validateForegroundBoundary(expected)
                ?: throw AccountBoundaryRejectedException()
            block(boundary)
        }
    }

    suspend fun currentBoundary(): AccountBoundary? = withActiveCacheBoundary { it }

    suspend fun <T> withActiveCacheBoundary(
        block: suspend (AccountBoundary) -> T,
    ): T? = withActiveCacheBoundary(null, null, block)

    suspend fun <T> withActiveCacheBoundary(
        expectedAccountId: String? = null,
        expectedBoundaryEpoch: Long? = null,
        block: suspend (AccountBoundary) -> T,
    ): T? = withRestoredBoundary(expectedAccountId, expectedBoundaryEpoch, false, block)

    suspend fun <T> withAuthenticatedBoundary(
        block: suspend (AccountBoundary) -> T,
    ): T? = withAuthenticatedBoundary(null, null, block)

    suspend fun <T> withAuthenticatedBoundary(
        expectedAccountId: String? = null,
        expectedBoundaryEpoch: Long? = null,
        block: suspend (AccountBoundary) -> T,
    ): T? = withRestoredBoundary(expectedAccountId, expectedBoundaryEpoch, true, block)

    /**
     * Runs [block] while holding the validated active-cache boundary gate, distinguishing confirmed
     * inactivity from indeterminate read/restoration failures so background workers never drop
     * successor scheduling silently on transient errors.
     */
    suspend fun <T> withActiveCacheBoundaryResult(
        block: suspend (AccountBoundary) -> T,
    ): ActiveBoundaryResult<T> {
        val durable = try {
            accountBoundaryGuard.activeBoundary()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return ActiveBoundaryResult.Indeterminate(error)
        }
        if (durable != null && accountRepository.sessionState.value.activeBindingOrNull() == null) {
            try {
                accountRepository.restoreForBoundary(durable)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                return ActiveBoundaryResult.Indeterminate(error)
            }
        }
        return mutationGate.withExclusive {
            val currentDurable = try {
                accountBoundaryGuard.activeBoundary()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                return@withExclusive ActiveBoundaryResult.Indeterminate(error)
            }
            if (currentDurable == null) {
                return@withExclusive ActiveBoundaryResult.ConfirmedInactive
            }
            val session = accountRepository.sessionState.value
            val live = session.activeBindingOrNull()?.takeIf { it.isValidActiveBinding() }?.asAccountBoundary()
            when {
                live == currentDurable -> ActiveBoundaryResult.Active(block(currentDurable))
                session !is AccountSessionState.Restoring -> ActiveBoundaryResult.ConfirmedInactive
                else -> ActiveBoundaryResult.Indeterminate()
            }
        }
    }

    /**
     * Runs either [onActive] or [onConfirmedInactive] synchronously while holding the shared
     * account mutation gate. Transient storage failures or indeterminate restoring states invoke
     * neither callback so valid scheduled work is never cancelled spuriously.
     */
    suspend fun withActiveCacheBoundaryOrConfirmedInactive(
        onActive: suspend (AccountBoundary) -> Unit,
        onConfirmedInactive: suspend () -> Unit,
    ) {
        val durable = try {
            accountBoundaryGuard.activeBoundary()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return
        }
        if (durable != null && accountRepository.sessionState.value.activeBindingOrNull() == null) {
            try {
                accountRepository.restoreForBoundary(durable)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return
            }
        }
        mutationGate.withExclusive {
            val currentDurable = try {
                accountBoundaryGuard.activeBoundary()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@withExclusive
            }
            if (currentDurable == null) {
                onConfirmedInactive()
                return@withExclusive
            }
            val session = accountRepository.sessionState.value
            val live = session.activeBindingOrNull()?.takeIf { it.isValidActiveBinding() }?.asAccountBoundary()
            when {
                live == currentDurable -> onActive(currentDurable)
                session !is AccountSessionState.Restoring -> onConfirmedInactive()
            }
        }
    }

    /**
     * Foreground account-state variant that never triggers restoration. Runs either [onActive] or
     * [onConfirmedInactive] while holding the shared mutation gate, skipping cancellation on
     * transient read errors or while initial restoration is still in progress.
     */
    suspend fun withForegroundBoundaryOrConfirmedInactive(
        onActive: suspend (AccountBoundary) -> Unit,
        onConfirmedInactive: suspend () -> Unit,
    ) {
        mutationGate.withExclusive {
            val session = accountRepository.sessionState.value
            if (session is AccountSessionState.Restoring) return@withExclusive
            val currentDurable = try {
                accountBoundaryGuard.activeBoundary()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@withExclusive
            }
            val live = session.activeBindingOrNull()?.takeIf { it.isValidActiveBinding() }?.asAccountBoundary()
            when {
                live != null && currentDurable == live -> onActive(live)
                live == null || currentDurable == null -> onConfirmedInactive()
            }
        }
    }

    private suspend fun <T> withRestoredBoundary(
        accountId: String?,
        epoch: Long?,
        authenticated: Boolean,
        block: suspend (AccountBoundary) -> T,
    ): T? {
        if ((accountId == null) != (epoch == null) || accountId?.isBlank() == true || (epoch ?: 1L) <= 0L) return null
        val expected = try {
            val durable = accountBoundaryGuard.activeBoundary() ?: return null
            if (authenticated && !durable.mode.isRemote) return null
            if (accountId != null && (durable.accountId != accountId || durable.boundaryEpoch != epoch)) return null
            val live = accountRepository.sessionState.value.activeBindingOrNull()
            if (live == null) {
                val restored = accountRepository.restoreForBoundary(durable) ?: return null
                if (restored.activeBindingOrNull()?.asAccountBoundary() != durable) return null
            } else if (!durable.matches(live)) return null
            durable
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return null
        }

        return mutationGate.withExclusive {
            val current = validateForegroundBoundary(expected) ?: return@withExclusive null
            block(current)
        }
    }

    private suspend fun validateForegroundBoundary(expected: AccountBoundary): AccountBoundary? {
        if (captureForegroundBoundary() != expected) return null
        return try {
            accountBoundaryGuard.activeBoundary()?.takeIf { it == expected }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }
}

sealed interface ActiveBoundaryResult<out T> {
    data class Active<T>(val value: T) : ActiveBoundaryResult<T>
    data object ConfirmedInactive : ActiveBoundaryResult<Nothing>
    data class Indeterminate(val cause: Exception? = null) : ActiveBoundaryResult<Nothing>
}

class AccountBoundaryRejectedException : IllegalStateException(
    "Foreground account-bound action was rejected because the active cache boundary is unavailable or stale",
)

/** Compatibility seam for direct action tests; production DI always supplies the executor. */
suspend fun <T> AccountBoundaryExecutor?.withForegroundActionBoundary(
    block: suspend () -> T,
): T = if (this == null) block() else withForegroundBoundary { block() }

/** Compatibility seam for direct tests; production callers provide both values. */
suspend fun <T> AccountBoundaryExecutor?.withForegroundActionBoundary(
    expectedBoundary: AccountBoundary?,
    block: suspend () -> T,
): T = if (this == null) {
    block()
} else {
    withForegroundBoundary(expectedBoundary ?: throw AccountBoundaryRejectedException()) { block() }
}
