package com.udnahc.opentasks.domain.action.task

import com.udnahc.opentasks.domain.action.reminder.RebuildReminderQueueAction
import kotlinx.coroutines.CancellationException
import org.lighthousegames.logging.logging

private val log = logging("TaskReminderMaintenance")

/** Runs platform-aware reminder maintenance after a committed task mutation. */
internal suspend fun runTaskReminderMaintenance(
    rebuildReminderQueueAction: RebuildReminderQueueAction?,
    schedule: suspend () -> Unit,
): Throwable? {
    if (rebuildReminderQueueAction != null) {
        return rebuildReminderQueueAction.afterRecordChangeResult(scheduleDirectly = schedule)
    }
    return try {
        schedule()
        null
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        log.w(error) { "Task reminder maintenance failed after a committed write" }
        error
    }
}
