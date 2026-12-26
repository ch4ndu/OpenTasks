package com.udnahc.opentasks.widget

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import com.udnahc.opentasks.data.model.Category
import com.udnahc.opentasks.ui.theme.OpenTasksTheme
import opentasks.composeapp.generated.resources.Res
import opentasks.composeapp.generated.resources.widget_click_go_to_list
import opentasks.composeapp.generated.resources.widget_click_open_task
import opentasks.composeapp.generated.resources.widget_filter_all
import opentasks.composeapp.generated.resources.widget_filter_next_7_days
import opentasks.composeapp.generated.resources.widget_filter_today
import opentasks.composeapp.generated.resources.widget_filter_tomorrow
import opentasks.composeapp.generated.resources.widget_preview_date_sample
import opentasks.composeapp.generated.resources.widget_preview_task_1
import opentasks.composeapp.generated.resources.widget_preview_task_2
import opentasks.composeapp.generated.resources.widget_preview_task_3
import opentasks.composeapp.generated.resources.widget_setting_font_size
import opentasks.composeapp.generated.resources.widget_setting_hide_due_date
import opentasks.composeapp.generated.resources.widget_setting_hide_due_date_description
import opentasks.composeapp.generated.resources.widget_setting_list_tag
import opentasks.composeapp.generated.resources.widget_setting_on_task_click
import opentasks.composeapp.generated.resources.widget_setting_sort_by
import opentasks.composeapp.generated.resources.widget_setting_theme
import opentasks.composeapp.generated.resources.widget_settings_section_appearance
import opentasks.composeapp.generated.resources.widget_settings_section_behavior
import opentasks.composeapp.generated.resources.widget_settings_section_content
import opentasks.composeapp.generated.resources.widget_settings_title
import opentasks.composeapp.generated.resources.widget_sort_by_date
import opentasks.composeapp.generated.resources.widget_sort_by_name
import opentasks.composeapp.generated.resources.widget_sort_by_priority
import org.jetbrains.compose.resources.stringResource

