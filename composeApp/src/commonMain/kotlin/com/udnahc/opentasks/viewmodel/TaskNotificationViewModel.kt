package com.udnahc.opentasks.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.udnahc.opentasks.NotificationDeepLinkEvent
import com.udnahc.opentasks.data.auth.AccountBoundary
import com.udnahc.opentasks.data.auth.AccountBoundaryExecutor
import com.udnahc.opentasks.data.auth.AccountBoundaryRejectedException
import com.udnahc.opentasks.data.auth.withForegroundActionBoundary
import com.udnahc.opentasks.data.extensions.utcToLocal
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.notification.ReminderCommandRejectedException
import com.udnahc.opentasks.data.notification.ReminderIdentity
import com.udnahc.opentasks.data.notification.ReminderKind
import com.udnahc.opentasks.data.repository.CommittedMutation
import com.udnahc.opentasks.domain.action.task.DismissTaskNotificationAction
import com.udnahc.opentasks.domain.action.task.MarkTaskNotificationDoneAction
import com.udnahc.opentasks.domain.action.task.TaskWriteResult
import com.udnahc.opentasks.domain.time.DateTimeTextFormatter
import com.udnahc.opentasks.domain.time.LocalDaySignal
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import com.udnahc.opentasks.domain.usecase.task.ObserveTaskByIdUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.lighthousegames.logging.logging

private val log = logging("TaskNotificationViewModel")

data class TaskNotificationUiState(
    val event: NotificationDeepLinkEvent? = null,
    val task: Task? = null,
    val taskTitle: String = "",
    val notificationTimeText: String = "",
    val dueText: String = "",
    val isBusy: Boolean = false,
    val hasActionError: Boolean = false,
    val hasReadError: Boolean = false,
    val isLoading: Boolean = false,
    val outcome: TaskNotificationOutcome? = null,
)

enum class TaskNotificationSheetFeedback {
    SAVED_WARNING,
    OBSOLETE,
    TASK_MISSING,
    STALE,
}

data class TaskNotificationSheetDecision(
    val close: Boolean,
    val feedback: TaskNotificationSheetFeedback? = null,
)

/** Purely maps committed task outcomes to the shared sheet's close/message behavior. */
fun taskNotificationSheetDecision(
    mutation: CommittedMutation<TaskWriteResult>,
): TaskNotificationSheetDecision = when (mutation.value) {
    is TaskWriteResult.Updated -> TaskNotificationSheetDecision(
        close = true,
        feedback = mutation.postCommitWarning?.let { TaskNotificationSheetFeedback.SAVED_WARNING },
    )
    TaskWriteResult.NoOp -> TaskNotificationSheetDecision(
        close = true,
        feedback = TaskNotificationSheetFeedback.OBSOLETE,
    )
    TaskWriteResult.Missing -> TaskNotificationSheetDecision(
        close = true,
        feedback = TaskNotificationSheetFeedback.TASK_MISSING,
    )
    TaskWriteResult.StaleOccurrence -> TaskNotificationSheetDecision(
        close = true,
        feedback = TaskNotificationSheetFeedback.STALE,
    )
    TaskWriteResult.DraftRetained,
    is TaskWriteResult.CompletionChoiceRequired -> TaskNotificationSheetDecision(close = false)
}

