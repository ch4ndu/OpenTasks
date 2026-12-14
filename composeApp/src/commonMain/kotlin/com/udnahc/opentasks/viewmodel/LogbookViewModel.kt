package com.udnahc.opentasks.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.udnahc.opentasks.data.model.TaskCompletion
import com.udnahc.opentasks.data.extensions.startOfDayLocalMillis
import com.udnahc.opentasks.domain.time.LocalDaySignal
import com.udnahc.opentasks.domain.time.DateTimeTextFormatter
import com.udnahc.opentasks.domain.usecase.task.ObserveCompletionsUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveActiveTaskIdsUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus

sealed interface LogbookIntent {
    data object Retry : LogbookIntent
    data class SetPeriod(val period: LogbookPeriod) : LogbookIntent
    data class SetCategory(val categoryId: String?) : LogbookIntent
}

enum class LogbookPeriod { WEEK, MONTH, ALL }
data class LogbookRow(val entry: TaskCompletion, val dateText: String)
data class LogbookCategory(val id: String, val name: String)
data class LogbookState(
    val period: LogbookPeriod = LogbookPeriod.WEEK,
    val categoryId: String? = null,
    val categoryName: String = "",
    val categories: List<LogbookCategory> = emptyList(),
    val rows: List<LogbookRow> = emptyList(),
    val activeTaskIds: Set<String> = emptySet(),
    val loading: Boolean = true,
    val error: Boolean = false,
)

private data class LogbookFilter(
    val period: LogbookPeriod = LogbookPeriod.WEEK,
    val categoryId: String? = null,
) {
    fun from(today: LocalDate): Long {
        val days = when (period) {
            LogbookPeriod.WEEK -> 6
            LogbookPeriod.MONTH -> 29
            LogbookPeriod.ALL -> return Long.MIN_VALUE
        }
        val first = today.minus(days, DateTimeUnit.DAY)
        return startOfDayLocalMillis(first.year, first.monthNumber, first.dayOfMonth)
    }

    fun initial(error: Boolean = false) =
        LogbookState(period, categoryId, loading = !error, error = error)
}

@OptIn(ExperimentalCoroutinesApi::class)
class LogbookViewModel(
    completions: ObserveCompletionsUseCase,
    tasks: ObserveActiveTaskIdsUseCase,
    day: LocalDaySignal,
    formatter: DateTimeTextFormatter,
) : ViewModel() {
    private val filter = MutableStateFlow(LogbookFilter())
    private val readGeneration = MutableStateFlow(0L)

    val state = readGeneration.flatMapLatest {
        flow {
            emit(filter.value.initial())
            val history = completions().map { entries ->
                val categories = entries.distinctBy { it.categoryId }
                    .map { LogbookCategory(it.categoryId, it.categoryName) }
                    .sortedBy { it.name }
                val ordered = entries.sortedWith(compareByDescending<TaskCompletion> { it.completedAt }.thenBy { it.id })
                ordered to categories
            }
            val contexts = day.formattingContexts { formatter.formattingContextKey }
            var previousContext: String? = null
            var previousRows = emptyMap<String, LogbookRow>()
            val projected = combine(history, day.dates, filter, contexts) { (entries, categories), today, selected, context ->
                val from = selected.from(today)
                val rows = entries.mapNotNull { entry ->
                    if (entry.completedAt < from || (selected.categoryId != null && entry.categoryId != selected.categoryId)) {
                        return@mapNotNull null
                    }
                    val prior = previousRows[entry.id]?.takeIf {
                        previousContext == context && it.entry.completedAt == entry.completedAt
                    }
                    when {
                        prior == null -> LogbookRow(entry, formatter.formatDateWithYear(entry.completedAt) + " · " + formatter.formatTime(entry.completedAt))
                        prior.entry == entry -> prior
                        else -> prior.copy(entry = entry)
                    }
                }
                previousRows = rows.associateBy { it.entry.id }
                previousContext = context
                LogbookState(
                    period = selected.period,
                    categoryId = selected.categoryId,
                    categoryName = categories.firstOrNull { it.id == selected.categoryId }?.name.orEmpty(),
                    categories = categories,
                    rows = rows,
                    loading = false,
                )
            }
            emitAll(combine(projected, tasks()) { state, ids -> state.copy(activeTaskIds = ids) })
        }.catch { error ->
            if (error is CancellationException) throw error
            emit(filter.value.initial(error = true))
        }
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000, 0), LogbookState())

    fun onIntent(intent: LogbookIntent) {
        when (intent) {
            LogbookIntent.Retry -> readGeneration.update { it + 1 }
            is LogbookIntent.SetPeriod -> filter.update { it.copy(period = intent.period) }
            is LogbookIntent.SetCategory -> filter.update { it.copy(categoryId = intent.categoryId) }
        }
    }
}
