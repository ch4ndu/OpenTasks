package com.udnahc.opentasks.data.sync

import com.udnahc.opentasks.data.auth.AccountBoundary
import com.udnahc.opentasks.data.auth.AccountBoundaryRejectedException
import com.udnahc.opentasks.data.auth.ActiveBoundaryResult
import com.udnahc.opentasks.data.auth.CacheMode
import com.udnahc.opentasks.data.auth.isRemote
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

enum class BackgroundRefreshOutcome {
    EXECUTED,
    CONFIRMED_INACTIVE,
    FAILED,
}

suspend fun executeBackgroundRefreshWithReschedule(
    withActiveBoundaryAndReschedule: suspend (onActiveBoundary: () -> Unit) -> AccountBoundary?,
    onActiveBoundary: () -> Unit,
    runMaintenance: suspend (AccountBoundary) -> Unit,
): Boolean {
    val capturedBoundary = withActiveBoundaryAndReschedule(onActiveBoundary) ?: return false
    currentCoroutineContext().ensureActive()
    runMaintenance(capturedBoundary)
    return true
}

/**
 * Distinguishes confirmed inactivity from indeterminate boundary failures with one bounded retry,
 * and propagates successor-scheduling failures so background refresh never ends its chain silently.
 */
suspend fun executeBackgroundRefreshWithRescheduleResult(
    withActiveBoundaryAndReschedule: suspend (
        onActiveBoundary: () -> Boolean,
    ) -> ActiveBoundaryResult<Pair<AccountBoundary, Boolean>>,
    onActiveBoundary: () -> Boolean,
    runMaintenance: suspend (AccountBoundary) -> Unit,
): BackgroundRefreshOutcome {
    var result = withActiveBoundaryAndReschedule(onActiveBoundary)
    if (result is ActiveBoundaryResult.Indeterminate) {
        currentCoroutineContext().ensureActive()
        result = withActiveBoundaryAndReschedule(onActiveBoundary)
    }
    return when (result) {
        is ActiveBoundaryResult.ConfirmedInactive -> BackgroundRefreshOutcome.CONFIRMED_INACTIVE
        is ActiveBoundaryResult.Indeterminate -> BackgroundRefreshOutcome.FAILED
        is ActiveBoundaryResult.Active -> {
            val (capturedBoundary, scheduledNext) = result.value
            currentCoroutineContext().ensureActive()
            runMaintenance(capturedBoundary)
            if (scheduledNext) BackgroundRefreshOutcome.EXECUTED else BackgroundRefreshOutcome.FAILED
        }
    }
}

suspend fun runScheduledSyncMaintenance(
    capturedBoundary: AccountBoundary,
    syncNetwork: suspend (AccountBoundary) -> Unit,
    withRevalidatedBoundary: suspend (
        AccountBoundary,
        suspend (AccountBoundary) -> Unit,
    ) -> Unit,
    maintenanceSteps: List<suspend (AccountBoundary) -> Unit>,
) {
    var syncFailure: Exception? = null
    if (capturedBoundary.mode == CacheMode.POCKETBASE) throw AccountBoundaryRejectedException()
    if (capturedBoundary.mode.isRemote) {
        try {
            withRevalidatedBoundary(capturedBoundary) { boundary ->
                syncNetwork(boundary)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: AccountBoundaryRejectedException) {
            throw error
        } catch (error: Exception) {
            error.rethrowSyncAuthenticationRejected()
            syncFailure = error
        }
    }

    val maintenanceFailures = mutableListOf<Exception>()
    try {
        withRevalidatedBoundary(capturedBoundary) { boundary ->
            maintenanceSteps.forEach { step ->
                try {
                    step(boundary)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: AccountBoundaryRejectedException) {
                    throw error
                } catch (error: Exception) {
                    error.rethrowSyncAuthenticationRejected()
                    maintenanceFailures += error
                }
            }
        }
    } catch (error: CancellationException) {
        maintenanceFailures.forEach(error::addSuppressed)
        throw error
    } catch (error: Exception) {
        val authenticationRejection = error.findSyncAuthenticationRejected()
        if (authenticationRejection != null) {
            maintenanceFailures.forEach(authenticationRejection::addSuppressed)
            throw authenticationRejection
        }
        val originalSyncFailure = syncFailure
        if (originalSyncFailure != null) {
            maintenanceFailures.forEach(originalSyncFailure::addSuppressed)
            originalSyncFailure.addSuppressed(error)
            throw originalSyncFailure
        }
        maintenanceFailures.forEach(error::addSuppressed)
        throw error
    }

    val originalSyncFailure = syncFailure
    if (originalSyncFailure != null) {
        maintenanceFailures.forEach(originalSyncFailure::addSuppressed)
        throw originalSyncFailure
    }
    if (maintenanceFailures.isNotEmpty()) {
        val firstFailure = maintenanceFailures.first()
        maintenanceFailures.drop(1).forEach(firstFailure::addSuppressed)
        throw firstFailure
    }
}
