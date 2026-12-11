package com.udnahc.opentasks.viewmodel

import com.udnahc.opentasks.domain.action.task.ToggleTaskCompleteAction
import com.udnahc.opentasks.domain.action.task.TaskCompletionHandler
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.udnahc.opentasks.data.auth.AccountBoundaryExecutor
import com.udnahc.opentasks.data.auth.AccountBoundaryRejectedException
import com.udnahc.opentasks.data.auth.withForegroundActionBoundary
import com.udnahc.opentasks.data.model.NoteOrganization
import com.udnahc.opentasks.domain.usecase.tag.ObserveAllTagsUseCase
import com.udnahc.opentasks.domain.action.note.GetOrCreateNoteTagAction
import kotlinx.coroutines.withContext
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.domain.usecase.task.ObserveAllTasksUseCase
import com.udnahc.opentasks.data.model.Note
import com.udnahc.opentasks.data.repository.CommittedMutation
import com.udnahc.opentasks.domain.action.note.AddNoteAction
import com.udnahc.opentasks.domain.action.note.DeleteNoteAction
import com.udnahc.opentasks.domain.action.note.UpdateNoteAction
import com.udnahc.opentasks.domain.time.DateTimeTextFormatter
import com.udnahc.opentasks.domain.time.EnglishDateTimeFormatter
import com.udnahc.opentasks.domain.time.LocalDaySignal
import com.udnahc.opentasks.domain.usecase.note.ObserveAllNotesUseCase
import com.udnahc.opentasks.domain.usecase.note.ObserveNoteByIdUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.lighthousegames.logging.logging

private val log = logging("NoteViewModel")

data class NoteListItem(
    val note: Note,
    val previewText: String,
    val updatedAtText: String,
    val linkedTaskCount: Int = 0,
    val searchText: String = "",
    val tagNames: String = "",
)

sealed interface NoteSelectionState {
    val noteId: String?

    data object Unselected : NoteSelectionState {
        override val noteId: String? = null
    }
    data class Loading(override val noteId: String) : NoteSelectionState
    data class Missing(override val noteId: String) : NoteSelectionState
    data class ReadError(override val noteId: String) : NoteSelectionState
    data class Ready(val note: Note, val readFailed: Boolean = false) : NoteSelectionState {
        override val noteId: String = note.id
    }
}

sealed interface NoteMutationOperation {
    val requestToken: Long

    data class Create(
        override val requestToken: Long,
        val recoveryNoteId: String? = null,
    ) : NoteMutationOperation

    data class Update(
        override val requestToken: Long,
        val noteId: String,
    ) : NoteMutationOperation

    data class Delete(
        override val requestToken: Long,
        val note: Note,
    ) : NoteMutationOperation
}

sealed interface NoteMutationState {
    data object Idle : NoteMutationState
    data class Busy(val operation: NoteMutationOperation) : NoteMutationState
    data class Success(
        val operation: NoteMutationOperation,
        val hasPostCommitWarning: Boolean,
        val committedNote: Note? = null,
    ) : NoteMutationState
    data class Error(val operation: NoteMutationOperation) : NoteMutationState
}

internal fun NoteMutationOperation.matchesEditor(requestToken: Long, noteId: String?): Boolean {
    if (this.requestToken != requestToken) return false
    return when (this) {
        is NoteMutationOperation.Create -> recoveryNoteId == noteId
        is NoteMutationOperation.Update -> this.noteId == noteId
        is NoteMutationOperation.Delete -> note.id == noteId
    }
}

