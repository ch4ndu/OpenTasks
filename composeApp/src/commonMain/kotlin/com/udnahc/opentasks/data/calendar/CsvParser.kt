package com.udnahc.opentasks.data.calendar

import com.udnahc.opentasks.data.model.RecurrenceType
import com.udnahc.opentasks.data.model.TaskPriority
import kotlin.time.Instant
import org.lighthousegames.logging.logging

private val log = logging("CsvParser")

private val ISO_OFFSET_REGEX = Regex("([+-])(\\d{2})(\\d{2})$")
private val DURATION_HOUR_REGEX = Regex("(\\d+)H")
private val DURATION_MIN_REGEX = Regex("(\\d+)M")
private val DURATION_SEC_REGEX = Regex("(\\d+)S")
private val HISTORICAL_RRULE_FREQ_REGEX = Regex("FREQ=(\\w+)")

/**
 * Parsed row from a TickTick CSV export.
 */
data class CsvTask(
    val title: String,
    val content: String,
    val listName: String,
    val startDate: Long?,
    val dueDate: Long?,
    val isAllDay: Boolean,
    val priority: TaskPriority,
    val isCompleted: Boolean,
    val completedAt: Long?,
    val durationReminders: String,
    val recurrenceType: RecurrenceType,
    val createdAt: Long,
    // Import identity retains the parser's historical FREQ interpretation; task behavior may be richer.
    val identityRecurrenceType: RecurrenceType = recurrenceType,
    val identityDurationReminders: String = durationReminders,
)

/**
 * Parses TickTick CSV exports into [CsvTask] objects.
 *
 * Expected format:
 * - Header comment lines: "Date: …", "Version: …", "Status: …" (multi-line)
 * - Column header row
 * - Data rows with quoted fields (may contain embedded newlines and commas)
 */
object CsvParser {

    fun parse(csvContent: String): List<CsvTask> {
        val lines = csvContent.replace("\r\n", "\n").replace("\r", "\n")

        // Parse all rows respecting quoted fields with embedded newlines
        val rows = parseRows(lines)

        // Find column header row and determine indices
        val headerIndex = rows.indexOfFirst { row ->
            val normalized = row.map(::normalizeHeader)
            "TITLE" in normalized && "DUE DATE" in normalized
        }
        if (headerIndex < 0) return emptyList()

        val header = rows[headerIndex]
        val colMap = header.withIndex().associate { (i, name) -> normalizeHeader(name) to i }

        val tasks = mutableListOf<CsvTask>()
        for (i in (headerIndex + 1) until rows.size) {
            val row = rows[i]
            if (row.size < header.size) continue
            parseCsvTask(row, colMap)?.let { tasks.add(it) }
        }
        return tasks
    }

    private fun parseCsvTask(
        fields: List<String>,
        col: Map<String, Int>
    ): CsvTask? {
        val title = fields.getOrNull(col["TITLE"] ?: -1)?.trim() ?: return null
        if (title.isBlank()) return null

        val content = fields.getOrNull(col["CONTENT"] ?: -1)?.trim() ?: ""
        val listName = fields.getOrNull(col["LIST NAME"] ?: -1)?.trim() ?: "Inbox"
        val startDateStr = fields.getOrNull(col["START DATE"] ?: -1)?.trim() ?: ""
        val dueDateStr = fields.getOrNull(col["DUE DATE"] ?: -1)?.trim() ?: ""
        val isAllDayStr = fields.getOrNull(col["IS ALL DAY"] ?: -1)?.trim() ?: "false"
        val priorityStr = fields.getOrNull(col["PRIORITY"] ?: -1)?.trim() ?: "0"
        val statusStr = fields.getOrNull(col["STATUS"] ?: -1)?.trim() ?: "0"
        val reminderStr = fields.getOrNull(col["REMINDER"] ?: -1)?.trim() ?: ""
        val repeatStr = fields.getOrNull(col["REPEAT"] ?: -1)?.trim() ?: ""
        val createdStr = fields.getOrNull(col["CREATED TIME"] ?: -1)?.trim() ?: ""
        val completedStr = fields.getOrNull(col["COMPLETED TIME"] ?: -1)?.trim() ?: ""

        val recurrenceType = parseRecurrence(repeatStr)
        val reminders = reminderStr.lineSequence().mapNotNull { line ->
            val token = line.trim()
            if (token == "-PT-1M") -1 else parseDurationToMinutes(token)
        }.toList()
        // Only the old writer's malformed at-end token yields -1. The entry parser read it as 1.
        val historicalReminders = reminders.joinToString(",") { if (it == -1) "1" else it.toString() }
        return CsvTask(
            title = title,
            content = content,
            listName = listName.ifBlank { "Inbox" },
            startDate = parseIso8601(startDateStr),
            dueDate = parseIso8601(dueDateStr),
            isAllDay = isAllDayStr.equals("true", ignoreCase = true),
            priority = parsePriority(priorityStr),
            isCompleted = statusStr == "1" || statusStr == "2",
            completedAt = parseIso8601(completedStr),
            durationReminders = reminders.joinToString(","),
            identityDurationReminders = historicalReminders,
            recurrenceType = recurrenceType,
            createdAt = parseIso8601(createdStr) ?: Instant.DISTANT_PAST.toEpochMilliseconds(),
            identityRecurrenceType = parseHistoricalRecurrence(repeatStr),
        )
    }

