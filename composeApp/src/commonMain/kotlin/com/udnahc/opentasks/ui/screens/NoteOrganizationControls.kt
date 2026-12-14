package com.udnahc.opentasks.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import com.udnahc.opentasks.ui.theme.minimumInteractiveTargetSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import com.udnahc.opentasks.data.model.Note
import com.udnahc.opentasks.data.model.Tag
import com.udnahc.opentasks.data.model.NoteOrganization
import com.udnahc.opentasks.ui.theme.OpenTasksTheme
import com.udnahc.opentasks.viewmodel.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import opentasks.composeapp.generated.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

internal val NoteOrganizationSaver = Saver<NoteOrganization, String>(
    save = { Json.encodeToString(it) }, restore = { Json.decodeFromString(it) },
)

/** Organization is part of the editor draft and commits through the ordinary note Save action. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun NoteOrganizationControls(
    model: NoteViewModel, noteId: String?, value: NoteOrganization,
    onChange: (NoteOrganization) -> Unit, enabled: Boolean, onOpenNote: (Note) -> Unit,
) {
    var dialog by rememberSaveable { mutableStateOf<String?>(null) }
    FlowRow(Modifier.fillMaxWidth()) {
        TextButton(onClick = { dialog = "organize" }, enabled = enabled) { Text(stringResource(Res.string.note_organize)) }
        TextButton(onClick = { dialog = "links" }, enabled = enabled) { Text(stringResource(Res.string.note_links)) }
        if (value.isPinned) Text(stringResource(Res.string.note_pinned), style = MaterialTheme.typography.labelSmall)
        if (value.isArchived) Text(stringResource(Res.string.note_archived), style = MaterialTheme.typography.labelSmall)
    }
    if (dialog == "organize") {
        val tags by model.tagRead.collectAsState()
        NoteOrganizationDialog(
            value, tags.value.orEmpty(), onChange, createTag = { model.awaitTagCreation(it) },
            onDismiss = { dialog = null },
            loadState = tags.state, onRetry = { model.onIntent(NoteIntent.RetryTags) },
        )
    } else if (dialog == "links") {
        val context = NoteEditorContext(noteId, value)
        LaunchedEffect(context) { model.onIntent(NoteIntent.EditorContextChanged(context)) }
        val read by model.relationRead.collectAsState()
        val relations = read.value?.takeIf { it.context == context }
        NoteLinksDialog(
            value, relations ?: NoteRelations(), onChange, onDismiss = { dialog = null },
            onOpenNote = { dialog = null; onOpenNote(it) },
            loadState = if (read.state == NoteLoadState.READY && relations == null) NoteLoadState.LOADING else read.state,
            onRetry = { model.onIntent(NoteIntent.RetryRelations) },
        )
    }
}

/** Keep the suspend callback owned by the dialog, including cancellation on disposal. */
private suspend fun NoteViewModel.awaitTagCreation(name: String): String? {
    val request = NoteIntent.CreateTag(name)
    if (!onIntent(request)) return null
    return try {
        val result = tagCreation.first { it == null || it.request !== request || !it.busy }
        if (result == null || result.request !== request) throw CancellationException("Tag request retired")
        result.tagId
    } finally {
        onIntent(NoteIntent.ReleaseTagRequest(request))
    }
}

