package com.udnahc.opentasks.viewmodel

import com.udnahc.opentasks.data.model.UiExperience
import com.udnahc.opentasks.domain.usecase.settings.ObserveUiExperienceUseCase
import com.udnahc.opentasks.domain.action.settings.SaveUiExperienceAction
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.udnahc.opentasks.ExternalLaunchResult
import com.udnahc.opentasks.data.auth.AccountBoundaryExecutor
import com.udnahc.opentasks.data.auth.AccountBoundaryRejectedException
import com.udnahc.opentasks.data.auth.withForegroundActionBoundary
import com.udnahc.opentasks.data.calendar.CalendarPermissionStatus
import com.udnahc.opentasks.data.model.TextSizePreference
import com.udnahc.opentasks.data.model.ThemeMode
import com.udnahc.opentasks.data.notification.ExactReminderPermissionStatus
import com.udnahc.opentasks.data.notification.NotificationCapability
import com.udnahc.opentasks.data.sync.SyncOutcome
import com.udnahc.opentasks.domain.action.settings.SaveTextSizePreferenceAction
import com.udnahc.opentasks.domain.action.settings.SaveThemePreferenceAction
import com.udnahc.opentasks.domain.action.settings.TriggerSyncAction
import com.udnahc.opentasks.domain.usecase.settings.CheckCalendarPermissionUseCase
import com.udnahc.opentasks.domain.usecase.settings.CheckNotificationPermissionUseCase
import com.udnahc.opentasks.domain.usecase.settings.ObserveTextSizePreferenceUseCase
import com.udnahc.opentasks.domain.usecase.settings.ObserveThemePreferenceUseCase
import com.udnahc.opentasks.domain.usecase.task.GenerateCsvExportUseCase
import com.udnahc.opentasks.domain.usecase.task.GenerateIcsExportUseCase
import com.udnahc.opentasks.data.calendar.CsvReminderOmission
import com.udnahc.opentasks.ui.util.FileExportLauncher
import com.udnahc.opentasks.ui.util.FileExportRequest
import com.udnahc.opentasks.ui.util.FileExportResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.lighthousegames.logging.logging

private val log = logging("SettingsViewModel")

enum class SyncStatus { IDLE, CHECKING, SYNCING, SUCCESS, ERROR, SYNC_ERROR, TOO_LARGE }

sealed class ExportResult {
    data object Idle : ExportResult()
    data class Success(val count: Int, val omissions: Set<CsvReminderOmission> = emptySet()) : ExportResult()
    data object Error : ExportResult()
}

/** Each save owns a distinct notification, even when its result matches the previous one. */
internal class ExportNotification(val result: ExportResult)

enum class SettingsLaunchTarget {
    NOTIFICATION_SETTINGS,
    EXACT_REMINDER_SETTINGS,
}

data class SettingsLaunchFailureEvent(
    val id: Long,
    val target: SettingsLaunchTarget,
)

