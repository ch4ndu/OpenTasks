package com.udnahc.opentasks.data.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import androidx.room.Upsert
import com.udnahc.opentasks.data.model.CalendarTaskRecord
import com.udnahc.opentasks.data.model.CalendarTaskSpan
import com.udnahc.opentasks.data.model.LinkedTaskRow
import com.udnahc.opentasks.data.model.NoteTaskLink
import com.udnahc.opentasks.data.model.ShortlistTaskRow
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.TaskListRow
import com.udnahc.opentasks.data.model.TaskOverviewRow
import com.udnahc.opentasks.data.model.TaskPriority
import kotlinx.coroutines.flow.Flow

private const val FILTER_ROWS = """
    SELECT id, title, CASE WHEN :includeContent THEN content ELSE '' END AS content,
           priority, deadline, recurrenceType, status, completedAt, isStarred, isShortlisted,
           categoryId, createdAt, updatedAt, NULL AS pbId, 0 AS isSynced
    FROM tasks WHERE isDeleted = 0 AND
"""

// Match the reverse scan of the (isDeleted, updatedAt) index even when a filter uses another index.
private const val UPDATE_ORDER = " ORDER BY updatedAt DESC, rowid DESC"

@Dao
interface TaskDao {

    @Insert
    suspend fun insert(task: Task): Long

    @Update
    suspend fun update(task: Task)

    @Delete
    suspend fun delete(task: Task)

    @Query("SELECT * FROM tasks WHERE isDeleted = 0 ORDER BY updatedAt DESC")
    fun getAllTasks(): Flow<List<Task>>

    @Query("""
        SELECT categoryId, status, deadline, priority, isStarred, isShortlisted
        FROM tasks WHERE isDeleted = 0
    """)
    fun observeTaskOverviewRows(): Flow<List<TaskOverviewRow>>

    @Query("""
        SELECT id, title, CASE WHEN :includeContent THEN content ELSE '' END AS content,
               priority, deadline, recurrenceType, status, completedAt, isStarred, isShortlisted,
               categoryId, createdAt, updatedAt,
               CASE WHEN :includeSyncState THEN pbId END AS pbId,
               CASE WHEN :includeSyncState THEN isSynced ELSE 0 END AS isSynced
        FROM tasks WHERE isDeleted = 0 ORDER BY updatedAt DESC
    """)
    fun observeTaskListRows(includeContent: Boolean, includeSyncState: Boolean): Flow<List<TaskListRow>>

    @Query("""
        SELECT id, title, categoryId, status, deadline, recurrenceType, priority, isShortlisted,
               createdAt, updatedAt
        FROM tasks WHERE isDeleted = 0 AND status != 'DONE'
    """ + UPDATE_ORDER)
    fun observeShortlistRows(): Flow<List<ShortlistTaskRow>>

    @Query(FILTER_ROWS + "categoryId = :categoryId" + UPDATE_ORDER)
    fun observeCategoryRows(categoryId: String, includeContent: Boolean): Flow<List<TaskListRow>>

    @Query(FILTER_ROWS + "isStarred != 0" + UPDATE_ORDER)
    fun observeStarredRows(includeContent: Boolean): Flow<List<TaskListRow>>

    @Query(FILTER_ROWS + "status != 'DONE' AND isShortlisted != 0" + UPDATE_ORDER)
    fun observeShortlistedListRows(includeContent: Boolean): Flow<List<TaskListRow>>

    @Query(FILTER_ROWS + "status != 'DONE' AND deadline IS NULL" + UPDATE_ORDER)
    fun observeUndatedRows(includeContent: Boolean): Flow<List<TaskListRow>>

    @Query(FILTER_ROWS + "status != 'DONE' AND priority = 'HIGH'" + UPDATE_ORDER)
    fun observeHighPriorityRows(includeContent: Boolean): Flow<List<TaskListRow>>

    @Query(FILTER_ROWS + """
        ((status != 'DONE' AND deadline < :endUtc)
         OR (status = 'DONE' AND completedAt >= :startUtc AND completedAt < :endUtc))
    """ + UPDATE_ORDER)
    fun observeTodayRows(startUtc: Long, endUtc: Long, includeContent: Boolean): Flow<List<TaskListRow>>

    @Query(FILTER_ROWS + "status != 'DONE' AND deadline < :endUtc" + UPDATE_ORDER)
    fun observeOverdueRows(endUtc: Long, includeContent: Boolean): Flow<List<TaskListRow>>

    @Query(FILTER_ROWS + "status != 'DONE' AND deadline >= :startUtc AND deadline < :endUtc" + UPDATE_ORDER)
    fun observeWeekRows(startUtc: Long, endUtc: Long, includeContent: Boolean): Flow<List<TaskListRow>>

    // Mirror Converters.toTaskPriority for unrecognized stored values.
    @Query("""
        SELECT id, title, CASE WHEN :includeContent THEN content ELSE '' END AS content,
               priority, deadline, recurrenceType, status, completedAt, isStarred, isShortlisted,
               categoryId, createdAt, updatedAt, pbId, isSynced
        FROM tasks WHERE isDeleted = 0 AND
            (priority = :priority OR (:priority = 'NONE' AND priority NOT IN ('HIGH', 'MEDIUM', 'LOW')))
    """ + UPDATE_ORDER)
    fun observeQuadrantRows(priority: TaskPriority, includeContent: Boolean): Flow<List<TaskListRow>>

