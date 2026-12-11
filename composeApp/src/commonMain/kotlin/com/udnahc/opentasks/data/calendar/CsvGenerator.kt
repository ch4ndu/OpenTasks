package com.udnahc.opentasks.data.calendar

import com.udnahc.opentasks.data.model.Category
import com.udnahc.opentasks.data.model.NotifyBeforeUnit
import com.udnahc.opentasks.data.model.RecurrenceType
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.TaskPriority
import com.udnahc.opentasks.data.model.TaskStatus
import kotlin.time.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

enum class CsvReminderOmission { END_RELATIVE, RECURRING_CIVIL, UNREPRESENTABLE_OFFSET }

data class CsvExport(
    val content: String,
    val itemCount: Int,
    val omissions: Set<CsvReminderOmission>,
)

/**
 * Generates TickTick-compatible CSV content for round-trip with [CsvParser].
 *
 * Column headers match what CsvParser expects:
 * Folder Name, List Name, Title, Content, Is All Day, Start Date, Due Date,
 * Reminder, Repeat, Priority, Status, Created Time, Completed Time, Order, Timezone, Is Floating
 */
object CsvGenerator {

    private val COLUMNS = listOf(
        "Folder Name",
        "List Name",
        "Title",
        "Content",
        "Is All Day",
        "Start Date",
        "Due Date",
        "Reminder",
        "Repeat",
        "Priority",
        "Status",
        "Created Time",
        "Completed Time",
        "Order",
        "Timezone",
        "Is Floating",
    )

    fun generate(
        tasks: List<Task>,
        categories: List<Category>
    ): String = generateWithDetails(tasks, categories) { null }.content

    internal fun generateWithDetails(
        tasks: List<Task>,
        categories: List<Category>,
        legacyMinutes: (Task) -> Int?,
    ): CsvExport {
        val omissions = mutableSetOf<CsvReminderOmission>()
        val categoryMap = categories.associateBy { it.id }
        val sb = StringBuilder()

        // Header row
        sb.appendLine(COLUMNS.joinToString(",") { escapeCsv(it) })

        for (task in tasks) {
            val listName = categoryMap[task.categoryId]?.name ?: "Inbox"
            val row = listOf(
                "",                                             // Folder Name
                listName,                                       // List Name
                task.title,                                     // Title
                task.content,                                   // Content
                if (task.isAllDay) "true" else "false",         // Is All Day
                formatDeadline(task.deadline),                  // Start Date
                formatDeadline(task.endDeadline ?: task.deadline), // Due Date
                formatReminders(task, legacyMinutes, omissions),        // Reminder
                formatRecurrence(task.recurrenceType),          // Repeat
                formatPriority(task.priority),                  // Priority
                if (task.status == TaskStatus.DONE) "2" else "0", // Status
                formatCreatedAt(task.createdAt),                // Created Time
                if (task.status == TaskStatus.DONE) formatDeadline(task.completedAt) else "", // Completed Time
                "0",                                            // Order
                "",                                             // Timezone
                "",                                             // Is Floating
            )
            sb.appendLine(row.joinToString(",") { escapeCsv(it) })
        }

        return CsvExport(sb.toString(), tasks.size, omissions.toSet())
    }

    /** Escape a CSV field: wrap in double quotes, double any embedded quotes. */
    private fun escapeCsv(value: String): String {
        val escaped = value.replace("\"", "\"\"")
        return "\"$escaped\""
    }

    /**
     * Format UTC millis deadline to ISO 8601 UTC string for CSV.
     * Tasks are provided with raw UTC timestamps from the repository.
     * Format: 2026-03-26T21:00:00+0000
     */
    private fun formatDeadline(utcMillis: Long?): String {
        if (utcMillis == null || utcMillis == 0L) return ""
        return formatUtcMillisToIso8601(utcMillis)
    }

    /**
     * Format createdAt (UTC millis) to ISO 8601 UTC string.
     */
    private fun formatCreatedAt(utcMillis: Long): String {
        if (utcMillis == 0L) return ""
        return formatUtcMillisToIso8601(utcMillis)
    }

    /** Format UTC millis to ISO 8601 string like "2026-03-26T21:00:00+0000". */
    private fun formatUtcMillisToIso8601(utcMillis: Long): String {
        val instant = Instant.fromEpochMilliseconds(utcMillis)
        val dt = instant.toLocalDateTime(TimeZone.UTC)
        return buildString {
            append(dt.year.toString().padStart(4, '0'))
            append('-')
            append(dt.monthNumber.toString().padStart(2, '0'))
            append('-')
            append(dt.dayOfMonth.toString().padStart(2, '0'))
            append('T')
            append(dt.hour.toString().padStart(2, '0'))
            append(':')
            append(dt.minute.toString().padStart(2, '0'))
            append(':')
            append(dt.second.toString().padStart(2, '0'))
            append("+0000")
        }
    }

    /** Reverse of CsvParser.parsePriority: HIGH->5, MEDIUM->3, LOW->1, NONE->0. */
    private fun formatPriority(priority: TaskPriority): String = when (priority) {
        TaskPriority.HIGH -> "5"
        TaskPriority.MEDIUM -> "3"
        TaskPriority.LOW -> "1"
        TaskPriority.NONE -> "0"
    }

    private fun formatReminders(
        task: Task,
        legacyMinutes: (Task) -> Int?,
        omissions: MutableSet<CsvReminderOmission>,
    ): String {
        val offsets = linkedSetOf<Int>()
        fun addExplicit(values: String, duration: Boolean) {
            for (token in values.split(',')) {
                if (token.isBlank()) continue
                val minutes = token.trim().toIntOrNull()
                when {
                    minutes != null && minutes >= 0 -> offsets.add(minutes)
                    duration && minutes == -1 -> omissions.add(CsvReminderOmission.END_RELATIVE)
                    else -> omissions.add(CsvReminderOmission.UNREPRESENTABLE_OFFSET)
                }
            }
        }
        if (task.dateReminders.isNotBlank() || task.durationReminders.isNotBlank()) {
            addExplicit(task.dateReminders, duration = false)
            addExplicit(task.durationReminders, duration = true)
        } else if (task.notifyBeforeValue > 0 && task.notifyBeforeUnit != NotifyBeforeUnit.NONE) {
            if (task.recurrenceType != RecurrenceType.NONE) {
                omissions.add(CsvReminderOmission.RECURRING_CIVIL)
            } else {
                val minutes = legacyMinutes(task)
                if (minutes != null) offsets.add(minutes)
                else omissions.add(CsvReminderOmission.UNREPRESENTABLE_OFFSET)
            }
        }
        return offsets.joinToString("\n") { minutes ->
            when {
                minutes == 0 -> "-PT0S"
                minutes % 60 == 0 -> "-PT${minutes / 60}H"
                minutes >= 60 -> "-PT${minutes / 60}H${minutes % 60}M"
                else -> "-PT${minutes}M"
            }
        }
    }

    /** Format RecurrenceType to RRULE string. */
    private fun formatRecurrence(type: RecurrenceType): String = when (type) {
        RecurrenceType.NONE -> ""
        RecurrenceType.DAILY -> "RRULE:FREQ=DAILY"
        RecurrenceType.WEEKLY -> "RRULE:FREQ=WEEKLY"
        RecurrenceType.MONTHLY -> "RRULE:FREQ=MONTHLY"
        RecurrenceType.YEARLY -> "RRULE:FREQ=YEARLY"
        RecurrenceType.EVERY_WEEKDAY -> "RRULE:FREQ=DAILY;BYDAY=MO,TU,WE,TH,FR"
    }
}
