package com.udnahc.opentasks.widget

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.withResumed
import com.udnahc.opentasks.data.auth.AccountBoundary
import com.udnahc.opentasks.data.model.Category
import com.udnahc.opentasks.ui.theme.OpenTasksTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import opentasks.composeapp.generated.resources.Res
import opentasks.composeapp.generated.resources.close
import opentasks.composeapp.generated.resources.ic_check
import opentasks.composeapp.generated.resources.ic_close
import opentasks.composeapp.generated.resources.save
import opentasks.composeapp.generated.resources.widget_filter_save_failed
import opentasks.composeapp.generated.resources.widget_font_size_large
import opentasks.composeapp.generated.resources.widget_font_size_normal
import opentasks.composeapp.generated.resources.widget_font_size_small
import opentasks.composeapp.generated.resources.widget_settings_save_failed
import opentasks.composeapp.generated.resources.widget_theme_dark
import opentasks.composeapp.generated.resources.widget_theme_light
import opentasks.composeapp.generated.resources.widget_theme_system
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WidgetSettingsTopBar(
    title: String,
    onCancel: () -> Unit,
    onSave: () -> Unit,
    enabled: Boolean = true,
) {
    CenterAlignedTopAppBar(
        title = {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        },
        navigationIcon = {
            IconButton(onClick = onCancel, enabled = enabled) {
                Icon(
                    painter = painterResource(Res.drawable.ic_close),
                    contentDescription = stringResource(Res.string.close),
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }
        },
        actions = {
            IconButton(onClick = onSave, enabled = enabled) {
                Icon(
                    painter = painterResource(Res.drawable.ic_check),
                    contentDescription = stringResource(Res.string.save),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        },
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.background,
        ),
    )
}

@Composable
internal fun LifecycleOwner.WidgetSaveResultEffect(model: WidgetSaveViewModel, onFinish: (Boolean) -> Unit) {
    val outcome = model.saveOutcome
    if (outcome == null || outcome == WidgetSettingsSaveOutcome.PERSIST_FAILED) return
    LaunchedEffect(model, outcome, lifecycle) {
        lifecycle.withResumed {
            model.consumeOutcome()?.let { onFinish(it == WidgetSettingsSaveOutcome.SAVED) }
        }
    }
}

@Composable
internal fun WidgetSaveError(filterPicker: Boolean = false) {
    val dimens = OpenTasksTheme.dimens
    Text(
        text = stringResource(
            if (filterPicker) Res.string.widget_filter_save_failed else Res.string.widget_settings_save_failed,
        ),
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier
            .padding(horizontal = dimens.paddingXXLarge, vertical = dimens.paddingSmall)
            .semantics { liveRegion = LiveRegionMode.Polite },
    )
}

@Composable
internal fun WidgetSettingsSectionHeader(title: String) {
    val dimens = OpenTasksTheme.dimens
    Text(
        text = title.uppercase(),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(start = dimens.paddingSmall, bottom = dimens.paddingMedium),
    )
}

@Composable
internal fun WidgetSettingsCard(
    content: @Composable () -> Unit,
) {
    val dimens = OpenTasksTheme.dimens
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(dimens.cornerXLarge),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(
                horizontal = dimens.paddingXLarge,
                vertical = dimens.paddingSmall,
            ),
        ) {
            content()
        }
    }
}

@Composable
internal fun WidgetSettingsDivider() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(OpenTasksTheme.dimens.dividerThin)
            .background(MaterialTheme.colorScheme.outlineVariant),
    )
}

