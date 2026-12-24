package com.udnahc.opentasks.ui.util

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import com.udnahc.opentasks.data.calendar.CalendarPermissionStatus
import com.udnahc.opentasks.data.calendar.IosCalendarProvider
import kotlinx.coroutines.launch

@Composable
actual fun rememberCalendarPermissionLauncher(onResult: (Boolean) -> Unit): () -> Unit {
    val scope = rememberCoroutineScope()
    val provider = remember { IosCalendarProvider() }
    val currentOnResult = rememberUpdatedState(onResult)
    return remember(scope, provider) {
        {
            scope.launch {
                val status = provider.requestPermission()
                currentOnResult.value(status == CalendarPermissionStatus.GRANTED)
            }
        }
    }
}
