package com.udnahc.opentasks.viewmodel

import com.udnahc.opentasks.NotificationDeepLinkEvent
import com.udnahc.opentasks.data.auth.AccountBoundary
import com.udnahc.opentasks.data.repository.CommittedMutation
import com.udnahc.opentasks.domain.action.task.TaskWriteResult

sealed interface TaskNotificationIntent {
    sealed interface Action : TaskNotificationIntent

    data class Show(val event: NotificationDeepLinkEvent) : Action
    data object RetryLoad : Action
    data class Clear(val event: NotificationDeepLinkEvent) : TaskNotificationIntent
    data class MarkDone(
        val event: NotificationDeepLinkEvent,
        val onTaskUpdated: suspend (AccountBoundary) -> Unit,
    ) : Action
    data class GotIt(val event: NotificationDeepLinkEvent) : Action
    data class ConsumeOutcome(val outcome: TaskNotificationOutcome) : TaskNotificationIntent
}

sealed interface TaskNotificationOutcome {
    val event: NotificationDeepLinkEvent

    class MarkedDone(
        override val event: NotificationDeepLinkEvent,
        val mutation: CommittedMutation<TaskWriteResult>,
    ) : TaskNotificationOutcome

    class Dismissed(override val event: NotificationDeepLinkEvent) : TaskNotificationOutcome
}

internal data class NotificationSession(
    val event: NotificationDeepLinkEvent? = null,
    val busy: Boolean = false,
    val failed: Boolean = false,
    val outcome: TaskNotificationOutcome? = null,
) {
    fun show(next: NotificationDeepLinkEvent?): NotificationSession =
        if (event == next) this else NotificationSession(event = next, busy = busy)

    fun canAct(expected: NotificationDeepLinkEvent): Boolean =
        event == expected && !busy && outcome == null

    fun finish(
        expected: NotificationDeepLinkEvent,
        result: TaskNotificationOutcome?,
        error: Boolean,
    ): NotificationSession =
        if (event == expected) copy(busy = false, failed = error, outcome = result)
        else copy(busy = false)
}
