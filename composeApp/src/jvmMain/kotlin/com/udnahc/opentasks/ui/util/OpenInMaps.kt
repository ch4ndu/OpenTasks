package com.udnahc.opentasks.ui.util

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import com.udnahc.opentasks.ExternalLaunchResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Desktop
import java.net.URI
import java.net.URLEncoder
import org.lighthousegames.logging.logging

private val log = logging("OpenInMaps")

@Composable
actual fun rememberOpenInMapsAction(): (String, (ExternalLaunchResult) -> Unit) -> Unit {
    val scope = rememberCoroutineScope()
    return remember(scope) {
        { location, onResult ->
            scope.launch {
                val result = withContext(Dispatchers.IO) {
                    try {
                        if (!Desktop.isDesktopSupported()) {
                            mapsLaunchFailure()
                        } else {
                            val desktop = Desktop.getDesktop()
                            if (!desktop.isSupported(Desktop.Action.BROWSE)) {
                                mapsLaunchFailure()
                            } else {
                                val encoded = URLEncoder.encode(location, "UTF-8")
                                desktop.browse(URI("https://www.google.com/maps/search/$encoded"))
                                ExternalLaunchResult.SUCCESS
                            }
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        mapsLaunchFailure()
                    }
                }
                onResult(result)
            }
        }
    }
}

private fun mapsLaunchFailure(): ExternalLaunchResult {
    log.e { "Maps launch failed" }
    return ExternalLaunchResult.FAILURE
}
