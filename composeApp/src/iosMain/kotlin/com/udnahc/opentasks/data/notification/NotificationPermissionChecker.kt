package com.udnahc.opentasks.data.notification

import kotlinx.coroutines.suspendCancellableCoroutine
import com.udnahc.opentasks.ExternalLaunchResult
import platform.Foundation.NSURL
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationOpenSettingsURLString
import platform.UserNotifications.UNAuthorizationStatusAuthorized
import platform.UserNotifications.UNAuthorizationStatusProvisional
import platform.UserNotifications.UNUserNotificationCenter
import kotlin.coroutines.resume
import org.lighthousegames.logging.logging

private val log = logging("NotificationPermissionChecker")

actual class NotificationPermissionChecker {
    actual val capability: NotificationCapability = NotificationCapability.SUPPORTED

    actual suspend fun isGranted(): Boolean = suspendCancellableCoroutine { cont ->
        UNUserNotificationCenter.currentNotificationCenter().getNotificationSettingsWithCompletionHandler { settings ->
            if (!cont.isActive) return@getNotificationSettingsWithCompletionHandler
            val status = settings?.authorizationStatus
            cont.resume(status == UNAuthorizationStatusAuthorized || status == UNAuthorizationStatusProvisional)
        }
    }

    actual suspend fun exactReminderStatus(): ExactReminderPermissionStatus =
        ExactReminderPermissionStatus.NOT_REQUIRED

    actual suspend fun openSettings(): ExternalLaunchResult {
        val url = NSURL.URLWithString(UIApplicationOpenSettingsURLString)
            ?: return settingsLaunchFailure()
        return suspendCancellableCoroutine { cont ->
            UIApplication.sharedApplication.openURL(url, options = emptyMap<Any?, Any>()) { success ->
                if (cont.isActive) cont.resume(if (success) ExternalLaunchResult.SUCCESS else settingsLaunchFailure())
            }
        }
    }

    actual suspend fun openExactReminderSettings(): ExternalLaunchResult = ExternalLaunchResult.SUCCESS
}

private fun settingsLaunchFailure(): ExternalLaunchResult {
    log.e { "Settings launch failed" }
    return ExternalLaunchResult.FAILURE
}
