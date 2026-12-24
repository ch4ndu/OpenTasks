package com.udnahc.opentasks.viewmodel

import org.lighthousegames.logging.logging
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.udnahc.opentasks.data.auth.AccountBoundaryExecutor
import com.udnahc.opentasks.data.extensions.dayKey
import com.udnahc.opentasks.data.model.CalendarListDisplayModePreference
import com.udnahc.opentasks.data.model.CalendarTaskSpan
import com.udnahc.opentasks.data.model.CalendarViewPreference
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.isCountdownItem
import com.udnahc.opentasks.domain.action.settings.SaveCalendarListDisplayModePreferenceAction
import com.udnahc.opentasks.domain.action.settings.SaveCalendarViewPreferenceAction
import com.udnahc.opentasks.domain.action.task.TaskCompletionHandler
import com.udnahc.opentasks.domain.action.task.ToggleTaskCompleteAction
import com.udnahc.opentasks.domain.time.LocalDaySignal
import com.udnahc.opentasks.domain.time.DateTimeTextFormatter
import com.udnahc.opentasks.domain.time.EnglishDateTimeFormatter
import com.udnahc.opentasks.domain.usecase.category.ObserveAllCategoriesUseCase
import com.udnahc.opentasks.domain.usecase.countdown.ObserveAllCountdownsUseCase
import com.udnahc.opentasks.domain.usecase.countdown.projectCountdownCalendarTasks
import com.udnahc.opentasks.domain.usecase.countdown.projectCountdownOccurrence
import com.udnahc.opentasks.domain.usecase.settings.ObserveCalendarListDisplayModePreferenceUseCase
import com.udnahc.opentasks.domain.usecase.settings.ObserveCalendarViewPreferenceUseCase
import com.udnahc.opentasks.domain.usecase.task.CalendarDayLookup
import com.udnahc.opentasks.domain.usecase.task.CalendarVisibleRange
import com.udnahc.opentasks.domain.usecase.task.CalendarProjectionCache
import com.udnahc.opentasks.domain.usecase.task.CalendarRenderState
import com.udnahc.opentasks.domain.usecase.task.ObserveTasksByDayUseCase
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate

private val log = logging("CalendarViewModel")

private data class CalendarSourceSnapshot(
    val today: LocalDate,
    val dayInputs: Map<Long, List<Task>>,
    val formattingContextKey: String,
)

enum class CalendarLoadState { LOADING, READY, ERROR }

internal fun calendarUsesCategoryNames(
    view: CalendarViewPreference,
    reimagined: Boolean,
    listDisplayMode: CalendarListDisplayModePreference? = null,
): Boolean = when {
    view == CalendarViewPreference.MONTH -> true
    view == CalendarViewPreference.LIST -> listDisplayMode != CalendarListDisplayModePreference.TIMELINE
    else -> reimagined && view != CalendarViewPreference.YEAR
}

internal fun calendarLoadStateForView(
    content: CalendarLoadState,
    categories: CalendarLoadState,
    view: CalendarViewPreference,
    reimagined: Boolean,
    listDisplayMode: CalendarListDisplayModePreference? = null,
): CalendarLoadState = if (calendarUsesCategoryNames(view, reimagined, listDisplayMode)) {
    combineCalendarLoadStates(content, categories)
} else content

private fun combineCalendarLoadStates(first: CalendarLoadState, second: CalendarLoadState): CalendarLoadState = when {
    first == CalendarLoadState.ERROR || second == CalendarLoadState.ERROR -> CalendarLoadState.ERROR
    first == CalendarLoadState.LOADING || second == CalendarLoadState.LOADING -> CalendarLoadState.LOADING
    else -> CalendarLoadState.READY
}

