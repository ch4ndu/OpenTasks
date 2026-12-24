package com.udnahc.opentasks.widget

import android.annotation.SuppressLint
import android.content.Context

enum class WidgetTheme { DARK, LIGHT, SYSTEM }
enum class WidgetFontSize { SMALL, NORMAL, LARGE }
enum class WidgetFilterType { ALL, TODAY, TOMORROW, NEXT_7_DAYS, CATEGORY }
enum class WidgetSortBy { DATE, PRIORITY, NAME }
enum class WidgetClickAction { OPEN_TASK, GO_TO_LIST }

data class WidgetPreferences(
    val widgetId: Int,
    val theme: WidgetTheme = WidgetTheme.DARK,
    val fontSize: WidgetFontSize = WidgetFontSize.NORMAL,
    val filterType: WidgetFilterType = WidgetFilterType.ALL,
    val filterCategoryId: String? = null,
    val sortBy: WidgetSortBy = WidgetSortBy.DATE,
    val hideDueDate: Boolean = false,
    val onClickAction: WidgetClickAction = WidgetClickAction.OPEN_TASK,
) {
    companion object {
        private fun prefsName(widgetId: Int) = "widget_$widgetId"

        fun load(context: Context, widgetId: Int): WidgetPreferences {
            val sp = context.getSharedPreferences(prefsName(widgetId), Context.MODE_PRIVATE)
            return WidgetPreferences(
                widgetId = widgetId,
                theme = WidgetTheme.entries.firstOrNull {
                    it.name == sp.getString("theme", WidgetTheme.DARK.name)
                } ?: WidgetTheme.DARK,
                fontSize = WidgetFontSize.entries.firstOrNull {
                    it.name == sp.getString("fontSize", WidgetFontSize.NORMAL.name)
                } ?: WidgetFontSize.NORMAL,
                filterType = WidgetFilterType.entries.firstOrNull {
                    it.name == sp.getString("filterType", WidgetFilterType.ALL.name)
                } ?: WidgetFilterType.ALL,
                filterCategoryId = sp.getString("filterCategoryId", null),
                sortBy = WidgetSortBy.entries.firstOrNull {
                    it.name == sp.getString("sortBy", WidgetSortBy.DATE.name)
                } ?: WidgetSortBy.DATE,
                hideDueDate = sp.getBoolean("hideDueDate", false),
                onClickAction = WidgetClickAction.entries.firstOrNull {
                    it.name == sp.getString("onClickAction", WidgetClickAction.OPEN_TASK.name)
                } ?: WidgetClickAction.OPEN_TASK,
            )
        }

        // The widget is refreshed immediately after saving, so asynchronous apply() could expose stale preferences.
        // SharedPreferencesImpl updates its in-memory map before disk flush, so roll back in-memory state if commit() fails.
        @SuppressLint("ApplySharedPref", "UseKtx")
        fun save(context: Context, prefs: WidgetPreferences): Boolean {
            val sp = context.getSharedPreferences(prefsName(prefs.widgetId), Context.MODE_PRIVATE)
            val previousEntries = sp.all.toMap()
            val committed = sp.edit()
                .putString("theme", prefs.theme.name)
                .putString("fontSize", prefs.fontSize.name)
                .putString("filterType", prefs.filterType.name)
                .putString("filterCategoryId", prefs.filterCategoryId)
                .putString("sortBy", prefs.sortBy.name)
                .putBoolean("hideDueDate", prefs.hideDueDate)
                .putString("onClickAction", prefs.onClickAction.name)
                .commit()
            if (!committed) {
                restoreSharedPreferencesCache(sp, previousEntries)
            }
            return committed
        }

        @SuppressLint("UseKtx")
        internal fun restoreSharedPreferencesCache(
            sp: android.content.SharedPreferences,
            previousEntries: Map<String, *>,
        ) {
            val editor = sp.edit().clear()
            for ((key, value) in previousEntries) {
                when (value) {
                    is String -> editor.putString(key, value)
                    is Boolean -> editor.putBoolean(key, value)
                    is Int -> editor.putInt(key, value)
                    is Long -> editor.putLong(key, value)
                    is Float -> editor.putFloat(key, value)
                }
            }
            // apply() runs commitToMemory() synchronously so subsequent in-process reads immediately
            // see the last confirmed values instead of the failed commit's dirty cache entries.
            editor.apply()
        }

        fun delete(context: Context, widgetId: Int) {
            context.deleteSharedPreferences(prefsName(widgetId))
        }
    }
}
