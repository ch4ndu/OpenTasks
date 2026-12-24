package com.udnahc.opentasks.data.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import androidx.room.Upsert
import androidx.room.Transaction
import com.udnahc.opentasks.data.model.Attachment
import com.udnahc.opentasks.data.model.AttachmentFileCleanup
import com.udnahc.opentasks.data.model.AttachmentSyncState
import com.udnahc.opentasks.data.model.TaskImageSummaryRow
import kotlinx.coroutines.flow.Flow

@Dao
interface AttachmentDao {

    @Insert
    suspend fun insert(attachment: Attachment): Long

    @Update
    suspend fun update(attachment: Attachment)

    @Delete
    suspend fun delete(attachment: Attachment)

    @Upsert
    suspend fun upsert(attachment: Attachment)

    @Upsert
    suspend fun upsertAttachmentFileCleanup(entries: List<AttachmentFileCleanup>)

    @Query("SELECT path FROM attachment_file_cleanup ORDER BY path ASC")
    suspend fun getAttachmentFileCleanupPaths(): List<String>

    @Query(
        """
        SELECT EXISTS(
            SELECT 1 FROM attachments
            WHERE localPath = :path OR thumbnailPath = :path
        )
        """
    )
    suspend fun isAttachmentFilePathReferenced(path: String): Boolean

    @Query(
        """
        SELECT EXISTS(SELECT 1 FROM sync_conflict_files WHERE path = :path)
            OR EXISTS(SELECT 1 FROM attachments
                      WHERE isDeleted = 0 AND (localPath = :path OR thumbnailPath = :path))
        """
    )
    suspend fun isAttachmentFilePathProtected(path: String): Boolean

    @Query(
        """
        SELECT EXISTS(
            SELECT 1 FROM attachments a
            JOIN tasks t ON t.id = a.ownerId
            JOIN record_sync_state s ON s.collection = 'tasks' AND s.id = t.id
            WHERE a.ownerType = 'task' AND a.isDeleted = 1 AND t.isDeleted = 1
            AND (a.localPath = :path OR a.thumbnailPath = :path)
            AND (s.original IS NOT NULL OR s.pendingOperationId IS NOT NULL OR s.uncertainOperationId IS NOT NULL)
        )
        """
    )
    suspend fun isPendingTaskDeletionPath(path: String): Boolean

    @Query("DELETE FROM attachment_file_cleanup WHERE path = :path")
    suspend fun deleteAttachmentFileCleanupPath(path: String): Int

    @Query("DELETE FROM attachment_file_cleanup")
    suspend fun deleteAllAttachmentFileCleanup()

    @Query(
        """
        SELECT * FROM attachments
        WHERE ownerType = :ownerType AND ownerId = :ownerId AND kind = :kind AND isDeleted = 0
        ORDER BY sortOrder ASC, createdAt ASC
        """
    )
    fun observeForOwner(ownerType: String, ownerId: String, kind: String): Flow<List<Attachment>>

    @Query(
        """
        SELECT * FROM attachments
        WHERE ownerType = 'task' AND kind = 'image' AND isDeleted = 0
        ORDER BY ownerId ASC, sortOrder ASC, createdAt ASC
        """
    )
    fun observeActiveTaskImagesOrdered(): Flow<List<Attachment>>

    @Query(
        """
        SELECT ownerId, thumbnailPath, syncState FROM attachments
        WHERE ownerType = 'task' AND kind = 'image' AND isDeleted = 0
        ORDER BY ownerId ASC, sortOrder ASC, createdAt ASC
        """
    )
    fun observeTaskImageSummaryRows(): Flow<List<TaskImageSummaryRow>>

    @Query("SELECT COALESCE(MAX(sortOrder), -1) FROM attachments WHERE ownerType = :ownerType AND ownerId = :ownerId AND kind = :kind")
    suspend fun maxSortOrder(ownerType: String, ownerId: String, kind: String): Int

    @Query("SELECT EXISTS(SELECT 1 FROM tasks WHERE id = :taskId AND isDeleted = 0)")
    suspend fun hasActiveTask(taskId: String): Boolean

    @Query("SELECT * FROM attachments WHERE id = :id")
    suspend fun findByIdAnyState(id: String): Attachment?

    /** Includes tombstones so a task graph cannot discard an already-remote child relation. */
    @Query("SELECT * FROM attachments WHERE ownerType = :ownerType AND ownerId = :ownerId")
    suspend fun getForOwnerAnyState(ownerType: String, ownerId: String): List<Attachment>

    @Query("SELECT * FROM attachments WHERE isSynced = 0")
    suspend fun getUnsynced(): List<Attachment>

    @Query(
        """
        SELECT EXISTS(SELECT 1 FROM attachments a JOIN record_sync_state s
            ON s.collection = 'attachments' AND s.id = a.id
            WHERE a.ownerType = 'task' AND a.ownerId = :taskId
              AND (s.acknowledgedRevision > 0 OR s.uploadVersion IS NOT NULL OR s.uncertainOperationId IS NOT NULL))
        """
    )
    suspend fun hasRemoteIdentityForTask(taskId: String): Boolean

    @Query("SELECT * FROM attachments")
    suspend fun getAllOnce(): List<Attachment>

    @Query("UPDATE attachments SET isSynced = 1, syncState = 'SYNCED', lastSyncError = NULL WHERE id = :id AND updatedAt = :updatedAt AND isDeleted = :isDeleted")
    suspend fun markSyncedIfUnchanged(id: String, updatedAt: Long, isDeleted: Boolean): Int

    @Query("UPDATE attachments SET syncState = :syncState, lastSyncError = :error, isSynced = 0 WHERE id = :id")
    suspend fun markSyncFailed(id: String, syncState: String, error: String?)

    @Query("UPDATE attachments SET remoteFileName = :remoteFileName WHERE id = :id")
    suspend fun updateRemoteFileName(id: String, remoteFileName: String?)

    @Query("UPDATE attachments SET isSynced = 0, syncState = 'LOCAL_ONLY', lastSyncError = NULL WHERE id = :id")
    suspend fun markUnsynced(id: String)

    @Query("UPDATE attachments SET isDeleted = 1, isSynced = 0, syncState = 'LOCAL_ONLY', lastSyncError = NULL, updatedAt = :updatedAt WHERE ownerType = :ownerType AND ownerId = :ownerId AND isDeleted = 0")
    suspend fun tombstoneActiveForOwner(ownerType: String, ownerId: String, updatedAt: Long)

    @Query("SELECT * FROM attachments WHERE isDeleted = 1 AND (localPath != '' OR thumbnailPath != '')")
    suspend fun getTombstonesWithRetainedFilePaths(): List<Attachment>

    @Query(
        """
        UPDATE attachments
        SET localPath = '', thumbnailPath = ''
        WHERE id = :id
            AND isDeleted = 1
            AND updatedAt = :updatedAt
            AND localPath = :expectedLocalPath
            AND thumbnailPath = :expectedThumbnailPath
        """
    )
    suspend fun clearTombstoneFilePathsIfUnchanged(
        id: String,
        updatedAt: Long,
        expectedLocalPath: String,
        expectedThumbnailPath: String,
    ): Int

    @Query("DELETE FROM attachments")
    suspend fun deleteAll()
}
