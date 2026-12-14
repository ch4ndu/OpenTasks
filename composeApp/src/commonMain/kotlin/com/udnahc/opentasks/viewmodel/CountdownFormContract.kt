package com.udnahc.opentasks.viewmodel

import com.udnahc.opentasks.data.model.Countdown
import com.udnahc.opentasks.data.repository.PostCommitWarning
import com.udnahc.opentasks.domain.usecase.countdown.CountdownOccurrence

sealed interface CountdownFormIntent {
    data class Open(val id: String) : CountdownFormIntent
    data object Retry : CountdownFormIntent
    data class Add(val countdown: Countdown) : CountdownFormIntent
    data class Update(val countdown: Countdown) : CountdownFormIntent
    data class Delete(val countdown: Countdown) : CountdownFormIntent
    data class Consume(val event: CountdownMutationEvent) : CountdownFormIntent
}

// Outcomes use reference identity. Two identical saves still require separate acknowledgements.
sealed interface CountdownMutationEvent {
    class Saved(
        val countdown: Countdown,
        val postCommitWarning: PostCommitWarning? = null,
    ) : CountdownMutationEvent

    class Deleted(
        val countdown: Countdown,
        val postCommitWarning: PostCommitWarning? = null,
    ) : CountdownMutationEvent

    class Failed(val error: Throwable) : CountdownMutationEvent
}

data class CountdownMutationState(
    val isSaving: Boolean = false,
    val event: CountdownMutationEvent? = null,
) {
    internal fun begin(): CountdownMutationState? =
        if (isSaving || event != null) null else copy(isSaving = true)
}

sealed interface CountdownDestinationState {
    data object Loading : CountdownDestinationState
    data class Ready(
        val countdown: Countdown,
        val occurrence: CountdownOccurrence,
    ) : CountdownDestinationState
    data object Missing : CountdownDestinationState
}

data class CountdownFormState(
    val countdownId: String? = null,
    val destination: CountdownDestinationState = CountdownDestinationState.Loading,
    val loadState: CountdownLoadState = CountdownLoadState.LOADING,
    internal val generation: Long = 0L,
) {
    fun canMutate(id: String): Boolean =
        loadState == CountdownLoadState.READY && destination is CountdownDestinationState.Ready &&
            destination.countdown.id == id
}
