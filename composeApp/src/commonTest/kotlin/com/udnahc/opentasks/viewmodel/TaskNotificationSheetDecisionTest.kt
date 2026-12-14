package com.udnahc.opentasks.viewmodel

import com.udnahc.opentasks.NotificationDeepLinkEvent
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.repository.CommittedMutation
import com.udnahc.opentasks.data.repository.PostCommitWarning
import com.udnahc.opentasks.data.repository.PostCommitWarningPhase
import com.udnahc.opentasks.dismissTaskNotificationIfCurrent
import com.udnahc.opentasks.domain.action.task.TaskWriteResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TaskNotificationSheetDecisionTest {
    private val task = Task(id = "task", title = "Task", content = "Content")

    @Test
    fun delayedDismissalPreservesReplacementEvenForAnotherDeliveryOfTheSameTask() {
        for (taskId in listOf("other", task.id)) {
            var pending: NotificationDeepLinkEvent? = NotificationDeepLinkEvent(eventId = task.id, deliverySequence = 1L)
            val displayed = assertNotNull(pending)
            val replacement = NotificationDeepLinkEvent(eventId = taskId, deliverySequence = 2L)
            var clears = 0
            fun dismiss(expected: NotificationDeepLinkEvent) =
                dismissTaskNotificationIfCurrent(pending, expected) {
                    clears++
                    pending = null
                }

            pending = replacement
            assertFalse(dismiss(displayed))
            assertEquals(replacement, pending)
            assertEquals(0, clears)
            assertTrue(dismiss(replacement))
            assertNull(pending)
            assertFalse(dismiss(replacement))
            assertEquals(1, clears)
        }
    }

    @Test
    fun everyCommittedUpdatedWarningUsesTheSavedWarningFeedback() {
        assertEquals(
            TaskNotificationSheetDecision(close = true),
            taskNotificationSheetDecision(CommittedMutation(TaskWriteResult.Updated(task))),
        )

        PostCommitWarningPhase.entries.forEach { phase ->
            assertEquals(
                TaskNotificationSheetDecision(
                    close = true,
                    feedback = TaskNotificationSheetFeedback.SAVED_WARNING,
                ),
                taskNotificationSheetDecision(
                    CommittedMutation(
                        value = TaskWriteResult.Updated(task),
                        postCommitWarning = PostCommitWarning(
                            cause = IllegalStateException("maintenance failed"),
                            phase = phase,
                        ),
                    ),
                ),
            )
        }
    }

    @Test
    fun nonUpdatedResultsKeepTheirApprovedSheetDecisions() {
        assertEquals(
            TaskNotificationSheetDecision(close = false),
            taskNotificationSheetDecision(CommittedMutation(TaskWriteResult.DraftRetained)),
        )
        assertEquals(
            TaskNotificationSheetDecision(
                close = true,
                feedback = TaskNotificationSheetFeedback.OBSOLETE,
            ),
            taskNotificationSheetDecision(CommittedMutation(TaskWriteResult.NoOp)),
        )
        assertEquals(
            TaskNotificationSheetDecision(
                close = true,
                feedback = TaskNotificationSheetFeedback.TASK_MISSING,
            ),
            taskNotificationSheetDecision(CommittedMutation(TaskWriteResult.Missing)),
        )
        assertEquals(
            TaskNotificationSheetDecision(
                close = true,
                feedback = TaskNotificationSheetFeedback.STALE,
            ),
            taskNotificationSheetDecision(CommittedMutation(TaskWriteResult.StaleOccurrence)),
        )
        assertEquals(
            TaskNotificationSheetDecision(close = false),
            taskNotificationSheetDecision(
                CommittedMutation(TaskWriteResult.CompletionChoiceRequired(expectedOccurrence = 100L)),
            ),
        )
    }
}
