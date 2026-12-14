package com.udnahc.opentasks.data.attachment

import com.udnahc.opentasks.data.dao.AttachmentDao
import com.udnahc.opentasks.data.dao.SyncStateDao
import com.udnahc.opentasks.data.model.Attachment
import com.udnahc.opentasks.data.model.AttachmentFileCleanup
import com.udnahc.opentasks.domain.action.task.isTaskImage

class AttachmentFileLeaseRecorder(
    private val dao: AttachmentDao,
    private val syncState: SyncStateDao? = null,
) {
    suspend fun lease(paths: Iterable<String>) {
        val entries = paths
            .filter(String::isNotBlank)
            .distinct()
            .map(::AttachmentFileCleanup)
        if (entries.isNotEmpty()) dao.upsertAttachmentFileCleanup(entries)
    }

    suspend fun listedPaths(): List<String> = dao.getAttachmentFileCleanupPaths()

    suspend fun isReferenced(path: String): Boolean =
        dao.isAttachmentFilePathReferenced(path) || (syncState?.isPathHeld(path) ?: dao.isAttachmentFilePathProtected(path))

    // Call in the recovery writer transaction, after inserting every fresh image and before consuming the draft.
    suspend fun transfer(taskId: String, images: List<Attachment>) {
        for (image in images) {
            val saved = checkNotNull(dao.findByIdAnyState(image.id))
            check(saved.isTaskImage(taskId) && saved.localPath == image.localPath &&
                saved.thumbnailPath == image.thumbnailPath)
        }
        for (image in images) {
            release(image.localPath)
            release(image.thumbnailPath)
        }
    }

    suspend fun release(path: String) {
        if (path.isNotBlank()) dao.deleteAttachmentFileCleanupPath(path)
    }
}