@Composable
fun WidgetSettingsContent(
    preferences: WidgetPreferences,
    categories: List<Category>,
    onThemeChange: (WidgetTheme) -> Unit,
    onFontSizeChange: (WidgetFontSize) -> Unit,
    onFilterChange: (WidgetFilterType, String?) -> Unit,
    onSortByChange: (WidgetSortBy) -> Unit,
    onHideDueDateChange: (Boolean) -> Unit,
    onClickActionChange: (WidgetClickAction) -> Unit,
    onSave: () -> Unit,
    onCancel: () -> Unit,
    enabled: Boolean = true,
    categoryNamesById: Map<String, String> = remember(categories) { categories.associate { it.id to it.name } },
    saveFailed: Boolean = false,
) {
    val dimens = OpenTasksTheme.dimens
    val theme = preferences.theme
    val fontSize = preferences.fontSize
    val filterType = preferences.filterType
    val filterCategoryId = preferences.filterCategoryId
    val sortBy = preferences.sortBy
    val hideDueDate = preferences.hideDueDate
    val onClickAction = preferences.onClickAction

    val themeOptions = rememberWidgetThemeOptions()
    val fontSizeOptions = rememberWidgetFontSizeOptions()
    val sortDateLabel = WidgetSortBy.DATE.displayName()
    val sortPriorityLabel = WidgetSortBy.PRIORITY.displayName()
    val sortNameLabel = WidgetSortBy.NAME.displayName()
    val sortByOptions = remember(sortDateLabel, sortPriorityLabel, sortNameLabel) {
        listOf(
            WidgetSortBy.DATE.name to sortDateLabel,
            WidgetSortBy.PRIORITY.name to sortPriorityLabel,
            WidgetSortBy.NAME.name to sortNameLabel,
        )
    }
    val clickOpenTaskLabel = WidgetClickAction.OPEN_TASK.displayName()
    val clickGoToListLabel = WidgetClickAction.GO_TO_LIST.displayName()
    val clickActionOptions = remember(clickOpenTaskLabel, clickGoToListLabel) {
        listOf(
            WidgetClickAction.OPEN_TASK.name to clickOpenTaskLabel,
            WidgetClickAction.GO_TO_LIST.name to clickGoToListLabel,
        )
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Column {
                WidgetSettingsTopBar(
                    title = stringResource(Res.string.widget_settings_title),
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
            WidgetPreviewSection(
                theme = theme,
                fontSize = fontSize,
                filterType = filterType,
                filterCategoryId = filterCategoryId,
                hideDueDate = hideDueDate,
                categoryNamesById = categoryNamesById,
            )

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

            Spacer(modifier = Modifier.height(dimens.spacerXLarge))

            WidgetSettingsSectionHeader(title = stringResource(Res.string.widget_settings_section_content))
            WidgetSettingsCard {
                FilterRow(
                    filterType = filterType,
                    filterCategoryId = filterCategoryId,
                    categories = categories,
                    categoryNamesById = categoryNamesById,
                    onFilterSelected = onFilterChange,
                    enabled = enabled,
                )
                WidgetSettingsDivider()
                WidgetDropdownSettingRow(
                    label = stringResource(Res.string.widget_setting_sort_by),
                    currentValue = sortBy.displayName(),
                    options = sortByOptions,
                    onSelect = { onSortByChange(WidgetSortBy.valueOf(it)) },
                    enabled = enabled,
                )
                WidgetSettingsDivider()
                SwitchSettingRow(
                    label = stringResource(Res.string.widget_setting_hide_due_date),
                    description = stringResource(Res.string.widget_setting_hide_due_date_description),
                    checked = hideDueDate,
                    onCheckedChange = onHideDueDateChange,
                    enabled = enabled,
                )
            }

            Spacer(modifier = Modifier.height(dimens.spacerXLarge))

            WidgetSettingsSectionHeader(title = stringResource(Res.string.widget_settings_section_behavior))
            WidgetSettingsCard {
                WidgetDropdownSettingRow(
                    label = stringResource(Res.string.widget_setting_on_task_click),
                    currentValue = onClickAction.displayName(),
                    options = clickActionOptions,
                    onSelect = { onClickActionChange(WidgetClickAction.valueOf(it)) },
                    enabled = enabled,
                )
            }

            Spacer(modifier = Modifier.height(dimens.spacerXXLarge))
        }
    }
}

@Composable
private fun WidgetPreviewSection(
    theme: WidgetTheme,
    fontSize: WidgetFontSize,
    filterType: WidgetFilterType,
    filterCategoryId: String?,
    hideDueDate: Boolean,
    categoryNamesById: Map<String, String>,
) {
    val dimens = OpenTasksTheme.dimens
    val palette = rememberWidgetPreviewPalette(theme)
    val dateColor = MaterialTheme.colorScheme.error

    val filterLabel = when (filterType) {
        WidgetFilterType.ALL -> stringResource(Res.string.widget_filter_all)
        WidgetFilterType.TODAY -> stringResource(Res.string.widget_filter_today)
        WidgetFilterType.TOMORROW -> stringResource(Res.string.widget_filter_tomorrow)
        WidgetFilterType.NEXT_7_DAYS -> stringResource(Res.string.widget_filter_next_7_days)
        WidgetFilterType.CATEGORY -> {
            filterCategoryId?.let(categoryNamesById::get)
                ?: stringResource(Res.string.widget_filter_all)
        }
    }

    val textSizeSp = when (fontSize) {
        WidgetFontSize.SMALL -> 12.sp
        WidgetFontSize.NORMAL -> 14.sp
        WidgetFontSize.LARGE -> 16.sp
    }

    val task1 = stringResource(Res.string.widget_preview_task_1)
    val task2 = stringResource(Res.string.widget_preview_task_2)
    val task3 = stringResource(Res.string.widget_preview_task_3)
    val todayLabel = stringResource(Res.string.widget_filter_today)
    val tomorrowLabel = stringResource(Res.string.widget_filter_tomorrow)
    val sampleDate = stringResource(Res.string.widget_preview_date_sample)
    val sampleTasks = remember(task1, task2, task3, todayLabel, tomorrowLabel, sampleDate) {
        listOf(
            WidgetTask("1", task1, todayLabel, isOverdue = false),
            WidgetTask("2", task2, tomorrowLabel, isOverdue = false),
            WidgetTask("3", task3, sampleDate, isOverdue = false),
        )
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(dimens.cornerXLarge))
            .background(palette.background)
            .padding(dimens.paddingLarge),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = filterLabel,
                color = palette.text,
                fontSize = textSizeSp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "+",
                color = palette.text,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
            )
        }
        Spacer(modifier = Modifier.height(dimens.spacerMedium))

        sampleTasks.forEach { task ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = dimens.paddingSmall),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = task.title,
                    color = palette.text,
                    fontSize = textSizeSp,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!hideDueDate && task.dateLabel != null) {
                    Spacer(modifier = Modifier.width(dimens.spacerMedium))
                    Text(
                        text = task.dateLabel,
                        color = dateColor,
                        fontSize = textSizeSp,
                    )
                }
            }
        }
    }
}

