package com.udnahc.opentasks.data.repository

import com.udnahc.opentasks.data.dao.CountdownDao
import com.udnahc.opentasks.data.database.AppDatabase
import com.udnahc.opentasks.data.sync.writeRecord
import com.udnahc.opentasks.data.extensions.localNow
import com.udnahc.opentasks.data.extensions.localToUtc
import com.udnahc.opentasks.data.extensions.utcNow
import com.udnahc.opentasks.data.extensions.utcToLocal
import com.udnahc.opentasks.data.model.Countdown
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
import org.lighthousegames.logging.logging

private val log = logging("CountdownRepository")

class CountdownRepositoryImpl(
    private val countdownDao: CountdownDao,
    private val syncTrigger: SyncTrigger,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mutationGate: AccountMutationGate,
    private val database: AppDatabase,
) : CountdownRepository {

    override fun getAllCountdowns(): Flow<List<Countdown>> =
        countdownDao.getAllCountdowns()
            .map { countdowns -> countdowns.map { it.withLocalTimestamps() } }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    override fun observeCountdownById(id: String): Flow<Countdown?> =
        countdownDao.observeCountdownById(id)
            .map { it?.withLocalTimestamps() }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    override suspend fun getCountdownById(id: String): Countdown? =
        withContext(ioDispatcher) { countdownDao.getCountdownById(id)?.withLocalTimestamps() }

    override suspend fun getCountdownByIdUtc(id: String): Countdown? =
        withContext(ioDispatcher) { countdownDao.getCountdownByIdUtc(id) }

    override suspend fun getAllCountdownsForReminderReconciliationUtc(): List<Countdown> =
        withContext(ioDispatcher) { countdownDao.getAllCountdownsForReminderReconciliationUtc() }

    override suspend fun insert(countdown: Countdown): CommittedMutation<Countdown> = mutationGate.withExclusive {
        val committed = countdown.withDefaultTimestamps().copy(isSynced = false)
        withContext(ioDispatcher) {
            database.writeRecord("countdowns", committed.id) { countdownDao.insert(committed.withUtcTimestamps()) }
        }
        CommittedMutation(committed).withPostCommitWarning(
            triggerSyncAfterCommit(),
            PostCommitWarningPhase.SYNC,
        )
    }

    override suspend fun update(countdown: Countdown): CommittedMutation<Countdown> = mutationGate.withExclusive {
        val committed = withContext(ioDispatcher) {
            val stored = checkNotNull(countdownDao.getCountdownByIdUtc(countdown.id)) {
                "Cannot update a missing countdown"
            }
            check(!stored.isDeleted) { "Cannot update a deleted countdown" }
            val updated = stored.copy(
                title = countdown.title,
                targetDate = if (countdown.targetDate == utcToLocal(stored.targetDate)) stored.targetDate
                    else localToUtc(countdown.targetDate),
                countdownType = countdown.countdownType,
                countingMode = countdown.countingMode,
                reminders = countdown.reminders,
                recurrenceType = countdown.recurrenceType,
                smartListVisibility = countdown.smartListVisibility,
                isSynced = false,
                updatedAt = maxOf(
                    localToUtc(localNow()),
                    localToUtc(countdown.updatedAt),
                    stored.updatedAt + 1,
                ),
            )
            database.writeRecord("countdowns", countdown.id) { countdownDao.update(updated) }
            updated.withLocalTimestamps()
        }
        CommittedMutation(committed).withPostCommitWarning(
            triggerSyncAfterCommit(),
            PostCommitWarningPhase.SYNC,
        )
    }

    override suspend fun delete(countdown: Countdown): CommittedMutation<Countdown> = mutationGate.withExclusive {
        withContext(ioDispatcher) {
            val stored = checkNotNull(countdownDao.getCountdownByIdUtc(countdown.id)) {
                "Cannot delete a missing countdown"
            }
            if (stored.isDeleted) return@withContext CommittedMutation(stored.withLocalTimestamps())
            val deleted = stored.copy(
                isDeleted = true,
                isSynced = false,
                updatedAt = maxOf(utcNow(), localToUtc(localNow()), localToUtc(countdown.updatedAt), stored.updatedAt + 1),
            )
            database.writeRecord("countdowns", countdown.id) { countdownDao.update(deleted) }
            CommittedMutation(deleted.withLocalTimestamps()).withPostCommitWarning(
                triggerSyncAfterCommit(),
                PostCommitWarningPhase.SYNC,
            )
        }
    }

    private suspend fun triggerSyncAfterCommit(): Throwable? = try {
        syncTrigger.triggerSync()
        null
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        log.w { "Countdown write committed, but sync scheduling failed" }
        error
    }

    private fun Countdown.withDefaultTimestamps(): Countdown {
        val now = localNow()
        return copy(
            createdAt = if (createdAt == 0L) now else createdAt,
            updatedAt = if (updatedAt == 0L) now else updatedAt,
        )
    }

    /** Converts UTC timestamps from the database to local time for presentation. */
    private fun Countdown.withLocalTimestamps() = copy(
        targetDate = utcToLocal(targetDate),
        createdAt = utcToLocal(createdAt),
        updatedAt = utcToLocal(updatedAt)
    )

    /** Converts local-shifted timestamps to UTC for database storage. */
    private fun Countdown.withUtcTimestamps() = copy(
        targetDate = localToUtc(targetDate),
        createdAt = localToUtc(createdAt),
        updatedAt = localToUtc(updatedAt),
    )
}