class NoteViewModel(
    observeAllNotes: ObserveAllNotesUseCase,
    private val observeNoteById: ObserveNoteByIdUseCase,
    private val addNoteAction: AddNoteAction,
    private val updateNoteAction: UpdateNoteAction,
    private val deleteNoteAction: DeleteNoteAction,
    toggleTaskCompleteAction: ToggleTaskCompleteAction,
    private val accountBoundaryExecutor: AccountBoundaryExecutor? = null,
    observeAllTasks: ObserveAllTasksUseCase? = null,
    private val dateTimeFormatter: DateTimeTextFormatter = EnglishDateTimeFormatter,
    localDaySignal: LocalDaySignal = LocalDaySignal(),
    observeAllTags: ObserveAllTagsUseCase? = null,
    private val getOrCreateTag: GetOrCreateNoteTagAction? = null,
) : ViewModel() {

    private val mutationLauncher = ForegroundMutationLauncher(
        accountBoundaryExecutor,
        viewModelScope,
    )
    private val taskMutationFailureEvents = TaskMutationFailureEventStore()
    val taskMutationFailureEvent = taskMutationFailureEvents.event
    private val completionHandler = TaskCompletionHandler(
        toggleTaskCompleteAction,
        viewModelScope,
        accountBoundaryExecutor,
        mutationLauncher::launch,
        onMutationBoundaryRejected = {
            taskMutationFailureEvents.publish(TaskMutationFailureReason.BOUNDARY_CHANGED)
        },
        onMutationFailure = {
            taskMutationFailureEvents.publish(TaskMutationFailureReason.OPERATION_FAILED)
        },
        onMutationRejected = {
            taskMutationFailureEvents.publish(TaskMutationFailureReason.OPERATION_FAILED)
        },
    )
    val taskPendingSeriesChoice = completionHandler.taskPendingSeriesChoice

    fun toggleLinkedTaskComplete(task: Task) = completionHandler.toggleComplete(
        task.id,
        task.status,
        task.recurrenceType,
        task.deadline,
    )
    fun completeLinkedTaskOccurrence() = completionHandler.completeOccurrence()
    fun completeLinkedTaskSeries() = completionHandler.completeSeries()
    fun dismissLinkedTaskSeriesChoice() = completionHandler.dismissSeriesChoice()

    fun consumeTaskMutationFailureEvent(event: TaskMutationFailureEvent): Boolean =
        taskMutationFailureEvents.consume(event)

    private val _selectedNoteId = MutableStateFlow<String?>(null)
    private val _mutationState = MutableStateFlow<NoteMutationState>(NoteMutationState.Idle)
    val mutationState: StateFlow<NoteMutationState> = _mutationState

    val searchQuery = MutableStateFlow("")

    val noteListItems: StateFlow<List<NoteListItem>> = flow {
        val projections = NoteListProjectionCache(dateTimeFormatter)
        emitAll(combine(
            observeAllNotes(),
            localDaySignal.formattingContexts { dateTimeFormatter.formattingContextKey },
        ) { notes, context -> projections.project(notes, context) })
    }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val allTasks: StateFlow<List<Task>> = (observeAllTasks?.invoke() ?: flowOf(emptyList()))
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val tags = (observeAllTags?.invoke() ?: flowOf(emptyList()))
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val libraryFilter = MutableStateFlow(NoteLibraryFilter())
    @OptIn(ExperimentalCoroutinesApi::class)
    val selectedTagName = libraryFilter.map { it.tagId }
        .distinctUntilChanged()
        .flatMapLatest { tagId ->
            if (tagId == null) flowOf(null)
            else tags.map { list -> list.firstOrNull { it.id == tagId }?.name }
        }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    private val editorContext = MutableStateFlow(NoteEditorContext())

    private val librarySource = combine(noteListItems, allTasks, tags) { items, tasks, tags ->
        noteLibrarySource(items, tasks, tags)
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), NoteLibrarySource())

    val libraryItems = combine(librarySource, searchQuery, libraryFilter, localDaySignal.dates) { source, query, filter, today ->
        filterNoteLibrary(source, query, filter, today)
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val editorRelations = combine(noteListItems, editorContext) { notes, context ->
        projectNoteRelations(notes, context)
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), NoteRelations())

    fun setEditorContext(noteId: String?, organization: NoteOrganization) {
        editorContext.value = NoteEditorContext(noteId, organization)
    }

    suspend fun createTag(name: String): String? {
        val action = getOrCreateTag ?: return null
        val boundary = accountBoundaryExecutor?.captureForegroundBoundary()
        if (accountBoundaryExecutor != null && boundary == null) return null
        return try {
            withContext(Dispatchers.IO) {
                accountBoundaryExecutor.withForegroundActionBoundary(boundary) { action(name) }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
    }

    private val readGeneration = MutableStateFlow(0L)

    @OptIn(ExperimentalCoroutinesApi::class)
    val selectedNoteState: StateFlow<NoteSelectionState> = _selectedNoteId.flatMapLatest { id ->
        if (id == null) return@flatMapLatest flowOf(NoteSelectionState.Unselected)
        var retained: Note? = null
        readGeneration.flatMapLatest {
            flow { emitAll(observeNoteById(id)) }
                .flowOn(Dispatchers.Default)
                .map<Note?, NoteSelectionState> { note ->
                    retained = note
                    if (note == null) NoteSelectionState.Missing(id) else NoteSelectionState.Ready(note)
                }
                .onStart {
                    emit(retained?.let { NoteSelectionState.Ready(it) } ?: NoteSelectionState.Loading(id))
                }
                .catch { error ->
                    if (error is CancellationException) throw error
                    emit(retained?.let { NoteSelectionState.Ready(it, readFailed = true) }
                        ?: NoteSelectionState.ReadError(id))
                }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), NoteSelectionState.Unselected)

    fun retryLoad() {
        readGeneration.update { it + 1 }
    }

    val linkedTasks = combine(_selectedNoteId, allTasks) { id, tasks ->
        if (id == null) emptyList() else tasks.filter { it.sourceNoteId == id }
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val linkedTaskPreview = linkedTasks.map { it.take(2) }
        .flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun selectNote(noteId: String?) {
        _selectedNoteId.value = noteId
    }

    fun addNote(
        title: String,
        content: String
    ) {
        addNote(LEGACY_NOTE_REQUEST_TOKEN, title, content)
    }

    fun addNote(
        requestToken: Long,
        title: String,
        content: String,
        recoveryNoteId: String? = null,
        organization: NoteOrganization = NoteOrganization(),
    ) {
        launchMutation(NoteMutationOperation.Create(requestToken, recoveryNoteId)) {
            addNoteAction(title, content, organization)
        }
    }

    fun updateNote(note: Note) {
        updateNote(LEGACY_NOTE_REQUEST_TOKEN, note)
    }

    fun updateNote(requestToken: Long, note: Note) {
        launchMutation(NoteMutationOperation.Update(requestToken, note.id)) {
            updateNoteAction(note)
        }
    }

    fun deleteNote(note: Note) {
        deleteNote(LEGACY_NOTE_REQUEST_TOKEN, note)
    }

    fun deleteNote(requestToken: Long, note: Note) {
        launchMutation(NoteMutationOperation.Delete(requestToken, note)) {
            deleteNoteAction(note)
        }
    }

    fun consumeMutationState(state: NoteMutationState): Boolean =
        when (state) {
            is NoteMutationState.Success,
            is NoteMutationState.Error,
            -> _mutationState.compareAndSet(state, NoteMutationState.Idle)
            NoteMutationState.Idle,
            is NoteMutationState.Busy,
            -> false
        }

    private fun launchMutation(
        operation: NoteMutationOperation,
        block: suspend () -> CommittedMutation<Note>,
    ) {
        val busy = NoteMutationState.Busy(operation)
        if (!_mutationState.compareAndSet(NoteMutationState.Idle, busy)) return
        val expectedBoundary = accountBoundaryExecutor?.captureForegroundBoundary()
        if (accountBoundaryExecutor != null && expectedBoundary == null) {
            log.w { "Note mutation rejected because no foreground account boundary is active" }
            _mutationState.compareAndSet(busy, NoteMutationState.Error(operation))
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val committed = accountBoundaryExecutor.withForegroundActionBoundary(
                    expectedBoundary,
                    block,
                )
                _mutationState.compareAndSet(
                    busy,
                    NoteMutationState.Success(
                        operation = operation,
                        hasPostCommitWarning = committed.postCommitWarning != null,
                        committedNote = committed.value,
                    ),
                )
            } catch (error: CancellationException) {
                _mutationState.compareAndSet(busy, NoteMutationState.Idle)
                throw error
            } catch (_: AccountBoundaryRejectedException) {
                log.w { "Note mutation skipped because the foreground account boundary changed" }
                _mutationState.compareAndSet(busy, NoteMutationState.Error(operation))
            } catch (_: Exception) {
                log.e { "Note mutation failed before commit" }
                _mutationState.compareAndSet(busy, NoteMutationState.Error(operation))
            }
        }
    }
}

/** Confined to one collection; only the current list's display inputs are retained. */
internal class NoteListProjectionCache(
    private val dateTimeFormatter: DateTimeTextFormatter,
    private val previewContent: (String) -> String = ::noteContentPreview,
) {
    private var itemsById = emptyMap<String, NoteListItem>()
    private var previousContext: String? = null

    fun project(notes: List<Note>, formattingContext: String): List<NoteListItem> {
        val items = notes.map { note ->
            val previous = itemsById[note.id]
            val preview = if (previous != null && previous.note.content == note.content) {
                previous.previewText
            } else {
                previewContent(note.content)
            }
            val searchText = if (previous != null && previous.note.content == note.content) {
                previous.searchText
            } else noteSearchText(note.content)
            val date = if (previous != null && previous.note.updatedAt == note.updatedAt &&
                previousContext == formattingContext
            ) {
                previous.updatedAtText
            } else {
                formatNoteDate(note.updatedAt, dateTimeFormatter)
            }
            if (previous != null && previous.note === note &&
                previous.previewText == preview && previous.updatedAtText == date
            ) {
                previous
            } else {
                // Keep the latest entity for callbacks even when its display inputs are unchanged.
                NoteListItem(note = note, previewText = preview, updatedAtText = date, searchText = searchText)
            }
        }
        itemsById = items.associateBy { it.note.id }
        previousContext = formattingContext
        return items
    }
}

/** Converts saved rich-text HTML into a compact Markdown-style preview. */
private fun noteContentPreview(content: String): String =
    content.toMarkdownPreview().take(160)

private val lineBreak = Regex("<br\\s*/?>", RegexOption.IGNORE_CASE)
private val paragraphEnd = Regex("</p\\s*>", RegexOption.IGNORE_CASE)
private val listItemStart = Regex("<li\\b[^>]*>", RegexOption.IGNORE_CASE)
private val listItemEnd = Regex("</li\\s*>", RegexOption.IGNORE_CASE)
private val boldStart = Regex("<strong\\b[^>]*>|<b\\b[^>]*>", RegexOption.IGNORE_CASE)
private val boldEnd = Regex("</strong\\s*>|</b\\s*>", RegexOption.IGNORE_CASE)
private val italicStart = Regex("<em\\b[^>]*>|<i\\b[^>]*>", RegexOption.IGNORE_CASE)
private val italicEnd = Regex("</em\\s*>|</i\\s*>", RegexOption.IGNORE_CASE)
private val codeStart = Regex("<code\\b[^>]*>", RegexOption.IGNORE_CASE)
private val codeEnd = Regex("</code\\s*>", RegexOption.IGNORE_CASE)
private val strikeStart = Regex("<s\\b[^>]*>|<strike\\b[^>]*>|<del\\b[^>]*>", RegexOption.IGNORE_CASE)
private val strikeEnd = Regex("</s\\s*>|</strike\\s*>|</del\\s*>", RegexOption.IGNORE_CASE)
private val underlineStart = Regex("<u\\b[^>]*>", RegexOption.IGNORE_CASE)
private val underlineEnd = Regex("</u\\s*>", RegexOption.IGNORE_CASE)
private val htmlTag = Regex("<[^>]*>")

private fun String.toMarkdownPreview(): String =
    this
        .replace(lineBreak, "\n")
        .replace(paragraphEnd, "\n")
        .replace(listItemStart, "- ")
        .replace(listItemEnd, "\n")
        .replace(boldStart, "**")
        .replace(boldEnd, "**")
        .replace(italicStart, "_")
        .replace(italicEnd, "_")
        .replace(codeStart, "`")
        .replace(codeEnd, "`")
        .replace(strikeStart, "~~")
        .replace(strikeEnd, "~~")
        .replace(underlineStart, "__")
        .replace(underlineEnd, "__")
        .replace(htmlTag, "")
        .decodeHtmlEntities()
        .lineSequence()
        .map { it.trim() }
        .filter { it.isNotBlank() }
        .joinToString("\n")

private fun String.decodeHtmlEntities(): String =
    replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")

private fun formatNoteDate(
    localMillis: Long,
    dateTimeFormatter: DateTimeTextFormatter,
): String {
    if (localMillis == 0L) return ""
    return dateTimeFormatter.formatDateWithYear(localMillis)
}

private const val LEGACY_NOTE_REQUEST_TOKEN = 0L
