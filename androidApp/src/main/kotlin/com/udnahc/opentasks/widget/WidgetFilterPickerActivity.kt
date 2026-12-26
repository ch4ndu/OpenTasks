package com.udnahc.opentasks.widget

import android.appwidget.AppWidgetManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.lifecycleScope
import com.udnahc.opentasks.EXTRA_ACCOUNT_ID
import com.udnahc.opentasks.EXTRA_BOUNDARY_EPOCH
import com.udnahc.opentasks.data.auth.AccountBoundary
import com.udnahc.opentasks.data.auth.AccountBoundaryRejectedException
import com.udnahc.opentasks.data.auth.AccountRepository
import com.udnahc.opentasks.data.auth.WidgetAccountGate
import com.udnahc.opentasks.data.auth.activeBindingOrNull
import com.udnahc.opentasks.data.auth.asAccountBoundary
import com.udnahc.opentasks.data.model.Category
import com.udnahc.opentasks.data.model.ThemeMode
import com.udnahc.opentasks.ui.theme.OpenTasksTheme
import com.udnahc.opentasks.widget.WidgetBoundaryMarker.ifCurrent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import opentasks.composeapp.generated.resources.Res
import opentasks.composeapp.generated.resources.cancel
import opentasks.composeapp.generated.resources.ic_check
import opentasks.composeapp.generated.resources.widget_filter_picker_title
import opentasks.composeapp.generated.resources.widget_filter_all
import opentasks.composeapp.generated.resources.widget_filter_next_7_days
import opentasks.composeapp.generated.resources.widget_filter_today
import opentasks.composeapp.generated.resources.widget_filter_tomorrow
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource
import org.lighthousegames.logging.logging
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

private val log = logging("WidgetFilterPicker")

private data class FilterOption(
    val key: String,
    val label: String,
    val type: WidgetFilterType,
    val categoryId: String? = null,
)

class WidgetFilterPickerActivity : ComponentActivity(), KoinComponent {

    private val widgetAccountGate: WidgetAccountGate by inject()
    private val accountRepository: AccountRepository by inject()
    private val pickerModel: WidgetFilterPickerViewModel by lazy {
        androidx.lifecycle.ViewModelProvider(this)[WidgetFilterPickerViewModel::class.java]
    }
    private var resumeJob: Job? = null
    private var picker by mutableStateOf<PickerData?>(null)
    private data class PickerData(
        val boundary: AccountBoundary,
        val prefs: WidgetPreferences,
        val categoryOptions: List<FilterOption>,
    )

