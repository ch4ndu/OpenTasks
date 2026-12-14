package com.udnahc.opentasks.data.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import com.udnahc.opentasks.data.model.RecordSyncState
import com.udnahc.opentasks.data.model.SyncCheckpoint
import com.udnahc.opentasks.data.model.SyncConflict
import com.udnahc.opentasks.data.model.SyncConflictFile
import com.udnahc.opentasks.data.model.SyncOwner
import com.udnahc.opentasks.domain.action.task.RecoveredTask
import com.udnahc.opentasks.domain.action.task.canConsume
import kotlinx.coroutines.flow.Flow

@Dao
abstract class SyncStateDao {
    @Query("SELECT * FROM record_sync_state WHERE owner = :owner AND collection = :collection AND id = :id")
    abstract suspend fun record(owner: SyncOwner, collection: String, id: String): RecordSyncState?

    @Query("SELECT * FROM record_sync_state WHERE owner = :owner AND collection = :collection ORDER BY id")
    abstract suspend fun records(owner: SyncOwner, collection: String): List<RecordSyncState>

    @Upsert
    protected abstract suspend fun storeRecord(row: RecordSyncState)

    // Compare the entire attempt, including any newer local generation or file intent.
    @Transaction
    open suspend fun replaceRecord(expected: RecordSyncState?, next: RecordSyncState): Boolean {
        if (record(next.owner, next.collection, next.id) != expected) return false
        if (expected != null && (next.generation < expected.generation ||
                next.acknowledgedRevision < expected.acknowledgedRevision)) return false
        storeRecord(next)
        return true
    }

    suspend fun acknowledge(expected: RecordSyncState, operationId: String, revision: Long, snapshot: String): Boolean {
        if (operationId != expected.pendingOperationId || revision <= expected.acknowledgedRevision) return false
        if (expected.pendingRevision != null && revision != expected.pendingRevision) return false
        if (expected.uncertainOperationId != null && (expected.uncertainOperationId != operationId ||
                expected.uncertainRevision != revision || expected.uncertainGeneration != expected.generation)) return false
        return replaceRecord(expected, expected.copy(
            acknowledgedRevision = revision, acknowledgedSnapshot = snapshot, original = null,
            pendingOperationId = null, pendingRevision = null, uncertainOperationId = null,
            uncertainRevision = null, uncertainGeneration = null,
        ))
    }

    @Query("""
        SELECT COUNT(*) FROM record_sync_state WHERE owner = :owner AND
        (original IS NOT NULL OR pendingOperationId IS NOT NULL OR uncertainOperationId IS NOT NULL
         OR uploadVersion IS NOT NULL OR downloadVersion IS NOT NULL OR cleanupVersions != '[]')
    """)
    abstract suspend fun pendingCount(owner: SyncOwner): Int

    @Query("SELECT * FROM sync_checkpoints WHERE owner = :owner AND collection = :collection")
    abstract suspend fun checkpoint(owner: SyncOwner, collection: String): SyncCheckpoint?

    @Upsert
    abstract suspend fun putCheckpoint(checkpoint: SyncCheckpoint)

    @Query("SELECT * FROM sync_conflicts WHERE owner = :owner ORDER BY taskId, generation")
    abstract fun observeConflicts(owner: SyncOwner): Flow<List<SyncConflict>>

    @Query("SELECT COUNT(*) FROM sync_conflicts WHERE owner = :owner")
    abstract suspend fun reviewCount(owner: SyncOwner): Int

    @Query("SELECT * FROM sync_conflicts WHERE owner = :owner AND taskId = :taskId ORDER BY generation")
    abstract suspend fun conflicts(owner: SyncOwner, taskId: String): List<SyncConflict>

    @Query("SELECT * FROM sync_conflicts WHERE owner = :owner AND taskId = :taskId AND generation = :generation")
    abstract suspend fun conflict(owner: SyncOwner, taskId: String, generation: Long): SyncConflict?

    // A path can be shared. Cleanup must respect every outstanding hold in this cache.
    @Query("SELECT EXISTS(SELECT 1 FROM sync_conflict_files WHERE path = :path)")
    abstract suspend fun isPathHeld(path: String): Boolean

    @Insert
    protected abstract suspend fun insertConflict(row: SyncConflict)

