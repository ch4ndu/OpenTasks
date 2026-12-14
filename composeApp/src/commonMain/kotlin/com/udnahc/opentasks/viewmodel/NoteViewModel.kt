package com.udnahc.opentasks.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.udnahc.opentasks.data.auth.AccountBoundaryExecutor
import com.udnahc.opentasks.data.auth.AccountBoundaryRejectedException
import com.udnahc.opentasks.data.auth.withForegroundActionBoundary
import com.udnahc.opentasks.data.model.Note
import com.udnahc.opentasks.data.model.Tag
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.repository.CommittedMutation
import com.udnahc.opentasks.domain.action.note.AddNoteAction
import com.udnahc.opentasks.domain.action.note.DeleteNoteAction
import com.udnahc.opentasks.domain.action.note.GetOrCreateNoteTagAction
import com.udnahc.opentasks.domain.action.note.UpdateNoteAction
import com.udnahc.opentasks.domain.action.task.TaskCompletionChoice
import com.udnahc.opentasks.domain.action.task.TaskCompletionHandler
import com.udnahc.opentasks.domain.action.task.ToggleTaskCompleteAction
import com.udnahc.opentasks.domain.time.DateTimeTextFormatter
import com.udnahc.opentasks.domain.time.EnglishDateTimeFormatter
import com.udnahc.opentasks.domain.time.LocalDaySignal
import com.udnahc.opentasks.domain.usecase.note.ObserveAllNotesUseCase
import com.udnahc.opentasks.domain.usecase.note.ObserveNoteByIdUseCase
import com.udnahc.opentasks.domain.usecase.tag.ObserveAllTagsUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveLinkedTasksUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveNoteTaskLinksUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDate
import org.lighthousegames.logging.logging

private val log = logging("NoteViewModel")

internal enum class NoteLoadState { LOADING, READY, ERROR }

internal data class NoteRead<T>(
    val value: T? = null,
    val state: NoteLoadState = NoteLoadState.LOADING,
)

internal data class LinkedNoteTasks(val noteId: String?, val tasks: List<Task>) {
    val preview = tasks.take(2)
}

// A hidden panel must not replay actionable rows before a fresh observation starts.
private val whileVisible = SharingStarted.WhileSubscribed(replayExpirationMillis = 0)

private data class LibraryRequest(
    val source: NoteRead<NoteLibrarySource>,
    val query: String,
    val filter: NoteLibraryFilter,
    val today: LocalDate,
)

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
        val openTasks: Boolean = false,
    ) : NoteMutationOperation

    data class Update(
        override val requestToken: Long,
        val noteId: String,
        val openTasks: Boolean = false,
    ) : NoteMutationOperation

    data class Delete(
        override val requestToken: Long,
        val note: Note,
    ) : NoteMutationOperation
}

sealed interface NoteMutationState {
    data object Idle : NoteMutationState
    data class Busy(val operation: NoteMutationOperation) : NoteMutationState
    // Two attempts on the same editor may have equal values but must be claimed independently.
    class Success(
        val operation: NoteMutationOperation,
        val hasPostCommitWarning: Boolean,
        val committedNote: Note,
    ) : NoteMutationState {
        val linkedNoteId: String? = when (operation) {
            is NoteMutationOperation.Create -> committedNote.id.takeIf { operation.openTasks }
            is NoteMutationOperation.Update -> committedNote.id.takeIf { operation.openTasks }
            is NoteMutationOperation.Delete -> null
        }
    }
    class Error(val operation: NoteMutationOperation) : NoteMutationState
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
    observeNoteTaskLinks: ObserveNoteTaskLinksUseCase,
    private val observeLinkedTasks: ObserveLinkedTasksUseCase,
    private val accountBoundaryExecutor: AccountBoundaryExecutor? = null,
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

    /** Admission and terminal claims happen synchronously, before the host acts on the result. */
    fun onIntent(intent: NoteIntent): Boolean {
        when (intent) {
            is NoteIntent.Search -> _searchQuery.value = intent.query
            is NoteIntent.Filter -> _libraryFilter.update { it.reduce(intent) }
            is NoteIntent.Select -> selectNote(intent.noteId)
            is NoteIntent.EditorContextChanged -> editorContext.value = intent.context
            NoteIntent.RetryLibrary -> retryLibrary()
            NoteIntent.RetrySelection -> readGeneration.update { it + 1 }
            NoteIntent.RetryRelations -> noteRetry.update { it + 1 }
            NoteIntent.RetryTags -> tagRetry.update { it + 1 }
            NoteIntent.RetryLinkedTasks -> linkedRetry.update { it + 1 }
            is NoteIntent.CreateTag -> return createTag(intent)
            is NoteIntent.ReleaseTagRequest -> releaseTagRequest(intent.request)
            is NoteIntent.Create -> return launchMutation(
                NoteMutationOperation.Create(intent.requestToken, intent.recoveryNoteId, intent.openTasks),
            ) { addNoteAction(intent.title, intent.content, intent.organization) }
            is NoteIntent.Update -> return launchMutation(
                NoteMutationOperation.Update(intent.requestToken, intent.note.id, intent.openTasks),
            ) { updateNoteAction(intent.note) }
            is NoteIntent.Delete -> return launchMutation(
                NoteMutationOperation.Delete(intent.requestToken, intent.note),
            ) { deleteNoteAction(intent.note) }
            is NoteIntent.ConsumeMutation -> return consumeMutationState(intent.state)
            is NoteIntent.ToggleLinkedTask -> toggleLinkedTaskComplete(intent.task)
            is NoteIntent.CompleteOccurrence -> confirmChoice(intent.choice, completionHandler::completeOccurrence)
            is NoteIntent.CompleteSeries -> confirmChoice(intent.choice, completionHandler::completeSeries)
            is NoteIntent.DismissSeries -> {
                if (intent.choice === taskPendingSeriesChoice.value) completionHandler.dismissSeriesChoice()
            }
            is NoteIntent.ConsumeTaskFailure -> return taskMutationFailureEvents.consume(intent.event)
        }
        return true
    }

