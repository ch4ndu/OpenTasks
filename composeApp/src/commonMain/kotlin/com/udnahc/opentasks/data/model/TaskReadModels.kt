package com.udnahc.opentasks.data.model

data class TaskOverviewRow(
    val categoryId: String,
    val status: TaskStatus,
    val deadline: Long?,
    val priority: TaskPriority,
    val isStarred: Boolean,
    val isShortlisted: Boolean,
)

data class ShortlistTaskRow(
    val id: String,
    val title: String,
    val categoryId: String,
    val status: TaskStatus,
    val deadline: Long?,
    val recurrenceType: RecurrenceType,
    val priority: TaskPriority,
    val isShortlisted: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
) {
    fun toDisplayTask() = Task(
        id = id, title = title, content = "", categoryId = categoryId, status = status,
        deadline = deadline, recurrenceType = recurrenceType, priority = priority,
        isShortlisted = isShortlisted, createdAt = createdAt, updatedAt = updatedAt,
    )
}

/** Only preview-bearing lists request content. Matrix callbacks also track sync acknowledgements. */
data class TaskListRow(
    val id: String,
    val title: String,
    val content: String,
    val priority: TaskPriority,
    val deadline: Long?,
    val recurrenceType: RecurrenceType,
    val status: TaskStatus,
    val completedAt: Long?,
    val isStarred: Boolean,
    val isShortlisted: Boolean,
    val categoryId: String,
    val createdAt: Long,
    val updatedAt: Long,
    val pbId: String?,
    val isSynced: Boolean,
) {
    /** For display and ID/occurrence callbacks only. Editors and writers must reload the full task. */
    fun toDisplayTask() = Task(
        id = id, title = title, content = content, priority = priority, deadline = deadline,
        recurrenceType = recurrenceType, status = status, completedAt = completedAt,
        isStarred = isStarred, isShortlisted = isShortlisted, categoryId = categoryId,
        createdAt = createdAt, updatedAt = updatedAt, pbId = pbId, isSynced = isSynced,
    )
}

data class CalendarTaskRecord(
    val id: String,
    val title: String,
    val priority: TaskPriority,
    val deadline: Long,
    val endDeadline: Long?,
    val isAllDay: Boolean,
    val notifyBeforeValue: Int,
    val recurrenceType: RecurrenceType,
    val status: TaskStatus,
    val categoryId: String,
    val updatedAt: Long,
    val pbId: String?,
    val isSynced: Boolean,
) {
    /** Keep the original occurrence even when the visible segment starts on another day. */
    fun toDisplayTask() = Task(
        id = id, title = title, content = "", priority = priority, deadline = deadline,
        endDeadline = endDeadline, isAllDay = isAllDay, notifyBeforeValue = notifyBeforeValue,
        recurrenceType = recurrenceType, status = status, categoryId = categoryId,
        updatedAt = updatedAt, pbId = pbId, isSynced = isSynced,
    )
}

data class CalendarTaskSpan(val deadline: Long, val endDeadline: Long?)

data class NoteTaskLink(val sourceNoteId: String, val taskCount: Int, val hasUnfinished: Boolean)

data class LinkedTaskRow(
    val id: String,
    val sourceNoteId: String,
    val title: String,
    val categoryId: String,
    val status: TaskStatus,
    val recurrenceType: RecurrenceType,
    val deadline: Long?,
    val updatedAt: Long,
) {
    fun toDisplayTask() = Task(
        id = id, sourceNoteId = sourceNoteId, title = title, content = "", categoryId = categoryId,
        status = status, recurrenceType = recurrenceType, deadline = deadline, updatedAt = updatedAt,
    )
}
