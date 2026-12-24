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
import com.udnahc.opentasks.data.model.Category
import com.udnahc.opentasks.data.model.ThemeMode
import com.udnahc.opentasks.ui.theme.OpenTasksTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.lighthousegames.logging.logging
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

private val log = logging("WidgetSettingsActivity")

class WidgetSettingsActivity : ComponentActivity(), KoinComponent {

    private val widgetAccountGate: WidgetAccountGate by inject()
    private val accountRepository: AccountRepository by inject()
    private val draftModel: TaskWidgetDraftViewModel by lazy {
        androidx.lifecycle.ViewModelProvider(this)[TaskWidgetDraftViewModel::class.java]
    }
    private var resumeJob: Job? = null
    private var activeSettings by mutableStateOf<InitialSettings?>(null)
    private var appWidgetId: Int = AppWidgetManager.INVALID_APPWIDGET_ID
    private var launchOrigin: WidgetLaunchOrigin = WidgetLaunchOrigin.Invalid

    private data class InitialSettings(
        val boundary: AccountBoundary,
        val prefs: WidgetPreferences,
        val categories: List<Category>,
        val categoryIds: Set<String>,
        val categoryNamesById: Map<String, String>,
    )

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

        // Set RESULT_CANCELED initially so if user backs out, the widget won't be added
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
                activeSettings?.let { initial ->
                    key(appWidgetId, initial.boundary) {
                        val activeDraft = draftModel.currentFor(appWidgetId, initial.boundary)
                        val displayPrefs = (activeDraft ?: TaskWidgetDraft(appWidgetId, initial.boundary))
                            .displayPreferences(initial.prefs, initial.categoryIds)
                        fun updateDraft(transform: TaskWidgetDraft.() -> TaskWidgetDraft) {
                            draftModel.update(appWidgetId, initial.boundary, transform)
                        }
                        WidgetSettingsContent(
                            preferences = displayPrefs,
                            categories = initial.categories,
                            onThemeChange = { value -> updateDraft { copy(theme = value) } },
                            onFontSizeChange = { value -> updateDraft { copy(fontSize = value) } },
                            onFilterChange = { type, categoryId ->
                                updateDraft {
                                    copy(
                                        filterEdited = true,
                                        filterType = type,
                                        filterCategoryId = categoryId,
                                    )
                                }
                            },
                            onSortByChange = { value -> updateDraft { copy(sortBy = value) } },
                            onHideDueDateChange = { value -> updateDraft { copy(hideDueDate = value) } },
                            onClickActionChange = { value -> updateDraft { copy(onClickAction = value) } },
                            onSave = {
                                if (draftModel.isSaving) return@WidgetSettingsContent
                                val latestDraft = draftModel.currentFor(appWidgetId, initial.boundary)
                                    ?: TaskWidgetDraft(appWidgetId, initial.boundary)
                                saveAndFinish(latestDraft, appWidgetId, initial.boundary)
                            },
                            onCancel = {
                                if (!draftModel.isSaving) finish()
                            },
                            enabled = !draftModel.isSaving,
                            saveFailed = draftModel.saveOutcome == WidgetSettingsSaveOutcome.PERSIST_FAILED,
                            categoryNamesById = initial.categoryNamesById,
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
                    val loader: suspend (AccountBoundary) -> InitialSettings? = { boundary ->
                        if (boundOrigin != null && !WidgetBoundaryMarker.matches(boundOrigin, boundary)) {
                            null
                        } else {
                            val categories = WidgetDataProvider().getCategoriesWithinBoundary()
                            InitialSettings(
                                boundary = boundary,
                                prefs = WidgetPreferences.load(this@WidgetSettingsActivity, appWidgetId),
                                categories = categories,
                                categoryIds = categories.mapTo(mutableSetOf()) { it.id },
                                categoryNamesById = categories.associate { it.id to it.name },
                            )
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
                log.e(error) { "Failed to load widget settings for $appWidgetId" }
                null
            }
            val liveBoundary = widgetAccountGate.captureForegroundBoundary()
            if (initial != null && liveBoundary == initial.boundary &&
                draftModel.bind(appWidgetId, initial.boundary)
            ) {
                activeSettings = initial
                accountRepository.sessionState.first { state ->
                    val live = state.activeBindingOrNull()?.asAccountBoundary()
                    live != initial.boundary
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

    private fun saveAndFinish(draft: TaskWidgetDraft, appWidgetId: Int, expected: AccountBoundary) {
        val appContext = applicationContext
        draftModel.startSave {
            try {
                widgetAccountGate.withForegroundBoundary(expected) { boundary ->
                    val latestStored = WidgetPreferences.load(appContext, appWidgetId)
                    val latestCategories = WidgetDataProvider().getCategoriesWithinBoundary()
                    val merged = draft.applyTo(latestStored, latestCategories)
                    if (!WidgetPreferences.save(appContext, merged)) {
                        return@withForegroundBoundary WidgetSettingsSaveOutcome.PERSIST_FAILED
                    }
                    try {
                        TaskWidget.refreshWidgetWithinBoundary(appContext, appWidgetId, boundary)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        log.e(error) { "Widget preferences persisted for $appWidgetId, but Glance refresh failed" }
                    }
                    WidgetSettingsSaveOutcome.SAVED
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: AccountBoundaryRejectedException) {
                WidgetSettingsSaveOutcome.REJECTED
            } catch (error: Exception) {
                log.e(error) { "Failed to save widget settings for $appWidgetId" }
                WidgetSettingsSaveOutcome.PERSIST_FAILED
            }
        }
    }
}
