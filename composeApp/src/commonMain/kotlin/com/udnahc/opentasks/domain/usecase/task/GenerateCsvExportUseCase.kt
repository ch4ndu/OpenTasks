package com.udnahc.opentasks.domain.usecase.task

import com.udnahc.opentasks.data.calendar.CsvExport
import com.udnahc.opentasks.data.calendar.CsvGenerator
import com.udnahc.opentasks.data.extensions.MILLIS_PER_MINUTE
import com.udnahc.opentasks.data.model.NotifyBeforeUnit
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.repository.CategoryRepository
import com.udnahc.opentasks.data.repository.TaskRepository
import com.udnahc.opentasks.domain.action.task.legacyReminderTriggerUtcMillis
import kotlinx.coroutines.flow.first
import kotlinx.datetime.DateTimeArithmeticException

class GenerateCsvExportUseCase(
    private val taskRepository: TaskRepository,
    private val categoryRepository: CategoryRepository,
) {
    suspend operator fun invoke(): Pair<String, Int> {
        val result = generateWithDetails()
        return result.content to result.itemCount
    }

    suspend fun generateWithDetails(): CsvExport {
        val tasks = taskRepository.getAllTasksOnceUtc()
        val categories = categoryRepository.getAllCategories().first()
        return CsvGenerator.generateWithDetails(tasks, categories, ::legacyMinutes)
    }

    private fun legacyMinutes(task: Task): Int? {
        val deadline = task.deadline?.takeUnless { it == 0L } ?: return null
        // The scheduler expresses weeks as an Int number of civil days.
        if (task.notifyBeforeUnit == NotifyBeforeUnit.WEEKS && task.notifyBeforeValue > Int.MAX_VALUE / 7) {
            return null
        }
        val trigger = try {
            legacyReminderTriggerUtcMillis(deadline, task.notifyBeforeValue, task.notifyBeforeUnit)
        } catch (_: DateTimeArithmeticException) {
            return null
        }
        val elapsed = deadline - trigger
        if (trigger > deadline || elapsed !in 0L..(Int.MAX_VALUE * MILLIS_PER_MINUTE)) return null
        return if (elapsed % MILLIS_PER_MINUTE == 0L) (elapsed / MILLIS_PER_MINUTE).toInt() else null
    }
}
