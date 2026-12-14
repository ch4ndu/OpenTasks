package com.udnahc.opentasks.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.udnahc.opentasks.data.auth.AccountBoundaryExecutor
import com.udnahc.opentasks.data.auth.AccountBoundaryRejectedException
import com.udnahc.opentasks.data.model.Countdown
import com.udnahc.opentasks.domain.action.countdown.AddCountdownAction
import com.udnahc.opentasks.domain.action.countdown.DeleteCountdownAction
import com.udnahc.opentasks.domain.action.countdown.UpdateCountdownAction
import com.udnahc.opentasks.domain.time.LocalDaySignal
import com.udnahc.opentasks.domain.usecase.countdown.ObserveCountdownByIdUseCase
import com.udnahc.opentasks.domain.usecase.countdown.projectCountdownOccurrence
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import org.lighthousegames.logging.logging

private val log = logging("CountdownFormViewModel")

private data class CountdownRequest(val id: String? = null, val generation: Long = 0L)

private data class CountdownReadResult(
    val countdown: Countdown?,
    val status: CountdownLoadState,
    val missing: Boolean = false,
)

class CountdownFormViewModel(
    private val addCountdownAction: AddCountdownAction,
    private val updateCountdownAction: UpdateCountdownAction,
    private val deleteCountdownAction: DeleteCountdownAction,
    private val observeCountdownByIdUseCase: ObserveCountdownByIdUseCase,
    private val localDaySignal: LocalDaySignal,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    accountBoundaryExecutor: AccountBoundaryExecutor? = null,
    projectionDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {

    private val request = MutableStateFlow(CountdownRequest())
    private val pending = MutableStateFlow(CountdownMutationState())
    val mutation = pending.asStateFlow()
    private val mutationLauncher = ForegroundMutationLauncher(
        accountBoundaryExecutor,
        viewModelScope,
        ioDispatcher,
    )

    @OptIn(ExperimentalCoroutinesApi::class)
    val state: StateFlow<CountdownFormState> = request.flatMapLatest { read ->
        observeDestination(read)
    }.flowOn(projectionDispatcher)
        .filter { it.generation == request.value.generation }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), CountdownFormState())

    private fun observeDestination(read: CountdownRequest): Flow<CountdownFormState> = flow {
        val id = read.id ?: return@flow
        val previous = state.value.takeIf { it.countdownId == id }?.destination
        var latest = CountdownReadResult(
            (previous as? CountdownDestinationState.Ready)?.countdown,
            CountdownLoadState.LOADING,
        )
        val reads = observeCountdownByIdUseCase(id)
            .map { countdown ->
                latest = CountdownReadResult(countdown, CountdownLoadState.READY, missing = countdown == null)
                latest
            }
            .onStart { emit(latest) }
            .catch { error ->
                if (error is CancellationException) throw error
                emit(latest.copy(status = CountdownLoadState.ERROR))
            }
        combine(reads, localDaySignal.dates) { result, today ->
            val countdown = result.countdown
            val destination = when {
                countdown != null -> CountdownDestinationState.Ready(
                    countdown, projectCountdownOccurrence(countdown, today),
                )
                result.missing -> CountdownDestinationState.Missing
                else -> CountdownDestinationState.Loading
            }
            CountdownFormState(id, destination, result.status, read.generation)
        }.collect { emit(it) }
    }

    fun onIntent(intent: CountdownFormIntent): Boolean = when (intent) {
        is CountdownFormIntent.Open -> open(intent.id)
        CountdownFormIntent.Retry -> retry()
        is CountdownFormIntent.Consume -> consume(intent.event)
        is CountdownFormIntent.Add -> request.value.id == null && mutate {
            val committed = addCountdownAction(intent.countdown)
            CountdownMutationEvent.Saved(committed.value, committed.postCommitWarning)
        }
        is CountdownFormIntent.Update -> canMutate(intent.countdown.id) && mutate {
            val committed = updateCountdownAction(intent.countdown)
            CountdownMutationEvent.Saved(committed.value, committed.postCommitWarning)
        }
        is CountdownFormIntent.Delete -> canMutate(intent.countdown.id) && mutate {
            val committed = deleteCountdownAction(intent.countdown)
            CountdownMutationEvent.Deleted(committed.value, committed.postCommitWarning)
        }
    }

    private fun open(id: String): Boolean {
        val current = request.value
        if (current.id == id) return true
        if (pending.value.isSaving || pending.value.event != null) return false
        request.value = CountdownRequest(id, current.generation + 1)
        return true
    }

    private fun retry(): Boolean {
        val current = request.value
        if (current.id == null || pending.value.isSaving) return false
        request.value = current.copy(generation = current.generation + 1)
        return true
    }

    private fun canMutate(id: String): Boolean {
        val current = state.value
        return current.generation == request.value.generation && current.canMutate(id)
    }

    private fun consume(event: CountdownMutationEvent): Boolean {
        val current = pending.value
        return current.event === event && pending.compareAndSet(current, CountdownMutationState())
    }

    private fun mutate(action: suspend () -> CountdownMutationEvent): Boolean {
        val current = pending.value
        val saving = current.begin() ?: return false
        if (!pending.compareAndSet(current, saving)) return false
        mutationLauncher.launch(
            onBoundaryRejected = { handleMutationFailure(AccountBoundaryRejectedException()) },
            onFailure = ::handleMutationFailure,
        ) {
            try {
                pending.value = CountdownMutationState(event = action())
            } catch (error: CancellationException) {
                pending.value = CountdownMutationState()
                throw error
            }
        }
        return true
    }

    private fun handleMutationFailure(error: Throwable) {
        log.e { "Countdown mutation failed" }
        pending.value = CountdownMutationState(event = CountdownMutationEvent.Failed(error))
    }
}