@Composable
internal fun NoteOrganizationDialog(
    value: NoteOrganization, tags: List<Tag>, onChange: (NoteOrganization) -> Unit,
    createTag: suspend (String) -> String?, onDismiss: () -> Unit,
    loadState: NoteLoadState = NoteLoadState.READY, onRetry: () -> Unit = {},
) {
    var tagName by rememberSaveable { mutableStateOf("") }
    var adding by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = { if (!adding) onDismiss() },
        title = { Text(stringResource(Res.string.note_organize)) },
        text = {
            Column {
                Text(stringResource(Res.string.note_organization_save_hint), style = MaterialTheme.typography.bodySmall)
                NoteOptionRow(stringResource(Res.string.note_pinned), value.isPinned, !adding) { onChange(value.copy(isPinned = it)) }
                NoteOptionRow(stringResource(Res.string.note_archived), value.isArchived, !adding) { onChange(value.copy(isArchived = it)) }
                Text(stringResource(Res.string.note_tags), style = MaterialTheme.typography.titleSmall)
                NoteReadStatus(loadState, onRetry)
                if (tags.isEmpty() && loadState == NoteLoadState.READY) Text(stringResource(Res.string.none))
                LazyColumn(Modifier.weight(1f, fill = false)) {
                    items(tags, key = { it.id }) { tag ->
                        NoteOptionRow(tag.name, tag.id in value.tagIds, !adding && loadState == NoteLoadState.READY) { checked ->
                            onChange(value.copy(tagIds = if (checked) (value.tagIds + tag.id).distinct() else value.tagIds - tag.id))
                        }
                    }
                }
                OutlinedTextField(tagName, { tagName = it; failed = false }, enabled = !adding, singleLine = true,
                    label = { Text(stringResource(Res.string.note_new_tag)) }, modifier = Modifier.fillMaxWidth())
                if (failed) Text(stringResource(Res.string.note_tag_save_error), color = MaterialTheme.colorScheme.error)
                TextButton(enabled = !adding && loadState == NoteLoadState.READY && tagName.isNotBlank(), onClick = {
                    adding = true
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            val id = createTag(tagName)
                            failed = id == null
                            if (id != null) { onChange(value.copy(tagIds = (value.tagIds + id).distinct())); tagName = "" }
                        } finally { adding = false }
                    }
                }) { Text(stringResource(Res.string.note_add_tag)) }
                if (adding) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        confirmButton = { TextButton(onClick = onDismiss, enabled = !adding) { Text(stringResource(Res.string.done)) } },
    )
}

