package com.udnahc.opentasks.viewmodel

import com.udnahc.opentasks.data.model.Note
import com.udnahc.opentasks.data.model.NoteOrganization
import com.udnahc.opentasks.data.model.RecurrenceType
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.TaskStatus
import com.udnahc.opentasks.domain.action.task.TaskCompletionChoice

sealed interface NoteIntent {
    data class Search(val query: String) : NoteIntent
    sealed interface Filter : NoteIntent {
        data class View(val view: NoteLibraryView) : Filter
        data class Tag(val tagId: String?) : Filter
        data object Clear : Filter
    }

    data class Select(val noteId: String?) : NoteIntent
    data class EditorContextChanged(val context: NoteEditorContext) : NoteIntent
    data object RetryLibrary : NoteIntent
    data object RetrySelection : NoteIntent
    data object RetryRelations : NoteIntent
    data object RetryTags : NoteIntent
    data object RetryLinkedTasks : NoteIntent

    data class Create(
        val requestToken: Long,
        val title: String,
        val content: String,
        val organization: NoteOrganization = NoteOrganization(),
        val recoveryNoteId: String? = null,
        val openTasks: Boolean = false,
    ) : NoteIntent
    data class Update(val requestToken: Long, val note: Note, val openTasks: Boolean = false) : NoteIntent
    data class Delete(val requestToken: Long, val note: Note) : NoteIntent
    data class ConsumeMutation(val state: NoteMutationState) : NoteIntent

    class CreateTag(val name: String) : NoteIntent
    class ReleaseTagRequest(val request: CreateTag) : NoteIntent

    data class ToggleLinkedTask(val task: Task) : NoteIntent
    data class CompleteOccurrence(val choice: TaskCompletionChoice) : NoteIntent
    data class CompleteSeries(val choice: TaskCompletionChoice) : NoteIntent
    data class DismissSeries(val choice: TaskCompletionChoice) : NoteIntent
    data class ConsumeTaskFailure(val event: TaskMutationFailureEvent) : NoteIntent
}

internal data class NoteTagCreation(
    val request: NoteIntent.CreateTag,
    val busy: Boolean = true,
    val tagId: String? = null,
)

internal data class NoteFilterState(
    val filter: NoteLibraryFilter = NoteLibraryFilter(),
    val selectedTagName: String? = null,
)

internal fun NoteLibraryFilter.reduce(intent: NoteIntent.Filter): NoteLibraryFilter = when (intent) {
    is NoteIntent.Filter.View -> copy(view = intent.view)
    is NoteIntent.Filter.Tag -> copy(tagId = intent.tagId)
    NoteIntent.Filter.Clear -> NoteLibraryFilter()
}

// Selection can trail a new editor by a frame. Scope both rows and retry to their original note.
internal fun NoteRead<LinkedNoteTasks>.forEditor(noteId: String?): NoteRead<LinkedNoteTasks> =
    if (value?.noteId == noteId) this else NoteRead()

internal fun NoteRead<LinkedNoteTasks>.currentTasks(noteId: String?): List<Task> =
    if (state == NoteLoadState.READY) forEditor(noteId).value?.tasks.orEmpty() else emptyList()

internal fun TaskCompletionChoice.matches(tasks: List<Task>): Boolean = tasks.any { task ->
    task.id == taskId && task.status != TaskStatus.DONE &&
        task.recurrenceType != RecurrenceType.NONE && task.deadline == expectedOccurrence
}
