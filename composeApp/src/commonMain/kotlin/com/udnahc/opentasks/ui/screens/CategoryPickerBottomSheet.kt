package com.udnahc.opentasks.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.SheetState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import com.udnahc.opentasks.data.model.Category
import com.udnahc.opentasks.ui.theme.OpenTasksTheme
import com.udnahc.opentasks.ui.theme.PrimaryBlue
import com.udnahc.opentasks.viewmodel.CategoryCreationState
import com.udnahc.opentasks.viewmodel.EditorLoadState
import com.udnahc.opentasks.viewmodel.TaskFormIntent
import com.udnahc.opentasks.viewmodel.TaskFormViewModel
import opentasks.composeapp.generated.resources.category_create_failed
import opentasks.composeapp.generated.resources.loading
import opentasks.composeapp.generated.resources.retry
import opentasks.composeapp.generated.resources.saved_items_load_failed
import opentasks.composeapp.generated.resources.Res
import opentasks.composeapp.generated.resources.add_list
import opentasks.composeapp.generated.resources.cancel
import opentasks.composeapp.generated.resources.close
import opentasks.composeapp.generated.resources.ic_add
import opentasks.composeapp.generated.resources.ic_check
import opentasks.composeapp.generated.resources.ic_close
import opentasks.composeapp.generated.resources.ic_inbox
import opentasks.composeapp.generated.resources.ic_list
import opentasks.composeapp.generated.resources.list_name
import opentasks.composeapp.generated.resources.lists
import opentasks.composeapp.generated.resources.move_to
import opentasks.composeapp.generated.resources.ok
import opentasks.composeapp.generated.resources.search
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CategoryPickerBottomSheet(
    sheetState: SheetState,
    categories: List<Category>,
    selectedCategoryId: String,
    onCategorySelected: (Category) -> Unit,
    onAddCategory: (String) -> Unit,
    onDismiss: () -> Unit,
    searchQuery: String = "",
    onSearchQueryChange: (String) -> Unit = {},
    formModel: TaskFormViewModel? = null,
) {
    var showAddDialog by rememberSaveable { mutableStateOf(false) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        dragHandle = null,
    ) {
        val picker = formModel?.categoryPickerState?.collectAsState()?.value
        val query = formModel?.categorySearchQuery?.collectAsState()?.value ?: searchQuery
        CategoryPickerContent(
            categories = picker?.categories ?: categories,
            selectedCategoryId = selectedCategoryId,
            searchQuery = query,
            onSearchQueryChange = onSearchQueryChange,
            onCategorySelected = onCategorySelected,
            onAddCategoryClick = { showAddDialog = true },
            loadState = when {
                picker == null -> EditorLoadState.READY
                picker.query != query -> EditorLoadState.LOADING
                else -> picker.loadState
            },
            onRetry = { formModel?.onIntent(TaskFormIntent.RetryCategories) },
            onDismiss = onDismiss,
        )
    }

    if (showAddDialog) {
        val creation = formModel?.categoryCreation?.collectAsState(initial = null)?.value
        AddCategoryDialog(
            onDismiss = { showAddDialog = false },
            onConfirm = { name ->
                onAddCategory(name)
                if (formModel == null) showAddDialog = false
            },
            creationState = creation?.state ?: CategoryCreationState.IDLE,
            onAcknowledge = {
                if (creation != null) formModel?.onIntent(TaskFormIntent.AcknowledgeCategoryCreation(creation.revision))
            },
        )
    }
}

@Composable
internal fun CategoryPickerContent(
    categories: List<Category>,
    selectedCategoryId: String,
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
    onCategorySelected: (Category) -> Unit,
    onAddCategoryClick: () -> Unit,
    onDismiss: () -> Unit,
    loadState: EditorLoadState = EditorLoadState.READY,
    onRetry: () -> Unit = {},
) {
    val dimens = OpenTasksTheme.dimens
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = dimens.paddingXXLarge),
    ) {
        // Header: X button + "Move to"
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = dimens.paddingSmall,
                    end = dimens.paddingXLarge,
                    top = dimens.paddingMedium
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onDismiss) {
                Icon(
                    painter = painterResource(Res.drawable.ic_close),
                    contentDescription = stringResource(Res.string.close),
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }
            Text(
                text = stringResource(Res.string.move_to),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }

        // Search bar
        OutlinedTextField(
            value = searchQuery,
            onValueChange = onSearchQueryChange,
            placeholder = {
                Text(
                    text = stringResource(Res.string.search),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = dimens.paddingXLarge, vertical = dimens.paddingMedium),
            shape = RoundedCornerShape(dimens.cornerXLarge),
            singleLine = true,
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = MaterialTheme.colorScheme.outline,
                unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
            ),
        )

        Spacer(Modifier.height(dimens.spacerSmall))

        if (loadState != EditorLoadState.READY) {
            EditorReadStatus(loadState, onRetry)
            return@Column
        }

        // List items
        LazyColumn(
            modifier = Modifier.fillMaxWidth(),
        ) {
            // Lists section header
            item(key = "lists_header") {
                SectionDivider(label = stringResource(Res.string.lists))
            }

            items(categories, key = { it.id }) { category ->
                CategoryPickerRow(
                    category = category,
                    isSelected = category.id == selectedCategoryId,
                    onClick = { onCategorySelected(category) },
                )
            }

            // Add Category row
            item {
                IconLabelActionRow(
                    icon = Res.drawable.ic_add,
                    label = stringResource(Res.string.add_list),
                    onClick = onAddCategoryClick,
                )
            }
        }
    }
}