    private fun toggleLinkedTaskComplete(task: Task) {
        val noteId = _selectedNoteId.value ?: return
        val read = linkedTaskRead.value.forEditor(noteId)
        if (task.sourceNoteId != noteId || read.state != NoteLoadState.READY) return
        val current = read.value?.tasks?.firstOrNull { it.id == task.id }
        if (current == null || current.status != task.status || current.deadline != task.deadline ||
            current.recurrenceType != task.recurrenceType
        ) {
            taskMutationFailureEvents.publish(TaskMutationFailureReason.OPERATION_FAILED)
            return
        }
        completionHandler.toggleComplete(task.id, task.status, task.recurrenceType, task.deadline)
    }

    private fun confirmChoice(choice: TaskCompletionChoice, complete: () -> Unit) {
        if (choice !== taskPendingSeriesChoice.value) return
        if (choice.matches(linkedTaskRead.value.currentTasks(_selectedNoteId.value))) complete()
        else completionHandler.dismissSeriesChoice()
    }

    private val _selectedNoteId = MutableStateFlow<String?>(null)
    private val _mutationState = MutableStateFlow<NoteMutationState>(NoteMutationState.Idle)
    val mutationState = _mutationState.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery = _searchQuery.asStateFlow()
    private val _libraryFilter = MutableStateFlow(NoteLibraryFilter())
    val libraryFilter = _libraryFilter.asStateFlow()

    private val noteRetry = MutableStateFlow(0L)
    private val linkCountsRetry = MutableStateFlow(0L)
    private val linkedRetry = MutableStateFlow(0L)
    private val tagRetry = MutableStateFlow(0L)

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> observeRows(
        retry: StateFlow<Long>,
        observe: () -> Flow<List<T>>,
    ): Flow<NoteRead<List<T>>> = flow {
        var retained: List<T>? = null
        emitAll(retry.flatMapLatest {
            flow { emitAll(observe()) }
                .map { rows ->
                    retained = rows
                    NoteRead(rows, NoteLoadState.READY)
                }
                .onStart { emit(NoteRead(retained)) }
                .catch { error ->
                    if (error is CancellationException) throw error
                    emit(NoteRead(retained, NoteLoadState.ERROR))
                }
        })
    }.flowOn(Dispatchers.Default)

