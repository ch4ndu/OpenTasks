package com.udnahc.opentasks.ui.util

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.udnahc.opentasks.ExternalLaunchResult
import platform.Foundation.NSURLComponents
import platform.Foundation.NSURLQueryItem
import platform.UIKit.UIApplication
import org.lighthousegames.logging.logging

private val log = logging("OpenInMaps")

@Composable
actual fun rememberOpenInMapsAction(): (String, (ExternalLaunchResult) -> Unit) -> Unit {
    return remember {
        { location, onResult ->
            val url = NSURLComponents().apply {
                scheme = "maps"
                host = ""
                queryItems = listOf(NSURLQueryItem(name = "q", value = location))
            }.URL
            if (url == null) {
                onResult(mapsLaunchFailure())
            } else {
                UIApplication.sharedApplication.openURL(url, options = emptyMap<Any?, Any>()) { success ->
                    onResult(if (success) ExternalLaunchResult.SUCCESS else mapsLaunchFailure())
                }
            }
        }
    }
}

private fun mapsLaunchFailure(): ExternalLaunchResult {
    log.e { "Maps launch failed" }
    return ExternalLaunchResult.FAILURE
}
