package com.udnahc.opentasks.data.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import androidx.room.Upsert
import androidx.room.Transaction
import com.udnahc.opentasks.data.model.Category
import com.udnahc.opentasks.data.model.isPristineInboxPlaceholder
import com.udnahc.opentasks.data.sync.RemoteMergeResult
import kotlinx.coroutines.flow.Flow

@Dao
interface CategoryDao {

    @Insert
    suspend fun insert(category: Category): Long

    @Update
    suspend fun update(category: Category)

    @Delete
    suspend fun delete(category: Category)

    @Query("SELECT * FROM categories WHERE isDeleted = 0 ORDER BY sortOrder ASC, id ASC")
    fun getAllCategories(): Flow<List<Category>>

    @Query("SELECT * FROM categories WHERE id = :id AND isDeleted = 0")
    suspend fun getCategoryById(id: String): Category?

    /** Unfiltered lookup including soft-deleted rows. For sync use only. */
    @Query("SELECT * FROM categories WHERE id = :id")
    suspend fun findCategoryByIdAnyState(id: String): Category?

    @Query("SELECT * FROM categories WHERE name = :name AND isDeleted = 0 LIMIT 1")
    suspend fun getCategoryByName(name: String): Category?

    @Query("SELECT * FROM categories WHERE isSynced = 0")
    suspend fun unsyncedIncludingPlaceholder(): List<Category>

    @Query("SELECT EXISTS(SELECT 1 FROM tasks WHERE categoryId = :id AND isSynced = 0)")
    suspend fun hasPendingTask(id: String): Boolean

    @Transaction
    suspend fun getUnsynced(): List<Category> = unsyncedIncludingPlaceholder().filter {
        !it.isPristineInboxPlaceholder() || hasPendingTask(it.id)
    }

    @Query("UPDATE categories SET isSynced = 1 WHERE id = :id")
    suspend fun markSynced(id: String)

    @Query("UPDATE categories SET isSynced = 1 WHERE id = :id AND updatedAt = :updatedAt AND isDeleted = :isDeleted")
    suspend fun markSyncedIfUnchanged(
        id: String,
        updatedAt: Long,
        isDeleted: Boolean
    ): Int

    @Query("UPDATE categories SET isSynced = 0 WHERE id = :id")
    suspend fun markUnsynced(id: String)

    @Upsert
    suspend fun upsert(category: Category)

    @Transaction
    suspend fun mergeRemoteIfNewer(remote: Category): RemoteMergeResult {
        val local = findCategoryByIdAnyState(remote.id)
        if (local != null && !shouldApplyRemoteCategory(local, remote)) {
            return RemoteMergeResult.KeptLocal
        }
        upsert(remote)
        return RemoteMergeResult.Applied
    }

    @Query("SELECT * FROM categories")
    suspend fun getAllCategoriesOnce(): List<Category>

    @Query("DELETE FROM categories")
    suspend fun deleteAll()
}

internal fun shouldApplyRemoteCategory(local: Category, remote: Category): Boolean =
    remote.updatedAt > local.updatedAt ||
        (remote.updatedAt == local.updatedAt && local.isPristineInboxPlaceholder())
