package com.udnahc.opentasks.ui.screens

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.Composition
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.use
import com.udnahc.opentasks.data.model.Note
import com.udnahc.opentasks.data.model.UiExperience
import com.udnahc.opentasks.testutil.testTask
import com.udnahc.opentasks.viewmodel.TaskFormDestinationState
import kotlinx.datetime.LocalDate
import com.udnahc.opentasks.testutil.testNote
import com.udnahc.opentasks.ui.theme.OpenTasksTheme
import kotlinx.coroutines.flow.MutableStateFlow
import opentasks.composeapp.generated.resources.Res
import opentasks.composeapp.generated.resources.try_again
import org.jetbrains.compose.resources.stringResource
import com.udnahc.opentasks.data.model.NoteOrganization
import com.mohamedrejeb.richeditor.model.RichTextState
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class NoteEditorRequestRestorationTest {
    @OptIn(ExperimentalMaterial3Api::class)
    @Test
    fun bothNoteEditorsKeepTypedTitleThroughRefreshFailureAndRetry() {
        for (experience in UiExperience.entries) {
            val requestToken = 7L
            val stored = testNote(id = "note", title = "Persisted")
            val note = mutableStateOf<Note?>(null)
            val failed = mutableStateOf(true)
            val retry = { failed.value = false }
            var retryLabel = ""
            ImageComposeScene(width = 480, height = 850) {
                OpenTasksTheme(uiExperience = experience) {
                    retryLabel = stringResource(Res.string.try_again)
                    val onRetry = retry.takeIf { failed.value }
                    val seed = note.value
                    NoteEditorRequestScope(requestToken) {
                        if (experience == UiExperience.REIMAGINED) {
                            ReimaginedNotesWorkspace(
                                active = true, loading = seed == null, requestToken = requestToken, note = seed,
                                initialCapture = "", savedRevision = 0L, isBusy = false, isMissing = false,
                                errorMessage = null, onRetryRead = onRetry, library = MutableStateFlow(emptyList()),
                                linkedTasks = MutableStateFlow(emptyList()), linkedTaskPreview = MutableStateFlow(emptyList()),
                                onSelectNote = {}, onClose = {}, onSaveAsNew = { _, _, _ -> },
                                onSave = { _, _, _ -> }, onSaveAndOpenTasks = null, onDelete = null,
                                onLinkedTaskComplete = {}, onBackHandler = { _, _ -> }, navigation = {},
                            )
                        } else if (seed == null) {
                            LoadingNoteBottomSheet(
                                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                                requestToken = requestToken,
                                isBusy = false,
                                onDismiss = {},
                                onBackHandler = { _, _ -> },
                                onRetryRead = onRetry,
                            )
                        } else {
                            CreateNoteBottomSheet(
                                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                                requestToken = requestToken,
                                editNote = seed,
                                onRetryRead = onRetry,
                                onDismiss = {},
                                onSave = { _, _, _ -> },
                            )
                        }
                    }
                }
            }.use { scene ->
                scene.render().close()
                scene.clickRetry(retryLabel)
                assertEquals(false, failed.value)
                note.value = stored
                val typed = "Unsaved title"
                assertEquals(true, scene.titleField(stored.title).config[SemanticsActions.SetText].action?.invoke(AnnotatedString(typed)))
                failed.value = true
                scene.titleField(typed)
                scene.clickRetry(retryLabel)
                assertEquals(false, failed.value)
                scene.titleField(typed)
                note.value = stored.copy(title = "Refreshed title")
                scene.titleField(typed)
            }
        }
    }

    @Test
    fun taskDestinationKeepsTypedTitleUntilRetryReturnsTheRefreshedTask() {
        val stored = testTask(id = "task", title = "Persisted")
        val state = mutableStateOf<TaskFormDestinationState>(TaskFormDestinationState.Ready(stored))
        var retryLabel = ""
        ImageComposeScene(width = 480, height = 850) {
            OpenTasksTheme {
                retryLabel = stringResource(Res.string.try_again)
                TaskEditorDestination(state.value, missingMessage = "", onBack = {},
                    onRetry = { state.value = TaskFormDestinationState.Ready(stored) }) { task ->
                    CreateTaskScreen(onBack = {}, currentDate = LocalDate(2026, 3, 10), editTask = task, onSave = {})
                }
            }
        }.use { scene ->
            val typed = "Unsaved task title"
            assertEquals(true, scene.titleField(stored.title).config[SemanticsActions.SetText].action?.invoke(AnnotatedString(typed)))
            state.value = TaskFormDestinationState.Ready(stored, readFailed = true)
            scene.titleField(typed)
            scene.clickRetry(retryLabel)
            assertEquals(TaskFormDestinationState.Ready(stored), state.value)
            scene.titleField(typed)
            state.value = TaskFormDestinationState.Ready(stored.copy(title = "Refreshed"))
            scene.titleField(typed)
        }
    }

    private fun ImageComposeScene.nodes(): List<SemanticsNode> {
        render().close()
        return semanticsOwners.flatMap { it.rootSemanticsNode.descendants() }
    }

    private fun ImageComposeScene.clickRetry(label: String) {
        require(label.isNotBlank()) { "Render the scene before reading the localized retry label" }
        val button = nodes()
            .filter { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
            .mapNotNull { textNode ->
                generateSequence(textNode) { it.parent }.firstOrNull { it.config.contains(SemanticsActions.OnClick) }
            }
            .distinctBy { it.id }
            .single()
        assertEquals(true, button.config[SemanticsActions.OnClick].action?.invoke())
    }

    private fun ImageComposeScene.titleField(value: String) = nodes().single {
        it.config.getOrNull(SemanticsProperties.EditableText)?.text == value
    }

    private fun SemanticsNode.descendants(): List<SemanticsNode> = listOf(this) + children.flatMap { it.descendants() }

    @Test
    fun discardDuringRestoredLoadingCannotTransferDraftToAnotherNoteOrNewNote() {
        EditorInputs.entries.forEach { inputs ->
            listOf("note-b", null).forEach { nextNoteId ->
                val saved = saveEditedDraft(inputs)
                DraftComposition(saved.values).use { restored ->
                    assertNull(restored.render(inputs, requestToken = 7L, noteId = "note-a", loading = true))
                    // The loading UI retires the request before its draft savers ever mount.
                    assertNull(restored.render(inputs, requestToken = 8L, noteId = null, active = false))
                    val next = assertNotNull(restored.render(
                        inputs,
                        requestToken = 9L,
                        noteId = nextNoteId,
                        title = if (nextNoteId == null) "" else "B title",
                        html = if (nextNoteId == null) "" else "<p>B body</p>",
                    ))

                    assertEquals(if (nextNoteId == null) "" else "B title", next.title.value)
                    assertEquals(normalizedHtml(if (nextNoteId == null) "" else "<p>B body</p>"), next.rich.toHtml())
                    assertEquals(NoteOrganization(), next.organization.value)
                    assertEquals(next.title.value, next.baselineTitle.value)
                    assertEquals(next.rich.toHtml(), next.baselineHtml.value)
                }
            }
        }
    }

    @Test
    fun sameRequestRestoresUnsavedFieldsAfterLoadingEvenWhenTheNoteIsMissing() {
        EditorInputs.entries.forEach { inputs ->
            val saved = saveEditedDraft(inputs)
            DraftComposition(saved.values).use { restored ->
                assertNull(restored.render(inputs, requestToken = 7L, noteId = "note-a", loading = true))
                // A missing note remounts the same identity with blank seed fields.
                val draft = assertNotNull(restored.render(inputs, requestToken = 7L, noteId = "note-a"))
                assertEquals(saved.draft, draft.snapshot())
            }
        }
    }

    @Test
    fun reimaginedCreateAndRecoveryKeepDraftStateWhenTheCommittedNoteIdChanges() {
        listOf(null, "deleted-note").forEach { originalNoteId ->
            DraftComposition().use { composition ->
                val draft = assertNotNull(composition.render(
                    EditorInputs.REQUEST_TOKEN,
                    requestToken = 7L,
                    noteId = originalNoteId,
                    title = "Draft title",
                    html = "<p>Draft body</p>",
                ))
                draft.title.value = "Saved title"
                draft.rich.setHtml("<p><strong>Saved body</strong></p>")
                draft.baselineTitle.value = draft.title.value
                draft.baselineHtml.value = draft.rich.toHtml()
                val saved = draft.snapshot()

                val committed = assertNotNull(composition.render(
                    EditorInputs.REQUEST_TOKEN,
                    requestToken = 7L,
                    noteId = "newly-committed-note",
                    title = "Different seed must not replace the draft",
                    html = "<p>Different seed</p>",
                ))
                assertEquals(saved, committed.snapshot())
            }
        }
    }

    private fun saveEditedDraft(inputs: EditorInputs): SavedDraft = DraftComposition().use { composition ->
        val draft = assertNotNull(composition.render(
            inputs,
            requestToken = 7L,
            noteId = "note-a",
            title = "A persisted title",
            html = "<p>A persisted body</p>",
        ))
        draft.organization.value = NoteOrganization(true, true, listOf("tag"), listOf("linked"))
        draft.title.value = "A unsaved title"
        draft.rich.setHtml("<p><em>A unsaved body</em></p>")
        SavedDraft(composition.save(), draft.snapshot())
    }

    private enum class EditorInputs { NOTE_ID, REQUEST_TOKEN }

    private data class Draft(
        val title: MutableState<String>,
        val rich: RichTextState,
        val baselineTitle: MutableState<String>,
        val baselineHtml: MutableState<String>,
        val organization: MutableState<NoteOrganization>,
    ) {
        fun snapshot() = DraftSnapshot(title.value, rich.toHtml(), baselineTitle.value, baselineHtml.value, organization.value)
    }

    private data class DraftSnapshot(val title: String, val html: String, val baselineTitle: String, val baselineHtml: String, val organization: NoteOrganization)
    private data class SavedDraft(val values: Map<String, List<Any?>>, val draft: DraftSnapshot)

    /** Exercises real composition/registry restoration without creating a native window or UI nodes. */
    private class DraftComposition(restoredValues: Map<String, List<Any?>>? = null) : AutoCloseable {
        private val registry = SaveableStateRegistry(restoredValues) { true }
        private val recomposer = Recomposer(EmptyCoroutineContext)
        private val composition = Composition(NoOpApplier(), recomposer)
        private var draft: Draft? = null

        fun render(
            inputs: EditorInputs,
            requestToken: Long,
            noteId: String?,
            title: String = "",
            html: String = "",
            loading: Boolean = false,
            active: Boolean = true,
        ): Draft? {
            if (loading || !active) draft = null
            composition.setContent {
                CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                    if (active) NoteEditorRequestScope(requestToken) {
                        if (!loading) {
                            val stateInput = when (inputs) {
                                EditorInputs.NOTE_ID -> noteId ?: "create-note"
                                EditorInputs.REQUEST_TOKEN -> requestToken
                            }
                            val currentTitle = rememberSaveable(stateInput) { mutableStateOf(title) }
                            val rich = rememberSaveable(stateInput, saver = RichTextState.Saver) {
                                RichTextState().apply { if (html.isNotBlank()) setHtml(html) }
                            }
                            val baselineTitle = rememberSaveable(stateInput) { mutableStateOf(title) }
                            val baselineHtml = rememberSaveable(stateInput) { mutableStateOf(normalizedHtml(html)) }
                            val organization = rememberSaveable(stateInput, stateSaver = NoteOrganizationSaver) { mutableStateOf(NoteOrganization()) }
                            SideEffect { draft = Draft(currentTitle, rich, baselineTitle, baselineHtml, organization) }
                        }
                    }
                }
            }
            return draft
        }

        fun save(): Map<String, List<Any?>> = registry.performSave()

        override fun close() {
            composition.dispose()
            recomposer.cancel()
        }
    }

    private class NoOpApplier : AbstractApplier<Unit>(Unit) {
        override fun insertTopDown(index: Int, instance: Unit) = Unit
        override fun insertBottomUp(index: Int, instance: Unit) = Unit
        override fun remove(index: Int, count: Int) = Unit
        override fun move(from: Int, to: Int, count: Int) = Unit
        override fun onClear() = Unit
    }

    private companion object {
        fun normalizedHtml(html: String): String = RichTextState().apply {
            if (html.isNotBlank()) setHtml(html)
        }.toHtml()
    }
}
