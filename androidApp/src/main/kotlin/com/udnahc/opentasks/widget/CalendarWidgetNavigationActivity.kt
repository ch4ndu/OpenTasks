package com.udnahc.opentasks.widget

import android.appwidget.AppWidgetManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.udnahc.opentasks.EXTRA_ACCOUNT_ID
import com.udnahc.opentasks.EXTRA_BOUNDARY_EPOCH
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.lighthousegames.logging.logging

private val log = logging("CalendarWidgetNav")

class CalendarWidgetNavigationActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val appWidgetId = intent.getIntExtra(
            "appWidgetId",
            AppWidgetManager.INVALID_APPWIDGET_ID,
        )
        val delta = intent.getIntExtra("delta", 0)

        val origin = WidgetBoundaryMarker.filterOrigin(
            intent.getStringExtra(EXTRA_ACCOUNT_ID),
            intent.getLongExtra(EXTRA_BOUNDARY_EPOCH, 0L),
        )
        if (origin == null || appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID || delta !in listOf(-1, 1)) {
            finish()
            return
        }

        log.d { "Navigating month: widget=$appWidgetId, delta=$delta" }

        lifecycleScope.launch(Dispatchers.IO) {
            CalendarWidget.navigateMonth(this@CalendarWidgetNavigationActivity, appWidgetId, delta, origin)
            withContext(Dispatchers.Main) { finish() }
        }
    }
}