@Composable
private fun FilterRow(
    filterType: WidgetFilterType,
    filterCategoryId: String?,
    categories: List<Category>,
    categoryNamesById: Map<String, String>,
    onFilterSelected: (WidgetFilterType, String?) -> Unit,
    enabled: Boolean = true,
) {
    val dimens = OpenTasksTheme.dimens
    var expanded by remember { mutableStateOf(false) }

    val currentLabel = when (filterType) {
        WidgetFilterType.ALL -> stringResource(Res.string.widget_filter_all)
        WidgetFilterType.TODAY -> stringResource(Res.string.widget_filter_today)
        WidgetFilterType.TOMORROW -> stringResource(Res.string.widget_filter_tomorrow)
        WidgetFilterType.NEXT_7_DAYS -> stringResource(Res.string.widget_filter_next_7_days)
        WidgetFilterType.CATEGORY -> {
            filterCategoryId?.let(categoryNamesById::get)
                ?: stringResource(Res.string.widget_filter_all)
        }
    }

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
                text = stringResource(Res.string.widget_setting_list_tag),
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                text = currentLabel,
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.bodyLarge,
            )
        }
        DropdownMenu(
            expanded = expanded && enabled,
            onDismissRequest = { expanded = false },
        ) {
            DropdownMenuItem(
                text = { Text(stringResource(Res.string.widget_filter_all)) },
                onClick = {
                    onFilterSelected(WidgetFilterType.ALL, null)
                    expanded = false
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(Res.string.widget_filter_today)) },
                onClick = {
                    onFilterSelected(WidgetFilterType.TODAY, null)
                    expanded = false
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(Res.string.widget_filter_tomorrow)) },
                onClick = {
                    onFilterSelected(WidgetFilterType.TOMORROW, null)
                    expanded = false
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(Res.string.widget_filter_next_7_days)) },
                onClick = {
                    onFilterSelected(WidgetFilterType.NEXT_7_DAYS, null)
                    expanded = false
                },
            )
            categories.forEach { category ->
                DropdownMenuItem(
                    text = { Text(category.name) },
                    onClick = {
                        onFilterSelected(WidgetFilterType.CATEGORY, category.id)
                        expanded = false
                    },
                )
            }
        }
    }
}

@Composable
private fun SwitchSettingRow(
    label: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
) {
    val dimens = OpenTasksTheme.dimens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = dimens.minimumInteractiveTargetSize)
            .padding(vertical = dimens.paddingMedium),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                text = description,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
            colors = SwitchDefaults.colors(
                checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                checkedTrackColor = MaterialTheme.colorScheme.primary,
                uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                uncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant,
            ),
        )
    }
}

@Composable
private fun WidgetSortBy.displayName(): String = when (this) {
    WidgetSortBy.DATE -> stringResource(Res.string.widget_sort_by_date)
    WidgetSortBy.PRIORITY -> stringResource(Res.string.widget_sort_by_priority)
    WidgetSortBy.NAME -> stringResource(Res.string.widget_sort_by_name)
}

@Composable
private fun WidgetClickAction.displayName(): String = when (this) {
    WidgetClickAction.OPEN_TASK -> stringResource(Res.string.widget_click_open_task)
    WidgetClickAction.GO_TO_LIST -> stringResource(Res.string.widget_click_go_to_list)
}
