package com.udnahc.opentasks.widget

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.lifecycle.lifecycleScope
import com.udnahc.opentasks.data.auth.AccountBoundary
import com.udnahc.opentasks.data.auth.WidgetAccountGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import opentasks.composeapp.generated.resources.Res
import opentasks.composeapp.generated.resources.week_widget_title
import org.jetbrains.compose.resources.stringResource
import org.lighthousegames.logging.logging
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

private val log = logging("WeekWidgetSettingsActivity")

class WeekWidgetSettingsActivity : ComponentActivity(), KoinComponent {

    private val widgetAccountGate: WidgetAccountGate by inject()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)

        val appWidgetId = intent?.extras?.getInt(
            AppWidgetManager.EXTRA_APPWIDGET_ID,
            AppWidgetManager.INVALID_APPWIDGET_ID,
        ) ?: AppWidgetManager.INVALID_APPWIDGET_ID

        setResult(
            RESULT_CANCELED,
            Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId),
        )

        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) {
            finish()
            return
        }

        lifecycleScope.launch(Dispatchers.IO) {
            val initial = widgetAccountGate.withActiveCacheBoundary { boundary ->
                boundary to CalendarWidgetPreferences.load(this@WeekWidgetSettingsActivity, appWidgetId)
            }
            withContext(Dispatchers.Main) {
                if (initial == null) {
                    finish()
                    return@withContext
                }
                val (openingBoundary, initialPrefs) = initial
                setContent {
                    MaterialTheme(colorScheme = darkColorScheme()) {
                        CalendarWidgetSettingsContent(
                            initialPreferences = initialPrefs,
                            onSave = { prefs -> saveAndFinish(prefs, appWidgetId, openingBoundary) },
                            onCancel = { finish() },
                            title = stringResource(Res.string.week_widget_title),
                            previewContent = { theme, fontSize ->
                                WeekPreviewSection(theme, fontSize)
                            },
                        )
                    }
                }
            }
        }
    }

    private fun saveAndFinish(prefs: CalendarWidgetPreferences, appWidgetId: Int, expected: AccountBoundary) {
        lifecycleScope.launch(Dispatchers.IO) {
            val saved = widgetAccountGate.withActiveCacheBoundary(expected.accountId, expected.boundaryEpoch) { boundary ->
                if (boundary != expected) return@withActiveCacheBoundary null
                CalendarWidgetPreferences.save(this@WeekWidgetSettingsActivity, prefs)
                WeekWidget.refreshWidgetWithinBoundary(this@WeekWidgetSettingsActivity, appWidgetId, boundary)
            }
            withContext(Dispatchers.Main) {
                if (saved != null) {
                    setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId))
                }
                finish()
            }
        }
    }
}