class TaskNotificationViewModel(
    private val observeTaskById: ObserveTaskByIdUseCase,
    private val markTaskNotificationDoneAction: MarkTaskNotificationDoneAction,
    private val dismissTaskNotificationAction: DismissTaskNotificationAction,
    private val accountBoundaryExecutor: AccountBoundaryExecutor? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val dateTimeFormatter: DateTimeTextFormatter = com.udnahc.opentasks.domain.time.EnglishDateTimeFormatter,
    private val localDaySignal: LocalDaySignal? = null,
) : ViewModel() {

    private val session = MutableStateFlow(NotificationSession())
    private val readGeneration = MutableStateFlow(0L)

    private val formattingContexts = localDaySignal
        ?.formattingContexts {
            "${dateTimeFormatter.formattingContextKey}|${kotlinx.datetime.TimeZone.currentSystemDefault().id}"
        }
        ?: flowOf("${dateTimeFormatter.formattingContextKey}|${kotlinx.datetime.TimeZone.currentSystemDefault().id}")

    @OptIn(ExperimentalCoroutinesApi::class)
    private val details = combine(
        session.map { it.event }.distinctUntilChanged(),
        readGeneration,
        formattingContexts,
    ) { event, generation, context -> Triple(event, generation, context) }
        .flatMapLatest { (event, _, _) ->
            if (event == null) return@flatMapLatest flowOf(TaskNotificationUiState())
            observeTaskById(event.eventId).map { task ->
                TaskNotificationUiState(
                    event = event,
                    task = task,
                    taskTitle = task?.title.orEmpty(),
                    notificationTimeText = event.notificationAtUtcMillis.formatUtcDateTime(),
                    dueText = task.formatDueText(),
                )
            }
                .onStart { emit(TaskNotificationUiState(event = event, isLoading = true)) }
                .catch { error ->
                    if (error is CancellationException) throw error
                    log.e { "Failed to load notification task details" }
                    emit(TaskNotificationUiState(event = event, isLoading = false, hasReadError = true))
                }
        }
        .flowOn(Dispatchers.Default)

    val uiState: StateFlow<TaskNotificationUiState> = combine(session, details) { current, loaded ->
        val matching = if (loaded.event == current.event) loaded
            else TaskNotificationUiState(event = current.event, isLoading = current.event != null)
        matching.copy(
            isBusy = current.busy || current.outcome != null,
            hasActionError = current.failed,
            outcome = current.outcome,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), TaskNotificationUiState())

    fun onIntent(intent: TaskNotificationIntent.Action) {
        when (intent) {
            is TaskNotificationIntent.Show -> session.update { it.show(intent.event) }
            TaskNotificationIntent.RetryLoad -> readGeneration.update { it + 1 }
            is TaskNotificationIntent.MarkDone -> markDone(intent.event, intent.onTaskUpdated)
            is TaskNotificationIntent.GotIt -> gotIt(intent.event)
        }
    }

    fun onIntent(intent: TaskNotificationIntent.Clear): Boolean {
        val current = session.value
        if (current.event != intent.event || current.busy) return false
        return session.compareAndSet(current, current.show(null))
    }

    fun onIntent(intent: TaskNotificationIntent.ConsumeOutcome): Boolean {
        val current = session.value
        if (current.outcome !== intent.outcome) return false
        return session.compareAndSet(current, current.copy(outcome = null))
    }

    private fun markDone(event: NotificationDeepLinkEvent, onTaskUpdated: suspend (AccountBoundary) -> Unit) {
        val rendered = uiState.value
        if (rendered.event != event || rendered.task?.id != event.eventId) return
        val semanticKey = event.markDoneSemanticKey(rendered.task)
        runAction(event) { expectedBoundary ->
            val (mutation, boundary) = withContext(ioDispatcher) {
                if (accountBoundaryExecutor == null) {
                    markTaskNotificationDoneAction(
                        taskId = event.eventId,
                        occurrenceDeadlineUtcMillis = event.occurrenceDeadlineUtcMillis,
                        semanticKey = semanticKey,
                        accountId = event.accountId,
                        boundaryEpoch = event.boundaryEpoch,
                    ) to null
                } else {
                    var committedBoundary: AccountBoundary? = null
                    val captured = expectedBoundary ?: throw AccountBoundaryRejectedException()
                    val mutation = accountBoundaryExecutor.withForegroundBoundary(captured) { boundary ->
                        if (event.accountId != boundary.accountId ||
                            event.boundaryEpoch != boundary.boundaryEpoch
                        ) {
                            throw AccountBoundaryRejectedException()
                        }
                        committedBoundary = boundary
                        markTaskNotificationDoneAction(
                            taskId = event.eventId,
                            occurrenceDeadlineUtcMillis = event.occurrenceDeadlineUtcMillis,
                            semanticKey = semanticKey,
                            accountId = boundary.accountId,
                            boundaryEpoch = boundary.boundaryEpoch,
                        )
                    }
                    mutation to committedBoundary
                }
            }
            if (mutation.value is TaskWriteResult.Updated && boundary != null) {
                try {
                    onTaskUpdated(boundary)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    log.e { "Notification widget callback failed after committed task update" }
                }
            }
            TaskNotificationOutcome.MarkedDone(event, mutation)
        }
    }

    private fun gotIt(event: NotificationDeepLinkEvent) {
        runAction(event) { expectedBoundary ->
            withContext(ioDispatcher) {
                accountBoundaryExecutor.withForegroundActionBoundary(expectedBoundary) {
                    val boundary = expectedBoundary
                    if (boundary != null &&
                        (event.accountId != boundary.accountId ||
                            event.boundaryEpoch != boundary.boundaryEpoch)
                    ) {
                        throw AccountBoundaryRejectedException()
                    }
                    dismissTaskNotificationAction(
                        taskId = event.eventId,
                        semanticKey = event.semanticKey,
                        occurrenceDeadlineUtcMillis = event.occurrenceDeadlineUtcMillis,
                        accountId = boundary?.accountId ?: event.accountId,
                        boundaryEpoch = boundary?.boundaryEpoch ?: event.boundaryEpoch,
                    )
                }
            }
            TaskNotificationOutcome.Dismissed(event)
        }
    }

    private fun runAction(
        event: NotificationDeepLinkEvent,
        block: suspend (AccountBoundary?) -> TaskNotificationOutcome,
    ) {
        val current = session.value
        if (!current.canAct(event)) return
        val expectedBoundary = accountBoundaryExecutor?.captureForegroundBoundary()
        if (accountBoundaryExecutor != null && expectedBoundary == null) {
            session.update { it.copy(failed = true) }
            return
        }
        if (!session.compareAndSet(current, current.copy(busy = true, failed = false))) return
        viewModelScope.launch {
            var outcome: TaskNotificationOutcome? = null
            var failed = false
            try {
                outcome = block(expectedBoundary)
            } catch (error: CancellationException) {
                throw error
            } catch (error: AccountBoundaryRejectedException) {
                failed = true
                log.w { "Notification action skipped because the foreground account boundary changed" }
            } catch (error: ReminderCommandRejectedException) {
                failed = true
                log.w { "Notification action rejected by its identity contract" }
            } catch (_: Exception) {
                failed = true
                log.e { "Notification action failed before a committed result" }
            } finally {
                session.update { it.finish(event, outcome, failed) }
            }
        }
    }

    private fun Long?.formatUtcDateTime(): String {
        val utcMillis = this ?: return ""
        val localMillis = utcToLocal(utcMillis)
        return "${dateTimeFormatter.formatShortDate(localMillis)}, ${dateTimeFormatter.formatTime(localMillis)}"
    }

    private fun Task?.formatDueText(): String {
        val task = this ?: return ""
        val deadline = task.deadline ?: return ""
        return if (task.isAllDay) {
            dateTimeFormatter.formatShortDate(deadline)
        } else {
            "${dateTimeFormatter.formatShortDate(deadline)}, ${dateTimeFormatter.formatTime(deadline)}"
        }
    }

    /** Ongoing Mark Done keeps the canonical identity after validating its task context. */
    private fun NotificationDeepLinkEvent.markDoneSemanticKey(task: Task?): String? {
        val identity = semanticKey?.let(ReminderIdentity::fromSemanticKey) ?: return null
        if (identity.kind != ReminderKind.ONGOING) return identity.semanticKey
        if (task?.id != eventId || task.isAllDay != true) return null
        return identity.semanticKey
    }
}
