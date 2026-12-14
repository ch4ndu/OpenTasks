package com.udnahc.opentasks.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.udnahc.opentasks.domain.action.task.ConflictChoice
import com.udnahc.opentasks.domain.action.task.ConflictField
import com.udnahc.opentasks.ui.theme.LocalWindowSizeCategory
import com.udnahc.opentasks.ui.theme.OpenTasksTheme
import com.udnahc.opentasks.ui.theme.WindowSizeCategory
import com.udnahc.opentasks.ui.theme.minimumInteractiveTargetSize
import com.udnahc.opentasks.viewmodel.ConflictReviewIntent
import com.udnahc.opentasks.viewmodel.ConflictReviewState
import com.udnahc.opentasks.viewmodel.ConflictReviewViewModel
import com.udnahc.opentasks.viewmodel.ReviewField
import com.udnahc.opentasks.viewmodel.ReviewItem
import com.udnahc.opentasks.viewmodel.ReviewValue
import opentasks.composeapp.generated.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun ConflictReviewBanner(viewModel: ConflictReviewViewModel, modifier: Modifier = Modifier) {
    val state by viewModel.state.collectAsState()
    if (state.bannerDismissed || state.modalBusy) return
    if (state.readFailed) {
        TextButton(onClick = { viewModel.onIntent(ConflictReviewIntent.Retry) }, modifier = modifier) {
            Text(stringResource(Res.string.conflict_load_failed))
        }
        return
    }
    if (state.items.isEmpty()) return
    val dimens = OpenTasksTheme.dimens
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(dimens.cornerXLarge),
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(
                Modifier.weight(1f).clickable(role = Role.Button, onClick = { viewModel.onIntent(ConflictReviewIntent.Open) })
                    .minimumInteractiveTargetSize().padding(horizontal = dimens.paddingXLarge, vertical = dimens.paddingMedium),
            ) {
                Text(stringResource(Res.string.review_changes), style = MaterialTheme.typography.titleSmall)
                Text(stringResource(Res.string.conflict_pending_count, state.items.size), style = MaterialTheme.typography.bodySmall)
            }
            OpenTasksCloseButton(onClick = { viewModel.onIntent(ConflictReviewIntent.DismissBanner) })
        }
    }
}

@Composable
internal fun ConflictReviewSettingsRow(viewModel: ConflictReviewViewModel) {
    val state by viewModel.state.collectAsState()
    if (state.readFailed) {
        SettingsRow(
            title = stringResource(Res.string.conflict_load_failed),
            onClick = { viewModel.onIntent(ConflictReviewIntent.Retry) },
        )
    } else if (state.items.isNotEmpty()) {
        SettingsRow(
            title = stringResource(Res.string.review_changes),
            summary = stringResource(Res.string.conflict_pending_count, state.items.size),
            onClick = { viewModel.onIntent(ConflictReviewIntent.Open) },
        )
    }
}