class SettingsViewModel(
    observeUiExperience: ObserveUiExperienceUseCase,
    observeThemePreference: ObserveThemePreferenceUseCase,
    observeTextSizePreference: ObserveTextSizePreferenceUseCase,
    private val triggerSyncAction: TriggerSyncAction,
    private val saveUiExperienceAction: SaveUiExperienceAction,
    private val saveThemePreferenceAction: SaveThemePreferenceAction,
    private val saveTextSizePreferenceAction: SaveTextSizePreferenceAction,
    private val checkNotificationPermission: CheckNotificationPermissionUseCase,
    private val checkCalendarPermission: CheckCalendarPermissionUseCase,
    private val generateCsvExport: GenerateCsvExportUseCase,
    private val generateIcsExport: GenerateIcsExportUseCase,
    private val accountBoundaryExecutor: AccountBoundaryExecutor? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    val uiExperience = observeUiExperience()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), UiExperience.CLASSIC)

    val themePreference: StateFlow<ThemeMode> = observeThemePreference()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), ThemeMode.SYSTEM)

    val textSizePreference: StateFlow<TextSizePreference> = observeTextSizePreference()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), TextSizePreference.SMALL)

    val syncStatus: StateFlow<SyncStatus> = triggerSyncAction.outcome
        .map(::toSettingsSyncStatus)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), SyncStatus.IDLE)

    val notificationCapability: NotificationCapability = checkNotificationPermission.capability
    private val mutablePermissions = MutableStateFlow(SettingsPermissions())
    internal val permissions = mutablePermissions.asStateFlow()
    private var permissionCheck: Job? = null
    private var calendarPermissionRevision = 0L

    private val _settingsLaunchFailure = MutableStateFlow<SettingsLaunchFailureEvent?>(null)
    val settingsLaunchFailure: StateFlow<SettingsLaunchFailureEvent?> =
        _settingsLaunchFailure.asStateFlow()
    private var nextSettingsLaunchFailureId = 0L

    private val mutableExport = MutableStateFlow(SettingsExportState())
    internal val exportState = mutableExport.asStateFlow()
    private var pendingExportCount = 0
    private var exportPreparationJob: Job? = null
    private var exportGeneration = 0L

    internal fun onIntent(intent: SettingsIntent.Action) {
        when (intent) {
            SettingsIntent.TriggerSync -> triggerSync()
            is SettingsIntent.SaveUiExperience -> launchSettingsOperation { saveUiExperienceAction(intent.experience) }
            is SettingsIntent.SaveThemePreference -> launchSettingsOperation { saveThemePreferenceAction(intent.mode) }
            is SettingsIntent.SaveTextSizePreference -> launchSettingsOperation { saveTextSizePreferenceAction(intent.preference) }
            SettingsIntent.RecheckPermissions -> recheckPermissions()
            is SettingsIntent.CalendarPermissionResult -> {
                calendarPermissionRevision++
                mutablePermissions.update { it.copy(calendarGranted = intent.granted) }
            }
            is SettingsIntent.OpenSettings -> openSettings(intent.target)
            is SettingsIntent.PrepareCsvExport -> prepareCsvExport(intent.launcher)
            is SettingsIntent.PrepareIcsExport -> prepareIcsExport(intent.launcher)
            is SettingsIntent.ExportFinished -> finishExport(intent.result.toUiResult(pendingExportCount))
            SettingsIntent.AbandonExport -> abandonExport()
            SettingsIntent.ClearExportResult -> mutableExport.update { it.copy(result = ExportResult.Idle) }
        }
    }

    internal fun onIntent(intent: SettingsIntent.Acknowledgement): Boolean = when (intent) {
        is SettingsIntent.ConsumeSettingsLaunchFailure -> _settingsLaunchFailure.compareAndSet(intent.event, null)
        is SettingsIntent.ConsumeExportNotification -> {
            val previous = mutableExport.getAndUpdate { it.consume(intent.notification) }
            previous.pendingNotifications.firstOrNull() === intent.notification
        }
    }

    private fun triggerSync() {
        log.d { "Manual sync triggered" }
        val expectedBoundary = accountBoundaryExecutor?.captureAuthenticatedForegroundBoundary()
        if (accountBoundaryExecutor != null && expectedBoundary == null) return
        viewModelScope.launch(ioDispatcher) {
            try {
                if (accountBoundaryExecutor != null && expectedBoundary != null) {
                    accountBoundaryExecutor.withForegroundActionBoundary(expectedBoundary) {
                        triggerSyncAction.syncNow()
                    }
                } else {
                    triggerSyncAction.syncNow()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: AccountBoundaryRejectedException) {
                log.w { "Manual sync skipped because the foreground account boundary changed" }
            } catch (_: Exception) {
                log.e { "Sync failed" }
            }
        }
    }

    private fun launchSettingsOperation(block: suspend () -> Unit) {
        viewModelScope.launch(ioDispatcher) {
            try {
                block()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                log.e(error) { "Settings operation failed" }
            }
        }
    }

    private fun openSettings(target: SettingsLaunchTarget) {
        if (notificationCapability != NotificationCapability.SUPPORTED) return
        val state = permissions.value
        when (target) {
            SettingsLaunchTarget.NOTIFICATION_SETTINGS -> if (state.notificationGranted) return
            SettingsLaunchTarget.EXACT_REMINDER_SETTINGS ->
                if (state.exactReminderStatus != ExactReminderPermissionStatus.NOT_GRANTED) return
        }
        viewModelScope.launch {
            val result = when (target) {
                SettingsLaunchTarget.NOTIFICATION_SETTINGS -> checkNotificationPermission.openSettings()
                SettingsLaunchTarget.EXACT_REMINDER_SETTINGS -> checkNotificationPermission.openExactReminderSettings()
            }
            publishSettingsLaunchResult(target, result)
        }
    }

    private fun recheckPermissions() {
        permissionCheck?.cancel()
        val revision = calendarPermissionRevision
        permissionCheck = viewModelScope.launch {
            try {
                if (notificationCapability == NotificationCapability.SUPPORTED) {
                    val (granted, exact) = withContext(ioDispatcher) {
                        checkNotificationPermission() to checkNotificationPermission.exactReminderStatus()
                    }
                    mutablePermissions.update { it.copy(notificationGranted = granted, exactReminderStatus = exact) }
                }
                val status = withContext(ioDispatcher) { checkCalendarPermission() }
                if (calendarPermissionRevision == revision) {
                    mutablePermissions.update { it.copy(calendarGranted = status == CalendarPermissionStatus.GRANTED) }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                log.e(error) { "Settings operation failed" }
            }
        }
    }

    private fun prepareCsvExport(launcher: FileExportLauncher) {
        prepareExport(launcher) {
            val csv = generateCsvExport.generateWithDetails()
            FileExportRequest("opentasks_export.csv", csv.content, "text/csv", csv.itemCount, csv.omissions)
        }
    }

    private fun prepareIcsExport(launcher: FileExportLauncher) {
        prepareExport(launcher) {
            val (content, count) = generateIcsExport()
            FileExportRequest("opentasks_export.ics", content, "text/calendar", count)
        }
    }

    private fun prepareExport(
        launcher: FileExportLauncher,
        generate: suspend () -> FileExportRequest,
    ) {
        if (launcher.isBusy || mutableExport.getAndUpdate { it.start() }.inProgress) return
        val generation = ++exportGeneration
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            var handedOff = false
            try {
                val request = withContext(ioDispatcher) { generate() }
                if (generation != exportGeneration) return@launch
                pendingExportCount = request.itemCount ?: 0
                handedOff = launcher.launch(request)
                if (!handedOff && generation == exportGeneration) finishExport(ExportResult.Error)
            } catch (e: CancellationException) {
                if (!handedOff && generation == exportGeneration) finishExport(ExportResult.Idle)
                throw e
            } catch (_: Exception) {
                if (handedOff || generation != exportGeneration) return@launch
                log.e { "Export preparation failed" }
                finishExport(ExportResult.Error)
            } finally {
                if (generation == exportGeneration) exportPreparationJob = null
            }
        }
        exportPreparationJob = job
        job.start()
    }

    /** Native launchers call this only for nonconfiguration caller abandonment. */
    private fun abandonExport() {
        exportGeneration += 1
        val preparation = exportPreparationJob
        exportPreparationJob = null
        finishExport(ExportResult.Idle)
        preparation?.cancel()
    }

    private fun finishExport(result: ExportResult) {
        pendingExportCount = 0
        mutableExport.update { it.finish(result) }
    }

    private fun publishSettingsLaunchResult(
        target: SettingsLaunchTarget,
        result: ExternalLaunchResult,
    ) {
        if (result == ExternalLaunchResult.SUCCESS) return
        nextSettingsLaunchFailureId += 1
        _settingsLaunchFailure.value = SettingsLaunchFailureEvent(
            id = nextSettingsLaunchFailureId,
            target = target,
        )
    }
}

internal fun FileExportResult.toUiResult(count: Int): ExportResult = when (this) {
    is FileExportResult.Completed -> ExportResult.Success(itemCount ?: count, omissions)
    FileExportResult.Cancelled -> ExportResult.Idle
    is FileExportResult.Error -> ExportResult.Error
}

internal fun toSettingsSyncStatus(outcome: SyncOutcome): SyncStatus = when (outcome) {
    SyncOutcome.Idle -> SyncStatus.IDLE
    SyncOutcome.Syncing -> SyncStatus.SYNCING
    SyncOutcome.Success -> SyncStatus.SUCCESS
    SyncOutcome.TooLarge -> SyncStatus.TOO_LARGE
    SyncOutcome.Failed,
    SyncOutcome.ReauthenticationRequired -> SyncStatus.SYNC_ERROR
}
