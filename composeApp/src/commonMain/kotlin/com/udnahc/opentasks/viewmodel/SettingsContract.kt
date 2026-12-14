package com.udnahc.opentasks.viewmodel

import com.udnahc.opentasks.data.model.TextSizePreference
import com.udnahc.opentasks.data.model.ThemeMode
import com.udnahc.opentasks.data.model.UiExperience
import com.udnahc.opentasks.data.notification.ExactReminderPermissionStatus
import com.udnahc.opentasks.ui.util.FileExportLauncher
import com.udnahc.opentasks.ui.util.FileExportResult

internal sealed interface SettingsIntent {
    sealed interface Action : SettingsIntent
    sealed interface Acknowledgement : SettingsIntent

    data object TriggerSync : Action
    data class SaveUiExperience(val experience: UiExperience) : Action
    data class SaveThemePreference(val mode: ThemeMode) : Action
    data class SaveTextSizePreference(val preference: TextSizePreference) : Action
    data object RecheckPermissions : Action
    data class CalendarPermissionResult(val granted: Boolean) : Action
    data class OpenSettings(val target: SettingsLaunchTarget) : Action
    data class PrepareCsvExport(val launcher: FileExportLauncher) : Action
    data class PrepareIcsExport(val launcher: FileExportLauncher) : Action
    data class ExportFinished(val result: FileExportResult) : Action
    data object AbandonExport : Action
    data object ClearExportResult : Action
    data class ConsumeSettingsLaunchFailure(val event: SettingsLaunchFailureEvent) : Acknowledgement
    data class ConsumeExportNotification(val notification: ExportNotification) : Acknowledgement
}

internal data class SettingsPermissions(
    val notificationGranted: Boolean = true,
    val exactReminderStatus: ExactReminderPermissionStatus = ExactReminderPermissionStatus.NOT_REQUIRED,
    val calendarGranted: Boolean = false,
)

internal data class SettingsExportState(
    val inProgress: Boolean = false,
    val result: ExportResult = ExportResult.Idle,
    val pendingNotifications: List<ExportNotification> = emptyList(),
) {
    fun start(): SettingsExportState =
        if (inProgress) this else copy(inProgress = true, result = ExportResult.Idle)

    fun finish(outcome: ExportResult): SettingsExportState = copy(
        inProgress = false,
        result = outcome,
        pendingNotifications = if (outcome == ExportResult.Idle) pendingNotifications
            else pendingNotifications + ExportNotification(outcome),
    )

    fun consume(notification: ExportNotification): SettingsExportState =
        if (pendingNotifications.firstOrNull() === notification) copy(pendingNotifications = pendingNotifications.drop(1))
        else this
}