@Composable
private fun SectionDivider(label: String) {
    val dimens = OpenTasksTheme.dimens
    Text(
        text = label,
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(
            horizontal = dimens.paddingXLarge,
            vertical = dimens.paddingMedium
        ),
    )
}

@Composable
private fun CategoryPickerRow(
    category: Category,
    isSelected: Boolean,
    onClick: () -> Unit,
) {
    val iconRes = if (category.icon == "inbox") {
        Res.drawable.ic_inbox
    } else {
        Res.drawable.ic_list
    }
    SelectableIconRow(
        iconRes = iconRes,
        iconTint = if (isSelected) PrimaryBlue else MaterialTheme.colorScheme.onSurfaceVariant,
        label = category.name,
        labelColor = if (isSelected) PrimaryBlue else MaterialTheme.colorScheme.onSurface,
        isSelected = isSelected,
        onClick = onClick,
    )
}

@Composable
private fun SelectableIconRow(
    iconRes: DrawableResource,
    iconTint: Color,
    label: String,
    labelColor: Color,
    isSelected: Boolean,
    onClick: () -> Unit,
) {
    val dimens = OpenTasksTheme.dimens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = dimens.paddingXLarge, vertical = dimens.paddingLarge),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = iconTint,
            modifier = Modifier.size(dimens.iconXLarge),
        )
        Spacer(Modifier.width(dimens.spacerXXLarge))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = labelColor,
            modifier = Modifier.weight(1f),
        )
        if (isSelected) {
            Icon(
                painter = painterResource(Res.drawable.ic_check),
                contentDescription = null,
                tint = PrimaryBlue,
                modifier = Modifier.size(dimens.touchTargetSmall),
            )
        }
    }
}

@Composable
internal fun EditorReadStatus(state: EditorLoadState, onRetry: () -> Unit) {
    when (state) {
        EditorLoadState.LOADING -> Text(stringResource(Res.string.loading))
        EditorLoadState.ERROR -> Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(Res.string.saved_items_load_failed), modifier = Modifier.weight(1f))
            TextButton(onClick = onRetry) { Text(stringResource(Res.string.retry)) }
        }
        EditorLoadState.READY -> Unit
    }
}

@Composable
internal fun AddCategoryDialog(
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
    creationState: CategoryCreationState = CategoryCreationState.IDLE,
    onAcknowledge: () -> Unit = {},
) {
    var name by rememberSaveable { mutableStateOf("") }
    val busy = creationState == CategoryCreationState.SAVING
    val failed = creationState == CategoryCreationState.FAILED
    val dismiss = {
        if (!busy) {
            onAcknowledge()
            onDismiss()
        }
    }
    LaunchedEffect(creationState) {
        if (creationState == CategoryCreationState.CREATED) dismiss()
    }

    AlertDialog(
        onDismissRequest = dismiss,
        title = {
            Text(
                text = stringResource(Res.string.add_list),
                fontWeight = FontWeight.Bold,
            )
        },
        text = {
            OutlinedTextField(
                value = name,
                enabled = !busy,
                isError = failed,
                supportingText = if (failed) {
                    { Text(stringResource(Res.string.category_create_failed)) }
                } else null,
                onValueChange = { name = it },
                placeholder = {
                    Text(stringResource(Res.string.list_name))
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(
                enabled = !busy && name.isNotBlank(),
                onClick = { onConfirm(name.trim()) },
            ) {
                Text(
                    text = stringResource(if (busy) Res.string.loading else Res.string.ok),
                    color = PrimaryBlue,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = dismiss, enabled = !busy) {
                Text(
                    text = stringResource(Res.string.cancel),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
    )
}
