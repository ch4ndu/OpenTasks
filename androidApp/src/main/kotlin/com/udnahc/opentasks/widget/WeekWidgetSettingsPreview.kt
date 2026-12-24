package com.udnahc.opentasks.widget

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.udnahc.opentasks.ui.theme.OpenTasksTheme
import com.udnahc.opentasks.ui.theme.PriorityMedium
import opentasks.composeapp.generated.resources.Res
import opentasks.composeapp.generated.resources.widget_preview_week_range
import opentasks.composeapp.generated.resources.widget_preview_week_task_1
import opentasks.composeapp.generated.resources.widget_preview_week_task_2
import opentasks.composeapp.generated.resources.widget_preview_week_task_3
import org.jetbrains.compose.resources.stringResource

private val WEEK_PREVIEW_DAY_HEADERS = listOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat")
private val WEEK_PREVIEW_DAY_NUMBERS = listOf(23, 24, 25, 26, 27, 28, 29)
private val WEEK_PREVIEW_TASK_DAYS = setOf(1, 3, 4)

@Composable
fun WeekPreviewSection(
    theme: WidgetTheme,
    fontSize: WidgetFontSize,
) {
    val dimens = OpenTasksTheme.dimens
    val palette = rememberWidgetPreviewPalette(theme)
    val dividerColor = Color(0x80888888)
    val taskBgColor = PriorityMedium.copy(alpha = 0.3f)
    val taskTextColor = PriorityMedium

    val titleSp = when (fontSize) {
        WidgetFontSize.SMALL -> 10.sp
        WidgetFontSize.NORMAL -> 12.sp
        WidgetFontSize.LARGE -> 14.sp
    }
    val daySp = when (fontSize) {
        WidgetFontSize.SMALL -> 10.sp
        WidgetFontSize.NORMAL -> 11.sp
        WidgetFontSize.LARGE -> 13.sp
    }
    val headerSp = when (fontSize) {
        WidgetFontSize.SMALL -> 6.sp
        WidgetFontSize.NORMAL -> 7.sp
        WidgetFontSize.LARGE -> 9.sp
    }
    val taskSp = when (fontSize) {
        WidgetFontSize.SMALL -> 7.sp
        WidgetFontSize.NORMAL -> 8.sp
        WidgetFontSize.LARGE -> 10.sp
    }

    val todayIndex = 4
    val task1 = stringResource(Res.string.widget_preview_week_task_1)
    val task2 = stringResource(Res.string.widget_preview_week_task_2)
    val task3 = stringResource(Res.string.widget_preview_week_task_3)
    val taskNames = remember(task1, task2, task3) {
        mapOf(1 to task1, 3 to task2, 4 to task3)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(dimens.cornerXLarge))
            .background(palette.background)
            .padding(dimens.paddingSmall),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(32.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Spacer(modifier = Modifier.width(40.dp))
            Text(
                text = "\u25C2",
                color = palette.text,
                fontSize = 14.sp,
                modifier = Modifier.padding(horizontal = dimens.paddingSmall),
            )
            Text(
                text = stringResource(Res.string.widget_preview_week_range),
                color = palette.text,
                fontSize = titleSp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
                textAlign = TextAlign.Center,
            )
            Text(
                text = "\u25B8",
                color = palette.text,
                fontSize = 14.sp,
                modifier = Modifier.padding(horizontal = dimens.paddingSmall),
            )
            Spacer(modifier = Modifier.width(40.dp))
        }

        Spacer(modifier = Modifier.height(dimens.paddingTiny))

        Row(modifier = Modifier.fillMaxWidth()) {
            WEEK_PREVIEW_DAY_HEADERS.forEachIndexed { index, header ->
                if (index > 0) {
                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .height(dimens.minimumInteractiveTargetSize)
                            .background(dividerColor),
                    )
                }

                val isToday = index == todayIndex
                val hasTask = index in WEEK_PREVIEW_TASK_DAYS

                Column(
                    modifier = Modifier.weight(1f),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    if (isToday) {
                        Column(
                            modifier = Modifier
                                .clip(RoundedCornerShape(dimens.cornerMedium))
                                .background(palette.accent)
                                .padding(horizontal = 1.dp, vertical = 1.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(
                                text = header,
                                color = Color.White,
                                fontSize = headerSp,
                                fontWeight = FontWeight.Bold,
                                textAlign = TextAlign.Center,
                            )
                            Text(
                                text = "${WEEK_PREVIEW_DAY_NUMBERS[index]}",
                                color = Color.White,
                                fontSize = daySp,
                                fontWeight = FontWeight.Bold,
                                textAlign = TextAlign.Center,
                            )
                        }
                    } else {
                        Text(
                            text = header,
                            color = palette.subtle,
                            fontSize = headerSp,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            text = "${WEEK_PREVIEW_DAY_NUMBERS[index]}",
                            color = palette.text,
                            fontSize = daySp,
                            textAlign = TextAlign.Center,
                        )
                    }

                    if (hasTask) {
                        Text(
                            text = taskNames[index] ?: "",
                            color = taskTextColor,
                            fontSize = taskSp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(2.dp))
                                .background(taskBgColor)
                                .padding(horizontal = 1.dp),
                        )
                    }
                }
            }
        }
    }
}