class CalendarViewModel(
    private val observeTasksByDay: ObserveTasksByDayUseCase,
    private val observeAllCountdowns: ObserveAllCountdownsUseCase,
    observeAllCategories: ObserveAllCategoriesUseCase,
    toggleTaskCompleteAction: ToggleTaskCompleteAction,
    observeCalendarViewPreference: ObserveCalendarViewPreferenceUseCase,
    saveCalendarViewPreference: SaveCalendarViewPreferenceAction,
    observeCalendarListDisplayModePreference: ObserveCalendarListDisplayModePreferenceUseCase,
    saveCalendarListDisplayModePreference: SaveCalendarListDisplayModePreferenceAction,
    private val localDaySignal: LocalDaySignal,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    projectionDispatcher: CoroutineDispatcher = Dispatchers.Default,
    accountBoundaryExecutor: AccountBoundaryExecutor? = null,
    private val dateTimeFormatter: DateTimeTextFormatter = EnglishDateTimeFormatter,
) : ViewModel() {

    private val readGeneration = MutableStateFlow(0L)
    private val pages = MutableStateFlow(CalendarPages())
    private val stripRange = MutableStateFlow<CalendarVisibleRange?>(null)
    private val selection = MutableStateFlow(CalendarSelection())
    private val projectionCache = CalendarProjectionCache(dateTimeFormatter)

    private val taskMutationFailureEvents = TaskMutationFailureEventStore()
    val taskMutationFailureEvent = taskMutationFailureEvents.event
    private val mutationLauncher = ForegroundMutationLauncher(
        accountBoundaryExecutor,
        viewModelScope,
        ioDispatcher,
    )
    private val completionHandler = TaskCompletionHandler(
        toggleTaskCompleteAction,
        viewModelScope,
        accountBoundaryExecutor,
        mutationLauncher::launch,
        onMutationBoundaryRejected = {
            taskMutationFailureEvents.publish(TaskMutationFailureReason.BOUNDARY_CHANGED)
        },
        onMutationFailure = {
            taskMutationFailureEvents.publish(TaskMutationFailureReason.OPERATION_FAILED)
        },
        onMutationRejected = {
            taskMutationFailureEvents.publish(TaskMutationFailureReason.OPERATION_FAILED)
        },
    )
    val taskPendingSeriesChoice = completionHandler.taskPendingSeriesChoice
    private val saveCalendarViewPreferenceAction = saveCalendarViewPreference
    private val saveCalendarListDisplayModePreferenceAction =
        saveCalendarListDisplayModePreference
    private val calendarViewPreferenceSource = observeCalendarViewPreference().distinctUntilChanged()
    private val calendarListDisplayModePreferenceSource =
        observeCalendarListDisplayModePreference().distinctUntilChanged()
    private val initialToday = localDaySignal.snapshot()

    @OptIn(ExperimentalCoroutinesApi::class)
    val categories: StateFlow<CalendarCategories> = readGeneration.flatMapLatest {
        observeAllCategories().map { items ->
            CalendarCategories(items.associate { it.id to it.name }, CalendarLoadState.READY)
        }.onStart { emit(CalendarCategories()) }
            .catch { error ->
                if (error is CancellationException) throw error
                emit(CalendarCategories(loadState = CalendarLoadState.ERROR))
            }
    }.flowOn(projectionDispatcher)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), CalendarCategories())

    @OptIn(ExperimentalCoroutinesApi::class)
    val state: StateFlow<CalendarState> = readGeneration.flatMapLatest { generation ->
        observeCalendar(retrying = generation != 0L)
    }.flowOn(projectionDispatcher)
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5000),
            CalendarState(
                CalendarRenderState(
                    viewPreference = CalendarViewPreference.MONTH,
                    listDisplayModePreference = CalendarListDisplayModePreference.TIMELINE,
                    today = initialToday,
                ),
            ),
        )

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observeCalendar(retrying: Boolean): Flow<CalendarState> {
        // The downstream StateFlow may still contain the previous mode when a new read fails.
        var latest = state.value
        return calendarViewPreferenceSource.flatMapLatest { view ->
            val reimagined = pages.value.reimagined
            val changed = latest.render.viewPreference != view || latest.reimagined != reimagined
            if (changed) {
                latest = CalendarState(
                    render = CalendarRenderState(view, latest.render.listDisplayModePreference, localDaySignal.snapshot()),
                    selection = selection.value,
                    reimagined = reimagined,
                )
            }
            flow {
                if (changed || retrying) emit(latest.copy(loadState = CalendarLoadState.LOADING))
                val renders = if (view == CalendarViewPreference.YEAR) {
                    projectionCache.clearDays()
                    yearStates()
                } else rowStates(view)
                emitAll(renders)
            }.onEach { latest = it }
                .catch { error ->
                    if (error is CancellationException) throw error
                    emit(latest.copy(loadState = CalendarLoadState.ERROR))
                }
        }.catch { error ->
            if (error is CancellationException) throw error
            emit(latest.copy(loadState = CalendarLoadState.ERROR))
        }
    }

    private fun yearStates(): Flow<CalendarState> {
        val source = combine(
            observeTasksByDay.occupancy(),
            observeAllCountdowns(),
            localDaySignal.dates,
        ) { spans, countdowns, today ->
            val countdownSpans = countdowns.asSequence().map {
                CalendarTaskSpan(projectCountdownOccurrence(it, today).effectiveTargetDate, null)
            }
            today to CalendarDayLookup.occupancy(spans.asSequence() + countdownSpans)
        }
        return combine(source, calendarListDisplayModePreferenceSource, pages) { snapshot, listMode, viewport ->
            val (today, lookup) = snapshot
            val anchor = CalendarPagerAnchor(today.year, today.monthNumber, today.dayOfMonth)
            val window = viewport.window(CalendarViewPreference.YEAR, anchor)
            CalendarState(
                render = CalendarRenderState(
                    viewPreference = CalendarViewPreference.YEAR,
                    listDisplayModePreference = listMode,
                    today = today,
                    taskDayKeys = lookup.occupiedKeys(window, viewport.reimagined),
                ),
                loadState = CalendarLoadState.READY,
                reimagined = viewport.reimagined,
            )
        }.combine(selection) { state, dates -> state.copy(selection = dates) }
    }

    private fun rowStates(view: CalendarViewPreference): Flow<CalendarState> {
        val source = combine(
            observeTasksByDay.displayRows(),
            observeAllCountdowns(),
            localDaySignal.dates,
            localDaySignal.formattingContexts { dateTimeFormatter.formattingContextKey },
        ) { taskInputs, countdowns, today, context ->
            val merged = taskInputs.toMutableMap()
            projectCountdownCalendarTasks(countdowns, today).forEach { task ->
                val key = dayKey(task.deadline ?: return@forEach)
                merged[key] = merged[key].orEmpty() + task
            }
            CalendarSourceSnapshot(today, merged, context)
        }
        return combine(
            source, calendarListDisplayModePreferenceSource, pages, selection, stripRange,
        ) { snapshot, listMode, viewport, dates, strip ->
            val today = snapshot.today
            val anchor = CalendarPagerAnchor(today.year, today.monthNumber, today.dayOfMonth)
            val render = projectionCache.render(
                today = today,
                dayInputs = snapshot.dayInputs,
                formattingContextKey = snapshot.formattingContextKey,
                viewPreference = view,
                listDisplayModePreference = listMode,
                listSelectedDayKey = dates.listDayMillis?.let(::dayKey),
                monthSelectedDayKey = dates.monthDay?.toEpochDays()?.toLong(),
                agendaDayKeys = viewport.agenda(view, anchor),
                visibleRange = viewport.window(view, anchor),
                expandSpans = viewport.reimagined,
            )
            CalendarState(
                render = render,
                selection = dates,
                loadState = CalendarLoadState.READY,
                stripTaskDayKeys = if (view == CalendarViewPreference.DAY && strip != null) {
                    projectionCache.occupiedKeys(snapshot.dayInputs, strip, viewport.reimagined)
                } else emptySet(),
                reimagined = viewport.reimagined,
            )
        }
    }

    fun onIntent(intent: CalendarIntent.Change) {
        when (intent) {
            CalendarIntent.Retry -> readGeneration.update { it + 1 }
            is CalendarIntent.Viewport -> pages.value = intent.pages
            is CalendarIntent.DayStrip -> stripRange.value = intent.range
            is CalendarIntent.SelectListDay -> selection.update { it.copy(listDayMillis = intent.millis) }
            is CalendarIntent.SelectWeekDay -> selection.update { it.copy(weekDayMillis = intent.millis) }
            is CalendarIntent.MonthDisplayed -> selection.update { it.monthDisplayed(intent) }
            is CalendarIntent.TapMonthDay -> selection.update { it.tapMonthDay(intent) }
            is CalendarIntent.SelectMonthDay -> selection.update { it.copy(monthDay = intent.date) }
            is CalendarIntent.SelectYearMonth -> selection.update { it.copy(yearMonth = intent.month) }
            is CalendarIntent.SaveListMode -> saveListMode(intent.mode)
            is CalendarIntent.ToggleComplete -> toggleComplete(intent.task)
            // Reopening the same occurrence creates an equal choice owned by a new dialog.
            is CalendarIntent.CompleteOccurrence -> if (taskPendingSeriesChoice.value === intent.choice) {
                completionHandler.completeOccurrence()
            }
            is CalendarIntent.CompleteSeries -> if (taskPendingSeriesChoice.value === intent.choice) {
                completionHandler.completeSeries()
            }
            is CalendarIntent.DismissChoice -> if (taskPendingSeriesChoice.value === intent.choice) {
                completionHandler.dismissSeriesChoice()
            }
        }
    }

    fun onIntent(intent: CalendarIntent.ConsumeFailure): Boolean =
        taskMutationFailureEvents.consume(intent.event)

    fun onIntent(intent: CalendarIntent.SaveView): Deferred<Boolean> =
        viewModelScope.async(ioDispatcher) {
            try {
                saveCalendarViewPreferenceAction(intent.view)
                true
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                false
            }
        }

    private fun saveListMode(preference: CalendarListDisplayModePreference) {
        viewModelScope.launch(ioDispatcher) {
            try {
                saveCalendarListDisplayModePreferenceAction(preference)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                log.e(error) { "Saving calendar list display mode failed" }
            }
        }
    }

    private fun toggleComplete(task: Task) {
        if (task.isCountdownItem) return
        completionHandler.toggleComplete(
            task.id,
            task.status,
            task.recurrenceType,
            task.deadline,
        )
    }
}