    private fun normalizeHeader(value: String): String = value.trim().uppercase()

    // ── CSV row parsing (handles quoted fields with embedded newlines/commas) ──

    private fun parseRows(content: String): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        val currentField = StringBuilder()
        val currentRow = mutableListOf<String>()
        var inQuotes = false
        var i = 0

        while (i < content.length) {
            val c = content[i]
            when {
                inQuotes -> {
                    if (c == '"') {
                        if (i + 1 < content.length && content[i + 1] == '"') {
                            currentField.append('"')
                            i++ // skip escaped quote
                        } else {
                            inQuotes = false
                        }
                    } else {
                        currentField.append(c)
                    }
                }

                c == '"' -> inQuotes = true
                c == ',' -> {
                    currentRow.add(currentField.toString())
                    currentField.clear()
                }

                c == '\n' -> {
                    currentRow.add(currentField.toString())
                    currentField.clear()
                    if (currentRow.any { it.isNotBlank() }) {
                        rows.add(currentRow.toList())
                    }
                    currentRow.clear()
                }

                else -> currentField.append(c)
            }
            i++
        }
        // Last row
        if (currentField.isNotEmpty() || currentRow.isNotEmpty()) {
            currentRow.add(currentField.toString())
            if (currentRow.any { it.isNotBlank() }) {
                rows.add(currentRow.toList())
            }
        }
        return rows
    }

    // ── Field parsers ──

    /** Parse ISO 8601 datetime like "2026-03-26T21:00:00+0000" to UTC millis. */
    private fun parseIso8601(value: String): Long? {
        if (value.isBlank()) return null
        return try {
            // Normalize offset: +0000 → +00:00
            val normalized = value.replace(ISO_OFFSET_REGEX, "$1$2:$3")
            Instant.parse(normalized).toEpochMilliseconds()
        } catch (e: Exception) {
            log.w { "Failed to parse imported date" }
            null
        }
    }

    /** TickTick priority: 0→NONE, 1→LOW, 3→MEDIUM, 5→HIGH */
    private fun parsePriority(value: String): TaskPriority = when (value) {
        "5" -> TaskPriority.HIGH
        "3" -> TaskPriority.MEDIUM
        "1" -> TaskPriority.LOW
        else -> TaskPriority.NONE
    }

    private fun parseDurationToMinutes(duration: String): Int? {
        if (duration.isBlank()) return null
        // Format: -PT30M, -PT0S, -PT1H, -PT1H30M, etc.
        val cleaned = duration.removePrefix("-").removePrefix("PT").removePrefix("P")
        if (cleaned.isBlank()) return null

        var minutes = 0
        val hourMatch = DURATION_HOUR_REGEX.find(cleaned)
        val minMatch = DURATION_MIN_REGEX.find(cleaned)
        val secMatch = DURATION_SEC_REGEX.find(cleaned)

        if (hourMatch == null && minMatch == null && secMatch == null) return null

        val hours = if (hourMatch == null) {
            0L
        } else {
            hourMatch.groupValues[1].toLongOrNull() ?: return null
        }
        val minuteValue = if (minMatch == null) {
            0L
        } else {
            minMatch.groupValues[1].toLongOrNull() ?: return null
        }
        if (hours > Int.MAX_VALUE.toLong() / 60L) return null
        val hourMinutes = hours * 60L
        if (minuteValue > Int.MAX_VALUE.toLong() - hourMinutes) return null
        minutes = (hourMinutes + minuteValue).toInt()
        if (secMatch != null && hourMatch == null && minMatch == null) minutes = 0 // PT0S = 0 min

        return minutes
    }

    /** Keep the original case-sensitive FREQ match for canonical identity bytes and duplicate ordinals. */
    private fun parseHistoricalRecurrence(value: String): RecurrenceType {
        val freq = HISTORICAL_RRULE_FREQ_REGEX.find(value)?.groupValues?.get(1)?.uppercase()
        return when (freq) {
            "DAILY" -> RecurrenceType.DAILY
            "WEEKLY" -> RecurrenceType.WEEKLY
            "MONTHLY" -> RecurrenceType.MONTHLY
            "YEARLY" -> RecurrenceType.YEARLY
            else -> RecurrenceType.NONE
        }
    }

    /** Preserve the weekday rule emitted by our exporter without interpreting other BYDAY rules. */
    private fun parseRecurrence(value: String): RecurrenceType {
        if (value.isBlank()) return RecurrenceType.NONE
        val parts = value.trim().uppercase().removePrefix("RRULE:").split(';')
            .mapNotNull { part ->
                val key = part.substringBefore('=', "").trim()
                key.takeIf { it.isNotEmpty() }?.let { it to part.substringAfter('=').trim() }
            }.toMap()
        val freq = parts["FREQ"]
        if (freq == "DAILY" && parts.keys == setOf("FREQ", "BYDAY") &&
            parts["BYDAY"]?.split(',')?.toSet() == setOf("MO", "TU", "WE", "TH", "FR")) {
            return RecurrenceType.EVERY_WEEKDAY
        }
        return when (freq) {
            "DAILY" -> RecurrenceType.DAILY
            "WEEKLY" -> RecurrenceType.WEEKLY
            "MONTHLY" -> RecurrenceType.MONTHLY
            "YEARLY" -> RecurrenceType.YEARLY
            else -> RecurrenceType.NONE
        }
    }
}
