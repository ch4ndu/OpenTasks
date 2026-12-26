package com.udnahc.opentasks.widget

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.udnahc.opentasks.ui.theme.OpenTasksTheme
import opentasks.composeapp.generated.resources.Res
import opentasks.composeapp.generated.resources.calendar_widget_title
import opentasks.composeapp.generated.resources.widget_preview_month_sample
import opentasks.composeapp.generated.resources.widget_setting_font_size
import opentasks.composeapp.generated.resources.widget_setting_theme
import opentasks.composeapp.generated.resources.widget_settings_section_appearance
import org.jetbrains.compose.resources.stringResource

private val CALENDAR_PREVIEW_DAY_HEADERS = listOf("S", "M", "T", "W", "T", "F", "S")
private val CALENDAR_PREVIEW_DAYS = listOf(
    listOf(1, 2, 3, 4, 5, 6, 7),
    listOf(8, 9, 10, 11, 12, 13, 14),
    listOf(15, 16, 17, 18, 19, 20, 21),
    listOf(22, 23, 24, 25, 26, 27, 28),
    listOf(29, 30, 31, 0, 0, 0, 0),
)
private val CALENDAR_PREVIEW_TASK_DAYS = setOf(5, 12, 18, 26, 30)

@Composable
fun CalendarWidgetSettingsContent(
    preferences: CalendarWidgetPreferences,
    onThemeChange: (WidgetTheme) -> Unit,
    onFontSizeChange: (WidgetFontSize) -> Unit,
    onSave: () -> Unit,
    onCancel: () -> Unit,
    title: String? = null,
    previewContent: (@Composable (WidgetTheme, WidgetFontSize) -> Unit)? = null,
    enabled: Boolean = true,
    saveFailed: Boolean = false,
) {
    val dimens = OpenTasksTheme.dimens
    val theme = preferences.theme
    val fontSize = preferences.fontSize
    val screenTitle = title ?: stringResource(Res.string.calendar_widget_title)
    val themeOptions = rememberWidgetThemeOptions()
    val fontSizeOptions = rememberWidgetFontSizeOptions()

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Column {
                WidgetSettingsTopBar(
                    title = screenTitle,
                    onCancel = onCancel,
                    onSave = onSave,
                    enabled = enabled,
                )
                if (saveFailed) WidgetSaveError()
            }
        },
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = dimens.paddingXLarge),
        ) {
            if (previewContent != null) {
                previewContent(theme, fontSize)
            } else {
                CalendarPreviewSection(theme = theme, fontSize = fontSize)
            }

            Spacer(modifier = Modifier.height(dimens.spacerXLarge))

            WidgetSettingsSectionHeader(title = stringResource(Res.string.widget_settings_section_appearance))
            WidgetSettingsCard {
                WidgetDropdownSettingRow(
                    label = stringResource(Res.string.widget_setting_theme),
                    currentValue = theme.displayName(),
                    options = themeOptions,
                    onSelect = { onThemeChange(WidgetTheme.valueOf(it)) },
                    enabled = enabled,
                )
                WidgetSettingsDivider()
                WidgetDropdownSettingRow(
                    label = stringResource(Res.string.widget_setting_font_size),
                    currentValue = fontSize.displayName(),
                    options = fontSizeOptions,
                    onSelect = { onFontSizeChange(WidgetFontSize.valueOf(it)) },
                    enabled = enabled,
                )
            }

            Spacer(modifier = Modifier.height(dimens.spacerXXLarge))
        }
    }
}

@Composable
private fun CalendarPreviewSection(
    theme: WidgetTheme,
    fontSize: WidgetFontSize,
) {
    val dimens = OpenTasksTheme.dimens
    val palette = rememberWidgetPreviewPalette(theme)

    val titleSp = when (fontSize) {
        WidgetFontSize.SMALL -> 11.sp
        WidgetFontSize.NORMAL -> 13.sp
        WidgetFontSize.LARGE -> 15.sp
    }
    val daySp = when (fontSize) {
        WidgetFontSize.SMALL -> 10.sp
        WidgetFontSize.NORMAL -> 11.sp
        WidgetFontSize.LARGE -> 13.sp
    }
    val headerSp = when (fontSize) {
        WidgetFontSize.SMALL -> 9.sp
        WidgetFontSize.NORMAL -> 10.sp
        WidgetFontSize.LARGE -> 12.sp
    }

    val todayDay = 26

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(dimens.cornerXLarge))
            .background(palette.background)
            .padding(dimens.paddingMedium),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = "\u25C2", color = palette.text, fontSize = 16.sp)
            Text(
                text = stringResource(Res.string.widget_preview_month_sample),
                color = palette.text,
                fontSize = titleSp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
                textAlign = TextAlign.Center,
            )
            Text(text = "\u25B8", color = palette.text, fontSize = 16.sp)
            Text(
                text = " \u22EE",
                color = palette.text,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
            )
        }

        Spacer(modifier = Modifier.height(dimens.spacerSmall))

        Row(modifier = Modifier.fillMaxWidth()) {
            CALENDAR_PREVIEW_DAY_HEADERS.forEach { header ->
                Text(
                    text = header,
                    color = palette.subtle,
                    fontSize = headerSp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                    textAlign = TextAlign.Center,
                )
            }
        }

        Spacer(modifier = Modifier.height(dimens.paddingTiny))

        CALENDAR_PREVIEW_DAYS.forEach { week ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = dimens.paddingTiny),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                week.forEach { day ->
                    if (day == 0) {
                        Text(
                            text = "",
                            fontSize = daySp,
                            modifier = Modifier.weight(1f),
                        )
                    } else if (day == todayDay) {
                        Box(
                            modifier = Modifier.weight(1f),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(22.dp)
                                    .clip(CircleShape)
                                    .background(palette.accent),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = if (day in CALENDAR_PREVIEW_TASK_DAYS) "$day\u2022" else "$day",
                                    color = Color.White,
                                    fontSize = daySp,
                                    fontWeight = FontWeight.Bold,
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                    } else {
                        Text(
                            text = if (day in CALENDAR_PREVIEW_TASK_DAYS) "$day\u2022" else "$day",
                            color = if (day in CALENDAR_PREVIEW_TASK_DAYS) palette.accent else palette.text,
                            fontSize = daySp,
                            modifier = Modifier.weight(1f),
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        }
    }
}
