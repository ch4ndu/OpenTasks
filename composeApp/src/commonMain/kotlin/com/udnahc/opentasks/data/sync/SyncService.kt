package com.udnahc.opentasks.data.sync

import com.udnahc.opentasks.data.auth.AccountFailure
import com.udnahc.opentasks.data.auth.AccountMutationGate
import com.udnahc.opentasks.data.auth.BackendException
import com.udnahc.opentasks.data.auth.BackendFailure
import com.udnahc.opentasks.data.auth.accountFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class SyncService internal constructor(
    adapters: List<FirebaseSyncAdapter>,
    private val accountMutationGate: AccountMutationGate,
    private val activePass: () -> SyncPassContext?,
    private val isPristineInboxOnly: suspend () -> Boolean,
    private val onAuthenticationRejected: suspend (SyncPassContext) -> Boolean,
    private val onDestinationChanged: suspend (SyncPassContext, Boolean) -> Unit = { _, _ -> },
) {
    private val ordered = adapters.inDependencyOrder()
    private val syncMutex = Mutex()
    private val resetMutex = Mutex()
    private val resetInProgress = MutableStateFlow(false)
    private val _outcome = MutableStateFlow<SyncOutcome>(SyncOutcome.Idle)
    val outcome: StateFlow<SyncOutcome> = _outcome.asStateFlow()

    internal fun captureActivePass(): SyncPassContext? = activePass()?.takeUnless { resetInProgress.value }

    private fun isCurrent(pass: SyncPassContext) =
        captureActivePass() === pass && pass.boundary.matches(pass.session.binding)

    suspend fun syncAll() {
        val expected = captureActivePass() ?: return
        syncAll(expected)
    }

    internal suspend fun syncAll(expected: SyncPassContext) = withActivePass(expected) {
        execute(expected, initial = false)
    }

    internal suspend fun withActivePass(
        expected: SyncPassContext,
        block: suspend () -> Unit,
    ) = accountMutationGate.withExclusive {
        if (isCurrent(expected)) {
            currentCoroutineContext().ensureActive()
            block()
        }
    }

    suspend fun syncActiveClientWithinMutation(): Boolean {
        val pass = captureActivePass() ?: return false
        execute(pass, initial = false)
        return true
    }

    internal suspend fun initialPullWithinMutation(pass: SyncPassContext) = execute(pass, initial = true)

    private suspend fun execute(pass: SyncPassContext, initial: Boolean) = syncMutex.withLock {
        require(pass.importId == null && pass.boundary.matches(pass.session.binding))
        if (resetInProgress.value || !initial && captureActivePass() !== pass) {
            throw BackendException(BackendFailure.STALE)
        }
        _outcome.value = SyncOutcome.Syncing
        try {
            val namespace = pass.namespace
            val marker = namespace.read()
            if (marker?.state == FirebaseNamespaceState.IMPORTING) accountFailure(AccountFailure.SETUP_IN_PROGRESS)
            if (marker != null) {
                syncPass(pass, initial)
            } else if (!isPristineInboxOnly()) {
                syncPass(SyncPassContext(pass.session, pass.owner, unclaimed = true), initial)
            }
            if (initial && namespace.read() != marker) accountFailure(AccountFailure.RETRY)
            if (!initial && isCurrent(pass)) onDestinationChanged(pass, false)
            _outcome.value = SyncOutcome.Success
        } catch (error: CancellationException) {
            _outcome.value = SyncOutcome.Idle
            throw error
        } catch (error: Throwable) {
            val rejection = error.findSyncAuthenticationRejected()
            val changed = rejection == null && error.hasDestinationChange()
            if (rejection == null && !changed) {
                _outcome.value = if (error.hasBackendFailure(BackendFailure.TOO_LARGE)) {
                    SyncOutcome.TooLarge
                } else {
                    SyncOutcome.Failed
                }
                throw error
            }
            _outcome.value = SyncOutcome.Failed
            try {
                if (!initial && isCurrent(pass)) {
                    if (changed) {
                        onDestinationChanged(pass, true)
                    } else if (onAuthenticationRejected(pass)) {
                        _outcome.value = SyncOutcome.ReauthenticationRequired
                    }
                }
            } catch (cancelled: CancellationException) {
                _outcome.value = SyncOutcome.Idle
                throw cancelled
            } catch (_: Exception) {
                // Keep the original sync failure even if the account notification fails.
            }
            throw rejection ?: error
        }
    }

    // SyncException.cause only represents the first failed collection.
    private fun Throwable.hasDestinationChange(depth: Int = 12): Boolean = when {
        this is BackendException && destinationChanged -> true
        depth == 0 -> false
        this is SyncException -> failures.any { it.cause.hasDestinationChange(depth - 1) }
        else -> cause?.hasDestinationChange(depth - 1) == true
    }

    private suspend fun syncPass(pass: SyncPassContext, initial: Boolean) {
        val failures = mutableListOf<SyncCollectionFailure>()
        val blocked = mutableSetOf<String>()
        for (adapter in ordered) {
            currentCoroutineContext().ensureActive()
            val name = adapter.collectionName
            val parents = when (name) {
                "tasks" -> listOf("categories")
                "attachments", "task_completions" -> listOf("tasks")
                "task_tags" -> listOf("tasks", "tags")
                else -> emptyList()
            }
            if (parents.any { it in blocked }) {
                blocked += name
                continue
            }
            var operation = if (initial) "initial_pull" else "pull"
            try {
                adapter.pull(pass)
                if (initial || name == "categories" && isPristineInboxOnly()) continue
                currentCoroutineContext().ensureActive()
                operation = "push"
                adapter.push(pass)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                error.rethrowSyncAuthenticationRejected()
                if (error.hasBackendFailure(BackendFailure.STALE)) throw error
                val failure = SyncCollectionFailure(name, operation, error, pass.boundary)
                // No later adapter may send credentials to a confirmed replacement.
                if (error.hasDestinationChange()) throw SyncException(failures + failure)
                blocked += name
                failures += failure
            }
        }
        if (failures.isNotEmpty()) throw SyncException(failures)
    }

    suspend fun <T> runExclusiveReset(
        cancelPendingSync: suspend () -> Unit,
        clearLocalData: suspend () -> T,
    ): T = accountMutationGate.withExclusive {
        runExclusiveResetWithinAccountMutation(cancelPendingSync, clearLocalData)
    }

    suspend fun <T> runExclusiveResetWithinAccountMutation(
        cancelPendingSync: suspend () -> Unit = {},
        clearLocalData: suspend () -> T,
    ): T = resetMutex.withLock {
        resetInProgress.value = true
        try {
            cancelPendingSync()
            syncMutex.withLock { clearLocalData() }
        } finally {
            resetInProgress.value = false
            _outcome.value = SyncOutcome.Idle
        }
    }
}
