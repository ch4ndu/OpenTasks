package com.udnahc.opentasks.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.udnahc.opentasks.data.model.Countdown
import com.udnahc.opentasks.data.model.CountdownType
import com.udnahc.opentasks.data.model.CountingMode
import com.udnahc.opentasks.domain.time.DateTimeTextFormatter
import com.udnahc.opentasks.domain.time.EnglishDateTimeFormatter
import com.udnahc.opentasks.domain.time.LocalDaySignal
import com.udnahc.opentasks.domain.usecase.countdown.CountdownOccurrence
import com.udnahc.opentasks.domain.usecase.countdown.ObserveAllCountdownsUseCase
import com.udnahc.opentasks.domain.usecase.countdown.isCountdownVisibleInList
import com.udnahc.opentasks.domain.usecase.countdown.projectCountdownOccurrence
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlin.math.abs

private data class CountdownRead(
    val items: List<Countdown> = emptyList(),
    val status: CountdownLoadState = CountdownLoadState.LOADING,
)

class CountdownViewModel(
    observeAllCountdowns: ObserveAllCountdownsUseCase,
    localDaySignal: LocalDaySignal,
    private val dateTimeFormatter: DateTimeTextFormatter = EnglishDateTimeFormatter,
) : ViewModel() {

    private val readGeneration = MutableStateFlow(0L)
    private val selectedFilter = MutableStateFlow<CountdownType?>(null)

    fun onIntent(intent: CountdownIntent) {
        when (intent) {
            CountdownIntent.Retry -> readGeneration.update { it + 1 }
            is CountdownIntent.SelectFilter -> selectedFilter.value = intent.type
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val reads = readGeneration.flatMapLatest {
        observeAllCountdowns()
            .map { CountdownRead(it, CountdownLoadState.READY) }
            .onStart { emit(CountdownRead()) }
            .catch { error ->
                if (error is CancellationException) throw error
                emit(CountdownRead(status = CountdownLoadState.ERROR))
            }
    }

    val state: StateFlow<CountdownListState<CountdownOccurrence>> = combine(
        reads, selectedFilter, localDaySignal.dates,
    ) { read, filter, today ->
        val items = read.items.asSequence()
            .filter { filter == null || it.countdownType == filter }
            .filter { isCountdownVisibleInList(it, today) }
            .map { projectCountdownOccurrence(it, today) }
            .toList()
        CountdownListState(items, read.items.isNotEmpty(), filter, read.status)
    }.flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), CountdownListState())

    private val dateCache = mutableMapOf<String, Pair<Pair<Long, String>, String>>()

    val reimaginedState: StateFlow<CountdownListState<ReimaginedCountdownItem>> = combine(
        state,
        localDaySignal.formattingContexts { dateTimeFormatter.formattingContextKey },
    ) { list, contextKey ->
        val activeIds = HashSet<String>(list.items.size)
        val rows = list.items.sortedWith(compareBy({ abs(it.daysUntil) }, { it.countdown.id })).map { item ->
            val id = item.countdown.id
            activeIds.add(id)
            val cacheKey = item.effectiveTargetDate to contextKey
            val cached = dateCache[id]
            val formattedDate = if (cached != null && cached.first == cacheKey) {
                cached.second
            } else {
                dateTimeFormatter.formatDateWithYear(item.effectiveTargetDate).also {
                    dateCache[id] = cacheKey to it
                }
            }
            val up = item.countdown.countingMode == CountingMode.COUNT_UP
            val days = item.daysUntil
            ReimaginedCountdownItem(
                item, abs(days).toString(),
                when {
                    days == 0 -> CountdownRelativeLabel.TODAY
                    up && days < 0 -> CountdownRelativeLabel.SINCE
                    up -> CountdownRelativeLabel.UNTIL
                    days < 0 -> CountdownRelativeLabel.AGO
                    else -> CountdownRelativeLabel.LEFT
                },
                formattedDate,
            )
        }
        dateCache.keys.retainAll(activeIds)
        CountdownListState(rows, list.hasStoredCountdowns, list.selectedFilter, list.loadState)
    }.flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), CountdownListState())
}