    @Insert
    protected abstract suspend fun insertHolds(holds: List<SyncConflictFile>)

    @Query("""
        INSERT OR IGNORE INTO attachment_file_cleanup(path)
        SELECT path FROM sync_conflict_files WHERE owner = :owner AND taskId = :taskId AND generation = :generation
        AND NOT EXISTS (SELECT 1 FROM attachments WHERE isDeleted = 0 AND (localPath = path OR thumbnailPath = path))
    """)
    protected abstract suspend fun queueHeldPaths(owner: SyncOwner, taskId: String, generation: Long)

    @Delete
    protected abstract suspend fun deleteConflict(row: SyncConflict)

    @Transaction
    open suspend fun replaceConflict(expected: SyncConflict?, next: SyncConflict): Boolean {
        if (expected != null) {
            if (expected.owner != next.owner || expected.taskId != next.taskId || expected.generation > next.generation ||
                conflict(expected.owner, expected.taskId, expected.generation) != expected) return false
        }
        val existing = conflict(next.owner, next.taskId, next.generation)
        if (existing != null && existing != expected) return false
        val review = next.review()
        if (expected != null) {
            val prior = expected.review().conflict
            if (prior.revision > review.conflict.revision) return false
            if (prior.deleted && (!review.conflict.deleted || prior.mine != review.conflict.mine ||
                    prior.tagIds != review.conflict.tagIds || prior.attachments != review.conflict.attachments)) return false
            if (prior.attachments != review.conflict.attachments) {
                queueHeldPaths(expected.owner, expected.taskId, expected.generation)
            }
            deleteConflict(expected)
        }
        insertConflict(next)
        val paths = review.conflict.attachments.flatMap { listOf(it.localPath, it.thumbnailPath) }
            .filter(String::isNotBlank).distinct()
        if (paths.isNotEmpty()) {
            insertHolds(paths.map { SyncConflictFile(next.owner, next.taskId, next.generation, it) })
        }
        return true
    }

    // Use for confirmed discard or a resolved comparison. Recovery uses consumeDraft.
    @Transaction
    open suspend fun removeConflict(expected: SyncConflict): Boolean {
        if (conflict(expected.owner, expected.taskId, expected.generation) != expected) return false
        queueHeldPaths(expected.owner, expected.taskId, expected.generation)
        deleteConflict(expected)
        return true
    }

    @Query("""
        SELECT EXISTS(SELECT 1 FROM tasks WHERE id = :savedTaskId AND isDeleted = 0)
        AND NOT EXISTS (
            SELECT 1 FROM sync_conflict_files WHERE owner = :owner AND taskId = :taskId AND generation = :generation
            AND NOT EXISTS (
                SELECT 1 FROM attachments WHERE ownerType = 'task' AND ownerId = :savedTaskId
                AND kind = 'image' AND isDeleted = 0 AND (localPath = path OR thumbnailPath = path)
            )
        )
    """)
    protected abstract suspend fun hasRecoveredFiles(
        owner: SyncOwner, taskId: String, generation: Long, savedTaskId: String,
    ): Boolean

    internal suspend fun consumeDraft(
        expected: SyncConflict, copy: RecoveredTask, savedTaskId: String?, childrenRecorded: Boolean,
    ): Boolean {
        if (expected.owner.ownerId != copy.draft.ownerId ||
            !expected.review().conflict.canConsume(copy, savedTaskId, childrenRecorded)) return false
        return consumeIfCurrent(expected, copy.task.id)
    }

    @Transaction
    protected open suspend fun consumeIfCurrent(expected: SyncConflict, savedTaskId: String): Boolean {
        if (conflict(expected.owner, expected.taskId, expected.generation) != expected ||
            !hasRecoveredFiles(expected.owner, expected.taskId, expected.generation, savedTaskId)) return false
        return removeConflict(expected)
    }

    @Query("DELETE FROM sync_conflicts")
    protected abstract suspend fun clearConflicts()

    @Query("DELETE FROM record_sync_state")
    protected abstract suspend fun clearRecords()

    @Query("DELETE FROM sync_checkpoints")
    protected abstract suspend fun clearCheckpoints()

    @Transaction
    open suspend fun clearAll() {
        clearConflicts()
        clearRecords()
        clearCheckpoints()
    }
}
