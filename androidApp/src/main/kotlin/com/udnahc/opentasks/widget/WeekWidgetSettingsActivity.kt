package com.udnahc.opentasks.widget

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import com.udnahc.opentasks.data.auth.AccountBoundary
import com.udnahc.opentasks.data.auth.AccountBoundaryRejectedException
import com.udnahc.opentasks.data.auth.AccountRepository
import com.udnahc.opentasks.data.auth.WidgetAccountGate
import com.udnahc.opentasks.data.auth.activeBindingOrNull
import com.udnahc.opentasks.data.auth.asAccountBoundary
import com.udnahc.opentasks.data.model.ThemeMode
import com.udnahc.opentasks.ui.theme.OpenTasksTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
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
    private val accountRepository: AccountRepository by inject()
    private val draftModel: CalendarWidgetDraftViewModel by lazy {
        androidx.lifecycle.ViewModelProvider(this)[CalendarWidgetDraftViewModel::class.java]
    }
    private var resumeJob: Job? = null
    private var activeSettings by mutableStateOf<Pair<AccountBoundary, CalendarWidgetPreferences>?>(null)
    private var appWidgetId: Int = AppWidgetManager.INVALID_APPWIDGET_ID
    private var launchOrigin: WidgetLaunchOrigin = WidgetLaunchOrigin.Invalid

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (!draftModel.isSaving) finish()
                }
            },
        )

        appWidgetId = intent?.extras?.getInt(
            AppWidgetManager.EXTRA_APPWIDGET_ID,
            AppWidgetManager.INVALID_APPWIDGET_ID,
        ) ?: AppWidgetManager.INVALID_APPWIDGET_ID
        launchOrigin = resolveWidgetSettingsLaunchOrigin(intent)

        setResult(
            RESULT_CANCELED,
            Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId),
        )

        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID || launchOrigin is WidgetLaunchOrigin.Invalid) {
            finish()
            return
        }

        setContent {
            OpenTasksTheme(themeMode = ThemeMode.DARK) {
                WidgetSaveResultEffect(draftModel) { saved ->
                    if (saved) {
                        setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId))
                    }
                    finish()
                }
                activeSettings?.let { (openingBoundary, initialPrefs) ->
                    key(appWidgetId, openingBoundary) {
                        val activeDraft = draftModel.currentFor(appWidgetId, openingBoundary)
                        val effectivePrefs = activeDraft?.applyTo(initialPrefs) ?: initialPrefs
                        fun updateDraft(transform: CalendarWidgetDraft.() -> CalendarWidgetDraft) {
                            draftModel.update(appWidgetId, openingBoundary, transform)
                        }
                        CalendarWidgetSettingsContent(
                            preferences = effectivePrefs,
                            onThemeChange = { value -> updateDraft { copy(theme = value) } },
                            onFontSizeChange = { value -> updateDraft { copy(fontSize = value) } },
                            onSave = {
                                if (draftModel.isSaving) return@CalendarWidgetSettingsContent
                                val latestDraft = draftModel.currentFor(appWidgetId, openingBoundary)
                                    ?: CalendarWidgetDraft(appWidgetId, openingBoundary)
                                saveAndFinish(latestDraft, appWidgetId, openingBoundary)
                            },
                            onCancel = {
                                if (!draftModel.isSaving) finish()
                            },
                            title = stringResource(Res.string.week_widget_title),
                            previewContent = { theme, fontSize ->
                                WeekPreviewSection(theme, fontSize)
                            },
                            enabled = !draftModel.isSaving,
                            saveFailed = draftModel.saveOutcome == WidgetSettingsSaveOutcome.PERSIST_FAILED,
                        )
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (isFinishing || appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return
        val boundOrigin = (launchOrigin as? WidgetLaunchOrigin.Bound)?.origin
        resumeJob = lifecycleScope.launch {
            val initial = try {
                withContext(Dispatchers.IO) {
                    val loader: suspend (AccountBoundary) -> Pair<AccountBoundary, CalendarWidgetPreferences>? = { boundary ->
                        if (boundOrigin != null && !WidgetBoundaryMarker.matches(boundOrigin, boundary)) {
                            null
                        } else {
                            boundary to CalendarWidgetPreferences.load(this@WeekWidgetSettingsActivity, appWidgetId)
                        }
                    }
                    if (boundOrigin != null) {
                        widgetAccountGate.withActiveCacheBoundary(
                            boundOrigin.accountId,
                            boundOrigin.boundaryEpoch,
                            loader,
                        )
                    } else {
                        widgetAccountGate.withActiveCacheBoundary(loader)
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                log.e(error) { "Failed to load week widget settings for $appWidgetId" }
                null
            }
            val liveBoundary = widgetAccountGate.captureForegroundBoundary()
            if (initial != null && liveBoundary == initial.first &&
                draftModel.bind(appWidgetId, initial.first)
            ) {
                activeSettings = initial
                accountRepository.sessionState.first { state ->
                    val live = state.activeBindingOrNull()?.asAccountBoundary()
                    live != initial.first
                }
            }
            activeSettings = null
            draftModel.markBoundaryRetired()
        }
    }

    override fun onPause() {
        resumeJob?.cancel()
        activeSettings = null
        super.onPause()
    }

    private fun saveAndFinish(draft: CalendarWidgetDraft, appWidgetId: Int, expected: AccountBoundary) {
        val appContext = applicationContext
        draftModel.startSave {
            try {
                widgetAccountGate.withForegroundBoundary(expected) { boundary ->
                    val latestStored = CalendarWidgetPreferences.load(appContext, appWidgetId)
                    val merged = draft.applyTo(latestStored)
                    if (!CalendarWidgetPreferences.save(appContext, merged)) {
                        return@withForegroundBoundary WidgetSettingsSaveOutcome.PERSIST_FAILED
                    }
                    try {
                        WeekWidget.refreshWidgetWithinBoundary(appContext, appWidgetId, boundary)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        log.e(error) { "Week widget preferences persisted for $appWidgetId, but Glance refresh failed" }
                    }
                    WidgetSettingsSaveOutcome.SAVED
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: AccountBoundaryRejectedException) {
                WidgetSettingsSaveOutcome.REJECTED
            } catch (error: Exception) {
                log.e(error) { "Failed to save week widget settings for $appWidgetId" }
                WidgetSettingsSaveOutcome.PERSIST_FAILED
            }
        }
    }
}
