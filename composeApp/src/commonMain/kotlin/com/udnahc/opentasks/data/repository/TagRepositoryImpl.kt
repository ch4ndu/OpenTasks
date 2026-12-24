package com.udnahc.opentasks.data.repository

import com.udnahc.opentasks.data.dao.TagDao
import com.udnahc.opentasks.data.database.AppDatabase
import com.udnahc.opentasks.data.sync.records.taskTagLocalId
import com.udnahc.opentasks.data.sync.writeRecord
import com.udnahc.opentasks.data.extensions.localNow
import com.udnahc.opentasks.data.extensions.localToUtc
import com.udnahc.opentasks.data.extensions.utcToLocal
import com.udnahc.opentasks.data.model.Tag
import com.udnahc.opentasks.data.model.TaskTag
import com.udnahc.opentasks.data.auth.AccountMutationGate
import com.udnahc.opentasks.data.sync.SyncTrigger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

class TagRepositoryImpl(
    private val tagDao: TagDao,
    private val syncTrigger: SyncTrigger,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mutationGate: AccountMutationGate,
    private val database: AppDatabase,
) : TagRepository {

    override fun getAllTags(): Flow<List<Tag>> =
        tagDao.getAllTags()
            .map { tags -> tags.map { it.withLocalTimestamps() } }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    override suspend fun getTagById(id: String): Tag? =
        withContext(ioDispatcher) { tagDao.getTagById(id)?.withLocalTimestamps() }

    override suspend fun getTagByName(name: String): Tag? =
        withContext(ioDispatcher) { tagDao.getTagByName(name)?.withLocalTimestamps() }

    override fun getTagsForTask(taskId: String): Flow<List<Tag>> =
        tagDao.getTagsForTask(taskId)
            .map { tags -> tags.map { it.withLocalTimestamps() } }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    override suspend fun insertTag(tag: Tag): Long = mutationGate.withExclusive {
        val result = withContext(ioDispatcher) {
            database.writeRecord("tags", tag.id) {
                tagDao.insertTag(tag.withDefaultTimestamps().withUtcTimestamps().copy(isSynced = false))
            }
        }
        triggerSyncAfterCommit()
        result
    }

    override suspend fun insertTaskTag(taskTag: TaskTag) = mutationGate.withExclusive {
        val now = localNow()
        val stamped = taskTag.copy(
            isDeleted = false,
            isSynced = false,
            createdAt = if (taskTag.createdAt == 0L) now else taskTag.createdAt,
            updatedAt = now,
        ).withUtcTimestamps()
        withContext(ioDispatcher) {
            database.writeRecord("task_tags", taskTagLocalId(taskTag.taskId, taskTag.tagId)) {
                tagDao.restoreTaskTagPreservingCreatedAt(stamped)
            }
        }
        triggerSyncAfterCommit()
    }

    override suspend fun deleteTaskTag(taskTag: TaskTag) = mutationGate.withExclusive {
        val now = localNow()
        withContext(ioDispatcher) {
            database.writeRecord("task_tags", taskTagLocalId(taskTag.taskId, taskTag.tagId)) {
                tagDao.tombstoneTaskTagPreservingCreatedAt(
                    taskTag.copy(
                        isDeleted = true,
                        isSynced = false,
                        createdAt = if (taskTag.createdAt == 0L) now else taskTag.createdAt,
                        updatedAt = now,
                    ).withUtcTimestamps()
                )
            }
        }
        triggerSyncAfterCommit()
    }

    private suspend fun triggerSyncAfterCommit() {
        try {
            syncTrigger.triggerSync()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // Post-commit sync scheduling is best-effort; Room already committed the write.
        }
    }

    private fun Tag.withDefaultTimestamps(): Tag {
        val now = localNow()
        return copy(
            createdAt = if (createdAt == 0L) now else createdAt,
            updatedAt = if (updatedAt == 0L) now else updatedAt,
        )
    }

    private fun Tag.withLocalTimestamps() = copy(
        createdAt = utcToLocal(createdAt),
        updatedAt = utcToLocal(updatedAt),
    )

    private fun Tag.withUtcTimestamps() = copy(
        createdAt = localToUtc(createdAt),
        updatedAt = localToUtc(updatedAt),
    )

    private fun TaskTag.withUtcTimestamps() = copy(
        createdAt = localToUtc(createdAt),
        updatedAt = localToUtc(updatedAt),
    )

    private fun TaskTag.withLocalTimestamps() = copy(
        createdAt = utcToLocal(createdAt),
        updatedAt = utcToLocal(updatedAt),
    )
}
