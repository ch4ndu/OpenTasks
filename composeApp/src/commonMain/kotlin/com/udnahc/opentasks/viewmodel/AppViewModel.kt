package com.udnahc.opentasks.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.udnahc.opentasks.SharedTaskPayload
import com.udnahc.opentasks.completeSharedTaskReview
import com.udnahc.opentasks.data.auth.AccountBoundary
import com.udnahc.opentasks.data.auth.AccountBoundaryExecutor
import com.udnahc.opentasks.data.auth.AccountBoundaryRejectedException
import com.udnahc.opentasks.data.auth.withForegroundActionBoundary
import com.udnahc.opentasks.domain.action.task.ImportCalendarEventsAction
import com.udnahc.opentasks.domain.action.settings.TriggerSyncAction
import com.udnahc.opentasks.domain.usecase.task.ParseIcsUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.lighthousegames.logging.logging

private val log = logging("AppViewModel")

sealed interface SharedIcsImportResult {
    val payloadId: Long

    data class Success(
        override val payloadId: Long,
        val importedCount: Int,
    ) : SharedIcsImportResult

    data class Failed(
        override val payloadId: Long,
    ) : SharedIcsImportResult
}

class AppViewModel(
    triggerSyncAction: TriggerSyncAction,
    private val parseIcsUseCase: ParseIcsUseCase,
    private val importCalendarEventsAction: ImportCalendarEventsAction,
    private val accountBoundaryExecutor: AccountBoundaryExecutor,
    private val syncNow: suspend () -> Unit = { triggerSyncAction.syncNow() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    private data class PendingSharedIcs(
        val payload: SharedTaskPayload,
        val expectedBoundary: AccountBoundary?,
    )

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()
    private val mutableSharedIcs = MutableStateFlow(SharedIcsState())
    val sharedIcs = mutableSharedIcs.asStateFlow()
    private val sharedTaskReviewIds = mutableSetOf<Long>()
    private val sharedIcsPayloadIds = mutableSetOf<Long>()
    private val pendingSharedIcsConfirmations = ArrayDeque<PendingSharedIcs>()
    private val pendingSharedIcs = ArrayDeque<PendingSharedIcs>()
    private var activeSharedIcs: PendingSharedIcs? = null
    private var sharedIcsImportJob: Job? = null
    private var isEpochAlive = true

    fun onIntent(intent: AppIntent) {
        when (intent) {
            AppIntent.TriggerSync -> triggerSync()
            is AppIntent.TrackSharedTaskReview -> {
                if (isEpochAlive) {
                    sharedTaskReviewIds.add(intent.reviewId)
                } else {
                    completeSharedTaskReview(intent.reviewId)
                }
            }
            is AppIntent.CompleteSharedTaskReview -> {
                sharedTaskReviewIds.remove(intent.reviewId)
                completeSharedTaskReview(intent.reviewId)
            }
            is AppIntent.SharedIcs -> onIntent(intent)
        }
    }

    fun onIntent(intent: AppIntent.SharedIcs): Boolean = when (intent) {
        is AppIntent.RequestSharedIcsImport -> requestSharedIcsImport(intent.payload)
        is AppIntent.ConfirmSharedIcsImport -> decideSharedIcsImport(intent.payloadId, confirmed = true)
        is AppIntent.DismissSharedIcsImport -> decideSharedIcsImport(intent.payloadId, confirmed = false)
        is AppIntent.ConsumeSharedIcsImportResult -> consumeSharedIcsImportResult(intent.result)
    }

    private fun requestSharedIcsImport(payload: SharedTaskPayload): Boolean {
        val pending = captureSharedIcs(payload) ?: return false
        pendingSharedIcsConfirmations += pending
        mutableSharedIcs.value = sharedIcs.value.copy(confirmationId = pendingSharedIcsConfirmations.first().payload.id)
        return true
    }

    private fun decideSharedIcsImport(payloadId: Long, confirmed: Boolean): Boolean {
        if (!isEpochAlive || pendingSharedIcsConfirmations.firstOrNull()?.payload?.id != payloadId) return false
        val pending = pendingSharedIcsConfirmations.removeFirst()
        if (confirmed) pendingSharedIcs += pending else completeSharedTaskReview(payloadId)
        advanceSharedIcs()
        return true
    }

    private fun consumeSharedIcsImportResult(result: SharedIcsImportResult): Boolean {
        if (!isEpochAlive || sharedIcs.value.result !== result || activeSharedIcs?.payload?.id != result.payloadId) return false
        activeSharedIcs = null
        sharedIcsImportJob = null
        completeSharedTaskReview(result.payloadId)
        advanceSharedIcs()
        return true
    }

    // Publish confirmation, active lease and outcome together, including direct handoff to another claim.
    private fun advanceSharedIcs() {
        val confirmationId = pendingSharedIcsConfirmations.firstOrNull()?.payload?.id
        if (activeSharedIcs != null) {
            mutableSharedIcs.value = sharedIcs.value.copy(confirmationId = confirmationId)
            return
        }
        val next = pendingSharedIcs.removeFirstOrNull()
        activeSharedIcs = next
        mutableSharedIcs.value = SharedIcsState(confirmationId, next?.payload?.id)
        if (next == null) return
        val boundary = next.expectedBoundary
        if (boundary == null) {
            mutableSharedIcs.value = sharedIcs.value.completed(SharedIcsImportResult.Failed(next.payload.id))
            return
        }

        val payloadId = next.payload.id
        sharedIcsImportJob = viewModelScope.launch(ioDispatcher) {
            try {
                val events = parseIcsUseCase(next.payload.icsContent)
                if (events.isEmpty()) {
                    throw IllegalArgumentException("The shared ICS payload contains no events")
                }
                val importedCount = accountBoundaryExecutor.withForegroundActionBoundary(boundary) {
                    importCalendarEventsAction(events)
                }
                publishSharedIcsResult(
                    SharedIcsImportResult.Success(
                        payloadId = payloadId,
                        importedCount = importedCount,
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                log.e { "Shared ICS import failed" }
                publishSharedIcsResult(SharedIcsImportResult.Failed(payloadId))
            } finally {
                withContext(NonCancellable) {
                    finishSharedIcs(payloadId)
                }
            }
        }
    }

    private fun captureSharedIcs(payload: SharedTaskPayload): PendingSharedIcs? {
        if (!isEpochAlive || !sharedIcsPayloadIds.add(payload.id)) return null

        // Capture before queueing or coroutine dispatch: every claimed
        // payload gets its own exact account/epoch boundary.
        return PendingSharedIcs(
            payload = payload,
            expectedBoundary = accountBoundaryExecutor.captureForegroundBoundary(),
        )
    }

    private suspend fun publishSharedIcsResult(result: SharedIcsImportResult) {
        withContext(Dispatchers.Main.immediate) {
            if (isEpochAlive) mutableSharedIcs.value = sharedIcs.value.completed(result)
        }
    }

    private suspend fun finishSharedIcs(payloadId: Long) {
        withContext(Dispatchers.Main.immediate) {
            if (!isEpochAlive) return@withContext
            if (activeSharedIcs?.payload?.id != payloadId) return@withContext

            // A terminal result remains owned until the host consumes it. A
            // child cancellation has no result, so it advances immediately.
            sharedIcsImportJob = null
            if (sharedIcs.value.result == null) {
                activeSharedIcs = null
                completeSharedTaskReview(payloadId)
                advanceSharedIcs()
            }
        }
    }

    override fun onCleared() {
        isEpochAlive = false
        sharedTaskReviewIds.forEach(::completeSharedTaskReview)
        sharedTaskReviewIds.clear()
        sharedIcsPayloadIds.forEach(::completeSharedTaskReview)
        pendingSharedIcsConfirmations.clear()
        pendingSharedIcs.clear()
        activeSharedIcs = null
        mutableSharedIcs.value = SharedIcsState()
        sharedIcsImportJob?.cancel()
        sharedIcsImportJob = null
        sharedIcsPayloadIds.clear()
        super.onCleared()
    }

    private fun triggerSync() {
        val expectedBoundary = accountBoundaryExecutor.captureAuthenticatedForegroundBoundary()
        if (expectedBoundary == null) return
        if (!_isRefreshing.compareAndSet(expect = false, update = true)) return
        viewModelScope.launch(ioDispatcher) {
            try {
                accountBoundaryExecutor.withForegroundActionBoundary(expectedBoundary) {
                    syncNow()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: AccountBoundaryRejectedException) {
                log.w { "Pull-to-refresh skipped because the foreground account boundary changed" }
            } catch (_: Exception) {
                log.e { "Pull-to-refresh sync failed" }
            } finally {
                _isRefreshing.value = false
            }
        }
    }
}
