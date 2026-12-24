package com.udnahc.opentasks.domain.action.task

import com.udnahc.opentasks.data.auth.AccountBoundaryExecutor
import com.udnahc.opentasks.data.auth.withForegroundActionBoundary
import com.udnahc.opentasks.data.calendar.calendarTaskEndUtcMillis
import com.udnahc.opentasks.data.extensions.localNow
import com.udnahc.opentasks.data.extensions.utcToLocal
import com.udnahc.opentasks.data.model.CalendarEvent
import com.udnahc.opentasks.data.model.Category
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.repository.ImportedTaskTimes
import com.udnahc.opentasks.data.repository.CategoryRepository
import com.udnahc.opentasks.data.repository.TagRepository
import com.udnahc.opentasks.data.repository.TaskRepository
import com.udnahc.opentasks.domain.action.tag.AddTagAction
import com.udnahc.opentasks.domain.action.reminder.RebuildReminderQueueAction
import com.udnahc.opentasks.domain.time.DateTimeTextFormatter
import com.udnahc.opentasks.domain.time.EnglishDateTimeFormatter
import opentasks.composeapp.generated.resources.Res
import opentasks.composeapp.generated.resources.calendar_import_all_day_event
import opentasks.composeapp.generated.resources.calendar_import_calendar_name
import org.jetbrains.compose.resources.getString
import com.udnahc.opentasks.data.auth.AccountBoundaryRejectedException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.cancellation.CancellationException
import org.lighthousegames.logging.logging

private val log = logging("ImportCalendarEventsAction")

