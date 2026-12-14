package com.udnahc.opentasks.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import com.udnahc.opentasks.data.model.Note
import com.udnahc.opentasks.ui.theme.isReimagined
import com.udnahc.opentasks.ui.theme.OpenTasksTheme
import com.udnahc.opentasks.viewmodel.NoteIntent
import com.udnahc.opentasks.viewmodel.NoteListItem
import com.udnahc.opentasks.viewmodel.NoteLoadState
import com.udnahc.opentasks.viewmodel.NoteViewModel
import opentasks.composeapp.generated.resources.note_pinned
import opentasks.composeapp.generated.resources.note_archived
import opentasks.composeapp.generated.resources.Res
import opentasks.composeapp.generated.resources.empty_notes
import opentasks.composeapp.generated.resources.loading
import opentasks.composeapp.generated.resources.retry
import opentasks.composeapp.generated.resources.saved_items_load_failed
import opentasks.composeapp.generated.resources.notes
import opentasks.composeapp.generated.resources.note_linked_count
import opentasks.composeapp.generated.resources.note_untitled
import org.jetbrains.compose.resources.stringResource

@Composable
fun NotesScreen(
    viewModel: NoteViewModel,
    onNoteClick: (Note) -> Unit,
    onCreateNote: (String) -> Unit = {},
    onSettingsClick: () -> Unit = {},
    isRefreshing: Boolean = false,
    syncEnabled: Boolean = true,
    onRefresh: () -> Unit = {},
    isObscured: Boolean = false,
) {
    if (isReimagined) {
        // Keep the library's local UI state mounted without observing data behind the workspace.
        val library = if (isObscured) viewModel.libraryRead.value else viewModel.libraryRead.collectAsState().value
        val query = if (isObscured) viewModel.searchQuery.value else viewModel.searchQuery.collectAsState().value
        ReimaginedNotesLibrary(library.value.orEmpty(), query, { viewModel.onIntent(NoteIntent.Search(it)) }, onNoteClick, onCreateNote, onSettingsClick,
            isRefreshing = isRefreshing, syncEnabled = syncEnabled, onRefresh = onRefresh,
            loadState = library.state, onRetry = { viewModel.onIntent(NoteIntent.RetryLibrary) },
            controls = { if (!isObscured) NoteLibraryControls(viewModel) })
        return
    }
    val library by viewModel.libraryRead.collectAsState()
    NotesContent(
        controls = { NoteLibraryControls(viewModel, showSearch = true) },
        notes = library.value.orEmpty(),
        loadState = library.state,
        onRetry = { viewModel.onIntent(NoteIntent.RetryLibrary) },
        onNoteClick = onNoteClick,
        onSettingsClick = onSettingsClick,
        isRefreshing = isRefreshing,
        syncEnabled = syncEnabled,
        onRefresh = onRefresh,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NotesContent(
    notes: List<NoteListItem>,
    onNoteClick: (Note) -> Unit,
    onSettingsClick: () -> Unit = {},
    isRefreshing: Boolean = false,
    syncEnabled: Boolean = true,
    onRefresh: () -> Unit = {},
    loadState: NoteLoadState = NoteLoadState.READY,
    onRetry: () -> Unit = {},
    controls: @Composable () -> Unit = {},
) {
    val dimens = OpenTasksTheme.dimens
    val density = LocalDensity.current
    val statusBarHeight = with(density) {
        WindowInsets.statusBars.getTop(this).toDp()
    }
    val navBarHeight = with(density) {
        WindowInsets.navigationBars.getBottom(this).toDp()
    }
    val topBarHeight = dimens.topBarHeight + statusBarHeight

    Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Column(Modifier.fillMaxSize().padding(top = topBarHeight)) {
        controls()
        NoteReadStatus(loadState, onRetry)
        SyncPullToRefresh(
            isRefreshing = isRefreshing,
            enabled = syncEnabled,
            onRefresh = onRefresh,
            modifier = Modifier.fillMaxSize(),
        ) {
            if (notes.isEmpty() && loadState == NoteLoadState.READY) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(Res.string.empty_notes),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        top = dimens.paddingMedium,
                        bottom = navBarHeight + dimens.fabAreaBottom + dimens.paddingXLarge,
                    ),
                ) {
                    items(notes, key = { it.note.id }) { note ->
                        NoteCard(note, enabled = loadState == NoteLoadState.READY) { onNoteClick(note.note) }
                    }
                }
            }
        }

        }
        // Translucent Top bar overlay
        OpenTasksTopBar(
            title = stringResource(Res.string.notes),
            containerStyle = OpenTasksTopBarContainerStyle.Translucent,
            actions = {
                OpenTasksSettingsButton(onClick = onSettingsClick)
            },
        )
    }
}

