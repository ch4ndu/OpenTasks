package com.udnahc.opentasks.data.auth

import androidx.room.useReaderConnection
import com.udnahc.opentasks.data.attachment.AttachmentFileStorage
import com.udnahc.opentasks.data.database.AppDatabase
import com.udnahc.opentasks.data.model.AppConstants
import com.udnahc.opentasks.data.model.AttachmentSyncState
import com.udnahc.opentasks.data.model.Category
import com.udnahc.opentasks.data.model.SyncOwner
import com.udnahc.opentasks.data.model.isPristineInboxPlaceholder
import com.udnahc.opentasks.data.settings.AccountStateStore
import com.udnahc.opentasks.data.sync.SyncService
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext

internal data class LegacyCacheSnapshot(
    val unsyncedRowCount: Int,
    val isPristineInboxOnly: Boolean,
    val pendingFiles: Int = 0,
    val reviews: Int = 0,
    val pendingOperations: Int = 0,
)

internal fun interface AccountCacheInspectorContract {
    suspend fun inspect(owner: SyncOwner?): LegacyCacheSnapshot
}

internal class AccountCacheInspector(
    private val database: AppDatabase,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : AccountCacheInspectorContract {
    override suspend fun inspect(owner: SyncOwner?): LegacyCacheSnapshot = withContext(ioDispatcher) {
        val files = database.attachmentDao().getUnsynced()
        val unsynced = database.categoryDao().getUnsynced().count { !it.isPristineInboxPlaceholder() } +
            database.tagDao().getUnsynced().size + database.tagDao().getUnsyncedTaskTags().size +
            database.taskDao().getUnsynced().size + files.size + database.noteDao().getUnsynced().size +
            database.countdownDao().getUnsynced().size + database.taskCompletionDao().getUnsynced().size +
            database.habitDao().getUnsyncedHabits().size + database.habitDao().getUnsyncedChecks().size
        val journal = database.syncStateDao()
        val pendingFiles = if (owner == null) {
            files.size + database.attachmentDao().getAttachmentFileCleanupPaths().size
        } else {
            val uploads = files.filter { !it.isDeleted && it.syncState != AttachmentSyncState.NEEDS_DOWNLOAD }
                .mapTo(mutableSetOf()) { it.id }
            journal.records(owner, "attachments").filter { it.uploadVersion != null }.mapTo(uploads) { it.id }
            uploads.size
        }
        LegacyCacheSnapshot(
            unsynced, isPristineInboxOnly() && !hasJournal(), pendingFiles,
            owner?.let { journal.reviewCount(it) } ?: 0,
            owner?.let { journal.pendingCount(it) } ?: 0,
        )
    }

    suspend fun isPristineInboxOnly(): Boolean = withContext(ioDispatcher) {
        val categories = database.categoryDao().getAllCategoriesOnce()
        if (categories.isNotEmpty() && categories.singleOrNull()?.isPristineInboxPlaceholder() != true) {
            return@withContext false
        }
        // Tombstones count as user data. A checkpoint or cleanup lease alone must never cause a cloud write.
        database.useReaderConnection { connection ->
            connection.usePrepared(
                """
                SELECT EXISTS(SELECT 1 FROM tasks) OR EXISTS(SELECT 1 FROM tags)
                    OR EXISTS(SELECT 1 FROM task_tags) OR EXISTS(SELECT 1 FROM attachments)
                    OR EXISTS(SELECT 1 FROM notes)
                    OR EXISTS(SELECT 1 FROM countdowns) OR EXISTS(SELECT 1 FROM task_completions)
                    OR EXISTS(SELECT 1 FROM habits) OR EXISTS(SELECT 1 FROM habit_checks)
                """
            ) { it.step() && it.getLong(0) == 0L }
        }
    }

    private suspend fun hasJournal(): Boolean = database.useReaderConnection { connection ->
        connection.usePrepared(
            """
            SELECT EXISTS(SELECT 1 FROM attachment_file_cleanup) OR EXISTS(SELECT 1 FROM record_sync_state)
                OR EXISTS(SELECT 1 FROM sync_conflicts) OR EXISTS(SELECT 1 FROM sync_checkpoints)
                OR EXISTS(SELECT 1 FROM sync_conflict_files)
            """
        ) { !it.step() || it.getLong(0) != 0L }
    }
}

internal interface AccountCacheResetterContract {
    suspend fun replaceCacheWithinMutation(
        binding: CacheBinding?,
        transition: AccountTransition,
        clearInstallationSettings: Boolean = false,
    )

    suspend fun clearAttachmentFilesWithinMutation()
}

/** Clears only account-owned content; installation-wide settings remain intact. */
internal class AccountCacheResetter(
    private val database: AppDatabase,
    private val attachmentFileStorage: AttachmentFileStorage,
    private val syncService: SyncService,
    private val stateStore: AccountStateStore,
    private val cancelPendingSync: suspend () -> Unit = {},
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : AccountCacheResetterContract {
    /**
     * Atomically installs the empty Room cache and its durable transition
     * marker. Callers then clear account-owned files as a distinct recoverable
     * step while task UI remains gated by the marker.
     */
    override suspend fun replaceCacheWithinMutation(
        binding: CacheBinding?,
        transition: AccountTransition,
        clearInstallationSettings: Boolean,
    ) {
        check(transition.phase == AccountTransitionPhase.FILES_PENDING)
        check(stateStore.readTransition() == transition.copy(phase = AccountTransitionPhase.PRE_RESET))
        syncService.runExclusiveResetWithinAccountMutation(cancelPendingSync) {
            withContext(ioDispatcher) {
                replaceDatabaseAndPersist(binding, transition, clearInstallationSettings)
            }
        }
    }

    /** Retries the post-commit file boundary during transition recovery. */
    override suspend fun clearAttachmentFilesWithinMutation() {
        check(stateStore.readTransition()?.phase == AccountTransitionPhase.FILES_PENDING)
        syncService.runExclusiveResetWithinAccountMutation {
            withContext(ioDispatcher) { attachmentFileStorage.clearAll() }
        }
    }

    private suspend fun replaceDatabaseAndPersist(
        binding: CacheBinding?,
        transition: AccountTransition,
        clearInstallationSettings: Boolean = false,
    ) {
        stateStore.replaceCacheAndPersist(binding, transition) {
            database.syncStateDao().clearAll()
            database.tagDao().deleteAllTaskTags()
            database.attachmentDao().deleteAllAttachmentFileCleanup()
            database.attachmentDao().deleteAll()
            database.countdownDao().deleteAll()
            database.taskCompletionDao().deleteAll()
            database.habitDao().deleteAllChecks()
            database.habitDao().deleteAllHabits()
            database.tagDao().deleteAllTags()
            database.taskDao().deleteAll()
            database.noteDao().deleteAll()
            database.categoryDao().deleteAll()
            if (clearInstallationSettings) {
                database.appSettingsDao().deleteAll()
            }
            database.categoryDao().insert(
                Category(
                    id = AppConstants.DEFAULT_INBOX_ID,
                    name = "Inbox",
                    icon = "inbox",
                    sortOrder = 0,
                    createdAt = 0L,
                )
            )
        }
    }
}