    @Query("""
        SELECT id, title, priority, deadline, endDeadline, isAllDay, notifyBeforeValue,
               recurrenceType, status, categoryId, updatedAt, pbId, isSynced
        FROM tasks WHERE isDeleted = 0 AND deadline IS NOT NULL ORDER BY updatedAt DESC
    """)
    fun observeCalendarTasks(): Flow<List<CalendarTaskRecord>>

    @Query("SELECT deadline, endDeadline FROM tasks WHERE isDeleted = 0 AND deadline IS NOT NULL")
    fun observeCalendarSpans(): Flow<List<CalendarTaskSpan>>

    @Query("SELECT id FROM tasks WHERE isDeleted = 0")
    fun observeActiveTaskIds(): Flow<List<String>>

    @Query("""
        SELECT sourceNoteId, COUNT(*) AS taskCount, MAX(status != 'DONE') AS hasUnfinished
        FROM tasks WHERE isDeleted = 0 AND sourceNoteId IS NOT NULL GROUP BY sourceNoteId
    """)
    fun observeNoteTaskLinks(): Flow<List<NoteTaskLink>>

    @Query("""
        SELECT id, sourceNoteId, title, categoryId, status, recurrenceType, deadline, updatedAt
        FROM tasks WHERE isDeleted = 0 AND sourceNoteId = :noteId ORDER BY updatedAt DESC
    """)
    fun observeLinkedTasks(noteId: String): Flow<List<LinkedTaskRow>>

    @Query("SELECT id FROM tasks WHERE isDeleted = 0")
    suspend fun getActiveTaskIds(): List<String>

    @Query("SELECT * FROM tasks WHERE status != 'DONE' AND isDeleted = 0 AND deadline IS NOT NULL")
    suspend fun getTasksWithDeadlines(): List<Task>

    @Query("SELECT * FROM tasks WHERE id = :id AND isDeleted = 0")
    suspend fun getTaskById(id: String): Task?

    @Query("SELECT * FROM tasks WHERE id = :id AND isDeleted = 0")
    fun observeTaskById(id: String): Flow<Task?>

    /** Unfiltered lookup including soft-deleted rows. For sync use only. */
    @Query("SELECT * FROM tasks WHERE id = :id")
    suspend fun findTaskByIdAnyState(id: String): Task?

    @Query("SELECT * FROM tasks WHERE sourceExternalId = :externalId AND isDeleted = 0 LIMIT 1")
    suspend fun getTaskByExternalId(externalId: String): Task?

    @Query("SELECT * FROM tasks WHERE isSynced = 0")
    suspend fun getUnsynced(): List<Task>

    @Query("UPDATE tasks SET isSynced = 1 WHERE id = :id")
    suspend fun markSynced(id: String)

    @Query("UPDATE tasks SET isSynced = 1 WHERE id = :id AND updatedAt = :updatedAt AND isDeleted = :isDeleted")
    suspend fun markSyncedIfUnchanged(
        id: String,
        updatedAt: Long,
        isDeleted: Boolean
    ): Int

    @Query("UPDATE tasks SET isSynced = 0 WHERE id = :id")
    suspend fun markUnsynced(id: String)

    @Upsert
    suspend fun upsert(task: Task)


    @Query("SELECT * FROM tasks")
    suspend fun getAllTasksOnce(): List<Task>

    @Query("DELETE FROM tasks")
    suspend fun deleteAll()

    @Query("SELECT * FROM tasks WHERE isDeleted = 0 AND status != 'DONE' AND deadline IS NOT NULL AND deadline >= :startUtc AND deadline < :endUtc ORDER BY deadline ASC")
    suspend fun getTasksInDateRange(
        startUtc: Long,
        endUtc: Long
    ): List<Task>

    /** Calendar surfaces include completed tasks; task-list and reminder queries do not. */
    @Query("SELECT * FROM tasks WHERE isDeleted = 0 AND deadline IS NOT NULL AND deadline >= :startUtc AND deadline < :endUtc ORDER BY deadline ASC")
    suspend fun getTasksInDateRangeIncludingCompleted(
        startUtc: Long,
        endUtc: Long,
    ): List<Task>

    /** One-shot active-row query. Unlike widget task-list queries, it retains DONE rows. */
    @Query("SELECT * FROM tasks WHERE isDeleted = 0 ORDER BY deadline ASC, updatedAt DESC")
    suspend fun getActiveTasksOnce(): List<Task>

    /** Task-list widget query; calendar widgets deliberately use the DONE-inclusive range query. */
    @Query("SELECT * FROM tasks WHERE isDeleted = 0 AND status != 'DONE' ORDER BY deadline ASC, updatedAt DESC")
    suspend fun getIncompleteTasksOnce(): List<Task>
}

sealed interface TaskMutationStorageResult {
    data object Missing : TaskMutationStorageResult
    data object DraftRetained : TaskMutationStorageResult
    data class Existing(val previous: Task, val next: Task?) : TaskMutationStorageResult
}