@Composable
internal fun NoteReadStatus(state: NoteLoadState, onRetry: () -> Unit) {
    if (state == NoteLoadState.READY) return
    Row(
        Modifier.fillMaxWidth().padding(horizontal = OpenTasksTheme.dimens.paddingMedium),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(if (state == NoteLoadState.ERROR) Res.string.saved_items_load_failed else Res.string.loading),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        if (state == NoteLoadState.ERROR) {
            TextButton(onClick = onRetry) { Text(stringResource(Res.string.retry)) }
        }
    }
}

@Composable
internal fun NoteCard(
    note: NoteListItem,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val noteData = note.note
    val dimens = OpenTasksTheme.dimens
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = dimens.paddingLarge, vertical = dimens.paddingSmall),
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(dimens.cornerLarge),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
    ) {
        Column(modifier = Modifier.padding(dimens.paddingLarge)) {
            if (noteData.isPinned) Text(stringResource(Res.string.note_pinned), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            if (noteData.isArchived) Text(stringResource(Res.string.note_archived), style = MaterialTheme.typography.labelSmall)
            if (note.tagNames.isNotBlank()) Text(note.tagNames, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (noteData.title.isNotBlank() || isReimagined) {
                Text(
                    text = if (noteData.title.isBlank()) stringResource(Res.string.note_untitled) else noteData.title,
                    modifier = Modifier.fillMaxWidth(),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(dimens.spacerSmall))
            }
            if (note.previewText.isNotBlank()) {
                Text(
                    text = note.previewText,
                    modifier = Modifier.fillMaxWidth(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(dimens.spacerSmall))
            }
            if (isReimagined && note.linkedTaskCount > 0) Text(stringResource(Res.string.note_linked_count, note.linkedTaskCount), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            Text(
                text = note.updatedAtText,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

// -- Previews ------------------------------------------------------------------

internal val previewNotes = listOf(
    NoteListItem(
        note = Note(
            id = "preview-note-1",
            title = "Meeting Notes",
            content = "Discussed roadmap priorities for Q2 and assigned owners",
            createdAt = 1773619200000L,
            updatedAt = 1773619200000L,
        ),
        previewText = "Discussed roadmap priorities for Q2 and assigned owners",
        updatedAtText = "Mar 15 2026",
    ),
    NoteListItem(
        note = Note(
            id = "preview-note-2",
            title = "Shopping List",
            content = "Milk, eggs, bread, coffee beans",
            createdAt = 1773532800000L,
            updatedAt = 1773532800000L,
        ),
        previewText = "Milk, eggs, bread, coffee beans",
        updatedAtText = "Mar 14 2026",
    ),
    NoteListItem(
        note = Note(
            id = "preview-note-3",
            title = "",
            content = "Quick thought: look into Kotlin Notebooks for data exploration",
            createdAt = 1773446400000L,
            updatedAt = 1773446400000L,
        ),
        previewText = "Quick thought: look into Kotlin Notebooks for data exploration",
        updatedAtText = "Mar 13 2026",
    ),
)
