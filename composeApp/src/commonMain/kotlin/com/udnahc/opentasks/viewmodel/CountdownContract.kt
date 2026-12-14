package com.udnahc.opentasks.viewmodel

import com.udnahc.opentasks.data.model.CountdownType
import com.udnahc.opentasks.domain.usecase.countdown.CountdownOccurrence

sealed interface CountdownIntent {
    data object Retry : CountdownIntent
    data class SelectFilter(val type: CountdownType?) : CountdownIntent
}

enum class CountdownRelativeLabel { TODAY, SINCE, UNTIL, AGO, LEFT }

data class ReimaginedCountdownItem(
    val occurrence: CountdownOccurrence,
    val amount: String,
    val relativeLabel: CountdownRelativeLabel,
    val dateText: String,
)

enum class CountdownLoadState { LOADING, READY, ERROR }

data class CountdownListState<T>(
    val items: List<T> = emptyList(),
    val hasStoredCountdowns: Boolean = false,
    val selectedFilter: CountdownType? = null,
    val loadState: CountdownLoadState = CountdownLoadState.LOADING,
)
