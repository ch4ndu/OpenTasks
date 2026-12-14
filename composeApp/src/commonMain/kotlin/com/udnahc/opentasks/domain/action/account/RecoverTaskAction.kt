package com.udnahc.opentasks.domain.action.account

import com.udnahc.opentasks.data.auth.AccountBoundaryExecutor
import com.udnahc.opentasks.data.auth.isRemote
import com.udnahc.opentasks.data.auth.syncOwner
import com.udnahc.opentasks.data.auth.withForegroundActionBoundary
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.TaskFormData
import com.udnahc.opentasks.data.model.TaskReview
import com.udnahc.opentasks.data.repository.CommittedMutation
import com.udnahc.opentasks.data.repository.ConflictRepository
import com.udnahc.opentasks.data.repository.PostCommitWarningPhase
import com.udnahc.opentasks.domain.action.reminder.RebuildReminderQueueAction
import com.udnahc.opentasks.domain.action.task.RecoveredTask
import com.udnahc.opentasks.domain.action.task.ScheduleTaskRemindersAction

internal class RecoverTaskAction(
    private val repository: ConflictRepository,
    private val scheduleReminders: ScheduleTaskRemindersAction,
    private val rebuildQueue: RebuildReminderQueueAction,
    private val accountBoundaryExecutor: AccountBoundaryExecutor?,
) {
    suspend fun prepare(expected: TaskReview): RecoveredTask? =
        withDraftOwner(expected) { repository.prepareCopy(expected) }

    suspend operator fun invoke(expected: TaskReview, copy: RecoveredTask, form: TaskFormData): CommittedMutation<Task>? {
        if (copy.draft != expected.conflict || form.title.isBlank()) return null
        return withDraftOwner(expected) {
            val saved = repository.saveCopy(expected, copy, form) ?: return@withDraftOwner null
            val warning = rebuildQueue.afterRecordChangeResult { scheduleReminders(saved.id) }
            CommittedMutation(saved).withPostCommitWarning(warning, PostCommitWarningPhase.REMINDER_MAINTENANCE)
        }
    }

    private suspend fun <T> withDraftOwner(expected: TaskReview, block: suspend () -> T?): T? {
        if (!expected.conflict.deleted) return null
        val executor = accountBoundaryExecutor ?: return block()
        val boundary = executor.captureForegroundBoundary() ?: return null
        if (!boundary.mode.isRemote || boundary.syncOwner() != expected.owner) return null
        return executor.withForegroundActionBoundary(boundary) { block() }
    }
}