@Composable
internal fun WidgetDropdownSettingRow(
    label: String,
    currentValue: String,
    options: List<Pair<String, String>>,
    onSelect: (String) -> Unit,
    enabled: Boolean = true,
) {
    val dimens = OpenTasksTheme.dimens
    var expanded by remember { mutableStateOf(false) }

    Box {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = dimens.minimumInteractiveTargetSize)
                .clickable(enabled = enabled) { expanded = true }
                .padding(vertical = dimens.paddingLarge),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                text = currentValue,
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.bodyLarge,
            )
        }
        DropdownMenu(
            expanded = expanded && enabled,
            onDismissRequest = { expanded = false },
        ) {
            options.forEach { (key, display) ->
                DropdownMenuItem(
                    text = { Text(display) },
                    enabled = enabled,
                    onClick = {
                        onSelect(key)
                        expanded = false
                    },
                )
            }
        }
    }
}

internal data class WidgetPreviewPalette(
    val background: Color,
    val text: Color,
    val subtle: Color,
    val accent: Color,
)

@Composable
internal fun rememberWidgetPreviewPalette(theme: WidgetTheme): WidgetPreviewPalette {
    val isDark = theme == WidgetTheme.DARK ||
        (theme == WidgetTheme.SYSTEM && isSystemInDarkTheme())
    val accent = MaterialTheme.colorScheme.primary
    return remember(isDark, accent) {
        WidgetPreviewPalette(
            background = if (isDark) Color(0xFF1E1E1E) else Color(0xFFF5F5F5),
            text = if (isDark) Color.White else Color.Black,
            subtle = if (isDark) Color.Gray else Color.DarkGray,
            accent = accent,
        )
    }
}

@Composable
internal fun WidgetTheme.displayName(): String = when (this) {
    WidgetTheme.DARK -> stringResource(Res.string.widget_theme_dark)
    WidgetTheme.LIGHT -> stringResource(Res.string.widget_theme_light)
    WidgetTheme.SYSTEM -> stringResource(Res.string.widget_theme_system)
}

@Composable
internal fun WidgetFontSize.displayName(): String = when (this) {
    WidgetFontSize.SMALL -> stringResource(Res.string.widget_font_size_small)
    WidgetFontSize.NORMAL -> stringResource(Res.string.widget_font_size_normal)
    WidgetFontSize.LARGE -> stringResource(Res.string.widget_font_size_large)
}

@Composable
internal fun rememberWidgetThemeOptions(): List<Pair<String, String>> {
    val dark = WidgetTheme.DARK.displayName()
    val light = WidgetTheme.LIGHT.displayName()
    val system = WidgetTheme.SYSTEM.displayName()
    return remember(dark, light, system) {
        listOf(
            WidgetTheme.DARK.name to dark,
            WidgetTheme.LIGHT.name to light,
            WidgetTheme.SYSTEM.name to system,
        )
    }
}

@Composable
internal fun rememberWidgetFontSizeOptions(): List<Pair<String, String>> {
    val small = WidgetFontSize.SMALL.displayName()
    val normal = WidgetFontSize.NORMAL.displayName()
    val large = WidgetFontSize.LARGE.displayName()
    return remember(small, normal, large) {
        listOf(
            WidgetFontSize.SMALL.name to small,
            WidgetFontSize.NORMAL.name to normal,
            WidgetFontSize.LARGE.name to large,
        )
    }
}

