package com.udnahc.opentasks.data.sync.records

import com.udnahc.opentasks.data.auth.firebaseSegment
import com.udnahc.opentasks.data.model.NotifyBeforeUnit
import com.udnahc.opentasks.data.model.RecurrenceType
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.TaskPriority
import com.udnahc.opentasks.data.model.TaskStatus
import com.udnahc.opentasks.data.sync.SubtaskArrayStringSerializer
import com.udnahc.opentasks.data.sync.SyncRecord
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

@Serializable
internal data class TaskRecord(
    override val id: String,
    val title: String,
    val content: String,
    @Serializable(with = SubtaskArrayStringSerializer::class) val subtasks: String,
    val priority: TaskPriority,
    val deadline: Long?,
    val endDeadline: Long?,
    val notifyBeforeValue: Int,
    val notifyBeforeUnit: NotifyBeforeUnit,
    val recurrenceType: RecurrenceType,
    val recurrenceInterval: Int,
    val recurrenceAnchorDay: Int?,
    val status: TaskStatus,
    val completedAt: Long?,
    val isStarred: Boolean,
    val isShortlisted: Boolean,
    val section: String?,
    val isUrgent: Boolean,
    val isImportant: Boolean,
    val categoryId: String,
    val isAllDay: Boolean,
    val sourceExternalId: String?,
    val sourceNoteId: String?,
    val location: String,
    val url: String,
    val organizer: String,
    val eventStatus: String,
    val attendees: String,
    val durationReminders: String,
    val dateReminders: String,
    override val isDeleted: Boolean,
    val createdAt: Long,
    override val updatedAt: Long,
    val lifecycleId: String,
    val completionId: String?,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault
    val advanceFrom: Long? = null,
) : SyncRecord {
    init {
        firebaseSegment(categoryId)
        firebaseSegment(lifecycleId)
        sourceNoteId?.let(::firebaseSegment)
        completionId?.let(::firebaseSegment)
        require(completionId == null || !isDeleted && completionId == lifecycleId)
        require(advanceFrom == null || completionId != null && status != TaskStatus.DONE &&
            recurrenceType != RecurrenceType.NONE && deadline != null && deadline > advanceFrom)
        require(title.isNotEmpty() && (endDeadline == null || deadline != null && endDeadline >= deadline))
        require(recurrenceAnchorDay == null || recurrenceAnchorDay in 1..31 && deadline != null &&
            (recurrenceType == RecurrenceType.MONTHLY || recurrenceType == RecurrenceType.YEARLY))
        require(if (status == TaskStatus.DONE) !isShortlisted else completedAt == null)
    }
}

internal fun Task.toTaskRecord(
    lifecycleId: String = id, completionId: String? = null, advanceFrom: Long? = null,
) = TaskRecord(
    id, title, content, subtasks, priority, deadline, endDeadline, notifyBeforeValue, notifyBeforeUnit,
    recurrenceType, recurrenceInterval, recurrenceAnchorDay, status, completedAt, isStarred, isShortlisted,
    section, isUrgent, isImportant, categoryId, isAllDay, sourceExternalId, sourceNoteId, location, url,
    organizer, eventStatus, attendees, durationReminders, dateReminders, isDeleted, createdAt, updatedAt,
    lifecycleId, completionId, advanceFrom,
)

internal fun TaskRecord.toTask() = Task(
    id, title, content, subtasks, priority, deadline, endDeadline, notifyBeforeValue, notifyBeforeUnit,
    recurrenceType, recurrenceInterval, recurrenceAnchorDay, status, completedAt, isStarred, isShortlisted,
    section, isUrgent, isImportant, categoryId, isAllDay, sourceExternalId, sourceNoteId, location, url,
    organizer, eventStatus, attendees, durationReminders, dateReminders,
    isSynced = true, isDeleted = isDeleted, createdAt = createdAt, updatedAt = updatedAt,
)
