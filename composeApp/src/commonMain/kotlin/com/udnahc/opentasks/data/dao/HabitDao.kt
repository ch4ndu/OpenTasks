package com.udnahc.opentasks.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import androidx.room.Upsert
import com.udnahc.opentasks.data.model.Habit
import com.udnahc.opentasks.data.model.HabitCheck
import kotlinx.coroutines.flow.Flow

@Dao
interface HabitDao {

    @Insert
    suspend fun insertHabit(habit: Habit)

    @Update
    suspend fun updateHabit(habit: Habit)

    @Upsert
    suspend fun upsertHabit(habit: Habit)

    @Query("SELECT * FROM habits WHERE isDeleted = 0 ORDER BY sortOrder ASC, createdAt ASC, id ASC")
    fun getAllHabits(): Flow<List<Habit>>

    @Query("SELECT COALESCE(MAX(sortOrder), -1) + 1 FROM habits WHERE isDeleted = 0")
    suspend fun nextSortOrder(): Int

    /** Unfiltered lookup including soft-deleted rows. */
    @Query("SELECT * FROM habits WHERE id = :id")
    suspend fun findHabitByIdAnyState(id: String): Habit?

    @Query("SELECT * FROM habits WHERE isSynced = 0")
    suspend fun getUnsyncedHabits(): List<Habit>

    @Query("SELECT * FROM habits")
    suspend fun getAllHabitsOnce(): List<Habit>

    @Query("UPDATE habits SET isSynced = 1 WHERE id = :id AND updatedAt = :updatedAt AND isDeleted = :isDeleted")
    suspend fun markHabitSyncedIfUnchanged(id: String, updatedAt: Long, isDeleted: Boolean): Int

    @Query("DELETE FROM habits")
    suspend fun deleteAllHabits()

    @Insert
    suspend fun insertCheck(check: HabitCheck)

    @Update
    suspend fun updateCheck(check: HabitCheck)

    @Upsert
    suspend fun upsertCheck(check: HabitCheck)

    @Query("SELECT * FROM habit_checks WHERE isDeleted = 0 AND day BETWEEN :firstDay AND :lastDay")
    fun getChecksBetween(firstDay: Long, lastDay: Long): Flow<List<HabitCheck>>

    @Query("SELECT * FROM habit_checks WHERE habitId = :habitId AND day = :day AND isDeleted = 0 ORDER BY createdAt DESC, id DESC")
    suspend fun getChecksForDayNewestFirst(habitId: String, day: Long): List<HabitCheck>

    /** Unfiltered lookup including soft-deleted rows. */
    @Query("SELECT * FROM habit_checks WHERE id = :id")
    suspend fun findCheckByIdAnyState(id: String): HabitCheck?

    @Query("SELECT * FROM habit_checks WHERE isSynced = 0")
    suspend fun getUnsyncedChecks(): List<HabitCheck>

    @Query("SELECT * FROM habit_checks")
    suspend fun getAllChecksOnce(): List<HabitCheck>

    @Query("UPDATE habit_checks SET isSynced = 1 WHERE id = :id AND updatedAt = :updatedAt AND isDeleted = :isDeleted")
    suspend fun markCheckSyncedIfUnchanged(id: String, updatedAt: Long, isDeleted: Boolean): Int

    @Query("DELETE FROM habit_checks")
    suspend fun deleteAllChecks()
}