class ImportCalendarEventsAction(
    private val taskRepository: TaskRepository,
    private val categoryRepository: CategoryRepository,
    private val tagRepository: TagRepository,
    private val addTagAction: AddTagAction,
    private val scheduleTaskRemindersAction: ScheduleTaskRemindersAction,
    private val rebuildReminderQueueAction: RebuildReminderQueueAction? = null,
    internal val accountBoundaryExecutor: AccountBoundaryExecutor? = null,
    private val dateTimeFormatter: DateTimeTextFormatter = EnglishDateTimeFormatter,
) {
    private val taskWriteCoordinator = TaskWriteCoordinator(taskRepository)

    suspend operator fun invoke(events: List<CalendarEvent>): Int =
        accountBoundaryExecutor.withForegroundActionBoundary {
            log.d { "Importing ${events.size} calendar events" }
            if (events.isEmpty()) return@withForegroundActionBoundary 0

            // Find or create "Calendar Imports" category
            val category = categoryRepository.getCategoryByName(CATEGORY_NAME)
                ?: run {
                    val now = localNow()
                    val newCategory = Category(name = CATEGORY_NAME, icon = "calendar", createdAt = now, updatedAt = now)
                    categoryRepository.insert(newCategory)
                    newCategory
                }

            // Find or create "Imported" tag
            val tag = tagRepository.getTagByName(TAG_NAME)
                ?: run {
                    val tagId = addTagAction(TAG_NAME)
                    tagRepository.getTagById(tagId)
                        ?: return@withForegroundActionBoundary 0
                }

            val now = localNow()
            val identityBatch = ImportedIdentityBatch()
            val consumedLegacyAliases = mutableSetOf<String>()

            suspend fun alreadyImported(identity: ImportedExternalIdentity): Boolean {
                if (taskRepository.getTaskByExternalId(identity.canonicalId) != null) return true
                val alias = identity.legacyAlias
                if (alias == identity.canonicalId || alias in consumedLegacyAliases) return false
                if (taskRepository.getTaskByExternalId(alias) == null) return false
                consumedLegacyAliases.add(alias)
                return true
            }

            importWithReminderMaintenance(
                accountBoundaryExecutor, scheduleTaskRemindersAction, rebuildReminderQueueAction,
            ) { committedIds ->
                for (event in events) {
                    val identity = identityBatch.nextCalendar(event) { skipped ->
                        // A skipped historical row still gets its original turn to claim a legacy alias.
                        alreadyImported(skipped)
                    }
                    if (alreadyImported(identity)) {
                        log.v { "Skipping duplicate calendar event" }
                        continue
                    }

                    // Build content with time range (format from local millis already available)
                    val content = buildEventContent(event)

                    val times = ImportedTaskTimes(event.startTimeUtcMillis, calendarTaskEndUtcMillis(event))
                    val task = Task(
                        title = event.title,
                        content = content,
                        deadline = utcToLocal(event.startTimeUtcMillis),
                        endDeadline = times.endDeadlineUtc?.let { utcToLocal(it) },
                        isAllDay = event.isAllDay,
                        sourceExternalId = identity.canonicalId,
                        categoryId = category.id,
                        location = event.location,
                        url = event.url,
                        organizer = event.organizer,
                        eventStatus = event.status,
                        attendees = event.attendees.joinToString(", "),
                        createdAt = now,
                        updatedAt = now,
                    )
                    taskWriteCoordinator.createImported(task, times, tag.id)
                    committedIds += task.id
                }
            }
        }

    private suspend fun buildEventContent(event: CalendarEvent): String {
        val parts = mutableListOf<String>()

        if (event.isAllDay) {
            parts.add(getString(Res.string.calendar_import_all_day_event))
        } else {
            // Convert external UTC to local millis for display formatting
            val startLocal = utcToLocal(event.startTimeUtcMillis)
            val startDate = dateTimeFormatter.formatShortDate(startLocal)
            val startTime = dateTimeFormatter.formatTime(startLocal)
            if (event.endTimeUtcMillis != null) {
                val endLocal = utcToLocal(event.endTimeUtcMillis)
                val endDate = dateTimeFormatter.formatShortDate(endLocal)
                val endTime = dateTimeFormatter.formatTime(endLocal)
                if (endDate == startDate) {
                    parts.add("$startDate $startTime – $endTime")
                } else {
                    parts.add("$startDate $startTime – $endDate $endTime")
                }
            } else {
                parts.add("$startDate $startTime")
            }
        }

        if (event.calendarName.isNotBlank()) {
            parts.add(getString(Res.string.calendar_import_calendar_name, event.calendarName))
        }

        if (event.description.isNotBlank()) {
            parts.add(event.description)
        }

        return parts.joinToString("\n")
    }

    companion object {
        // Stable persisted names used for lookup/sync; intentionally not localized.
        const val CATEGORY_NAME = "Calendar Imports"
        const val TAG_NAME = "Imported"
    }
}

/** Called inside the original foreground boundary, which holds the mutation gate across the batch. */
internal suspend fun importWithReminderMaintenance(
    boundaryExecutor: AccountBoundaryExecutor?,
    schedule: ScheduleTaskRemindersAction,
    rebuild: RebuildReminderQueueAction?,
    importRows: suspend (MutableList<String>) -> Unit,
): Int {
    val owner = boundaryExecutor?.captureForegroundBoundary()
    val committed = mutableListOf<String>()
    suspend fun maintainReminders() {
        val direct: suspend () -> Unit = {
            for (id in committed) {
                try {
                    schedule(id)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    log.w(error) { "Reminder scheduling failed after import" }
                }
            }
        }
        if (rebuild == null) direct() else rebuild.afterRecordChangeResult(direct)
    }

    try {
        importRows(committed)
    } catch (error: CancellationException) {
        throw error
    } catch (error: AccountBoundaryRejectedException) {
        throw error
    } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        if (committed.isNotEmpty()) {
            try {
                boundaryExecutor.withForegroundActionBoundary(owner) { maintainReminders() }
            } catch (stale: AccountBoundaryRejectedException) {
                error.addSuppressed(stale)
            }
        }
        throw error
    }
    currentCoroutineContext().ensureActive()
    maintainReminders()
    return committed.size
}