    private fun <T> Flow<NoteRead<T>>.shareRows() =
        stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000, replayExpirationMillis = 0), NoteRead<T>())

    private val noteRead = observeRows(noteRetry) {
        val projections = NoteListProjectionCache(dateTimeFormatter)
        combine(
            observeAllNotes(),
            localDaySignal.formattingContexts { dateTimeFormatter.formattingContextKey },
        ) { notes, context -> projections.project(notes, context) }
    }.shareRows()
    private val linkCountsRead = observeRows(linkCountsRetry) { observeNoteTaskLinks() }.shareRows()
    internal val tagRead = observeRows<Tag>(tagRetry) { observeAllTags?.invoke() ?: flowOf(emptyList()) }.shareRows()

    private fun retryLibrary() {
        if (noteRead.value.state == NoteLoadState.ERROR) noteRetry.update { it + 1 }
        if (linkCountsRead.value.state == NoteLoadState.ERROR) linkCountsRetry.update { it + 1 }
        if (tagRead.value.state == NoteLoadState.ERROR) tagRetry.update { it + 1 }
    }

    val noteListItems = noteRead.map { it.value.orEmpty() }.stateIn(viewModelScope, whileVisible, emptyList())
    internal val filterState = combine(libraryFilter, tagRead) { filter, tags ->
        val name = filter.tagId?.let { id -> tags.value?.firstOrNull { it.id == id }?.name }
        NoteFilterState(filter, name)
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, whileVisible, NoteFilterState())
    private val editorContext = MutableStateFlow(NoteEditorContext())

    private val librarySource = combine(noteRead, linkCountsRead, tagRead) { notes, links, tags ->
        val states = listOf(notes.state, links.state, tags.state)
        val state = when {
            NoteLoadState.ERROR in states -> NoteLoadState.ERROR
            NoteLoadState.LOADING in states -> NoteLoadState.LOADING
            else -> NoteLoadState.READY
        }
        val source = if (notes.value != null && links.value != null && tags.value != null) {
            noteLibrarySource(notes.value, links.value, tags.value)
        } else null
        NoteRead(source, state)
    }.flowOn(Dispatchers.Default)

    @OptIn(ExperimentalCoroutinesApi::class)
    internal val libraryRead = combine(librarySource, searchQuery, libraryFilter, localDaySignal.dates) { source, query, filter, today ->
        LibraryRequest(source, query, filter, today)
    }.mapLatest { (source, query, filter, today) ->
        withContext(Dispatchers.Default) {
            val context = currentCoroutineContext()
            val rows = source.value?.let { filterNoteLibrary(it, query, filter, today) { context.ensureActive() } }
            NoteRead(rows, source.state)
        }
    }.buffer(0).stateIn(viewModelScope, whileVisible, NoteRead())

    val libraryItems = libraryRead.map { it.value.orEmpty() }.stateIn(viewModelScope, whileVisible, emptyList())

    internal val relationRead = combine(noteRead, editorContext) { notes, context ->
        NoteRead(notes.value?.let { projectNoteRelations(it, context) }, notes.state)
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, whileVisible, NoteRead())

    private val _tagCreation = MutableStateFlow<NoteTagCreation?>(null)
    internal val tagCreation = _tagCreation.asStateFlow()
    private var tagJob: Job? = null

    private fun createTag(request: NoteIntent.CreateTag): Boolean {
        val action = getOrCreateTag ?: return false
        val boundary = accountBoundaryExecutor?.captureForegroundBoundary()
        if (accountBoundaryExecutor != null && boundary == null) return false
        val pending = NoteTagCreation(request)
        if (!_tagCreation.compareAndSet(null, pending)) return false
        tagJob = viewModelScope.launch(Dispatchers.IO) {
            val id = try {
                accountBoundaryExecutor.withForegroundActionBoundary(boundary) { action(request.name) }
            } catch (error: CancellationException) {
                _tagCreation.compareAndSet(pending, null)
                throw error
            } catch (_: Exception) {
                null
            }
            _tagCreation.compareAndSet(pending, pending.copy(busy = false, tagId = id))
        }
        return true
    }

    private fun releaseTagRequest(request: NoteIntent.CreateTag) {
        if (_tagCreation.value?.request !== request) return
        tagJob?.cancel()
        tagJob = null
        _tagCreation.update { it?.takeUnless { creation -> creation.request === request } }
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
    }.buffer(0).stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000, replayExpirationMillis = 0),
        NoteSelectionState.Unselected,
    )

    @OptIn(ExperimentalCoroutinesApi::class)
    internal val linkedTaskRead = _selectedNoteId.flatMapLatest { id ->
        if (id == null) flowOf(NoteRead(LinkedNoteTasks(null, emptyList()), NoteLoadState.READY))
        else observeRows(linkedRetry) {
            observeLinkedTasks(id).map { rows -> rows.map { it.toDisplayTask() } }
        }.map { read ->
            val linked = if (read.value == null && read.state == NoteLoadState.LOADING) null
                else LinkedNoteTasks(id, read.value.orEmpty())
            NoteRead(linked, read.state)
        }
    }.buffer(0)
        .onEach { read ->
            val choice = taskPendingSeriesChoice.value
            if (choice != null && !choice.matches(read.currentTasks(_selectedNoteId.value))) {
                completionHandler.dismissSeriesChoice()
            }
        }
        .onCompletion { completionHandler.dismissSeriesChoice() }
        .stateIn(viewModelScope, whileVisible, NoteRead())

    val linkedTasks = linkedTaskRead.map { it.value?.tasks.orEmpty() }.stateIn(viewModelScope, whileVisible, emptyList())
    val linkedTaskPreview = linkedTaskRead.map { it.value?.preview.orEmpty() }.stateIn(viewModelScope, whileVisible, emptyList())

    private fun selectNote(noteId: String?) {
        if (noteId != _selectedNoteId.value) completionHandler.dismissSeriesChoice()
        _selectedNoteId.value = noteId
    }

    private fun consumeMutationState(state: NoteMutationState): Boolean =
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
    ): Boolean {
        val busy = NoteMutationState.Busy(operation)
        if (!_mutationState.compareAndSet(NoteMutationState.Idle, busy)) return false
        val expectedBoundary = accountBoundaryExecutor?.captureForegroundBoundary()
        if (accountBoundaryExecutor != null && expectedBoundary == null) {
            log.w { "Note mutation rejected because no foreground account boundary is active" }
            _mutationState.compareAndSet(busy, NoteMutationState.Error(operation))
            return true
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
        return true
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
