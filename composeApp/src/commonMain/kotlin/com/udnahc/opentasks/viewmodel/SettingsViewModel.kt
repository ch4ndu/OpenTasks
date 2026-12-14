package com.udnahc.opentasks.viewmodel

import com.udnahc.opentasks.data.model.UiExperience
import com.udnahc.opentasks.domain.usecase.settings.ObserveUiExperienceUseCase
import com.udnahc.opentasks.domain.action.settings.SaveUiExperienceAction
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.udnahc.opentasks.ExternalLaunchResult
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

    private val _notificationGranted = MutableStateFlow(true)
    val notificationGranted: StateFlow<Boolean> = _notificationGranted.asStateFlow()
    val notificationCapability: NotificationCapability = checkNotificationPermission.capability

    private val _exactReminderStatus = MutableStateFlow(ExactReminderPermissionStatus.NOT_REQUIRED)
    val exactReminderStatus: StateFlow<ExactReminderPermissionStatus> =
        _exactReminderStatus.asStateFlow()

    private val _calendarGranted = MutableStateFlow(false)
    val calendarGranted: StateFlow<Boolean> = _calendarGranted.asStateFlow()

    private val _settingsLaunchFailure = MutableStateFlow<SettingsLaunchFailureEvent?>(null)
    val settingsLaunchFailure: StateFlow<SettingsLaunchFailureEvent?> =
        _settingsLaunchFailure.asStateFlow()
    private var nextSettingsLaunchFailureId = 0L

    private val _exportResult = MutableStateFlow<ExportResult>(ExportResult.Idle)
    val exportResult: StateFlow<ExportResult> = _exportResult.asStateFlow()
    private val _pendingExportNotifications = MutableStateFlow(emptyList<ExportNotification>())
    internal val pendingExportNotifications = _pendingExportNotifications.asStateFlow()
    private val _exportInProgress = MutableStateFlow(false)
    val exportInProgress: StateFlow<Boolean> = _exportInProgress.asStateFlow()
    private var pendingExportCount = 0
    private var exportPreparationJob: Job? = null
    private var exportGeneration = 0L

    fun triggerSync() {
        log.d { "Manual sync triggered" }
        viewModelScope.launch(ioDispatcher) {
            try {
                triggerSyncAction.syncNow()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                log.e { "Sync failed" }
            }
        }
    }

    fun saveUiExperience(experience: UiExperience) {
        launchSettingsOperation { saveUiExperienceAction(experience) }
    }

    fun saveThemePreference(mode: ThemeMode) {
        launchSettingsOperation { saveThemePreferenceAction(mode) }
    }

    fun saveTextSizePreference(preference: TextSizePreference) {
        launchSettingsOperation { saveTextSizePreferenceAction(preference) }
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

    fun openNotificationSettings() {
        if (notificationCapability != NotificationCapability.SUPPORTED || _notificationGranted.value) return
        viewModelScope.launch {
            publishSettingsLaunchResult(
                target = SettingsLaunchTarget.NOTIFICATION_SETTINGS,
                result = checkNotificationPermission.openSettings(),
            )
        }
    }

    fun openExactReminderSettings() {
        if (
            notificationCapability != NotificationCapability.SUPPORTED ||
            _exactReminderStatus.value != ExactReminderPermissionStatus.NOT_GRANTED
        ) return
        viewModelScope.launch {
            publishSettingsLaunchResult(
                target = SettingsLaunchTarget.EXACT_REMINDER_SETTINGS,
                result = checkNotificationPermission.openExactReminderSettings(),
            )
        }
    }

    fun consumeSettingsLaunchFailure(event: SettingsLaunchFailureEvent): Boolean =
        _settingsLaunchFailure.compareAndSet(expect = event, update = null)

    fun recheckPermissions() {
        launchSettingsOperation {
            if (notificationCapability == NotificationCapability.SUPPORTED) {
                _notificationGranted.value = checkNotificationPermission()
                _exactReminderStatus.value = checkNotificationPermission.exactReminderStatus()
            }
            _calendarGranted.value = checkCalendarPermission() == CalendarPermissionStatus.GRANTED
        }
    }

    fun onCalendarPermissionResult(granted: Boolean) {
        _calendarGranted.value = granted
    }

    fun prepareCsvExport(launcher: FileExportLauncher) {
        prepareExport(launcher) {
            val csv = generateCsvExport.generateWithDetails()
            FileExportRequest("opentasks_export.csv", csv.content, "text/csv", csv.itemCount, csv.omissions)
        }
    }

    fun prepareIcsExport(launcher: FileExportLauncher) {
        prepareExport(launcher) {
            val (content, count) = generateIcsExport()
            FileExportRequest("opentasks_export.ics", content, "text/calendar", count)
        }
    }

    private fun prepareExport(
        launcher: FileExportLauncher,
        generate: suspend () -> FileExportRequest,
    ) {
        if (launcher.isBusy || !_exportInProgress.compareAndSet(expect = false, update = true)) return
        clearExportResult()
        val generation = ++exportGeneration
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            var handedOff = false
            try {
                val request = withContext(ioDispatcher) { generate() }
                if (generation != exportGeneration) return@launch
                pendingExportCount = request.itemCount ?: 0
                handedOff = launcher.launch(request)
                if (!handedOff) {
                    publishExportResult(ExportResult.Error)
                    resetExportPreparation()
                }
            } catch (e: CancellationException) {
                if (!handedOff && generation == exportGeneration) resetExportPreparation()
                throw e
            } catch (_: Exception) {
                if (handedOff || generation != exportGeneration) return@launch
                log.e { "Export preparation failed" }
                publishExportResult(ExportResult.Error)
                resetExportPreparation()
            } finally {
                if (generation == exportGeneration) exportPreparationJob = null
            }
        }
        exportPreparationJob = job
        job.start()
    }

    /** Native launchers call this only for nonconfiguration caller abandonment. */
    fun abandonExport() {
        clearExportResult()
        exportGeneration += 1
        val preparation = exportPreparationJob
        exportPreparationJob = null
        resetExportPreparation()
        preparation?.cancel()
    }

    fun onExportResult(result: FileExportResult) {
        publishExportResult(result.toUiResult(pendingExportCount))
        pendingExportCount = 0
        _exportInProgress.value = false
    }

    fun clearExportResult() {
        publishExportResult(ExportResult.Idle)
    }

    private fun publishExportResult(result: ExportResult) {
        _exportResult.value = result
        if (result != ExportResult.Idle) {
            _pendingExportNotifications.update { it + ExportNotification(result) }
        }
    }

    internal fun consumeExportNotification(notification: ExportNotification): Boolean {
        val previous = _pendingExportNotifications.getAndUpdate { pending ->
            if (pending.firstOrNull() === notification) pending.drop(1) else pending
        }
        return previous.firstOrNull() === notification
    }

    private fun resetExportPreparation() {
        pendingExportCount = 0
        _exportInProgress.value = false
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