internal data class TaskWidgetDraft(
    val widgetId: Int,
    val boundary: AccountBoundary,
    val theme: WidgetTheme? = null,
    val fontSize: WidgetFontSize? = null,
    val filterEdited: Boolean = false,
    val filterType: WidgetFilterType? = null,
    val filterCategoryId: String? = null,
    val sortBy: WidgetSortBy? = null,
    val hideDueDate: Boolean? = null,
    val onClickAction: WidgetClickAction? = null,
) {
    fun applyTo(stored: WidgetPreferences, categories: List<Category>): WidgetPreferences {
        val (resolvedFilterType, resolvedCategoryId) = if (!filterEdited) {
            // Preserve untouched stored filter fields verbatim; display fallback handles missing categories.
            stored.filterType to stored.filterCategoryId
        } else {
            val chosenType = filterType ?: stored.filterType
            val chosenCategoryId = filterCategoryId
            val validCategory = chosenType != WidgetFilterType.CATEGORY ||
                categories.any { it.id == chosenCategoryId }
            if (validCategory) chosenType to chosenCategoryId else WidgetFilterType.ALL to null
        }
        return WidgetPreferences(
            widgetId = stored.widgetId,
            theme = theme ?: stored.theme,
            fontSize = fontSize ?: stored.fontSize,
            filterType = resolvedFilterType,
            filterCategoryId = resolvedCategoryId,
            sortBy = sortBy ?: stored.sortBy,
            hideDueDate = hideDueDate ?: stored.hideDueDate,
            onClickAction = onClickAction ?: stored.onClickAction,
        )
    }

    fun displayPreferences(stored: WidgetPreferences, categoryIds: Set<String>): WidgetPreferences {
        val merged = applyTo(stored, emptyList())
        val resolvedType = if (!filterEdited) {
            stored.filterType
        } else {
            val chosenType = filterType ?: stored.filterType
            val validCategory = chosenType != WidgetFilterType.CATEGORY || filterCategoryId in categoryIds
            if (validCategory) chosenType else WidgetFilterType.ALL
        }
        val resolvedCategoryId = if (!filterEdited) {
            stored.filterCategoryId
        } else {
            if (resolvedType == WidgetFilterType.CATEGORY) filterCategoryId else null
        }
        val validDisplayCategory = resolvedType != WidgetFilterType.CATEGORY || resolvedCategoryId in categoryIds
        return merged.copy(
            filterType = if (validDisplayCategory) resolvedType else WidgetFilterType.ALL,
            filterCategoryId = if (validDisplayCategory) resolvedCategoryId else null,
        )
    }

    fun displayPreferences(stored: WidgetPreferences, categories: List<Category>): WidgetPreferences =
        displayPreferences(stored, categories.mapTo(mutableSetOf()) { it.id })
}

internal enum class WidgetSettingsSaveOutcome {
    SAVED,
    PERSIST_FAILED,
    REJECTED,
}

internal sealed interface WidgetLaunchOrigin {
    data object SystemConfigure : WidgetLaunchOrigin
    data class Bound(val origin: WidgetBoundaryMarker.Value) : WidgetLaunchOrigin
    data object Invalid : WidgetLaunchOrigin
}

internal fun resolveWidgetSettingsLaunchOrigin(
    action: String?,
    accountId: String?,
    boundaryEpoch: Long,
): WidgetLaunchOrigin {
    if (action == android.appwidget.AppWidgetManager.ACTION_APPWIDGET_CONFIGURE) {
        return WidgetLaunchOrigin.SystemConfigure
    }
    val marker = WidgetBoundaryMarker.filterOrigin(accountId, boundaryEpoch)
    return if (marker != null) WidgetLaunchOrigin.Bound(marker) else WidgetLaunchOrigin.Invalid
}

internal fun resolveWidgetSettingsLaunchOrigin(intent: android.content.Intent?): WidgetLaunchOrigin =
    resolveWidgetSettingsLaunchOrigin(
        action = intent?.action,
        accountId = intent?.getStringExtra(com.udnahc.opentasks.EXTRA_ACCOUNT_ID),
        boundaryEpoch = intent?.getLongExtra(com.udnahc.opentasks.EXTRA_BOUNDARY_EPOCH, 0L) ?: 0L,
    )

internal data class CalendarWidgetDraft(
    val widgetId: Int,
    val boundary: AccountBoundary,
    val theme: WidgetTheme? = null,
    val fontSize: WidgetFontSize? = null,
) {
    fun applyTo(stored: CalendarWidgetPreferences): CalendarWidgetPreferences =
        CalendarWidgetPreferences(
            widgetId = stored.widgetId,
            theme = theme ?: stored.theme,
            fontSize = fontSize ?: stored.fontSize,
        )
}