@Composable
private fun NoteOptionRow(label: String, checked: Boolean, enabled: Boolean, onChecked: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = onChecked)
        .minimumInteractiveTargetSize(), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
        Text(label, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun NoteLinksDialog(
    value: NoteOrganization, relations: NoteRelations, onChange: (NoteOrganization) -> Unit,
    onDismiss: () -> Unit, onOpenNote: (Note) -> Unit,
    loadState: NoteLoadState = NoteLoadState.READY, onRetry: () -> Unit = {},
) {
    val ready = loadState == NoteLoadState.READY
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column {
                Text(stringResource(Res.string.note_links))
                NoteReadStatus(loadState, onRetry)
            }
        },
        text = {
            LazyColumn {
                item { Text(stringResource(Res.string.note_organization_save_hint), style = MaterialTheme.typography.bodySmall) }
                item { Text(stringResource(Res.string.note_linked_notes), style = MaterialTheme.typography.titleSmall) }
                if (ready && relations.linked.isEmpty()) item { Text(stringResource(Res.string.note_no_links)) }
                items(relations.linked, key = { "linked:${it.id}" }) { reference ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { reference.note?.let(onOpenNote) }, enabled = ready && reference.note != null, modifier = Modifier.weight(1f)) {
                            Text(reference.title.ifBlank { stringResource(if (reference.note == null) Res.string.note_link_unavailable else Res.string.note_untitled) }, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        TextButton(enabled = ready, onClick = { onChange(value.copy(linkedNoteIds = value.linkedNoteIds - reference.id)) }) { Text(stringResource(Res.string.note_unlink)) }
                    }
                }
                item { Text(stringResource(Res.string.note_backlinks), style = MaterialTheme.typography.titleSmall) }
                if (ready && relations.backlinks.isEmpty()) item { Text(stringResource(Res.string.note_no_backlinks)) }
                items(relations.backlinks, key = { "backlink:${it.id}" }) { reference ->
                    TextButton(enabled = ready, onClick = { reference.note?.let(onOpenNote) }) {
                        Text(reference.title.ifBlank { stringResource(Res.string.note_untitled) }, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                item { Text(stringResource(Res.string.note_insert_link), style = MaterialTheme.typography.titleSmall) }
                items(relations.available, key = { "available:${it.id}" }) { reference ->
                    TextButton(enabled = ready, onClick = { onChange(value.copy(linkedNoteIds = (value.linkedNoteIds + reference.id).distinct())) }) {
                        Text(reference.title.ifBlank { stringResource(Res.string.note_untitled) }, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(Res.string.done)) } },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun NoteLibraryControls(model: NoteViewModel, showSearch: Boolean = false) {
    val (filter, selectedTagName) = model.filterState.collectAsState().value
    var viewMenu by remember { mutableStateOf(false) }
    var tagMenu by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(horizontal = OpenTasksTheme.dimens.paddingMedium)) {
        if (showSearch) {
            val query by model.searchQuery.collectAsState()
            OutlinedTextField(query, { model.onIntent(NoteIntent.Search(it)) }, singleLine = true,
                placeholder = { Text(stringResource(Res.string.notes_search_action)) }, modifier = Modifier.fillMaxWidth())
        }
        FlowRow {
            Box {
                TextButton(onClick = { viewMenu = true }) { Text(stringResource(filter.view.label())) }
                DropdownMenu(expanded = viewMenu, onDismissRequest = { viewMenu = false }) {
                    NoteLibraryView.entries.forEach { view ->
                        DropdownMenuItem(text = { Text(stringResource(view.label())) }, onClick = {
                            model.onIntent(NoteIntent.Filter.View(view))
                            viewMenu = false
                        })
                    }
                }
            }
            Box {
                TextButton(onClick = { tagMenu = true }) { Text(selectedTagName ?: stringResource(if (filter.tagId == null) Res.string.note_all_tags else Res.string.note_tag_filter), maxLines = 1, overflow = TextOverflow.Ellipsis) }
                if (tagMenu) {
                    val tags by model.tagRead.collectAsState()
                    NoteTagFilterDialog(
                        tags, filter.tagId, onRetry = { model.onIntent(NoteIntent.RetryTags) }, onDismiss = { tagMenu = false },
                        onSelect = { model.onIntent(NoteIntent.Filter.Tag(it)); tagMenu = false },
                    )
                }
            }
            if (filter != NoteLibraryFilter()) TextButton(onClick = { model.onIntent(NoteIntent.Filter.Clear) }) {
                Text(stringResource(Res.string.clear_filter))
            }
        }
    }
}

@Composable
private fun NoteTagFilterDialog(
    tags: NoteRead<List<Tag>>, selectedId: String?, onRetry: () -> Unit,
    onDismiss: () -> Unit, onSelect: (String?) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.note_tags)) },
        text = {
            Column {
                NoteReadStatus(tags.state, onRetry)
                LazyColumn(Modifier.heightIn(max = OpenTasksTheme.dimens.minimumInteractiveTargetSize * 7)) {
                    item(key = "all") {
                        SelectedOptionRow(stringResource(Res.string.note_all_tags), selectedId == null, onClick = { onSelect(null) })
                    }
                    items(tags.value.orEmpty(), key = { "tag:${it.id}" }) { tag ->
                        SelectedOptionRow(
                            tag.name, selectedId == tag.id,
                            onClick = if (tags.state == NoteLoadState.READY) ({ onSelect(tag.id) }) else null,
                        )
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { DialogCancelTextButton(onClick = onDismiss) },
    )
}

private fun NoteLibraryView.label(): StringResource = when (this) {
    NoteLibraryView.ACTIVE -> Res.string.note_view_active
    NoteLibraryView.PINNED -> Res.string.note_pinned
    NoteLibraryView.ARCHIVE -> Res.string.note_view_archive
    NoteLibraryView.RECENT -> Res.string.note_view_recent
    NoteLibraryView.UNTAGGED -> Res.string.note_view_untagged
    NoteLibraryView.UNFINISHED_TASKS -> Res.string.note_view_unfinished
}
