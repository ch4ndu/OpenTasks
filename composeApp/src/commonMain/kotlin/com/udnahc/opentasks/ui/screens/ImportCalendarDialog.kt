package com.udnahc.opentasks.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import com.udnahc.opentasks.data.calendar.CalendarPermissionStatus
import com.udnahc.opentasks.ui.theme.OpenTasksTheme
import com.udnahc.opentasks.ui.util.rememberCalendarPermissionLauncher
import com.udnahc.opentasks.viewmodel.ImportCalendarIntent
import com.udnahc.opentasks.viewmodel.ImportCalendarUiState
import com.udnahc.opentasks.viewmodel.ImportCalendarViewModel
import com.udnahc.opentasks.viewmodel.ImportRangeUnit
import opentasks.composeapp.generated.resources.Res
import opentasks.composeapp.generated.resources.calendar_not_available
import opentasks.composeapp.generated.resources.calendar_permission_denied
import opentasks.composeapp.generated.resources.days
import opentasks.composeapp.generated.resources.grant_calendar_permission
import opentasks.composeapp.generated.resources.import_button
import opentasks.composeapp.generated.resources.import_from_calendar
import opentasks.composeapp.generated.resources.import_range_label
import opentasks.composeapp.generated.resources.import_success
import opentasks.composeapp.generated.resources.months
import opentasks.composeapp.generated.resources.weeks
import opentasks.composeapp.generated.resources.years
import org.jetbrains.compose.resources.stringResource

@Composable
fun ImportCalendarDialog(
    viewModel: ImportCalendarViewModel,
    onDismiss: () -> Unit,
) {
    val uiState = viewModel.uiState.collectAsState().value
    val requestPermission = rememberCalendarPermissionLauncher { granted ->
        viewModel.onIntent(ImportCalendarIntent.PermissionResult(granted))
    }

    LaunchedEffect(viewModel) { viewModel.onIntent(ImportCalendarIntent.CheckPermission) }

    ImportCalendarDialogContent(
        uiState = uiState,
        isAvailable = viewModel.isAvailable,
        supportsExplicitImportWithoutPermissionRequest =
            viewModel.supportsExplicitImportWithoutPermissionRequest,
        onRangeTextChange = { viewModel.onIntent(ImportCalendarIntent.RangeText(it)) },
        onRangeValueChange = { viewModel.onIntent(ImportCalendarIntent.RangeValue(it)) },
        onRangeUnitChange = { viewModel.onIntent(ImportCalendarIntent.RangeUnit(it)) },
        onRequestPermission = requestPermission,
        onImport = { viewModel.onIntent(ImportCalendarIntent.ImportEvents) },
        onDismiss = {
            if (!uiState.isLoading && viewModel.uiState.value === uiState) {
                viewModel.onIntent(ImportCalendarIntent.Dismiss(uiState))
                onDismiss()
            }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ImportCalendarDialogContent(
    uiState: ImportCalendarUiState,
    isAvailable: Boolean,
    onRangeValueChange: (Int) -> Unit,
    onRangeUnitChange: (ImportRangeUnit) -> Unit,
    onRequestPermission: () -> Unit,
    onImport: () -> Unit,
    onDismiss: () -> Unit,
    onRangeTextChange: ((String) -> Unit)? = null,
    supportsExplicitImportWithoutPermissionRequest: Boolean = false,
) {
    val dimens = OpenTasksTheme.dimens
    val canImport = uiState.permissionStatus == CalendarPermissionStatus.GRANTED ||
            (supportsExplicitImportWithoutPermissionRequest &&
                    uiState.permissionStatus == CalendarPermissionStatus.NOT_DETERMINED)

    AlertDialog(
        onDismissRequest = { if (!uiState.isLoading) onDismiss() },
        properties = DialogProperties(
            dismissOnBackPress = !uiState.isLoading,
            dismissOnClickOutside = !uiState.isLoading,
        ),
        title = {
            Text(
                text = stringResource(Res.string.import_from_calendar),
                style = MaterialTheme.typography.titleMedium,
            )
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                when {
                    !isAvailable -> {
                        Text(
                            text = stringResource(Res.string.calendar_not_available),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    uiState.permissionStatus == CalendarPermissionStatus.DENIED -> {
                        ImportErrorText(stringResource(Res.string.calendar_permission_denied))
                    }

                    !canImport -> {
                        Text(
                            text = stringResource(Res.string.grant_calendar_permission),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    uiState.isLoading -> {
                        ImportLoadingRow()
                    }

                    uiState.importedCount != null -> {
                        ImportSuccessText(
                            stringResource(
                                Res.string.import_success,
                                uiState.importedCount
                            )
                        )
                    }

                    uiState.error != null -> {
                        ImportErrorText(importErrorText(uiState.error))
                    }

                    else -> {
                        // Range picker
                        Text(
                            text = stringResource(Res.string.import_range_label),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(dimens.spacerLarge))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            OutlinedTextField(
                                value = uiState.rangeText,
                                onValueChange = { text ->
                                    if (onRangeTextChange != null) {
                                        onRangeTextChange(text)
                                    } else if (text.all(Char::isDigit)) {
                                        text.toIntOrNull()?.takeIf { it > 0 }?.let(onRangeValueChange)
                                    }
                                },
                                isError = !uiState.isRangeValid,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.width(dimens.spacerLarge))
                            RangeUnitDropdown(
                                selectedUnit = uiState.rangeUnit,
                                onUnitSelected = onRangeUnitChange,
                                modifier = Modifier.weight(2f),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            when {
                !isAvailable -> {
                    ImportDoneButton(onDismiss)
                }

                uiState.importedCount != null -> {
                    ImportDoneButton(onDismiss)
                }

                !canImport -> {
                    PrimaryDialogTextButton(
                        text = stringResource(Res.string.grant_calendar_permission),
                        onClick = onRequestPermission,
                    )
                }

                uiState.isLoading -> { /* No button while loading */
                }

                else -> {
                    PrimaryDialogTextButton(
                        text = stringResource(Res.string.import_button),
                        onClick = onImport,
                        enabled = uiState.isRangeValid,
                    )
                }
            }
        },
        dismissButton = {
            if (!uiState.isLoading) {
                ImportCancelButton(onDismiss)
            }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RangeUnitDropdown(
    selectedUnit: ImportRangeUnit,
    onUnitSelected: (ImportRangeUnit) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }

    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = it },
        modifier = modifier,
    ) {
        OutlinedTextField(
            value = selectedUnit.label(),
            onValueChange = {},
            readOnly = true,
            singleLine = true,
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = Modifier
                .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                .fillMaxWidth(),
        )
        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            ImportRangeUnit.entries.forEach { unit ->
                DropdownMenuItem(
                    text = { Text(unit.label()) },
                    onClick = {
                        onUnitSelected(unit)
                        expanded = false
                    },
                )
            }
        }
    }
}

@Composable
private fun ImportRangeUnit.label(): String = when (this) {
    ImportRangeUnit.DAYS -> stringResource(Res.string.days)
    ImportRangeUnit.WEEKS -> stringResource(Res.string.weeks)
    ImportRangeUnit.MONTHS -> stringResource(Res.string.months)
    ImportRangeUnit.YEARS -> stringResource(Res.string.years)
}
