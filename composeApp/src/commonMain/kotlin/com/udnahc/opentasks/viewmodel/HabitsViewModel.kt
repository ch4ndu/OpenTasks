package com.udnahc.opentasks.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.udnahc.opentasks.data.auth.AccountBoundaryExecutor
import com.udnahc.opentasks.data.extensions.dayKey
import com.udnahc.opentasks.data.extensions.dayKeyToMillis
import com.udnahc.opentasks.data.extensions.startOfWeekLocalMillis
import com.udnahc.opentasks.data.extensions.toDayKey
import com.udnahc.opentasks.data.model.Habit
import com.udnahc.opentasks.domain.action.habit.AddHabitAction
import com.udnahc.opentasks.domain.action.habit.AddHabitCheckAction
import com.udnahc.opentasks.domain.action.habit.DeleteHabitAction
import com.udnahc.opentasks.domain.action.habit.RemoveHabitCheckAction
import com.udnahc.opentasks.domain.action.habit.SetHabitCheckedAction
import com.udnahc.opentasks.domain.action.habit.UpdateHabitAction
import com.udnahc.opentasks.domain.time.DateTimeTextFormatter
import com.udnahc.opentasks.domain.time.LocalDaySignal
import com.udnahc.opentasks.domain.usecase.habit.DAYS_PER_WEEK
import com.udnahc.opentasks.domain.usecase.habit.ObserveHabitWeekUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update

@OptIn(ExperimentalCoroutinesApi::class)
class HabitsViewModel(
    private val observeWeek: ObserveHabitWeekUseCase,
    private val daySignal: LocalDaySignal,
    private val formatter: DateTimeTextFormatter,
    private val addHabit: AddHabitAction,
    private val updateHabit: UpdateHabitAction,
    private val deleteHabit: DeleteHabitAction,
    private val setChecked: SetHabitCheckedAction,
    private val addCheck: AddHabitCheckAction,
    private val removeCheck: RemoveHabitCheckAction,
    boundary: AccountBoundaryExecutor,
) : ViewModel() {
    private val launcher = ForegroundMutationLauncher(boundary, viewModelScope)
    private val failures = TaskMutationFailureEventStore()
    val failure = failures.event

    private val readGeneration = MutableStateFlow(0L)

    // Null follows the current week across midnight. A chosen past week stays put.
    private val pastWeekFirstDay = MutableStateFlow<Long?>(null)

    private val _editor = MutableStateFlow<HabitEditor?>(null)
    val editor = _editor.asStateFlow()
    private var lastEditorRequest = 0L

    val state = readGeneration.flatMapLatest {
        flow {
            emit(HabitsState())
            emitAll(observeState())
        }.catch { error ->
            if (error is CancellationException) throw error
            emit(HabitsState(loading = false, error = true))
        }
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000, 0), HabitsState())

    private fun observeState(): Flow<HabitsState> {
        val contexts = daySignal.formattingContexts { formatter.formattingContextKey }
        return combine(pastWeekFirstDay, daySignal.dates, contexts) { past, date, _ ->
            val today = date.toDayKey()
            Triple(past ?: firstDayOfWeek(today), today, past == null)
        }.flatMapLatest { (firstDay, today, isCurrentWeek) ->
            val headers = List(DAYS_PER_WEEK) {
                val day = firstDay + it
                HabitDayHeader(day, formatter.formatDateLabel(dayKeyToMillis(day)), day == today)
            }
            val label = formatter.formatWeekRange(dayKeyToMillis(firstDay), dayKeyToMillis(firstDay + DAYS_PER_WEEK - 1))
            observeWeek(firstDay, today).map { rows ->
                HabitsState(label, headers, rows, isCurrentWeek, loading = false)
            }
        }
    }

    fun onIntent(intent: HabitsIntent): Boolean {
        when (intent) {
            HabitsIntent.Retry -> readGeneration.update { it + 1 }
            HabitsIntent.PreviousWeek -> moveWeek(-DAYS_PER_WEEK)
            HabitsIntent.NextWeek -> moveWeek(DAYS_PER_WEEK)
            is HabitsIntent.SetChecked -> changeDay { setChecked(intent.habitId, intent.day, intent.checked) }
            is HabitsIntent.AddOne -> changeDay { addCheck(intent.habitId, intent.day) }
            is HabitsIntent.RemoveOne -> changeDay { removeCheck(intent.habitId, intent.day) }
            HabitsIntent.Create -> openEditor(Habit(title = ""), isNew = true)
            is HabitsIntent.Edit -> openEditor(intent.habit, isNew = false)
            is HabitsIntent.Save -> submitEditor { current ->
                if (current.isNew) addHabit(intent.habit) else updateHabit(intent.habit)
            }
            HabitsIntent.Delete -> submitEditor { deleteHabit(it.habit.id) }
            HabitsIntent.DismissEditor -> _editor.update { current -> current?.takeIf { it.isSaving } }
            is HabitsIntent.ConsumeFailure -> return failures.consume(intent.event)
        }
        return true
    }

    private fun firstDayOfWeek(day: Long): Long = dayKey(startOfWeekLocalMillis(dayKeyToMillis(day)))

    private fun moveWeek(days: Int) {
        val currentWeek = firstDayOfWeek(daySignal.snapshot().toDayKey())
        pastWeekFirstDay.update { past -> ((past ?: currentWeek) + days).takeIf { it < currentWeek } }
    }

    private fun changeDay(action: suspend () -> Unit) = launcher.launch(
        onBoundaryRejected = { failures.publish(TaskMutationFailureReason.BOUNDARY_CHANGED) },
        onFailure = { failures.publish(TaskMutationFailureReason.OPERATION_FAILED) },
        action = action,
    )

    private fun openEditor(habit: Habit, isNew: Boolean) {
        if (_editor.value == null) _editor.value = HabitEditor(++lastEditorRequest, habit, isNew)
    }

    private fun submitEditor(action: suspend (HabitEditor) -> Unit) {
        val current = _editor.value?.takeUnless { it.isSaving } ?: return
        val saving = current.copy(isSaving = true, hasFailed = false)
        if (!_editor.compareAndSet(current, saving)) return
        fun failed() {
            _editor.compareAndSet(saving, current.copy(hasFailed = true))
        }
        launcher.launch(onBoundaryRejected = ::failed, onFailure = { failed() }) {
            action(current)
            _editor.compareAndSet(saving, null)
        }
    }
}
