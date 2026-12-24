package com.udnahc.opentasks.data.repository

import com.udnahc.opentasks.data.extensions.computeNextDeadlineLocal
import com.udnahc.opentasks.data.extensions.utcToLocal
import com.udnahc.opentasks.data.model.CalendarTaskRecord
import com.udnahc.opentasks.data.model.CalendarTaskSpan
import com.udnahc.opentasks.data.model.LinkedTaskRow
import com.udnahc.opentasks.data.model.NoteTaskLink
import com.udnahc.opentasks.data.model.ShortlistTaskRow
import com.udnahc.opentasks.data.model.TaskListFilter
import com.udnahc.opentasks.data.model.TaskListRow
import com.udnahc.opentasks.data.model.TaskOverviewRow
import com.udnahc.opentasks.data.model.TaskPriority
import com.udnahc.opentasks.data.model.TaskCompletion
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.TaskEditorSnapshot
import com.udnahc.opentasks.data.model.TaskFormData
import com.udnahc.opentasks.data.model.TaskStatus
import com.udnahc.opentasks.domain.action.task.isTaskOccurrence
import kotlinx.coroutines.flow.Flow
import kotlinx.datetime.LocalDate

/** Exact source instants supplied by an importer. Omitted fields retain their normalized defaults. */
data class ImportedTaskTimes(
    val deadlineUtc: Long?,
    val endDeadlineUtc: Long?,
    val completedAtUtc: Long? = null,
    val createdAtUtc: Long? = null,
)

interface TaskRepository {
    fun getAllTasks(): Flow<List<Task>>
    fun observeTaskOverviewRows(): Flow<List<TaskOverviewRow>>
    fun observeTaskListRows(includeContent: Boolean, includeSyncState: Boolean = false): Flow<List<TaskListRow>>
    fun observeShortlistRows(): Flow<List<ShortlistTaskRow>>
    /** Date filters return candidates. Apply exact local membership for the same day after conversion. */
    fun observeFilterCandidates(filter: TaskListFilter, today: LocalDate, includeContent: Boolean): Flow<List<TaskListRow>>
    fun observeQuadrantRows(priority: TaskPriority, includeContent: Boolean): Flow<List<TaskListRow>>
    fun observeCalendarTasks(): Flow<List<CalendarTaskRecord>>
    fun observeCalendarSpans(): Flow<List<CalendarTaskSpan>>
    fun observeActiveTaskIds(): Flow<Set<String>>
    fun observeNoteTaskLinks(): Flow<List<NoteTaskLink>>
    fun observeLinkedTasks(noteId: String): Flow<List<LinkedTaskRow>>
    suspend fun getTaskById(id: String): Task?
    fun observeTaskById(id: String): Flow<Task?>
    fun observeTaskForEditor(id: String): Flow<TaskEditorSnapshot?>
    suspend fun getTaskByExternalId(externalId: String): Task?
    suspend fun insert(task: Task): CommittedMutation<Long>

    suspend fun insertImported(task: Task, times: ImportedTaskTimes, tagId: String?): CommittedMutation<Long>

    /** Transform the current active row in civil time inside the Room writer transaction. */
    suspend fun mutateExisting(
        id: String,
        completion: ((Task, Task) -> TaskCompletion?)? = null,
        transform: (Task) -> Task?,
    ): CommittedMutation<TaskMutationResult>

    suspend fun mutateNotificationOccurrence(
        id: String,
        expectedOccurrenceUtc: Long?,
        completion: ((Task, Task) -> TaskCompletion?)?,
        transform: (Task) -> Task?,
    ): CommittedMutation<TaskMutationResult> = mutateExisting(id, completion) { task ->
        if (expectedOccurrenceUtc == null || task.status == TaskStatus.DONE ||
            isTaskOccurrence(task, utcToLocal(expectedOccurrenceUtc), ::computeNextDeadlineLocal)
        ) transform(task) else null
    }

    suspend fun mutateFromEditor(
        id: String,
        form: TaskFormData?,
        completion: ((Task, Task) -> TaskCompletion?)?,
        transform: (Task) -> Task?,
    ): CommittedMutation<TaskMutationResult> = mutateExisting(id, completion, transform)

    /**
     * Deletes one task and its child relations at the single Room writer boundary.
     * Paths are returned only after the transaction commits, for best-effort file cleanup.
     */
    suspend fun deleteGraph(id: String): CommittedMutation<TaskGraphDeletionResult>
    suspend fun getTasksWithDeadlines(): List<Task>

    /** Returns every task row with raw UTC timestamps for reminder reconciliation. */
    suspend fun getAllTasksForReminderReconciliationUtc(): List<Task>

    /** Returns task with raw UTC timestamps for notification scheduling. */
    suspend fun getTaskByIdUtc(id: String): Task?

    /** Returns all non-deleted tasks with local timestamps as a one-shot list. */
    suspend fun getAllTasksOnce(): List<Task>

    /** Returns all non-deleted tasks with raw UTC timestamps (for export generators). */
    suspend fun getAllTasksOnceUtc(): List<Task>
}

sealed interface TaskMutationResult {
    data object Missing : TaskMutationResult
    data object DraftRetained : TaskMutationResult
    data class Existing(
        val previous: Task,
        val next: Task?,
        val committedSnapshot: TaskEditorSnapshot? = null,
    ) : TaskMutationResult
}

sealed interface TaskGraphDeletionResult {
    data object Missing : TaskGraphDeletionResult
    data class Deleted(
        val task: Task,
        val neverUploadedFilePaths: List<TaskAttachmentFilePaths>,
    ) : TaskGraphDeletionResult
}

data class TaskAttachmentFilePaths(
    val localPath: String,
    val thumbnailPath: String,
)
