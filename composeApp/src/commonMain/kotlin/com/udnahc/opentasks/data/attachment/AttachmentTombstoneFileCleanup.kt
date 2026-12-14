package com.udnahc.opentasks.data.attachment

import com.udnahc.opentasks.data.dao.AttachmentDao
import com.udnahc.opentasks.data.model.Attachment
import com.udnahc.opentasks.data.sync.TaskEditorHold
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.cancellation.CancellationException

class AttachmentTombstoneFileCleanup(
    private val dao: AttachmentDao,
    private val fileStorage: AttachmentFileStorage,
    private val leaseRecorder: AttachmentFileLeaseRecorder = AttachmentFileLeaseRecorder(dao),
) {
    suspend fun retryAllRetainingRows() {
        val tombstones = try {
            dao.getTombstonesWithRetainedFilePaths()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            emptyList()
        }
        for (tombstone in tombstones) {
            currentCoroutineContext().ensureActive()
            retryRetainingRow(tombstone)
        }
        retryRecordedFileCleanup()
    }

    suspend fun retryRecordedFileCleanup() {
        val paths = try {
            leaseRecorder.listedPaths()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            return
        }
        retryLeasedPaths(paths)
    }

    suspend fun retryLeasedPaths(paths: Iterable<String>) {
        for (path in paths.filter(String::isNotBlank).distinct()) {
            currentCoroutineContext().ensureActive()
            cleanupLeasedPath(path)
        }
    }

    suspend fun retryRetainingRow(tombstone: Attachment) {
        if (!tombstone.isDeleted) return
        try {
            if (dao.findByIdAnyState(tombstone.id) != tombstone) return
            // A draft or a fresh attachment takes ownership without moving the underlying bytes.
            for (path in listOf(tombstone.localPath, tombstone.thumbnailPath).filter(String::isNotBlank).distinct()) {
                // Until the editor exits or the deletion settles, the tombstone itself owns the retry.
                if (TaskEditorHold.protects(dao, path) || dao.isPendingTaskDeletionPath(path)) return
                if (!dao.isAttachmentFilePathProtected(path) && !deleteThenProveAbsent(path)) return
            }
            currentCoroutineContext().ensureActive()
            dao.clearTombstoneFilePathsIfUnchanged(
                id = tombstone.id,
                updatedAt = tombstone.updatedAt,
                expectedLocalPath = tombstone.localPath,
                expectedThumbnailPath = tombstone.thumbnailPath,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // Keep the paths for the next retry.
        }
    }

    private suspend fun deleteThenProveAbsent(path: String): Boolean {
        currentCoroutineContext().ensureActive()
        if (path.isBlank()) return true
        try {
            fileStorage.delete(path)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // The existence check below is the authoritative cleanup proof.
        }
        currentCoroutineContext().ensureActive()
        return try {
            !fileStorage.exists(path)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun cleanupLeasedPath(path: String) {
        if (TaskEditorHold.protects(dao, path)) return
        val isReferenced = try {
            leaseRecorder.isReferenced(path)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            return
        }
        if (!isReferenced && !deleteThenProveAbsent(path)) return
        currentCoroutineContext().ensureActive()
        try {
            leaseRecorder.release(path)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // Keeping the durable entry makes the cleanup retryable.
        }
    }
}
