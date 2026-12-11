package com.udnahc.opentasks.domain.usecase.task

import com.udnahc.opentasks.data.notification.ReminderKind
import com.udnahc.opentasks.data.repository.TaskRepository
import com.udnahc.opentasks.domain.action.task.ScheduleTaskRemindersAction
import kotlinx.coroutines.CancellationException
import org.lighthousegames.logging.logging

private val log = logging("TaskReminderEligibility")

class TaskReminderEligibilityUseCase(
    private val repository: TaskRepository,
    private val scheduleReminders: ScheduleTaskRemindersAction,
) {
    suspend operator fun invoke(taskId: String): Boolean {
        try {
            val stored = repository.getTaskByIdUtc(taskId) ?: return false
            return scheduleReminders.buildFutureRequests(stored, occurrenceLimit = 1).any { request ->
                request.identity.kind == ReminderKind.DATE || request.identity.kind == ReminderKind.DURATION
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            log.w(error) { "Could not check post-save reminders" }
            return false
        }
    }
}