    private val widgetId by lazy {
        intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
    }
    private val origin by lazy {
        WidgetBoundaryMarker.filterOrigin(
            intent.getStringExtra(EXTRA_ACCOUNT_ID),
            intent.getLongExtra(EXTRA_BOUNDARY_EPOCH, 0L),
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (!pickerModel.isSaving) finish()
                }
            },
        )

        if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID || origin == null) {
            finish()
            return
        }

        setContent {
            OpenTasksTheme(themeMode = ThemeMode.DARK) {
                WidgetSaveResultEffect(pickerModel) { finish() }
                picker?.let { FilterPickerContent(it.boundary, it.prefs, it.categoryOptions) }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val expected = origin ?: return
        if (isFinishing) return
        resumeJob = lifecycleScope.launch {
            val data = try {
                withContext(Dispatchers.IO) {
                    widgetAccountGate.withActiveCacheBoundary(expected.accountId, expected.boundaryEpoch) { boundary ->
                        expected.ifCurrent(boundary) {
                            val categories = WidgetDataProvider().getCategoriesWithinBoundary()
                            PickerData(
                                boundary = boundary,
                                prefs = WidgetPreferences.load(this@WidgetFilterPickerActivity, widgetId),
                                categoryOptions = categories.map { cat ->
                                    FilterOption(
                                        key = "category:${cat.id}",
                                        label = cat.name,
                                        type = WidgetFilterType.CATEGORY,
                                        categoryId = cat.id,
                                    )
                                },
                            )
                        }
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                log.e(error) { "Failed to load widget filter picker for $widgetId" }
                null
            }
            val liveBoundary = widgetAccountGate.captureForegroundBoundary()
            if (data != null && liveBoundary == data.boundary &&
                pickerModel.bind(widgetId, data.boundary)
            ) {
                picker = data
                accountRepository.sessionState.first { state ->
                    val live = state.activeBindingOrNull()?.asAccountBoundary()
                    live != data.boundary
                }
            }
            picker = null
            pickerModel.markBoundaryRetired()
        }
    }

    override fun onPause() {
        resumeJob?.cancel()
        picker = null
        super.onPause()
    }

    @Composable
    private fun FilterPickerContent(
        openingBoundary: AccountBoundary,
        prefs: WidgetPreferences,
        categoryOptions: List<FilterOption>,
    ) {
        val selectedFilterType = prefs.filterType
        val selectedCategoryId = prefs.filterCategoryId
        val allLabel = stringResource(Res.string.widget_filter_all)
        val todayLabel = stringResource(Res.string.widget_filter_today)
        val tomorrowLabel = stringResource(Res.string.widget_filter_tomorrow)
        val next7DaysLabel = stringResource(Res.string.widget_filter_next_7_days)
        val staticOptions = remember(allLabel, todayLabel, tomorrowLabel, next7DaysLabel) {
            listOf(
                FilterOption(
                    key = "filter:${WidgetFilterType.ALL.name}",
                    label = allLabel,
                    type = WidgetFilterType.ALL,
                ),
                FilterOption(
                    key = "filter:${WidgetFilterType.TODAY.name}",
                    label = todayLabel,
                    type = WidgetFilterType.TODAY,
                ),
                FilterOption(
                    key = "filter:${WidgetFilterType.TOMORROW.name}",
                    label = tomorrowLabel,
                    type = WidgetFilterType.TOMORROW,
                ),
                FilterOption(
                    key = "filter:${WidgetFilterType.NEXT_7_DAYS.name}",
                    label = next7DaysLabel,
                    type = WidgetFilterType.NEXT_7_DAYS,
                ),
            )
        }
        val allOptions = remember(staticOptions, categoryOptions) { staticOptions + categoryOptions }

        val dimens = OpenTasksTheme.dimens
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Transparent)
                .clickable(enabled = !pickerModel.isSaving) { if (!pickerModel.isSaving) finish() },
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = dimens.paddingXXLarge)
                    .clickable(enabled = false) { /* block clicks through */ },
                shape = RoundedCornerShape(dimens.cornerXLarge),
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = dimens.paddingMedium,
            ) {
                Column(modifier = Modifier.padding(vertical = dimens.paddingXLarge)) {
                    Text(
                        text = stringResource(Res.string.widget_filter_picker_title),
                        color = MaterialTheme.colorScheme.onSurface,
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(
                            horizontal = dimens.paddingXXLarge,
                            vertical = dimens.paddingMedium,
                        ),
                    )

                    if (pickerModel.saveOutcome == WidgetSettingsSaveOutcome.PERSIST_FAILED) {
                        WidgetSaveError(filterPicker = true)
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                    LazyColumn(
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .fillMaxWidth(),
                    ) {
                        items(allOptions, key = { it.key }) { option ->
                            val draftKey = pickerModel.selectedKey
                            val isSelected = if (draftKey != null) {
                                draftKey == option.key
                            } else {
                                option.type == selectedFilterType &&
                                    (option.type != WidgetFilterType.CATEGORY || option.categoryId == selectedCategoryId)
                            }

                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = dimens.minimumInteractiveTargetSize)
                                    .clickable(enabled = !pickerModel.isSaving) {
                                        if (pickerModel.isSaving) return@clickable
                                        log.d { "Filter selected: ${option.type} category=${option.categoryId}" }
                                        saveSelectionAndFinish(openingBoundary, option)
                                    }
                                    .padding(
                                        horizontal = dimens.paddingXXLarge,
                                        vertical = dimens.paddingLarge,
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = option.label,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    style = MaterialTheme.typography.bodyLarge,
                                    modifier = Modifier.weight(1f),
                                )
                                if (isSelected) {
                                    Spacer(modifier = Modifier.width(dimens.spacerMedium))
                                    Icon(
                                        painter = painterResource(Res.drawable.ic_check),
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                    Spacer(modifier = Modifier.height(dimens.spacerMedium))

                    TextButton(
                        onClick = { if (!pickerModel.isSaving) finish() },
                        enabled = !pickerModel.isSaving,
                        modifier = Modifier
                            .align(Alignment.End)
                            .padding(horizontal = dimens.paddingXLarge),
                    ) {
                        Text(
                            text = stringResource(Res.string.cancel),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }
        }
    }

    private fun saveSelectionAndFinish(
        openingBoundary: AccountBoundary,
        option: FilterOption,
    ) {
        if (pickerModel.isSaving) return
        val expected = origin ?: return
        val appContext = applicationContext
        pickerModel.select(option.key) {
            try {
                widgetAccountGate.withForegroundBoundary(openingBoundary) { boundary ->
                    expected.ifCurrent(boundary) {
                        val latest = WidgetPreferences.load(appContext, widgetId)
                        val updated = latest.copy(
                            filterType = option.type,
                            filterCategoryId = option.categoryId,
                        )
                        if (!WidgetPreferences.save(appContext, updated)) {
                            return@ifCurrent WidgetSettingsSaveOutcome.PERSIST_FAILED
                        }
                        try {
                            TaskWidget.refreshWidgetWithinBoundary(appContext, widgetId, boundary)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            log.e(error) { "Widget filter persisted for $widgetId, but Glance refresh failed" }
                        }
                        WidgetSettingsSaveOutcome.SAVED
                    } ?: WidgetSettingsSaveOutcome.REJECTED
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: AccountBoundaryRejectedException) {
                WidgetSettingsSaveOutcome.REJECTED
            } catch (error: Exception) {
                log.e(error) { "Failed to save widget filter selection" }
                WidgetSettingsSaveOutcome.PERSIST_FAILED
            }
        }
    }

    override fun finish() {
        super.finish()
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
    }
}
