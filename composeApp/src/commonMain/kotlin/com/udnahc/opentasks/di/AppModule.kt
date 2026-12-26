package com.udnahc.opentasks.di

import com.udnahc.opentasks.data.model.SyncOwner
import com.udnahc.opentasks.data.sync.FirebaseSyncAdapter
import com.udnahc.opentasks.data.repository.ConflictRepository
import com.udnahc.opentasks.data.repository.ConflictRepositoryImpl
import com.udnahc.opentasks.viewmodel.ConflictReviewViewModel
import com.udnahc.opentasks.domain.usecase.account.ObserveSyncConflictsUseCase
import com.udnahc.opentasks.domain.action.account.ResetLegacyCacheAction
import com.udnahc.opentasks.domain.action.account.CancelLocalUploadAction
import com.udnahc.opentasks.domain.action.account.ConfirmLocalUploadAction
import com.udnahc.opentasks.domain.action.account.PrepareLocalUploadAction
import com.udnahc.opentasks.domain.action.account.ResolveSyncConflictAction
import com.udnahc.opentasks.domain.action.account.RecoverTaskAction
import com.udnahc.opentasks.domain.usecase.auth.ObserveTokenStorageWarningUseCase
import androidx.room.RoomDatabase
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.udnahc.opentasks.data.database.AppDatabase
import com.udnahc.opentasks.data.database.MIGRATION_1_2
import com.udnahc.opentasks.data.database.MIGRATION_2_3
import com.udnahc.opentasks.data.database.MIGRATION_3_4
import com.udnahc.opentasks.data.database.MIGRATION_4_5
import com.udnahc.opentasks.data.database.MIGRATION_5_6
import com.udnahc.opentasks.data.database.MIGRATION_6_7
import com.udnahc.opentasks.data.database.MIGRATION_7_8
import com.udnahc.opentasks.data.database.MIGRATION_8_9
import com.udnahc.opentasks.data.database.MIGRATION_9_10
import com.udnahc.opentasks.data.database.MIGRATION_10_11
import com.udnahc.opentasks.data.database.MIGRATION_11_12
import com.udnahc.opentasks.data.database.MIGRATION_12_13
import com.udnahc.opentasks.data.database.MIGRATION_13_14
import com.udnahc.opentasks.domain.usecase.task.ObserveAllTasksUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveCompletionsUseCase
import com.udnahc.opentasks.domain.action.note.GetOrCreateNoteTagAction
import com.udnahc.opentasks.domain.action.task.BulkUpdateTasksAction
import com.udnahc.opentasks.domain.action.task.TaskWriteCoordinator
import com.udnahc.opentasks.domain.usecase.tag.ObserveAllTagsUseCase
import com.udnahc.opentasks.viewmodel.HabitsViewModel
import com.udnahc.opentasks.viewmodel.WeeklyReviewViewModel
import com.udnahc.opentasks.viewmodel.LogbookViewModel
import com.udnahc.opentasks.viewmodel.BulkTasksViewModel
import com.udnahc.opentasks.viewmodel.NoteTasksViewModel
import com.udnahc.opentasks.domain.time.DateTimeTextFormatter
import com.udnahc.opentasks.data.database.MIGRATION_16_17
import com.udnahc.opentasks.data.database.MIGRATION_17_18
import com.udnahc.opentasks.data.database.MIGRATION_18_19
import com.udnahc.opentasks.data.database.MIGRATION_15_16
import com.udnahc.opentasks.data.repository.CompletionRepository
import com.udnahc.opentasks.data.repository.CompletionRepositoryImpl
import com.udnahc.opentasks.data.sync.adapters.TaskCompletionSyncAdapter
import com.udnahc.opentasks.data.database.MIGRATION_14_15
import com.udnahc.opentasks.data.model.AppConstants
import com.udnahc.opentasks.data.model.TaskListFilter
import com.udnahc.opentasks.data.auth.BackendConfig
import com.udnahc.opentasks.data.auth.BackendSessionFactory
import com.udnahc.opentasks.data.auth.BackendSetup
import com.udnahc.opentasks.data.auth.FirebaseClient
import com.udnahc.opentasks.data.auth.FirebaseSessionFactory
import com.udnahc.opentasks.data.auth.PocketBaseSessionFactory
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.plugins.HttpTimeout
import com.udnahc.opentasks.data.auth.FirebaseClientOptions
import com.udnahc.opentasks.data.auth.AccountCacheInspector
import com.udnahc.opentasks.data.auth.AccountCacheInspectorContract
import com.udnahc.opentasks.data.auth.AccountCacheResetter
import com.udnahc.opentasks.data.auth.AccountCacheResetterContract
import com.udnahc.opentasks.data.auth.AccountMutationGate
import com.udnahc.opentasks.data.auth.AccountBoundaryGuard
import com.udnahc.opentasks.data.auth.AccountBoundaryExecutor
import com.udnahc.opentasks.data.auth.AccountRepository
import com.udnahc.opentasks.data.auth.AccountRepositoryImpl
import com.udnahc.opentasks.data.auth.AuthTokenStore
import com.udnahc.opentasks.data.auth.MutexAccountMutationGate
import com.udnahc.opentasks.data.attachment.AttachmentTombstoneFileCleanup
import com.udnahc.opentasks.data.attachment.AttachmentFileLeaseRecorder
import com.udnahc.opentasks.data.notification.AllDayNotificationDismissalStore
import com.udnahc.opentasks.data.notification.NotificationScheduler
import com.udnahc.opentasks.data.notification.LocalizedReminderTextProvider
import com.udnahc.opentasks.data.notification.ReminderTextProvider
import com.udnahc.opentasks.data.repository.AppSettingsRepository
import com.udnahc.opentasks.data.repository.AppSettingsRepositoryImpl
import com.udnahc.opentasks.data.repository.AttachmentRepository
import com.udnahc.opentasks.data.repository.AttachmentRepositoryImpl
import com.udnahc.opentasks.data.repository.CategoryRepository
import com.udnahc.opentasks.data.repository.CategoryRepositoryImpl
import com.udnahc.opentasks.data.repository.CountdownRepository
import com.udnahc.opentasks.data.repository.CountdownRepositoryImpl
import com.udnahc.opentasks.data.repository.HabitRepository
import com.udnahc.opentasks.data.repository.HabitRepositoryImpl
import com.udnahc.opentasks.data.repository.NoteRepository
import com.udnahc.opentasks.data.repository.NoteRepositoryImpl
import com.udnahc.opentasks.data.repository.TagRepository
import com.udnahc.opentasks.data.repository.TagRepositoryImpl
import com.udnahc.opentasks.data.repository.TaskRepository
import com.udnahc.opentasks.data.repository.TaskRepositoryImpl
import com.udnahc.opentasks.data.settings.AccountStateStore
import com.udnahc.opentasks.data.settings.RoomAccountStateStore
import com.udnahc.opentasks.data.sync.ServerSeedExecutor
import com.udnahc.opentasks.data.sync.SyncService
import com.udnahc.opentasks.data.sync.SyncTrigger
import com.udnahc.opentasks.data.sync.adapters.CategorySyncAdapter
import com.udnahc.opentasks.data.sync.adapters.AttachmentSyncAdapter
import com.udnahc.opentasks.data.sync.adapters.CountdownSyncAdapter
import com.udnahc.opentasks.data.sync.adapters.HabitCheckSyncAdapter
import com.udnahc.opentasks.data.sync.adapters.HabitSyncAdapter
import com.udnahc.opentasks.data.sync.adapters.NoteSyncAdapter
import com.udnahc.opentasks.data.sync.adapters.TagSyncAdapter
import com.udnahc.opentasks.data.sync.adapters.TaskSyncAdapter
import com.udnahc.opentasks.data.sync.adapters.TaskTagSyncAdapter
import com.udnahc.opentasks.domain.action.category.AddCategoryAction
import com.udnahc.opentasks.domain.action.account.LoginAccountAction
import com.udnahc.opentasks.domain.action.account.LogoutAccountAction
import com.udnahc.opentasks.domain.action.account.TestBackendAction
import com.udnahc.opentasks.domain.usecase.account.GetBackendConfigUseCase
import com.udnahc.opentasks.domain.action.account.RestoreSessionAction
import com.udnahc.opentasks.domain.action.account.SwitchAccountAction
import com.udnahc.opentasks.domain.action.account.StartLocalOnlyAction
import com.udnahc.opentasks.domain.action.attachment.AddTaskImageAction
import com.udnahc.opentasks.domain.action.attachment.RemoveTaskImageAction
import com.udnahc.opentasks.domain.action.attachment.RetryAttachmentTombstoneFileCleanupAction
import com.udnahc.opentasks.domain.action.countdown.AddCountdownAction
import com.udnahc.opentasks.domain.action.countdown.DeleteCountdownAction
import com.udnahc.opentasks.domain.action.habit.AddHabitAction
import com.udnahc.opentasks.domain.action.habit.AddHabitCheckAction
import com.udnahc.opentasks.domain.action.habit.DeleteHabitAction
import com.udnahc.opentasks.domain.action.habit.RemoveHabitCheckAction
import com.udnahc.opentasks.domain.action.habit.SetHabitCheckedAction
import com.udnahc.opentasks.domain.action.habit.UpdateHabitAction
import com.udnahc.opentasks.domain.action.countdown.ScheduleCountdownRemindersAction
import com.udnahc.opentasks.domain.action.countdown.UpdateCountdownAction
import com.udnahc.opentasks.domain.action.note.AddNoteAction
import com.udnahc.opentasks.domain.action.note.DeleteNoteAction
import com.udnahc.opentasks.domain.action.note.UpdateNoteAction
import com.udnahc.opentasks.domain.action.reminder.RebuildReminderQueueAction
import com.udnahc.opentasks.domain.action.settings.ClearLocalDataAction
import com.udnahc.opentasks.domain.action.settings.InitializeSyncAction
import com.udnahc.opentasks.domain.action.settings.SaveCalendarListDisplayModePreferenceAction
import com.udnahc.opentasks.domain.action.settings.SaveCalendarViewPreferenceAction
import com.udnahc.opentasks.domain.action.settings.SaveTaskListViewModeAction
import com.udnahc.opentasks.domain.action.settings.SaveTaskSortOptionAction
import com.udnahc.opentasks.domain.action.settings.SaveTextSizePreferenceAction
import com.udnahc.opentasks.domain.action.settings.SaveThemePreferenceAction
import com.udnahc.opentasks.domain.action.settings.TriggerSyncAction
import com.udnahc.opentasks.domain.action.tag.AddTagAction
import com.udnahc.opentasks.domain.action.task.AddTaskAction
import com.udnahc.opentasks.domain.action.task.DeleteTaskAction
import com.udnahc.opentasks.domain.action.task.ImportCalendarEventsAction
import com.udnahc.opentasks.domain.action.task.ImportCsvTasksAction
import com.udnahc.opentasks.domain.action.task.DismissTaskNotificationAction
import com.udnahc.opentasks.domain.action.task.MarkTaskNotificationDoneAction
import com.udnahc.opentasks.domain.action.task.ScheduleTaskRemindersAction
import com.udnahc.opentasks.domain.action.task.ToggleTaskCompleteAction
import com.udnahc.opentasks.domain.action.task.SetTaskShortlistedAction
import com.udnahc.opentasks.domain.action.task.ToggleTaskStarredAction
import com.udnahc.opentasks.domain.action.task.UpdateTaskAction
import com.udnahc.opentasks.domain.action.task.UpdateTaskStatusAction
import com.udnahc.opentasks.domain.attachment.PendingTaskImageHandoff
import com.udnahc.opentasks.domain.time.LocalDaySignal
import com.udnahc.opentasks.domain.usecase.category.ObserveAllCategoriesUseCase
import com.udnahc.opentasks.domain.usecase.account.ObserveAccountSessionUseCase
import com.udnahc.opentasks.domain.usecase.attachment.ObserveTaskImageSummariesUseCase
import com.udnahc.opentasks.domain.usecase.attachment.ObserveTaskImagesUseCase
import com.udnahc.opentasks.domain.usecase.countdown.ObserveAllCountdownsUseCase
import com.udnahc.opentasks.domain.usecase.habit.ObserveHabitWeekUseCase
import com.udnahc.opentasks.domain.usecase.countdown.ObserveCountdownByIdUseCase
import com.udnahc.opentasks.domain.usecase.note.ObserveAllNotesUseCase
import com.udnahc.opentasks.domain.usecase.note.ObserveNoteByIdUseCase
import com.udnahc.opentasks.domain.usecase.settings.CheckCalendarPermissionUseCase
import com.udnahc.opentasks.domain.usecase.settings.CheckNotificationPermissionUseCase
import com.udnahc.opentasks.domain.usecase.settings.ObserveCalendarListDisplayModePreferenceUseCase
import com.udnahc.opentasks.domain.usecase.settings.ObserveCalendarViewPreferenceUseCase
import com.udnahc.opentasks.domain.usecase.settings.ObserveTaskListViewModeUseCase
import com.udnahc.opentasks.domain.usecase.settings.ObserveTaskSortOptionUseCase
import com.udnahc.opentasks.domain.usecase.settings.ObserveTextSizePreferenceUseCase
import com.udnahc.opentasks.domain.usecase.settings.ObserveThemePreferenceUseCase
import com.udnahc.opentasks.domain.usecase.task.FetchCalendarEventsUseCase
import com.udnahc.opentasks.domain.usecase.task.GenerateCsvExportUseCase
import com.udnahc.opentasks.domain.usecase.task.GenerateIcsExportUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveActiveTaskIdsUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveLinkedTasksUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveNoteTaskLinksUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveTaskByIdUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveTasksByDayUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveTasksByPriorityUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveShortlistUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveTaskOverviewCountsUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveTasksForFilterUseCase
import com.udnahc.opentasks.domain.usecase.task.ParseCsvUseCase
import com.udnahc.opentasks.domain.usecase.task.ParseIcsUseCase
import com.udnahc.opentasks.domain.usecase.task.ParseQuickTaskInputUseCase
import com.udnahc.opentasks.domain.usecase.task.QuickTaskCreationContext
import com.udnahc.opentasks.domain.usecase.task.LocalizedTaskDueTextProvider
import com.udnahc.opentasks.domain.usecase.task.TaskDueTextProvider
import com.udnahc.opentasks.domain.usecase.task.TaskReminderEligibilityUseCase
import com.udnahc.opentasks.viewmodel.AppViewModel
import com.udnahc.opentasks.domain.usecase.settings.ObserveUiExperienceUseCase
import com.udnahc.opentasks.domain.action.settings.SaveUiExperienceAction
import com.udnahc.opentasks.viewmodel.AppearanceViewModel
import com.udnahc.opentasks.viewmodel.AuthViewModel
import com.udnahc.opentasks.viewmodel.CalendarViewModel
import com.udnahc.opentasks.viewmodel.CountdownFormViewModel
import com.udnahc.opentasks.viewmodel.CountdownViewModel
import com.udnahc.opentasks.viewmodel.ImportCalendarViewModel
import com.udnahc.opentasks.viewmodel.ImportCsvViewModel
import com.udnahc.opentasks.viewmodel.ImportIcsViewModel
import com.udnahc.opentasks.viewmodel.MatrixViewModel
import com.udnahc.opentasks.viewmodel.NoteViewModel
import com.udnahc.opentasks.viewmodel.QuickAddTaskViewModel
import com.udnahc.opentasks.viewmodel.SettingsViewModel
import com.udnahc.opentasks.viewmodel.TaskFormViewModel
import com.udnahc.opentasks.viewmodel.ShortlistViewModel
import com.udnahc.opentasks.viewmodel.TaskListViewModel
import com.udnahc.opentasks.viewmodel.TaskOverviewViewModel
import com.udnahc.opentasks.viewmodel.TaskNotificationViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.koin.core.module.Module
import org.koin.core.module.dsl.viewModel
import org.koin.core.qualifier.named
import org.koin.dsl.module
import org.koin.dsl.onClose

