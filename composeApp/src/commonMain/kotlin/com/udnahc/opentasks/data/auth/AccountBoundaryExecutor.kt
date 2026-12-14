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
