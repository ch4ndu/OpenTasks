package com.udnahc.opentasks.data.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Upsert
import com.udnahc.opentasks.data.model.TaskCompletion
import kotlinx.coroutines.flow.Flow

@Dao
interface TaskCompletionDao {

    @Insert
    suspend fun insert(taskCompletion: TaskCompletion)

    @Delete
    suspend fun delete(taskCompletion: TaskCompletion)

    @Query("SELECT * FROM task_completions WHERE isDeleted = 0 ORDER BY completedAt DESC, id ASC")
    fun getAllTaskCompletions(): Flow<List<TaskCompletion>>

    /** Unfiltered lookup including soft-deleted rows. For sync use only. */
    @Query("SELECT * FROM task_completions WHERE id = :id")
    suspend fun findTaskCompletionByIdAnyState(id: String): TaskCompletion?

    @Query("SELECT * FROM task_completions WHERE isSynced = 0")
    suspend fun getUnsynced(): List<TaskCompletion>

    @Query("DELETE FROM task_completions WHERE id = :id AND taskId = :taskId AND isSynced = 0")
    suspend fun removeProvisional(id: String, taskId: String): Int

    @Query("UPDATE task_completions SET isSynced = 1 WHERE id = :id AND updatedAt = :updatedAt AND isDeleted = :isDeleted")
    suspend fun markSyncedIfUnchanged(
        id: String,
        updatedAt: Long,
        isDeleted: Boolean
    ): Int

    @Query("UPDATE task_completions SET isSynced = 0 WHERE id = :id")
    suspend fun markUnsynced(id: String)

    @Upsert
    suspend fun upsert(taskCompletion: TaskCompletion)


    @Query("SELECT * FROM task_completions")
    suspend fun getAllTaskCompletionsOnce(): List<TaskCompletion>

    @Query("DELETE FROM task_completions")
    suspend fun deleteAll()
}
