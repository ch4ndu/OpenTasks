package com.udnahc.opentasks.domain.action.task

import com.udnahc.opentasks.data.model.TaskFormData
import com.udnahc.opentasks.data.model.TaskPriority
import com.udnahc.opentasks.data.model.TaskStatus

enum class FormCompletionScope { OCCURRENCE, SERIES }

sealed interface TaskWriteIntent {
    data class FormUpdate(val formData: TaskFormData) : TaskWriteIntent
    data class ApplyFormAndComplete(
        val formData: TaskFormData,
        val expectedOccurrence: Long,
        val scope: FormCompletionScope,
    ) : TaskWriteIntent
    data class SetStatus(val status: TaskStatus) : TaskWriteIntent
    data class SetCategory(val categoryId: String) : TaskWriteIntent
    data class SetPriority(val priority: TaskPriority) : TaskWriteIntent
    data class SetStarred(val starred: Boolean) : TaskWriteIntent
    data class SetShortlisted(val shortlisted: Boolean) : TaskWriteIntent
    data object Reopen : TaskWriteIntent
    data class CompleteOccurrence(val expectedOccurrence: Long) : TaskWriteIntent
    data class CompleteSeries(val expectedOccurrence: Long? = null) : TaskWriteIntent
    data class NotificationMarkDone(
        val expectedOccurrence: Long? = null,
        val expectedOccurrenceUtc: Long? = null,
    ) : TaskWriteIntent
    data object Delete : TaskWriteIntent
}
