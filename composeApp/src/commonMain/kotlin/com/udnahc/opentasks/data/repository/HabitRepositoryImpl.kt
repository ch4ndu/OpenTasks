package com.udnahc.opentasks.data.repository

import com.udnahc.opentasks.data.auth.AccountMutationGate
import com.udnahc.opentasks.data.dao.HabitDao
import com.udnahc.opentasks.data.database.AppDatabase
import com.udnahc.opentasks.data.extensions.localNow
import com.udnahc.opentasks.data.extensions.localToUtc
import com.udnahc.opentasks.data.extensions.strictlyIncreasingUtcUpdatedAt
import com.udnahc.opentasks.data.extensions.utcToLocal
import com.udnahc.opentasks.data.model.Habit
import com.udnahc.opentasks.data.model.HabitCheck
import com.udnahc.opentasks.data.model.SyncOwner
import com.udnahc.opentasks.data.settings.RoomAccountStateStore
import com.udnahc.opentasks.data.sync.SyncTrigger
import com.udnahc.opentasks.data.sync.changed
import com.udnahc.opentasks.data.sync.recordOwner
import com.udnahc.opentasks.data.sync.recordTransaction
import com.udnahc.opentasks.data.sync.writeRecord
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

private val log = logging("HabitRepository")
private const val HABITS = "habits"
private const val HABIT_CHECKS = "habit_checks"

class HabitRepositoryImpl(
    private val habitDao: HabitDao,
    private val syncTrigger: SyncTrigger,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mutationGate: AccountMutationGate,
    private val database: AppDatabase,
) : HabitRepository {

    override fun observeHabits(): Flow<List<Habit>> = habitDao.getAllHabits()
        .map { habits -> habits.map { it.withLocalTimestamps() } }
        .distinctUntilChanged()
        .flowOn(Dispatchers.Default)

    override fun observeChecks(firstDay: Long, lastDay: Long): Flow<List<HabitCheck>> =
        habitDao.getChecksBetween(firstDay, lastDay)
            .map { checks ->
                checks.map { it.copy(createdAt = utcToLocal(it.createdAt), updatedAt = utcToLocal(it.updatedAt)) }
            }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    override suspend fun insert(habit: Habit): CommittedMutation<Habit> = mutate {
        database.writeRecord(HABITS, habit.id) {
            val now = localNow()
            val committed = habit.copy(
                sortOrder = habitDao.nextSortOrder(),
                isSynced = false,
                createdAt = if (habit.createdAt == 0L) now else habit.createdAt,
                updatedAt = if (habit.updatedAt == 0L) now else habit.updatedAt,
            )
            habitDao.insertHabit(
                committed.copy(createdAt = localToUtc(committed.createdAt), updatedAt = localToUtc(committed.updatedAt))
            )
            committed
        }
    }

    override suspend fun update(habit: Habit): CommittedMutation<Habit> = mutate {
        database.writeRecord(HABITS, habit.id) {
            val stored = checkNotNull(activeHabit(habit.id)) { "Cannot update a missing or deleted habit" }
            val updated = stored.copy(
                title = habit.title,
                icon = habit.icon,
                timeOfDay = habit.timeOfDay,
                timesPerDay = habit.timesPerDay,
                isSynced = false,
                updatedAt = strictlyIncreasingUtcUpdatedAt(stored.updatedAt, habit.updatedAt),
            )
            habitDao.updateHabit(updated)
            updated.withLocalTimestamps()
        }
    }

    override suspend fun delete(habitId: String): CommittedMutation<Unit> = mutate {
        database.recordTransaction {
            val stored = activeHabit(habitId) ?: return@recordTransaction
            val owner = RoomAccountStateStore(database).recordOwner()
            habitDao.updateHabit(
                stored.copy(
                    isDeleted = true,
                    isSynced = false,
                    updatedAt = strictlyIncreasingUtcUpdatedAt(stored.updatedAt, localNow()),
                )
            )
            if (owner != null) database.changed(owner, HABITS, habitId)
        }
    }

    override suspend fun setChecked(habitId: String, day: Long, checked: Boolean) =
        mutateDay(habitId, day) { habit, checks, owner ->
            if (habit.timesPerDay != 1) return@mutateDay
            if (!checked) {
                checks.forEach { removeCheck(it, owner) }
            } else if (checks.isEmpty()) {
                addCheck(habitId, day, owner)
            }
        }

    override suspend fun addOne(habitId: String, day: Long) = mutateDay(habitId, day) { habit, checks, owner ->
        if (habit.timesPerDay > 1 && checks.size < habit.timesPerDay) addCheck(habitId, day, owner)
    }

    override suspend fun removeOne(habitId: String, day: Long) = mutateDay(habitId, day) { habit, checks, owner ->
        if (habit.timesPerDay > 1) checks.firstOrNull()?.let { removeCheck(it, owner) }
    }

    private suspend fun mutateDay(
        habitId: String,
        day: Long,
        change: suspend (habit: Habit, newestFirst: List<HabitCheck>, owner: SyncOwner?) -> Unit,
    ): CommittedMutation<Unit> = mutate {
        database.recordTransaction {
            val habit = activeHabit(habitId) ?: return@recordTransaction
            change(
                habit,
                habitDao.getChecksForDayNewestFirst(habitId, day),
                RoomAccountStateStore(database).recordOwner(),
            )
        }
    }

    private suspend fun activeHabit(id: String): Habit? = habitDao.findHabitByIdAnyState(id)?.takeUnless { it.isDeleted }

    private suspend fun addCheck(habitId: String, day: Long, owner: SyncOwner?) {
        val now = localToUtc(localNow())
        val check = HabitCheck(habitId = habitId, day = day, createdAt = now, updatedAt = now)
        habitDao.insertCheck(check)
        if (owner != null) database.changed(owner, HABIT_CHECKS, check.id)
    }

    private suspend fun removeCheck(check: HabitCheck, owner: SyncOwner?) {
        habitDao.updateCheck(
            check.copy(
                isDeleted = true,
                isSynced = false,
                updatedAt = strictlyIncreasingUtcUpdatedAt(check.updatedAt, localNow()),
            )
        )
        if (owner != null) database.changed(owner, HABIT_CHECKS, check.id)
    }

    private suspend fun <T> mutate(write: suspend () -> T): CommittedMutation<T> = mutationGate.withExclusive {
        val committed = withContext(ioDispatcher) { write() }
        CommittedMutation(committed).withPostCommitWarning(triggerSyncAfterCommit(), PostCommitWarningPhase.SYNC)
    }

    private suspend fun triggerSyncAfterCommit(): Throwable? = try {
        syncTrigger.triggerSync()
        null
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        log.w { "Habit write committed, but sync scheduling failed" }
        error
    }

    private fun Habit.withLocalTimestamps() =
        copy(createdAt = utcToLocal(createdAt), updatedAt = utcToLocal(updatedAt))
}
