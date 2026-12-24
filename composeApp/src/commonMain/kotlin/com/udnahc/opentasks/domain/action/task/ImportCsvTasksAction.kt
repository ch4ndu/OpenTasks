package com.udnahc.opentasks.domain.action.task

import com.udnahc.opentasks.data.calendar.CsvTask
import com.udnahc.opentasks.data.auth.AccountBoundaryExecutor
import com.udnahc.opentasks.data.auth.withForegroundActionBoundary
import com.udnahc.opentasks.data.extensions.localNow
import com.udnahc.opentasks.data.extensions.utcToLocal
import com.udnahc.opentasks.data.model.AppConstants
import com.udnahc.opentasks.data.model.Category
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.TaskStatus
import com.udnahc.opentasks.data.repository.ImportedTaskTimes
import com.udnahc.opentasks.data.repository.CategoryRepository
import com.udnahc.opentasks.data.repository.TaskRepository
import com.udnahc.opentasks.domain.action.reminder.RebuildReminderQueueAction
import kotlin.time.Instant
import org.lighthousegames.logging.logging

private val log = logging("ImportCsvTasksAction")

class ImportCsvTasksAction(
    private val taskRepository: TaskRepository,
    private val categoryRepository: CategoryRepository,
    private val scheduleTaskRemindersAction: ScheduleTaskRemindersAction,
    private val rebuildReminderQueueAction: RebuildReminderQueueAction? = null,
    internal val accountBoundaryExecutor: AccountBoundaryExecutor? = null,
) {
    private val taskWriteCoordinator = TaskWriteCoordinator(taskRepository)

    suspend operator fun invoke(tasks: List<CsvTask>): Int =
        accountBoundaryExecutor.withForegroundActionBoundary {
            log.d { "Importing ${tasks.size} CSV tasks" }
            if (tasks.isEmpty()) return@withForegroundActionBoundary 0

            val categoryCache = mutableMapOf<String, String>()
            val now = localNow()
            val identityBatch = ImportedIdentityBatch()
            val consumedLegacyAliases = mutableSetOf<String>()

            importWithReminderMaintenance(
                accountBoundaryExecutor, scheduleTaskRemindersAction, rebuildReminderQueueAction,
            ) { committedIds ->
                for (csvTask in tasks) {
                    val identity = identityBatch.nextCsv(csvTask)
                    if (taskRepository.getTaskByExternalId(identity.canonicalId) != null) continue
                    val alias = identity.legacyAlias
                    val legacyMatch = alias != identity.canonicalId &&
                        alias !in consumedLegacyAliases &&
                        taskRepository.getTaskByExternalId(alias) != null
                    if (legacyMatch) {
                        consumedLegacyAliases.add(alias)
                        continue
                    }

                    val categoryId = resolveCategory(csvTask.listName, categoryCache)

                    val times = ImportedTaskTimes(
                        deadlineUtc = csvTask.startDate ?: csvTask.dueDate,
                        endDeadlineUtc = csvTask.dueDate.takeIf { csvTask.startDate != null },
                        completedAtUtc = csvTask.completedAt.takeIf { csvTask.isCompleted },
                        createdAtUtc = csvTask.createdAt.takeUnless { it == Instant.DISTANT_PAST.toEpochMilliseconds() },
                    )
                    val task = Task(
                        title = csvTask.title,
                        content = csvTask.content,
                        priority = csvTask.priority,
                        deadline = times.deadlineUtc?.let { utcToLocal(it) },
                        endDeadline = times.endDeadlineUtc?.let(::utcToLocal),
                        isAllDay = csvTask.isAllDay,
                        status = if (csvTask.isCompleted) TaskStatus.DONE else TaskStatus.TODO,
                        completedAt = if (csvTask.isCompleted) {
                            csvTask.completedAt?.let { utcToLocal(it) } ?: now
                        } else {
                            null
                        },
                        recurrenceType = csvTask.recurrenceType,
                        categoryId = categoryId,
                        durationReminders = csvTask.durationReminders,
                        sourceExternalId = identity.canonicalId,
                        createdAt = times.createdAtUtc?.let(::utcToLocal) ?: now,
                        updatedAt = now,
                    )
                    taskWriteCoordinator.createImported(task, times)
                    committedIds += task.id
                }
            }
        }

    private suspend fun resolveCategory(
        name: String,
        cache: MutableMap<String, String>,
    ): String {
        cache[name]?.let { return it }

        if (name.equals("Inbox", ignoreCase = true)) {
            cache[name] = DEFAULT_INBOX_ID
            return DEFAULT_INBOX_ID
        }

        val existing = categoryRepository.getCategoryByName(name)
        if (existing != null) {
            cache[name] = existing.id
            return existing.id
        }

        val now = localNow()
        val newCategory = Category(name = name, icon = "inbox", createdAt = now, updatedAt = now)
        categoryRepository.insert(newCategory)
        cache[name] = newCategory.id
        return newCategory.id
    }

    companion object {
        private const val DEFAULT_INBOX_ID = AppConstants.DEFAULT_INBOX_ID
    }
}
