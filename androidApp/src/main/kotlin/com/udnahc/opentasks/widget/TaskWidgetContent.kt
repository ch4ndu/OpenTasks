package com.udnahc.opentasks.widget

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.appwidget.AppWidgetManager
import androidx.glance.GlanceModifier
import androidx.glance.action.clickable
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.lazy.LazyColumn
import androidx.glance.appwidget.lazy.items
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import com.udnahc.opentasks.ACTION_CREATE_TASK
import com.udnahc.opentasks.ACTION_VIEW_LIST
import com.udnahc.opentasks.ACTION_VIEW_TASK
import com.udnahc.opentasks.EXTRA_WIDGET_ACTION
import com.udnahc.opentasks.EXTRA_WIDGET_TASK_ID
import com.udnahc.opentasks.EXTRA_ACCOUNT_ID
import com.udnahc.opentasks.EXTRA_BOUNDARY_EPOCH
import com.udnahc.opentasks.R

private const val PKG = "com.udnahc.opentasks"
private const val MAIN_ACTIVITY = "$PKG.MainActivity"

private fun mainIntent(
    action: String,
    taskId: String? = null,
    accountId: String? = null,
    boundaryEpoch: Long = 0L,
): Intent =
    Intent().apply {
        component = ComponentName(PKG, MAIN_ACTIVITY)
        putExtra(EXTRA_WIDGET_ACTION, action)
        if (taskId != null) putExtra(EXTRA_WIDGET_TASK_ID, taskId)
        if (accountId != null) putExtra(EXTRA_ACCOUNT_ID, accountId)
        putExtra(EXTRA_BOUNDARY_EPOCH, boundaryEpoch)
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
    }

private fun filterPickerIntent(appWidgetId: Int, accountId: String?, boundaryEpoch: Long): Intent =
    Intent().apply {
        component = ComponentName(PKG, "$PKG.widget.WidgetFilterPickerActivity")
        // PendingIntent identity ignores extras. Keep an older rendered action bound to its origin.
        data = Uri.Builder()
            .scheme("opentasks")
            .authority("widget-filter")
            .appendPath(appWidgetId.toString())
            .appendPath(accountId.orEmpty())
            .appendPath(boundaryEpoch.toString())
            .build()
        putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
        if (accountId != null) putExtra(EXTRA_ACCOUNT_ID, accountId)
        putExtra(EXTRA_BOUNDARY_EPOCH, boundaryEpoch)
        flags = Intent.FLAG_ACTIVITY_NEW_TASK
    }

private fun taskSettingsIntent(
    appWidgetId: Int,
    accountId: String?,
    boundaryEpoch: Long,
): Intent =
    Intent().apply {
        component = ComponentName(PKG, "$PKG.widget.WidgetSettingsActivity")
        data = Uri.Builder()
            .scheme("opentasks")
            .authority("widget-settings")
            .appendPath(appWidgetId.toString())
            .appendPath(accountId.orEmpty())
            .appendPath(boundaryEpoch.toString())
            .build()
        putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
        if (accountId != null) putExtra(EXTRA_ACCOUNT_ID, accountId)
        putExtra(EXTRA_BOUNDARY_EPOCH, boundaryEpoch)
        flags = Intent.FLAG_ACTIVITY_NEW_TASK
    }

@Composable
fun TaskWidgetContent(
    tasks: List<WidgetTask>,
    filterLabel: String,
    prefs: WidgetPreferences,
    appWidgetId: Int,
    emptyMessage: String?,
    accountId: String? = null,
    boundaryEpoch: Long = 0L,
) {
    val themeColors = widgetThemeColors(prefs.theme)
    val bgColor = widgetResourceColor(themeColors.background)
    val textColor = widgetResourceColor(themeColors.text)
    val dateColor = widgetResourceColor(R.color.widget_date_red)
    val grayColor = widgetResourceColor(R.color.widget_text_gray)

    val fontSize = when (prefs.fontSize) {
        WidgetFontSize.SMALL -> 12.sp
        WidgetFontSize.NORMAL -> 14.sp
        WidgetFontSize.LARGE -> 16.sp
    }
    val contentFontSize = when (prefs.fontSize) {
        WidgetFontSize.SMALL -> 10.sp
        WidgetFontSize.NORMAL -> 12.sp
        WidgetFontSize.LARGE -> 14.sp
    }

    Column(
        modifier = GlanceModifier
            .fillMaxSize()
            .background(bgColor)
            .let { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) it.cornerRadius(16.dp) else it }
            .padding(12.dp),
    ) {
        // Header
        Row(
            modifier = GlanceModifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "$filterLabel \u25BE",
                style = TextStyle(color = textColor, fontSize = fontSize, fontWeight = FontWeight.Bold),
                modifier = GlanceModifier
                    .padding(5.dp)
                    .defaultWeight()
                    .clickable(actionStartActivity(filterPickerIntent(appWidgetId, accountId, boundaryEpoch))),
            )
            Text(
                text = "+",
                style = TextStyle(color = textColor, fontSize = 20.sp, fontWeight = FontWeight.Bold),
                modifier = GlanceModifier
                    .padding(horizontal = 8.dp)
                    .clickable(actionStartActivity(mainIntent(ACTION_CREATE_TASK, accountId = accountId, boundaryEpoch = boundaryEpoch))),
            )
            Text(
                text = "\u21BB",
                style = TextStyle(color = textColor, fontSize = 20.sp, fontWeight = FontWeight.Bold),
                modifier = GlanceModifier
                    .padding(horizontal = 8.dp)
                    .clickable(actionRunCallback<TaskRefreshCallback>(WidgetBoundaryMarker.actionParameters(accountId, boundaryEpoch))),
            )
            Text(
                text = "\u2699",
                style = TextStyle(color = textColor, fontSize = 20.sp, fontWeight = FontWeight.Bold),
                modifier = GlanceModifier
                    .padding(start = 4.dp)
                    .clickable(actionStartActivity(taskSettingsIntent(appWidgetId, accountId, boundaryEpoch))),
            )
        }

        Spacer(modifier = GlanceModifier.height(8.dp))

        // Task list
        if (tasks.isEmpty() && emptyMessage != null) {
            Box(
                modifier = GlanceModifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = emptyMessage,
                    style = TextStyle(color = grayColor, fontSize = fontSize),
                )
            }
        } else {
            LazyColumn(modifier = GlanceModifier.fillMaxSize()) {
                items(tasks, itemId = { it.id.hashCode().toLong() }) { task ->
                    val clickAction = if (prefs.onClickAction == WidgetClickAction.OPEN_TASK) {
                        actionStartActivity(mainIntent(ACTION_VIEW_TASK, task.id, accountId, boundaryEpoch))
                    } else {
                        actionStartActivity(mainIntent(ACTION_VIEW_LIST, accountId = accountId, boundaryEpoch = boundaryEpoch))
                    }
                    Row(
                        modifier = GlanceModifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                            .clickable(clickAction),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = task.title,
                            style = TextStyle(color = textColor, fontSize = contentFontSize),
                            modifier = GlanceModifier.defaultWeight(),
                            maxLines = 1,
                        )
                        if (!prefs.hideDueDate && task.dateLabel != null) {
                            Text(
                                text = task.dateLabel,
                                style = TextStyle(color = dateColor, fontSize = contentFontSize),
                                modifier = GlanceModifier.padding(start = 8.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}
