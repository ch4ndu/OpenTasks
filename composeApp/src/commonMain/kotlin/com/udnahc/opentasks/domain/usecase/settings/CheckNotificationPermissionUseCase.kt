package com.udnahc.opentasks.domain.usecase.settings

import com.udnahc.opentasks.ExternalLaunchResult
import com.udnahc.opentasks.data.notification.ExactReminderPermissionStatus
import com.udnahc.opentasks.data.notification.NotificationCapability
import com.udnahc.opentasks.data.notification.NotificationPermissionChecker

class CheckNotificationPermissionUseCase(
    private val notificationPermissionChecker: NotificationPermissionChecker,
    val capability: NotificationCapability = notificationPermissionChecker.capability,
    private val isGranted: suspend () -> Boolean = notificationPermissionChecker::isGranted,
    openSettings: suspend () -> ExternalLaunchResult = notificationPermissionChecker::openSettings,
) {
    private val launchSettings = openSettings

    suspend operator fun invoke(): Boolean = isGranted()

    suspend fun exactReminderStatus(): ExactReminderPermissionStatus =
        notificationPermissionChecker.exactReminderStatus()

    suspend fun openSettings(): ExternalLaunchResult = launchSettings()

    suspend fun openExactReminderSettings(): ExternalLaunchResult =
        notificationPermissionChecker.openExactReminderSettings()
}
