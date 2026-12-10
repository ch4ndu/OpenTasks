package com.udnahc.opentasks.ui.preview

import androidx.compose.runtime.Composable
import com.udnahc.opentasks.data.model.Countdown
import com.udnahc.opentasks.data.model.CountdownType
import com.udnahc.opentasks.ui.screens.countdown.CreateCountdownContent
import com.udnahc.opentasks.ui.screens.countdown.countdownPreviewDate
import com.udnahc.opentasks.ui.theme.OpenTasksTheme

private const val JULY_17_2026_MILLIS = 1_784_246_400_000L
private val previewCurrentDate = countdownPreviewDate(JULY_17_2026_MILLIS)

@Composable
@LightDarkPreview
private fun CreateCountdownContentPreview() {
    OpenTasksTheme {
        CreateCountdownContent(
            editCountdown = null,
            initialType = CountdownType.COUNTDOWN,
            currentDate = previewCurrentDate,
            onSave = {},
            onBack = {},
            isSaving = false,
        )
    }
}

@Composable
@LightDarkPreview
private fun CreateCountdownEditPreview() {
    OpenTasksTheme {
        CreateCountdownContent(
            editCountdown = Countdown(
                id = "preview-edit",
                title = "Christmas",
                targetDate = 1766620800000L,
                countdownType = CountdownType.HOLIDAY,
            ),
            initialType = CountdownType.HOLIDAY,
            currentDate = previewCurrentDate,
            onSave = {},
            onBack = {},
            isSaving = false,
        )
    }
}