internal abstract class WidgetSaveViewModel : androidx.lifecycle.ViewModel() {
    var isSaving by mutableStateOf(false)
        private set
    var saveOutcome by mutableStateOf<WidgetSettingsSaveOutcome?>(null)
        private set
    protected var retired = false
        private set
    private var owner: Pair<Int, AccountBoundary>? = null

    // System configuration intents have no origin marker. Pin the first load even before any edits.
    fun bind(widgetId: Int, boundary: AccountBoundary): Boolean {
        clearUnlessMatches(widgetId, boundary)
        return !retired
    }

    fun clearUnlessMatches(widgetId: Int, boundary: AccountBoundary) {
        val requested = widgetId to boundary
        if (owner == null) owner = requested
        if (owner != requested) markBoundaryRetired()
    }

    protected abstract fun clearDraft()

    fun markBoundaryRetired() {
        retired = true
        clearDraft()
        if (!isSaving) saveOutcome = WidgetSettingsSaveOutcome.REJECTED
    }

    fun startSave(block: suspend () -> WidgetSettingsSaveOutcome) {
        if (isSaving || retired) return
        isSaving = true
        saveOutcome = null
        viewModelScope.launch(Dispatchers.IO) {
            val outcome = block()
            withContext(Dispatchers.Main) {
                if (outcome == WidgetSettingsSaveOutcome.PERSIST_FAILED && !retired) {
                    isSaving = false
                    saveOutcome = outcome
                } else {
                    clearDraft()
                    // A completed commit remains successful even if the account subsequently changed.
                    saveOutcome = if (outcome == WidgetSettingsSaveOutcome.SAVED) {
                        outcome
                    } else {
                        WidgetSettingsSaveOutcome.REJECTED
                    }
                }
            }
        }
    }

    fun consumeOutcome(): WidgetSettingsSaveOutcome? {
        val current = saveOutcome ?: return null
        if (current == WidgetSettingsSaveOutcome.PERSIST_FAILED) return null
        retired = true
        saveOutcome = null
        isSaving = false
        return current
    }
}

internal class TaskWidgetDraftViewModel : WidgetSaveViewModel() {
    var draft by mutableStateOf<TaskWidgetDraft?>(null)
        private set

    fun currentFor(widgetId: Int, boundary: AccountBoundary): TaskWidgetDraft? =
        draft?.takeIf { it.widgetId == widgetId && it.boundary == boundary }

    fun update(widgetId: Int, boundary: AccountBoundary, transform: TaskWidgetDraft.() -> TaskWidgetDraft) {
        if (isSaving || !bind(widgetId, boundary)) return
        val base = currentFor(widgetId, boundary) ?: TaskWidgetDraft(widgetId, boundary)
        draft = base.transform()
    }

    override fun clearDraft() {
        draft = null
    }
}

internal class CalendarWidgetDraftViewModel : WidgetSaveViewModel() {
    var draft by mutableStateOf<CalendarWidgetDraft?>(null)
        private set

    fun currentFor(widgetId: Int, boundary: AccountBoundary): CalendarWidgetDraft? =
        draft?.takeIf { it.widgetId == widgetId && it.boundary == boundary }

    fun update(widgetId: Int, boundary: AccountBoundary, transform: CalendarWidgetDraft.() -> CalendarWidgetDraft) {
        if (isSaving || !bind(widgetId, boundary)) return
        val base = currentFor(widgetId, boundary) ?: CalendarWidgetDraft(widgetId, boundary)
        draft = base.transform()
    }

    override fun clearDraft() {
        draft = null
    }
}

internal class WidgetFilterPickerViewModel : WidgetSaveViewModel() {
    var selectedKey by mutableStateOf<String?>(null)
        private set

    fun select(key: String, block: suspend () -> WidgetSettingsSaveOutcome) {
        if (isSaving || retired) return
        selectedKey = key
        startSave(block)
    }

    override fun clearDraft() {
        selectedKey = null
    }
}
