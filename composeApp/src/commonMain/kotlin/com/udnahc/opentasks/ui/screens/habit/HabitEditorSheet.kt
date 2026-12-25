package com.udnahc.opentasks.ui.screens.habit

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.udnahc.opentasks.data.model.HABIT_TIMES_PER_DAY_RANGE
import com.udnahc.opentasks.data.model.Habit
import com.udnahc.opentasks.data.model.HabitTimeOfDay
import com.udnahc.opentasks.ui.screens.ConfirmDestructiveDialog
import com.udnahc.opentasks.ui.theme.OpenTasksTheme
import com.udnahc.opentasks.viewmodel.HabitEditor
import opentasks.composeapp.generated.resources.*
import org.jetbrains.compose.resources.stringResource

private const val MAX_ICON_LENGTH = 16

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HabitEditorSheet(
    editor: HabitEditor,
    onSave: (Habit) -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    var confirmDelete by rememberSaveable(editor.requestId) { mutableStateOf(false) }
    ModalBottomSheet(
        onDismissRequest = { if (!editor.isSaving) onDismiss() },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        sheetGesturesEnabled = !editor.isSaving,
        properties = ModalBottomSheetProperties(
            shouldDismissOnBackPress = !editor.isSaving,
            shouldDismissOnClickOutside = !editor.isSaving,
        ),
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        HabitEditorContent(editor, onSave, onDeleteClick = { confirmDelete = true })
    }
    if (confirmDelete) {
        ConfirmDestructiveDialog(
            title = stringResource(Res.string.habit_delete_title),
            message = stringResource(Res.string.habit_delete_message),
            confirmLabel = stringResource(Res.string.delete),
            onConfirm = {
                confirmDelete = false
                onDelete()
            },
            onDismiss = { confirmDelete = false },
        )
    }
}

@Composable
internal fun HabitEditorContent(editor: HabitEditor, onSave: (Habit) -> Unit, onDeleteClick: () -> Unit) {
    val dimens = OpenTasksTheme.dimens
    val habit = editor.habit
    var title by rememberSaveable(editor.requestId) { mutableStateOf(habit.title) }
    var icon by rememberSaveable(editor.requestId) { mutableStateOf(habit.icon) }
    var timeOfDay by rememberSaveable(editor.requestId) { mutableStateOf(habit.timeOfDay) }
    var timesPerDay by rememberSaveable(editor.requestId) { mutableIntStateOf(habit.timesPerDay) }
    val enabled = !editor.isSaving
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(dimens.paddingXLarge),
        verticalArrangement = Arrangement.spacedBy(dimens.spacerXXLarge),
    ) {
        Text(
            stringResource(if (editor.isNew) Res.string.habit_add else Res.string.habit_edit),
            style = MaterialTheme.typography.titleLarge,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(dimens.spacerXLarge)) {
            OutlinedTextField(
                value = icon,
                onValueChange = { if (it.length <= MAX_ICON_LENGTH) icon = it },
                modifier = Modifier.width(dimens.habitSheetIconFieldWidth),
                enabled = enabled,
                label = { Text(stringResource(Res.string.habit_emoji), maxLines = 1) },
                singleLine = true,
            )
            OutlinedTextField(
                value = title,
                onValueChange = { title = it },
                modifier = Modifier.weight(1f),
                enabled = enabled,
                label = { Text(stringResource(Res.string.habit_name)) },
                singleLine = true,
            )
        }
        HabitTimeOfDayPicker(timeOfDay, enabled) { timeOfDay = it }
        HabitTimesPerDayStepper(timesPerDay, enabled) { timesPerDay = it }
        if (editor.hasFailed) {
            Text(stringResource(Res.string.habit_save_failed), color = MaterialTheme.colorScheme.error)
        }
        Button(
            onClick = {
                onSave(habit.copy(title = title.trim(), icon = icon.trim(), timeOfDay = timeOfDay, timesPerDay = timesPerDay))
            },
            modifier = Modifier.fillMaxWidth(),
            enabled = enabled && title.isNotBlank(),
        ) {
            Text(stringResource(if (editor.isSaving) Res.string.loading else Res.string.save))
        }
        if (!editor.isNew) {
            TextButton(onClick = onDeleteClick, modifier = Modifier.fillMaxWidth(), enabled = enabled) {
                Text(stringResource(Res.string.habit_delete), color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
private fun HabitTimeOfDayPicker(selected: HabitTimeOfDay, enabled: Boolean, onSelect: (HabitTimeOfDay) -> Unit) {
    Column {
        Text(stringResource(Res.string.habit_when), style = MaterialTheme.typography.labelLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(OpenTasksTheme.dimens.spacerLarge)) {
            HabitTimeOfDay.entries.forEach { option ->
                FilterChip(
                    selected = option == selected,
                    onClick = { onSelect(option) },
                    label = { Text(habitTimeOfDayLabel(option)) },
                    enabled = enabled,
                )
            }
        }
    }
}

@Composable
private fun HabitTimesPerDayStepper(value: Int, enabled: Boolean, onChange: (Int) -> Unit) {
    val fewer = stringResource(Res.string.habit_fewer_times)
    val more = stringResource(Res.string.habit_more_times)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            stringResource(Res.string.habit_times_per_day),
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.labelLarge,
        )
        TextButton(
            onClick = { onChange(value - 1) },
            modifier = Modifier.semantics { contentDescription = fewer },
            enabled = enabled && value > HABIT_TIMES_PER_DAY_RANGE.first,
        ) { Text("−", style = MaterialTheme.typography.titleLarge) }
        Text(value.toString(), style = MaterialTheme.typography.titleMedium)
        TextButton(
            onClick = { onChange(value + 1) },
            modifier = Modifier.semantics { contentDescription = more },
            enabled = enabled && value < HABIT_TIMES_PER_DAY_RANGE.last,
        ) { Text("+", style = MaterialTheme.typography.titleLarge) }
    }
}