/** Mount once alongside the entry points, using their shared session ViewModel. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConflictReviewSheet(viewModel: ConflictReviewViewModel) {
    val state by viewModel.state.collectAsState()
    LaunchedEffect(viewModel) { viewModel.observe() }
    if (!state.open) return
    if (LocalWindowSizeCategory.current == WindowSizeCategory.COMPACT) {
        ModalBottomSheet(
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            onDismissRequest = { viewModel.onIntent(ConflictReviewIntent.Close) },
            sheetGesturesEnabled = !state.busy,
            properties = ModalBottomSheetProperties(
                shouldDismissOnBackPress = !state.busy,
                shouldDismissOnClickOutside = !state.busy,
            ),
            containerColor = MaterialTheme.colorScheme.surface,
            dragHandle = null,
        ) {
            ConflictReviewPanel(state, viewModel)
        }
    } else {
        val dimens = OpenTasksTheme.dimens
        Dialog(
            onDismissRequest = { viewModel.onIntent(ConflictReviewIntent.Close) },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Surface(
                modifier = Modifier.padding(dimens.paddingXXLarge).widthIn(max = dimens.taskOverviewMaxWidth),
                shape = RoundedCornerShape(dimens.cornerXLarge),
            ) {
                ConflictReviewPanel(state, viewModel)
            }
        }
    }
}

@Composable
internal fun ConflictReviewPanel(state: ConflictReviewState, viewModel: ConflictReviewViewModel) {
    ConflictReviewContent(
        state = state,
        onClose = { viewModel.onIntent(ConflictReviewIntent.Close) },
        onRetry = { viewModel.onIntent(ConflictReviewIntent.Retry) },
        onBack = { viewModel.onIntent(ConflictReviewIntent.Back) },
        onSelect = { viewModel.onIntent(ConflictReviewIntent.Select(it)) },
        onChoose = { item, field, choice ->
            viewModel.onIntent(ConflictReviewIntent.Choose(item, field, choice))
        },
        onLater = { item, field -> viewModel.onIntent(ConflictReviewIntent.Later(item, field)) },
        onSaveAsNew = { viewModel.onIntent(ConflictReviewIntent.SaveAsNew(it)) },
        onRequestDiscard = { viewModel.onIntent(ConflictReviewIntent.ConfirmDiscard(it, true)) },
    )
    val selected = state.selected
    if (state.confirmingDiscard && selected != null) {
        val cancel = { viewModel.onIntent(ConflictReviewIntent.ConfirmDiscard(selected, false)) }
        AlertDialog(
            onDismissRequest = cancel,
            title = { Text(stringResource(Res.string.conflict_discard_title)) },
            text = { Text(stringResource(Res.string.conflict_discard_message, selected.title)) },
            dismissButton = { DialogCancelTextButton(onClick = cancel) },
            confirmButton = {
                TextButton(onClick = { viewModel.onIntent(ConflictReviewIntent.Discard(selected)) }) {
                    Text(stringResource(Res.string.discard), color = MaterialTheme.colorScheme.error)
                }
            },
        )
    }
}

@Composable
internal fun ConflictReviewContent(
    state: ConflictReviewState,
    onClose: () -> Unit,
    onRetry: () -> Unit,
    onBack: () -> Unit,
    onSelect: (ReviewItem) -> Unit,
    onChoose: (ReviewItem, ReviewField, ConflictChoice) -> Unit,
    onLater: (ReviewItem, ReviewField) -> Unit,
    onSaveAsNew: (ReviewItem) -> Unit,
    onRequestDiscard: (ReviewItem) -> Unit,
) {
    val dimens = OpenTasksTheme.dimens
    val selected = state.selected
    Column(Modifier.fillMaxWidth().padding(vertical = dimens.paddingMedium)) {
        Row(
            Modifier.padding(horizontal = dimens.paddingMedium),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (selected != null && state.editorTaskId == null && state.items.size > 1) OpenTasksBackButton(onClick = onBack)
            Text(
                selected?.title?.ifBlank { stringResource(Res.string.conflict_untitled) }
                    ?: stringResource(Res.string.review_changes),
                modifier = Modifier.weight(1f).padding(horizontal = dimens.paddingMedium).semantics { heading() },
                style = MaterialTheme.typography.titleLarge,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            OpenTasksCloseButton(onClick = onClose)
        }
        HorizontalDivider()
        when {
            state.readFailed -> TextButton(onClick = onRetry) { Text(stringResource(Res.string.conflict_load_failed)) }
            state.busy || (selected != null && state.visibleFields.isEmpty()) ->
                Text(stringResource(Res.string.loading), Modifier.padding(horizontal = dimens.paddingXLarge))
            state.actionFailed -> Text(
                stringResource(Res.string.conflict_action_failed),
                Modifier.padding(horizontal = dimens.paddingXLarge),
                color = MaterialTheme.colorScheme.error,
            )
        }
        key(selected?.key) {
            LazyColumn(Modifier.weight(1f, fill = false)) {
                if (state.editorTaskId != null && !state.readFailed) {
                    item(key = "editor_review") {
                        Text(
                            stringResource(if (selected == null) Res.string.conflict_review_unavailable else Res.string.conflict_review_required),
                            Modifier.padding(horizontal = dimens.paddingXLarge, vertical = dimens.paddingMedium),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
                if (state.editorTaskId != null && selected == null) return@LazyColumn
                when {
                    selected == null -> items(state.items, key = { it.key }) { item ->
                        SettingsRow(
                            title = item.title.ifBlank { stringResource(Res.string.conflict_untitled) },
                            summary = if (item.conflict.deleted) stringResource(Res.string.conflict_deleted)
                                else stringResource(Res.string.conflict_field_count, item.conflict.fields.size),
                            onClick = { onSelect(item) },
                            enabled = !state.busy,
                        )
                    }
                    selected.conflict.deleted -> {
                        item(key = "draft") {
                            Column(Modifier.padding(dimens.paddingXLarge)) {
                                Text(stringResource(Res.string.conflict_deleted_help), style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    stringResource(Res.string.conflict_draft_counts, selected.conflict.tagIds.size, selected.conflict.attachments.size),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        items(state.visibleFields, key = { it.field.name }) { field ->
                            ReviewValues(field.field.label(), field.mine, Modifier.padding(horizontal = dimens.paddingXLarge, vertical = dimens.paddingSmall))
                        }
                    }
                    else -> items(state.visibleFields, key = { it.field.name }) { field ->
                        FieldComparison(
                            field,
                            pending = selected.pending[field.field],
                            tooLarge = state.oversizedField == field.field,
                            enabled = !state.busy && !state.readFailed && selected.awaiting == null,
                            onChoose = { onChoose(selected, field, it) },
                            onLater = { onLater(selected, field) },
                        )
                    }
                }
            }
        }
        if (selected != null && selected.conflict.deleted) {
            DraftActions(
                enabled = !state.busy && !state.readFailed && state.visibleFields.isNotEmpty(),
                onLater = onBack,
                onSaveAsNew = { onSaveAsNew(selected) },
                onDiscard = { onRequestDiscard(selected) },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DraftActions(enabled: Boolean, onLater: () -> Unit, onSaveAsNew: () -> Unit, onDiscard: () -> Unit) {
    val dimens = OpenTasksTheme.dimens
    HorizontalDivider()
    FlowRow(
        Modifier.fillMaxWidth().padding(horizontal = dimens.paddingMedium),
        horizontalArrangement = Arrangement.spacedBy(dimens.spacerSmall, Alignment.End),
    ) {
        TextButton(onClick = onLater) { Text(stringResource(Res.string.conflict_later)) }
        TextButton(onClick = onDiscard, enabled = enabled) { Text(stringResource(Res.string.conflict_discard), color = MaterialTheme.colorScheme.error) }
        Button(onClick = onSaveAsNew, enabled = enabled) { Text(stringResource(Res.string.conflict_save_new)) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FieldComparison(
    field: ReviewField,
    pending: ConflictChoice?,
    tooLarge: Boolean,
    enabled: Boolean,
    onChoose: (ConflictChoice) -> Unit,
    onLater: () -> Unit,
) {
    val dimens = OpenTasksTheme.dimens
    Column(
        Modifier.fillMaxWidth().padding(horizontal = dimens.paddingXLarge, vertical = dimens.paddingLarge),
        verticalArrangement = Arrangement.spacedBy(dimens.spacerLarge),
    ) {
        Text(stringResource(field.field.label()), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        if (field.field == ConflictField.SCHEDULE) {
            Text(stringResource(Res.string.conflict_schedule_help), style = MaterialTheme.typography.bodySmall)
        }
        var showSource by remember(field) { mutableStateOf(false) }
        if (field.hasDescriptionSource) {
            TextButton(onClick = { showSource = !showSource }) {
                Text(stringResource(if (showSource) Res.string.conflict_show_preview else Res.string.conflict_show_source))
            }
        }
        if (LocalWindowSizeCategory.current == WindowSizeCategory.COMPACT) {
            ReviewValues(Res.string.conflict_original, field.original, showSource = showSource)
            ReviewValues(Res.string.conflict_synced, field.synced, showSource = showSource)
            ReviewValues(Res.string.conflict_mine, field.mine, showSource = showSource)
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(dimens.spacerXLarge)) {
                ReviewValues(Res.string.conflict_original, field.original, Modifier.weight(1f), showSource)
                ReviewValues(Res.string.conflict_synced, field.synced, Modifier.weight(1f), showSource)
                ReviewValues(Res.string.conflict_mine, field.mine, Modifier.weight(1f), showSource)
            }
        }
        if (pending != null) {
            val message = if (pending == ConflictChoice.MINE) Res.string.conflict_mine_pending
                else Res.string.conflict_synced_pending
            Text(stringResource(message), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
        } else {
            if (tooLarge) {
                Text(
                    stringResource(Res.string.conflict_choice_too_large),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(dimens.spacerSmall)) {
                OutlinedButton(enabled = enabled, onClick = { onChoose(ConflictChoice.SYNCED) }) { Text(stringResource(Res.string.conflict_use_synced)) }
                OutlinedButton(enabled = enabled, onClick = { onChoose(ConflictChoice.MINE) }) { Text(stringResource(Res.string.conflict_use_mine)) }
                TextButton(onClick = onLater) { Text(stringResource(Res.string.conflict_later)) }
            }
        }
    }
    HorizontalDivider()
}

@Composable
private fun ReviewValues(
    label: StringResource,
    values: List<ReviewValue>,
    modifier: Modifier = Modifier,
    showSource: Boolean = false,
) {
    Column(modifier) {
        Text(stringResource(label), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (values.isEmpty()) Text(stringResource(Res.string.none), style = MaterialTheme.typography.bodyMedium)
        for (value in values) {
            val text = when {
                showSource -> stringResource(Res.string.conflict_exact_description, value.source ?: value.text)
                value.resource == null -> value.text
                value.text.isEmpty() -> stringResource(value.resource)
                else -> stringResource(value.resource, value.text)
            }
            Text(
                if (value.label == null) text else stringResource(Res.string.conflict_labeled_value, stringResource(value.label), text),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

private fun ConflictField.label(): StringResource = when (this) {
    ConflictField.TITLE -> Res.string.conflict_title
    ConflictField.CONTENT -> Res.string.description_hint
    ConflictField.SUBTASKS -> Res.string.subtasks
    ConflictField.PRIORITY -> Res.string.priority
    ConflictField.SCHEDULE -> Res.string.conflict_due
    ConflictField.STARRED -> Res.string.starred
    ConflictField.SHORTLISTED -> Res.string.shortlist
    ConflictField.CATEGORY -> Res.string.task_view_list
    ConflictField.URGENT -> Res.string.conflict_urgent
    ConflictField.IMPORTANT -> Res.string.conflict_important
    ConflictField.SOURCE -> Res.string.conflict_source
    ConflictField.LOCATION -> Res.string.conflict_location
    ConflictField.URL -> Res.string.conflict_url
    ConflictField.ORGANIZER -> Res.string.organizer_hint
    ConflictField.EVENT_STATUS -> Res.string.event_status_hint
    ConflictField.ATTENDEES -> Res.string.conflict_attendees
}
