package com.udnahc.opentasks.data.database

import androidx.room.ConstructedBy
import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.RoomDatabaseConstructor
import androidx.room.TypeConverters
import com.udnahc.opentasks.data.dao.TaskCompletionDao
import com.udnahc.opentasks.data.model.TaskCompletion
import com.udnahc.opentasks.data.dao.AppSettingsDao
import com.udnahc.opentasks.data.dao.AttachmentDao
import com.udnahc.opentasks.data.dao.CategoryDao
import com.udnahc.opentasks.data.dao.CountdownDao
import com.udnahc.opentasks.data.dao.HabitDao
import com.udnahc.opentasks.data.dao.NoteDao
import com.udnahc.opentasks.data.dao.SyncStateDao
import com.udnahc.opentasks.data.dao.TagDao
import com.udnahc.opentasks.data.dao.TaskDao
import com.udnahc.opentasks.data.model.AppSettings
import com.udnahc.opentasks.data.model.Attachment
import com.udnahc.opentasks.data.model.AttachmentFileCleanup
import com.udnahc.opentasks.data.model.Category
import com.udnahc.opentasks.data.model.Countdown
import com.udnahc.opentasks.data.model.Habit
import com.udnahc.opentasks.data.model.HabitCheck
import com.udnahc.opentasks.data.model.Note
import com.udnahc.opentasks.data.model.RecordSyncState
import com.udnahc.opentasks.data.model.SyncCheckpoint
import com.udnahc.opentasks.data.model.SyncConflict
import com.udnahc.opentasks.data.model.SyncConflictFile
import com.udnahc.opentasks.data.model.SyncOwnerConverter
import com.udnahc.opentasks.data.model.Tag
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.TaskTag

@Database(
    entities = [
        TaskCompletion::class, Task::class, Category::class, Note::class, Tag::class, TaskTag::class,
        AppSettings::class, Countdown::class, Attachment::class, AttachmentFileCleanup::class,
        RecordSyncState::class, SyncCheckpoint::class, SyncConflict::class, SyncConflictFile::class,
        Habit::class, HabitCheck::class,
    ],
    version = 19
)
@TypeConverters(Converters::class, SyncOwnerConverter::class)
@ConstructedBy(AppDatabaseConstructor::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun taskDao(): TaskDao
    abstract fun taskCompletionDao(): TaskCompletionDao
    abstract fun categoryDao(): CategoryDao
    abstract fun noteDao(): NoteDao
    abstract fun tagDao(): TagDao
    abstract fun appSettingsDao(): AppSettingsDao
    abstract fun countdownDao(): CountdownDao
    abstract fun habitDao(): HabitDao
    abstract fun attachmentDao(): AttachmentDao
    abstract fun syncStateDao(): SyncStateDao
}

const val DB_NAME = "opentasks.db"

// Room KSP generates the actual implementations for each platform
@Suppress("NO_ACTUAL_FOR_EXPECT")
expect object AppDatabaseConstructor : RoomDatabaseConstructor<AppDatabase>