expect val platformModule: Module

internal expect fun syncEngine(): HttpClientEngineFactory<*>

internal fun createFirebaseClient(options: FirebaseClientOptions) = FirebaseClient(options, syncEngine())

private fun createPocketBaseClient() = HttpClient(syncEngine()) {
    followRedirects = false
    expectSuccess = false
    install(HttpTimeout) { requestTimeoutMillis = 30_000 }
}

val sharedModule = module {
    single<AccountMutationGate> { MutexAccountMutationGate() }
    single<ReminderTextProvider> { LocalizedReminderTextProvider() }
    single<TaskDueTextProvider> { LocalizedTaskDueTextProvider(get()) }
    single<AppDatabase> {
        get<androidx.room.RoomDatabase.Builder<AppDatabase>>()
            .addMigrations(
                MIGRATION_1_2,
                MIGRATION_2_3,
                MIGRATION_3_4,
                MIGRATION_4_5,
                MIGRATION_5_6,
                MIGRATION_6_7,
                MIGRATION_7_8,
                MIGRATION_8_9,
                MIGRATION_9_10,
                MIGRATION_10_11,
                MIGRATION_11_12,
                MIGRATION_12_13,
                MIGRATION_13_14,
                MIGRATION_14_15,
                MIGRATION_15_16,
                MIGRATION_16_17,
                MIGRATION_17_18,
                MIGRATION_18_19,
            )
            .setDriver(BundledSQLiteDriver())
            .addCallback(object : RoomDatabase.Callback() {
                override fun onCreate(connection: SQLiteConnection) {
                    super.onCreate(connection)
                    // Stable default category name used for import/export and sync lookup.
                    connection.execSQL(
                        "INSERT OR IGNORE INTO `categories` (`id`, `name`, `icon`, `sortOrder`, `isSynced`, `isDeleted`, `createdAt`, `updatedAt`) VALUES ('${AppConstants.DEFAULT_INBOX_ID}', 'Inbox', 'inbox', 0, 0, 0, 0, 0)"
                    )
                }
            })
            .build()
    }
    single { get<AppDatabase>().taskDao() }
    single { get<AppDatabase>().taskCompletionDao() }
    single<CompletionRepository> { CompletionRepositoryImpl(get()) }
    single { ObserveAllTasksUseCase(get()) }
    single { ObserveCompletionsUseCase(get()) }
    single { BulkUpdateTasksAction(get(), get(), get<AccountBoundaryExecutor>()) }
    viewModel { WeeklyReviewViewModel(get(), get(), get(), get(), get(), get(), get(), get()) }
    viewModel {
        HabitsViewModel(get(), get(), get<DateTimeTextFormatter>(), get(), get(), get(), get(), get(), get(), get())
    }
    viewModel { LogbookViewModel(get(), get(), get(), get<DateTimeTextFormatter>()) }
    viewModel { (filter: TaskListFilter?) -> BulkTasksViewModel(filter, get(), get(), get(), get(), get(), get()) }
    viewModel { (noteId: String) -> NoteTasksViewModel(noteId, get(), get(), get(), get(), get()) }
    single { get<AppDatabase>().categoryDao() }
    single { get<AppDatabase>().noteDao() }
    single<TaskRepository> { TaskRepositoryImpl(get(), get(), get(), mutationGate = get(), stateStore = get()) }
    single<CategoryRepository> { CategoryRepositoryImpl(get(), get(), mutationGate = get(), database = get()) }
    single<NoteRepository> { NoteRepositoryImpl(get(), get(), mutationGate = get(), database = get()) }
    single { get<AppDatabase>().tagDao() }
    single { get<AppDatabase>().appSettingsDao() }
    single { get<AppDatabase>().countdownDao() }
    single { get<AppDatabase>().habitDao() }
    single { get<AppDatabase>().attachmentDao() }
    single { get<AppDatabase>().syncStateDao() }
    single { AttachmentFileLeaseRecorder(get(), get()) }
    single { PendingTaskImageHandoff() }
    single<CountdownRepository> { CountdownRepositoryImpl(get(), get(), mutationGate = get(), database = get()) }
    single<HabitRepository> { HabitRepositoryImpl(get(), get(), mutationGate = get(), database = get()) }
    single<TagRepository> { TagRepositoryImpl(get(), get(), mutationGate = get(), database = get()) }
    single<AppSettingsRepository> { AppSettingsRepositoryImpl(get()) }
    single<AttachmentRepository> { AttachmentRepositoryImpl(get(), get(), mutationGate = get()) }
    single<AccountStateStore> { RoomAccountStateStore(get()) }
    single { AccountBoundaryGuard(get()) }
    single<AccountBoundaryExecutor> { AccountBoundaryExecutor(get(), get(), get()) }
    single { AccountCacheInspector(get()) }
    single<AccountCacheInspectorContract> { get<AccountCacheInspector>() }
    single<AccountCacheResetterContract> {
        AccountCacheResetter(get(), get(), get(), get(), cancelPendingSync = { get<TriggerSyncAction>().cancelPendingSync() })
    }
    single { PocketBaseSessionFactory(get(), get(), get(), ::createPocketBaseClient) }
    single<BackendSetup> { get<PocketBaseSessionFactory>() }
    single<BackendSessionFactory> {
        val firebase = FirebaseSessionFactory(get(), get(), get(), ::createFirebaseClient)
        val pocketBase = get<PocketBaseSessionFactory>()
        BackendSessionFactory { config, epoch, slot, binding, transition, uid ->
            val provider = when (config) {
                is BackendConfig.Firebase -> firebase
                is BackendConfig.PocketBase -> pocketBase
            }
            provider.open(config, epoch, slot, binding, transition, uid)
        }
    }
    single {
        AccountRepositoryImpl(
            tokenStore = get<AuthTokenStore>(),
            stateStore = get<AccountStateStore>(),
            cacheInspector = get(),
            cacheResetter = get(),
            mutationGate = get(),
            syncService = get(),
            seedExecutor = get(),
            cancelAccountReminders = { get<NotificationScheduler>().cancelAllAccountReminders() },
            sessionFactory = get(),
            backendSetup = get(),
        )
    }
    single<AccountRepository> { get<AccountRepositoryImpl>() }
    single { AllDayNotificationDismissalStore(get()) }

    // UseCases
    single { ObserveActiveTaskIdsUseCase(get()) }
    single { ObserveLinkedTasksUseCase(get()) }
    single { ObserveNoteTaskLinksUseCase(get()) }
    single { ObserveTasksByPriorityUseCase(get()) }
    single { ObserveTasksByDayUseCase(get()) }
    single { ObserveAllCategoriesUseCase(get()) }
    factory { ObserveTaskImagesUseCase(get()) }
    single { ObserveTaskImageSummariesUseCase(get()) }
    single { ObserveAllNotesUseCase(get()) }
    factory { ObserveNoteByIdUseCase(get()) }
    single { ObserveAllCountdownsUseCase(get()) }
    single { ObserveHabitWeekUseCase(get()) }
    factory { ObserveTokenStorageWarningUseCase(get()) }
    factory { ObserveCountdownByIdUseCase(get()) }
    factory { ObserveTaskByIdUseCase(get()) }
    single { ObserveAccountSessionUseCase(get()) }
    single(named<LocalDaySignal>()) {
        CoroutineScope(SupervisorJob() + Dispatchers.Default)
    } onClose { scope -> scope?.cancel() }
    single { LocalDaySignal(sharingScope = get<CoroutineScope>(named<LocalDaySignal>())) }
    single { ObserveTasksForFilterUseCase(get(), get()) }
    single { ObserveTaskOverviewCountsUseCase(get(), get()) }
    single { ObserveShortlistUseCase(get(), get()) }
    single { ObserveTaskSortOptionUseCase(get()) }
    single { ObserveTaskListViewModeUseCase(get()) }
    single { ObserveUiExperienceUseCase(get()) }
    single { SaveUiExperienceAction(get()) }
    single { ObserveThemePreferenceUseCase(get()) }
    single { ObserveTextSizePreferenceUseCase(get()) }
    single { ObserveCalendarViewPreferenceUseCase(get()) }
    single { ObserveCalendarListDisplayModePreferenceUseCase(get()) }
    single { CheckNotificationPermissionUseCase(get()) }
    single { CheckCalendarPermissionUseCase(get()) }
    single { FetchCalendarEventsUseCase(get()) }
    single { ParseCsvUseCase() }
    single { ParseIcsUseCase() }
    single { TaskReminderEligibilityUseCase(get(), get()) }
    single { ParseQuickTaskInputUseCase() }
    single { GenerateCsvExportUseCase(get(), get()) }
    single { GenerateIcsExportUseCase(get()) }

    // Actions
    single { TaskWriteCoordinator(get()) }
    single { AddTaskAction(get(), get(), get(), get<AccountBoundaryExecutor>(), coordinator = get()) }
    single { UpdateTaskAction(get(), get(), get(), get<AccountBoundaryExecutor>(), coordinator = get()) }
    single {
        DeleteTaskAction(
            get(), get(), get(), get(), get<AccountMutationGate>(), get<AccountBoundaryExecutor>(),
            tombstoneFileCleanup = get(),
            coordinator = get(),
        )
    }
    single { AddTaskImageAction(get(), get(), get(), get()) }
    single { RemoveTaskImageAction(get(), get(), get(), get()) }
    single { RetryAttachmentTombstoneFileCleanupAction(get(), get<AccountMutationGate>()) }
    single { ToggleTaskCompleteAction(get(), get(), get(), get<AccountBoundaryExecutor>(), coordinator = get()) }
    single { MarkTaskNotificationDoneAction(get()) }
    single { DismissTaskNotificationAction(get(), get(), get<NotificationScheduler>()) }
    single { ToggleTaskStarredAction(get(), get<AccountBoundaryExecutor>()) }
    single { SetTaskShortlistedAction(get(), get<AccountBoundaryExecutor>()) }
    single { AddCategoryAction(get(), get<AccountBoundaryExecutor>()) }
    single { AddNoteAction(get()) }
    single { AddCountdownAction(get(), get(), get(), get<AccountBoundaryExecutor>()) }
    single { UpdateCountdownAction(get(), get(), get(), get<AccountBoundaryExecutor>()) }
    single { DeleteCountdownAction(get(), get(), get(), get<AccountBoundaryExecutor>()) }
    single { AddHabitAction(get(), get<AccountBoundaryExecutor>()) }
    single { UpdateHabitAction(get(), get<AccountBoundaryExecutor>()) }
    single { DeleteHabitAction(get(), get<AccountBoundaryExecutor>()) }
    single { SetHabitCheckedAction(get(), get(), get<AccountBoundaryExecutor>()) }
    single { AddHabitCheckAction(get(), get(), get<AccountBoundaryExecutor>()) }
    single { RemoveHabitCheckAction(get(), get(), get<AccountBoundaryExecutor>()) }
    single { UpdateNoteAction(get()) }
    single { DeleteNoteAction(get()) }
    single { AddTagAction(get()) }
    single { ObserveAllTagsUseCase(get()) }
    single { GetOrCreateNoteTagAction(get(), get()) }
    single {
        ImportCalendarEventsAction(
            get(), get(), get(), get(), get(), get(), get<AccountBoundaryExecutor>(), get(),
        )
    }
    single { ImportCsvTasksAction(get(), get(), get(), get(), get<AccountBoundaryExecutor>()) }
    single { ScheduleTaskRemindersAction(get<NotificationScheduler>(), get(), get(), get()) }
    single { ScheduleCountdownRemindersAction(get<NotificationScheduler>(), get(), get()) }
    single { RebuildReminderQueueAction(get(), get(), get(), get(), get<NotificationScheduler>()) }
    single { RestoreSessionAction(get()) }
    single { StartLocalOnlyAction(get()) }
    single { PrepareLocalUploadAction(get()) }
    single { ConfirmLocalUploadAction(get()) }
    single { CancelLocalUploadAction(get()) }
    single { ResetLegacyCacheAction(get()) }
    single { LoginAccountAction(get()) }
    single { GetBackendConfigUseCase(get()) }
    single { TestBackendAction(get()) }
    single { SwitchAccountAction(get()) }
    single { LogoutAccountAction(get()) }
    single { TriggerSyncAction(get(), rebuildReminders = { get<RebuildReminderQueueAction>()() }) } onClose { it?.close() }
    single<SyncTrigger> { get<TriggerSyncAction>() }
    single { InitializeSyncAction(get()) }
    single { SaveTaskSortOptionAction(get()) }
    single { SaveTaskListViewModeAction(get()) }
    single { UpdateTaskStatusAction(get(), get(), get(), get<AccountBoundaryExecutor>(), coordinator = get()) }
    single { SaveThemePreferenceAction(get()) }
    single { SaveTextSizePreferenceAction(get()) }
    single { SaveCalendarViewPreferenceAction(get()) }
    single { SaveCalendarListDisplayModePreferenceAction(get()) }
    single { ClearLocalDataAction(get()) }

    // Sync
    single { AttachmentTombstoneFileCleanup(get(), get(), get()) }
    single<List<FirebaseSyncAdapter>> {
        listOf(
            CategorySyncAdapter(get()), TagSyncAdapter(get()), TaskSyncAdapter(get()),
            AttachmentSyncAdapter(get(), get(), get(), get(), account = get()), TaskTagSyncAdapter(get()),
            NoteSyncAdapter(get()), CountdownSyncAdapter(get()), TaskCompletionSyncAdapter(get()),
            HabitSyncAdapter(get()), HabitCheckSyncAdapter(get()),
        )
    }
    single { ServerSeedExecutor(get()) }
    single {
        // Resolve the active session at execution time so the service can be built before login.
        SyncService(
            adapters = get(),
            accountMutationGate = get(),
            activePass = { get<AccountRepositoryImpl>().activePass() },
            isPristineInboxOnly = { get<AccountCacheInspector>().isPristineInboxOnly() },
            onAuthenticationRejected = { pass -> get<AccountRepositoryImpl>().onAuthenticationRejected(pass) },
            onDestinationChanged = { pass, changed ->
                get<AccountRepositoryImpl>().onDestinationChanged(pass, changed)
            },
        )
    }
    single<ConflictRepository> { ConflictRepositoryImpl(get(), get(), get(), get(), get(), get()) }
    factory { ObserveSyncConflictsUseCase(get(), get(), get()) }
    factory { ResolveSyncConflictAction(get()) }
    factory { RecoverTaskAction(get(), get(), get(), get<AccountBoundaryExecutor>()) }

    // ViewModels
    viewModel { (owner: SyncOwner) ->
        ConflictReviewViewModel(owner, get(), get(), get(), get(), get())
    }
    viewModel {
        AuthViewModel(
            observeAccountSession = get(),
            restoreSessionAction = get(),
            loginAccountAction = get(),
            getBackendConfig = get(),
            testBackendAction = get(),
            switchAccountAction = get(),
            logoutAccountAction = get(),
            startLocalOnlyAction = get(),
            clearLocalDataAction = get(),
            observeTokenStorageWarning = get(),
            prepareLocalUploadAction = get(),
            confirmLocalUploadAction = get(),
            cancelLocalUploadAction = get(),
            resetLegacyCacheAction = get(),
        )
    }
    viewModel {
        TaskFormViewModel(
            get(), get(), get(), get(), get(), get(), get(), get(), get(), get(),
            accountBoundaryExecutor = get<AccountBoundaryExecutor>(),
            setTaskShortlistedAction = get(),
        )
    }
    viewModel { (context: QuickTaskCreationContext) ->
        QuickAddTaskViewModel(
            context = context,
            parser = get(),
            observeAllCategories = get(),
            addTaskAction = get(),
            accountBoundaryExecutor = get(),
        )
    }
    viewModel {
        TaskNotificationViewModel(
            observeTaskById = get(),
            markTaskNotificationDoneAction = get(),
            dismissTaskNotificationAction = get(),
            accountBoundaryExecutor = get<AccountBoundaryExecutor>(),
            dateTimeFormatter = get(),
            localDaySignal = get(),
        )
    }
    viewModel {
        MatrixViewModel(
            get(), get(), get(), get(), get(), get(), get(), get(),
            accountBoundaryExecutor = get<AccountBoundaryExecutor>(),
        )
    }
    viewModel { (filter: TaskListFilter) ->
        TaskListViewModel(
            filter = filter,
            observeTasksForFilter = get(),
            observeAllCategories = get(),
            toggleTaskCompleteAction = get(),
            toggleTaskStarredAction = get(),
            observeTaskSortOption = get(),
            saveTaskSortOptionAction = get(),
            observeTaskListViewMode = get(),
            saveTaskListViewModeAction = get(),
            updateTaskStatusAction = get(),
            observeTaskImageSummaries = get(),
            localDaySignal = get(),
            taskDueTextProvider = get(),
            accountBoundaryExecutor = get<AccountBoundaryExecutor>(),
        )
    }
    viewModel {
        ShortlistViewModel(
            localDaySignal = get(),
            observeShortlist = get(),
            observeAllCategories = get(),
            observeTaskSortOption = get(),
            toggleTaskCompleteAction = get(),
            setTaskShortlistedAction = get(),
            taskDueTextProvider = get(),
            accountBoundaryExecutor = get<AccountBoundaryExecutor>(),
        )
    }
    viewModel {
        TaskOverviewViewModel(
            observeTaskOverviewCounts = get(),
            observeAllCategories = get(),
            addCategoryAction = get(),
            accountBoundaryExecutor = get<AccountBoundaryExecutor>(),
        )
    }
    viewModel {
        CalendarViewModel(
            observeTasksByDay = get(),
            observeAllCountdowns = get(),
            observeAllCategories = get(),
            toggleTaskCompleteAction = get(),
            observeCalendarViewPreference = get(),
            saveCalendarViewPreference = get(),
            observeCalendarListDisplayModePreference = get(),
            saveCalendarListDisplayModePreference = get(),
            localDaySignal = get(),
            accountBoundaryExecutor = get<AccountBoundaryExecutor>(),
            dateTimeFormatter = get(),
        )
    }
    viewModel {
        NoteViewModel(
            observeAllNotes = get(),
            observeNoteById = get(),
            addNoteAction = get(),
            updateNoteAction = get(),
            deleteNoteAction = get(),
            toggleTaskCompleteAction = get(),
            observeAllTags = get(),
            getOrCreateTag = get(),
            observeNoteTaskLinks = get(),
            observeLinkedTasks = get(),
            accountBoundaryExecutor = get<AccountBoundaryExecutor>(),
            dateTimeFormatter = get(),
            localDaySignal = get(),
        )
    }
    viewModel {
        ImportCalendarViewModel(
            get(), get(), get(), accountBoundaryExecutor = get<AccountBoundaryExecutor>(),
        )
    }
    viewModel {
        ImportIcsViewModel(get(), get(), accountBoundaryExecutor = get<AccountBoundaryExecutor>())
    }
    viewModel {
        ImportCsvViewModel(get(), get(), accountBoundaryExecutor = get<AccountBoundaryExecutor>())
    }
    viewModel {
        CountdownViewModel(
            dateTimeFormatter = get(),
            observeAllCountdowns = get(),
            localDaySignal = get(),
        )
    }
    viewModel {
        CountdownFormViewModel(
            addCountdownAction = get(),
            updateCountdownAction = get(),
            deleteCountdownAction = get(),
            observeCountdownByIdUseCase = get(),
            localDaySignal = get(),
            accountBoundaryExecutor = get<AccountBoundaryExecutor>(),
        )
    }
    viewModel {
        AppearanceViewModel(
            observeUiExperience = get(),
            observeThemePreference = get(),
            observeTextSizePreference = get(),
        )
    }
    viewModel {
        SettingsViewModel(
            observeUiExperience = get(),
            observeThemePreference = get(),
            observeTextSizePreference = get(),
            triggerSyncAction = get(),
            saveUiExperienceAction = get(),
            saveThemePreferenceAction = get(),
            saveTextSizePreferenceAction = get(),
            checkNotificationPermission = get(),
            checkCalendarPermission = get(),
            generateCsvExport = get(),
            generateIcsExport = get(),
            accountBoundaryExecutor = get<AccountBoundaryExecutor>(),
        )
    }
    viewModel {
        AppViewModel(
            triggerSyncAction = get(),
            parseIcsUseCase = get(),
            importCalendarEventsAction = get(),
            accountBoundaryExecutor = get<AccountBoundaryExecutor>(),
        )
    }
}
