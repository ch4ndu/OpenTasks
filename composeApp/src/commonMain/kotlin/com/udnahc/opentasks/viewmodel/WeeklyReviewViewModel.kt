package com.udnahc.opentasks.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.udnahc.opentasks.data.auth.AccountBoundaryExecutor
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.TaskStatus
import com.udnahc.opentasks.domain.action.task.*
import com.udnahc.opentasks.domain.usecase.task.*
import com.udnahc.opentasks.domain.usecase.category.ObserveAllCategoriesUseCase
import com.udnahc.opentasks.domain.time.LocalDaySignal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*

sealed interface WeeklyReviewIntent {
    data object Retry : WeeklyReviewIntent
    data class SelectStep(val step: ReviewStep) : WeeklyReviewIntent
    data class Complete(val task: Task) : WeeklyReviewIntent
    data class ToggleShortlist(val task: Task) : WeeklyReviewIntent
    data class ResolveSeries(val response: TaskSeriesResponse) : WeeklyReviewIntent
    data class ConsumeFailure(val event: TaskMutationFailureEvent) : WeeklyReviewIntent
}

data class WeeklyReviewState(
    val step: ReviewStep = ReviewStep.INBOX,
    val rows: List<WorkflowTaskRow> = emptyList(),
    val loading: Boolean = true,
    val error: Boolean = false,
) {
    internal fun canRequest(id: String, pending: Set<String>) = !loading && !error && id !in pending
}

@OptIn(ExperimentalCoroutinesApi::class)
class WeeklyReviewViewModel(
    tasks: ObserveAllTasksUseCase,
    categories: ObserveAllCategoriesUseCase,
    day: LocalDaySignal,
    due: TaskDueTextProvider,
    toggle: ToggleTaskCompleteAction,
    private val shortlist: SetTaskShortlistedAction,
    boundary: AccountBoundaryExecutor,
    private val updateStatus: UpdateTaskStatusAction,
) : ViewModel() {
    private val step = MutableStateFlow(ReviewStep.INBOX)
    private val launcher = ForegroundMutationLauncher(boundary, viewModelScope)
    private val failures = TaskMutationFailureEventStore()
    val failure = failures.event
    private val pending = MutableStateFlow<Set<String>>(emptySet())
    val pendingIds = pending.asStateFlow()
    private fun failed() = failures.publish(TaskMutationFailureReason.OPERATION_FAILED)
    private fun boundaryChanged() = failures.publish(TaskMutationFailureReason.BOUNDARY_CHANGED)
    private val completion = TaskCompletionHandler(
        toggle, viewModelScope, boundary, launcher::launch,
        onMutationBoundaryRejected = ::boundaryChanged,
        onMutationFailure = { failed() },
        onMutationRejected = ::failed,
    )
    val taskPendingSeriesChoice = completion.taskPendingSeriesChoice
    private val readGeneration = MutableStateFlow(0L)

    val state = readGeneration.flatMapLatest {
        flow {
            emit(WeeklyReviewState(step = step.value))
            val projector = TaskRowProjector(due)
            val visible = combine(tasks.displayRows(), step, day.dates) { all, current, today ->
                current to reviewTasks(all, current, today)
            }
            val context = day.formattingContexts { due.formattingContextKey }
            emitAll(combine(visible, categories(), context) { (current, items), lists, key ->
                WeeklyReviewState(current, projector.workflowRows(items, lists, key), loading = false)
            })
        }.catch { error ->
            if (error is CancellationException) throw error
            emit(WeeklyReviewState(step = step.value, loading = false, error = true))
        }
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000, 0), WeeklyReviewState())

    fun onIntent(intent: WeeklyReviewIntent): Boolean {
        when (intent) {
            WeeklyReviewIntent.Retry -> readGeneration.update { it + 1 }
            is WeeklyReviewIntent.SelectStep -> step.value = intent.step
            is WeeklyReviewIntent.ConsumeFailure -> return failures.consume(intent.event)
            is WeeklyReviewIntent.ResolveSeries -> {
                val current = state.value
                if (!current.loading && !current.error) completion.resolve(intent.response)
            }
            is WeeklyReviewIntent.Complete -> complete(intent.task.id)
            is WeeklyReviewIntent.ToggleShortlist -> toggleShortlist(intent.task)
        }
        return true
    }

    private fun complete(id: String) = request(id) {
        // Done is idempotent. The persisted occurrence, not the review row, owns this choice.
        when (val result = updateStatus(id, TaskStatus.DONE).value) {
            is TaskWriteResult.Updated, TaskWriteResult.NoOp -> Unit
            is TaskWriteResult.CompletionChoiceRequired -> completion.requestSeriesChoice(id, result.expectedOccurrence)
            else -> failed()
        }
    }

    private fun toggleShortlist(task: Task) = request(task.id) {
        when (shortlist(task.id, !task.isShortlisted)) {
            is TaskWriteResult.Updated, TaskWriteResult.NoOp -> Unit
            else -> failed()
        }
    }

    private fun request(id: String, action: suspend () -> Unit) {
        if (!state.value.canRequest(id, pending.value)) return
        if (id in pending.getAndUpdate { it + id }) return
        fun release() = pending.update { it - id }
        launcher.launch(
            onBoundaryRejected = {
                release()
                boundaryChanged()
            },
            onFailure = { failed() },
        ) {
            try {
                action()
            } finally {
                release()
            }
        }
    }
}
