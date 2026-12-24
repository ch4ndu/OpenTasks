package com.udnahc.opentasks.domain.action.settings

import com.udnahc.opentasks.data.sync.SyncOutcome
import com.udnahc.opentasks.data.sync.SyncPassContext
import com.udnahc.opentasks.data.sync.SyncService
import com.udnahc.opentasks.data.sync.SyncTrigger
import com.udnahc.opentasks.data.sync.findSyncAuthenticationRejected
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.cancellation.CancellationException
import org.lighthousegames.logging.logging

private val log = logging("TriggerSyncAction")

class TriggerSyncAction internal constructor(
    private val syncService: SyncService,
    private val runSyncPass: suspend (SyncPassContext) -> Unit = { syncService.syncAll(it) },
    coroutineDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val waitForDebounce: suspend (Long) -> Unit = { delay(it) },
    private val rebuildReminders: (suspend () -> Unit)? = null,
) : SyncTrigger {
    // Long-lived scope: this class is a Koin `single` that lives for the app's lifetime.
    // SupervisorJob ensures individual sync failures don't cancel the entire scope.
    private val scope = CoroutineScope(SupervisorJob() + coroutineDispatcher)
    private val debounceMutex = Mutex()
    private var pendingDelayJob: Job? = null

    fun close() {
        scope.cancel()
    }

    val outcome: StateFlow<SyncOutcome> = syncService.outcome

    companion object {
        private const val DEBOUNCE_DELAY_MS = 2000L
    }

    /**
     * Captures the exact active session before queuing work.
     * Rapid calls are debounced: only the last call within a 2-second window
     * actually triggers the sync.
     */
    suspend operator fun invoke() = triggerSync()

    override suspend fun triggerSync() {
        log.d { "Triggering sync (debounced)" }
        val expected = syncService.captureActivePass() ?: return
        debounceMutex.withLock {
            pendingDelayJob?.cancel()
            val job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    waitForDebounce(DEBOUNCE_DELAY_MS)
                    val owningJob = currentCoroutineContext()[Job]
                    val claimed = debounceMutex.withLock {
                        if (pendingDelayJob === owningJob) {
                            pendingDelayJob = null
                            true
                        } else {
                            false
                        }
                    }
                    if (!claimed) return@launch
                    log.d { "Debounce elapsed, starting sync" }
                    syncAndMaintain(expected)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    log.e { "Debounced sync failed" }
                }
            }
            pendingDelayJob = job
            job.start()
        }
    }

    /**
     * Runs a full sync immediately in the caller's coroutine and suspends until it completes.
     * Cancels any pending debounced sync. Use for user-initiated syncs (e.g. pull-to-refresh)
     * that need to show progress tied to actual completion.
     */
    suspend fun syncNow(maintainReminders: Boolean = true) {
        log.d { "Triggering sync (immediate)" }
        val expected = syncService.captureActivePass() ?: return
        val pending = debounceMutex.withLock {
            pendingDelayJob.also { pendingDelayJob = null }
        }
        pending?.cancelAndJoin()
        syncAndMaintain(expected, maintainReminders)
    }

    private suspend fun syncAndMaintain(expected: SyncPassContext, maintainReminders: Boolean = true) {
        val rebuild = rebuildReminders?.takeIf { maintainReminders } ?: return runSyncPass(expected)
        // A stale record can follow committed schedule changes. Recheck the session under the gate.
        val failure = try {
            runSyncPass(expected)
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (error.findSyncAuthenticationRejected() != null) throw error
            error
        }
        try {
            syncService.withActivePass(expected, rebuild)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (failure == null) throw error
            failure.addSuppressed(error)
        }
        if (failure != null) throw failure
    }

    suspend fun cancelPendingSync() {
        val pending = debounceMutex.withLock {
            pendingDelayJob.also { pendingDelayJob = null }
        }
        pending?.cancelAndJoin()
    }
}
