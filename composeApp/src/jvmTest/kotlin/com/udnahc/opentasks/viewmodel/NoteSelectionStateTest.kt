package com.udnahc.opentasks.viewmodel

import androidx.lifecycle.viewModelScope
import com.udnahc.opentasks.domain.usecase.task.ObserveNoteTaskLinksUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveLinkedTasksUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import com.udnahc.opentasks.data.model.TaskStatus
import com.udnahc.opentasks.data.model.RecurrenceType
import com.udnahc.opentasks.testutil.testTask
import com.udnahc.opentasks.domain.action.task.ToggleTaskCompleteAction
import com.udnahc.opentasks.domain.action.task.ScheduleTaskRemindersAction
import com.udnahc.opentasks.data.notification.NotificationScheduler
import com.udnahc.opentasks.testutil.FakeTaskRepository
import app.cash.turbine.test
import com.udnahc.opentasks.data.model.Note
import com.udnahc.opentasks.data.model.NoteOrganization
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.repository.CommittedMutation
import com.udnahc.opentasks.data.repository.NoteRepository
import com.udnahc.opentasks.data.repository.TaskRepository
import com.udnahc.opentasks.domain.action.note.AddNoteAction
import com.udnahc.opentasks.domain.action.note.DeleteNoteAction
import com.udnahc.opentasks.domain.action.note.UpdateNoteAction
import com.udnahc.opentasks.domain.usecase.note.ObserveAllNotesUseCase
import com.udnahc.opentasks.domain.usecase.note.ObserveNoteByIdUseCase
import com.udnahc.opentasks.testutil.FakeNoteRepository
import com.udnahc.opentasks.testutil.testNote
import com.udnahc.opentasks.ui.screens.noteForOpenEditor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class NoteSelectionStateTest : MainDispatcherRule() {
    @Test
    fun restoredLiveEditorReceivesCompletedMissingWithoutSeeingALiveRowAgain() = runTest(dispatcher) {
        // The host saved a live editor ID/draft, with its missing flag still false.
        val read = MutableSharedFlow<Note?>(replay = 1)
        val repository = object : NoteRepository by FakeNoteRepository() {
            override fun observeNoteById(id: String) = read
        }
        val viewModel = viewModel(repository)

        viewModel.selectedNoteState.test {
            assertEquals(NoteSelectionState.Unselected, awaitItem())
            viewModel.onIntent(NoteIntent.Select("restored"))
            assertEquals(NoteSelectionState.Loading("restored"), awaitItem())
            assertNull(noteForOpenEditor("restored", null, null, isMissing = false))

            // The first completed Room observation is absent; it must not equal initial loading.
            read.emit(null)
            val missing = assertIs<NoteSelectionState.Missing>(awaitItem())
            assertEquals("restored", missing.noteId)
            val editorSeed = assertNotNull(noteForOpenEditor(missing.noteId, null, null, isMissing = true))
            assertEquals("restored", editorSeed.id) // Original saveable draft key stays intact.
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun delayedLiveReadDoesNotSeedEmptyEditorAndLaterDeletionIsExplicit() = runTest(dispatcher) {
        val read = MutableSharedFlow<Note?>(replay = 1)
        val repository = object : NoteRepository by FakeNoteRepository() {
            override fun observeNoteById(id: String) = read
        }
        val viewModel = viewModel(repository)
        val note = testNote(id = "live", title = "Saved title", content = "<p>Saved body</p>")

        viewModel.selectedNoteState.test {
            assertEquals(NoteSelectionState.Unselected, awaitItem())
            viewModel.onIntent(NoteIntent.Select(note.id))
            assertEquals(NoteSelectionState.Loading(note.id), awaitItem())
            expectNoEvents()
            read.emit(note)
            assertEquals(NoteSelectionState.Ready(note), awaitItem())
            read.emit(null)
            assertEquals(NoteSelectionState.Missing(note.id), awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun readFailureRetriesSameNoteAndRetainsReadyUntilSuccessfulNull() = runTest(dispatcher) {
        val note = testNote(id = "selected")
        val reads = Channel<Result<Note?>>()
        val repository = object : NoteRepository by FakeNoteRepository() {
            override fun observeNoteById(id: String) = reads.receiveAsFlow().map {
                assertEquals(note.id, id)
                it.getOrThrow()
            }
        }
        val model = viewModel(repository)
        model.selectedNoteState.test {
            assertEquals(NoteSelectionState.Unselected, awaitItem())
            model.onIntent(NoteIntent.Select(note.id))
            assertEquals(NoteSelectionState.Loading(note.id), awaitItem())
            reads.send(Result.failure(IllegalStateException("first read")))
            assertEquals(NoteSelectionState.ReadError(note.id), awaitItem())
            model.onIntent(NoteIntent.RetrySelection)
            assertEquals(NoteSelectionState.Loading(note.id), awaitItem())
            reads.send(Result.success(note))
            assertEquals(NoteSelectionState.Ready(note), awaitItem())
            reads.send(Result.failure(IllegalStateException("refresh")))
            assertEquals(NoteSelectionState.Ready(note, readFailed = true), awaitItem())
            model.onIntent(NoteIntent.RetrySelection)
            assertEquals(NoteSelectionState.Ready(note), awaitItem())
            val refreshed = note.copy(title = "New persisted title")
            reads.send(Result.success(refreshed))
            assertEquals(NoteSelectionState.Ready(refreshed), awaitItem())
            reads.send(Result.success(null))
            assertEquals(NoteSelectionState.Missing(note.id), awaitItem())
            reads.send(Result.failure(CancellationException("cancelled read")))
            reads.close()
            model.onIntent(NoteIntent.Select(null))
            assertEquals(NoteSelectionState.Unselected, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun selectionSwitchCannotUseThePreviousNotesCompletedRead() = runTest(dispatcher) {
        val firstRead = MutableSharedFlow<Note?>(replay = 1)
        val secondRead = MutableSharedFlow<Note?>(replay = 1)
        val repository = object : NoteRepository by FakeNoteRepository() {
            override fun observeNoteById(id: String) = if (id == "first") firstRead else secondRead
        }
        val viewModel = viewModel(repository)
        val first = testNote(id = "first")
        val second = testNote(id = "second", title = "Second")

        viewModel.selectedNoteState.test {
            assertEquals(NoteSelectionState.Unselected, awaitItem())
            viewModel.onIntent(NoteIntent.Select(first.id))
            assertEquals(NoteSelectionState.Loading(first.id), awaitItem())
            firstRead.emit(first)
            assertEquals(NoteSelectionState.Ready(first), awaitItem())
            viewModel.onIntent(NoteIntent.Select(second.id))
            assertEquals(NoteSelectionState.Loading(second.id), awaitItem())
            assertNull(noteForOpenEditor(second.id, first, first, isMissing = false))
            firstRead.emit(null)
            secondRead.emit(second)
            assertEquals(NoteSelectionState.Ready(second), awaitItem())
            viewModel.onIntent(NoteIntent.Select(null))
            assertEquals(NoteSelectionState.Unselected, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun failedRecoveryCanBeConsumedAndRetriedWithTheSameDraftAndOwnership() = runTest(dispatcher) {
        val storage = FakeNoteRepository()
        val insertOutcomes = Channel<Boolean>()
        val repository = object : NoteRepository by storage {
            override suspend fun insertCommitted(note: Note): CommittedMutation<Note> {
                if (!insertOutcomes.receive()) error("Injected recovery write failure")
                return storage.insertCommitted(note)
            }
        }
        val viewModel = viewModel(repository)
        val requestToken = 7L

        viewModel.mutationState.test {
            assertEquals(NoteMutationState.Idle, awaitItem())
            viewModel.onIntent(NoteIntent.Create(requestToken, "Draft title", "<p>Draft body</p>", recoveryNoteId = "deleted", openTasks = true))
            assertIs<NoteMutationState.Busy>(awaitItem())
            insertOutcomes.send(false)
            val error = assertIs<NoteMutationState.Error>(awaitItem())
            assertTrue(error.operation.matchesEditor(requestToken, "deleted"))
            assertTrue(viewModel.onIntent(NoteIntent.ConsumeMutation(error)))
            assertEquals(NoteMutationState.Idle, awaitItem())
            assertFalse(viewModel.onIntent(NoteIntent.ConsumeMutation(error)))

            viewModel.onIntent(NoteIntent.Create(requestToken, "Draft title", "<p>Draft body</p>", recoveryNoteId = "deleted", openTasks = true))
            assertIs<NoteMutationState.Busy>(awaitItem())
            insertOutcomes.send(true)
            val success = assertIs<NoteMutationState.Success>(awaitItem())
            assertTrue(success.operation.matchesEditor(requestToken, "deleted"))
            val recovered = success.committedNote
            assertEquals(recovered.id, success.linkedNoteId)
            assertFalse(viewModel.onIntent(NoteIntent.ConsumeMutation(error)))
            val duplicate = NoteMutationState.Success(success.operation, success.hasPostCommitWarning, recovered)
            assertFalse(viewModel.onIntent(NoteIntent.ConsumeMutation(duplicate)))
            assertTrue(viewModel.onIntent(NoteIntent.ConsumeMutation(success)))
            assertNotEquals("deleted", recovered.id)
            assertEquals("Draft title", recovered.title)
            assertEquals("<p>Draft body</p>", recovered.content)
            assertEquals(listOf(recovered), storage.inserted)
            assertEquals(NoteMutationState.Idle, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun relationFailureDoesNotInventMissingLinksOrRestartTheSelectedEditor() = runTest(dispatcher) {
        val note = testNote(id = "open")
        val target = testNote(id = "target")
        val reads = Channel<Result<List<Note>>>()
        val repository = object : NoteRepository by FakeNoteRepository(listOf(note)) {
            override fun getAllNotes() = reads.receiveAsFlow().map { it.getOrThrow() }
        }
        val linkedTask = testTask().copy(sourceNoteId = note.id)
        val model = viewModel(repository, FakeTaskRepository(listOf(linkedTask)))
        try {
            model.onIntent(NoteIntent.Select(note.id))
            model.onIntent(NoteIntent.EditorContextChanged(NoteEditorContext(note.id, NoteOrganization(linkedNoteIds = listOf(target.id)))))
            model.selectedNoteState.test {
                var selected = awaitItem()
                while (selected == NoteSelectionState.Unselected || selected == NoteSelectionState.Loading(note.id)) {
                    selected = awaitItem()
                }
                assertEquals(NoteSelectionState.Ready(note), selected)
                model.relationRead.test {
                    assertEquals(NoteLoadState.LOADING, awaitItem().state)
                    reads.send(Result.failure(IllegalStateException("relations")))
                    val failed = awaitItem()
                    assertEquals(NoteLoadState.ERROR, failed.state)
                    assertNull(failed.value)
                    assertEquals(NoteLoadState.ERROR, model.libraryRead.first { it.state != NoteLoadState.LOADING }.state)
                    val linked = model.linkedTaskRead.first { it.state != NoteLoadState.LOADING }
                    assertEquals(NoteLoadState.READY, linked.state)
                    assertEquals(linkedTask.id, linked.value?.tasks?.single()?.id)
                    model.onIntent(NoteIntent.RetryRelations)
                    assertEquals(NoteLoadState.LOADING, awaitItem().state)
                    reads.send(Result.success(listOf(note, target)))
                    val ready = awaitItem()
                    assertEquals(NoteLoadState.READY, ready.state)
                    assertEquals(target, ready.value?.linked?.single()?.note)
                    reads.send(Result.failure(IllegalStateException("refresh")))
                    assertEquals(ready.copy(state = NoteLoadState.ERROR), awaitItem())
                    model.onIntent(NoteIntent.RetryRelations)
                    assertEquals(ready.copy(state = NoteLoadState.LOADING), awaitItem())
                    reads.send(Result.success(emptyList()))
                    val absent = awaitItem()
                    assertEquals(NoteLoadState.READY, absent.state)
                    assertNull(assertNotNull(absent.value).linked.single().note)
                    cancelAndIgnoreRemainingEvents()
                }
                expectNoEvents()
                cancelAndIgnoreRemainingEvents()
            }
        } finally {
            model.viewModelScope.coroutineContext.job.cancelAndJoin()
        }
    }

    @Test
    fun linkedPreviewKeepsCurrentTasksAndRetryCannotShowAnotherNotesRows() = runTest(dispatcher) {
        val reads = Channel<Result<List<Task>>>()
        val tasks = object : TaskRepository by FakeTaskRepository() {
            override fun observeLinkedTasks(noteId: String) = reads.receiveAsFlow().map {
                FakeTaskRepository(it.getOrThrow()).observeLinkedTasks(noteId).first()
            }
        }
        val model = viewModel(FakeNoteRepository(), tasks)
        val first = testTask().copy(sourceNoteId = "a")
        val edited = first.copy(title = "Edited")
        model.onIntent(NoteIntent.Select("a"))
        model.linkedTaskRead.test {
            assertEquals(NoteLoadState.LOADING, awaitItem().state)
            reads.send(Result.success(listOf(first)))
            assertEquals(first.copy(content = "", createdAt = 0L), awaitItem().value?.preview?.single())
            reads.send(Result.success(listOf(edited)))
            val ready = awaitItem()
            assertEquals(edited.copy(content = "", createdAt = 0L), ready.value?.preview?.single())
            reads.send(Result.failure(IllegalStateException("tasks")))
            assertEquals(ready.copy(state = NoteLoadState.ERROR), awaitItem())
            assertEquals(NoteLoadState.READY, model.libraryRead.first { it.state != NoteLoadState.LOADING }.state)
            model.onIntent(NoteIntent.Select("b"))
            assertEquals(NoteLoadState.LOADING, awaitItem().state)
            reads.send(Result.failure(IllegalStateException("second note")))
            val switched = awaitItem()
            assertEquals(NoteLoadState.ERROR, switched.state)
            assertEquals("b", switched.value?.noteId)
            assertTrue(assertNotNull(switched.value).preview.isEmpty())
            model.onIntent(NoteIntent.RetryLinkedTasks)
            assertEquals(NoteRead<LinkedNoteTasks>(), awaitItem())
            reads.send(Result.success(emptyList()))
            assertEquals(switched.copy(state = NoteLoadState.READY), awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun linkedChoiceRetiresOnReadFailureChangedOccurrenceAndNoteSwitch() = runTest(dispatcher) {
        val recurring = testTask(recurrenceType = RecurrenceType.DAILY, deadline = 100L).copy(sourceNoteId = "a")
        val storage = FakeTaskRepository(listOf(recurring))
        val reads = Channel<Result<List<Task>>>()
        val tasks = object : TaskRepository by storage {
            override fun observeLinkedTasks(noteId: String) = reads.receiveAsFlow().map {
                FakeTaskRepository(it.getOrThrow()).observeLinkedTasks(noteId).first()
            }
        }
        val model = viewModel(FakeNoteRepository(), tasks)
        model.onIntent(NoteIntent.Select("a"))
        model.linkedTaskRead.test {
            assertEquals(NoteLoadState.LOADING, awaitItem().state)
            reads.send(Result.success(listOf(recurring)))
            assertEquals(NoteLoadState.READY, awaitItem().state)
            model.onIntent(NoteIntent.ToggleLinkedTask(recurring))
            val stale = assertNotNull(model.taskPendingSeriesChoice.value)
            assertEquals(recurring.id, stale.taskId)

            reads.send(Result.failure(IllegalStateException("tasks")))
            assertEquals(NoteLoadState.ERROR, awaitItem().state)
            assertNull(model.taskPendingSeriesChoice.value)
            model.onIntent(NoteIntent.CompleteOccurrence(stale))
            model.onIntent(NoteIntent.ToggleLinkedTask(recurring))
            assertNull(model.taskPendingSeriesChoice.value)
            model.onIntent(NoteIntent.CompleteSeries(stale))

            model.onIntent(NoteIntent.RetryLinkedTasks)
            assertEquals(NoteLoadState.LOADING, awaitItem().state)
            reads.send(Result.success(listOf(recurring)))
            assertEquals(NoteLoadState.READY, awaitItem().state)
            model.onIntent(NoteIntent.ToggleLinkedTask(recurring))
            assertNotNull(model.taskPendingSeriesChoice.value)
            val moved = recurring.copy(deadline = 200L)
            reads.send(Result.success(listOf(moved)))
            assertEquals(moved.copy(content = "", createdAt = 0L), awaitItem().value?.preview?.single())
            assertNull(model.taskPendingSeriesChoice.value)

            model.onIntent(NoteIntent.ToggleLinkedTask(moved))
            assertNotNull(model.taskPendingSeriesChoice.value)
            model.onIntent(NoteIntent.Select("b"))
            assertNull(model.taskPendingSeriesChoice.value)
            model.onIntent(NoteIntent.CompleteSeries(stale))
            assertEquals(0, storage.mutateExistingCalls)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun linkedTaskCompletionUsesNotesChoiceAndFailureState() = runTest(dispatcher) {
        val single = testTask(id = "single").copy(sourceNoteId = "note")
        val recurring = single.copy(id = "recurring", recurrenceType = RecurrenceType.DAILY, deadline = 100L)
        val tasks = FakeTaskRepository(listOf(single, recurring))
        val notes = viewModel(FakeNoteRepository(), tasks)
        notes.onIntent(NoteIntent.Select("note"))
        backgroundScope.launch { notes.linkedTaskRead.collect() }
        notes.linkedTaskRead.first { it.state == NoteLoadState.READY }

        notes.onIntent(NoteIntent.ToggleLinkedTask(single))
        tasks.getAllTasks().first { rows -> rows.any { it.id == single.id && it.status == TaskStatus.DONE } }

        notes.onIntent(NoteIntent.ToggleLinkedTask(recurring))
        assertEquals(recurring.id, notes.taskPendingSeriesChoice.value?.taskId)
        val discarded = assertNotNull(notes.taskPendingSeriesChoice.value)
        notes.onIntent(NoteIntent.DismissSeries(discarded))
        assertNull(notes.taskPendingSeriesChoice.value)
        notes.onIntent(NoteIntent.ToggleLinkedTask(recurring))
        val current = assertNotNull(notes.taskPendingSeriesChoice.value)
        notes.onIntent(NoteIntent.CompleteSeries(discarded))
        assertTrue(current === notes.taskPendingSeriesChoice.value)
        notes.onIntent(NoteIntent.CompleteOccurrence(current))
        val advanced = tasks.getAllTasks().first { rows ->
            rows.any { it.id == recurring.id && it.deadline != recurring.deadline }
        }.single { it.id == recurring.id }
        assertEquals(TaskStatus.TODO, advanced.status)
        notes.taskPendingSeriesChoice.first { it == null }

        notes.onIntent(NoteIntent.ToggleLinkedTask(single.copy(id = "missing")))
        val failure = assertNotNull(notes.taskMutationFailureEvent.first { it != null })
        assertEquals(TaskMutationFailureReason.OPERATION_FAILED, failure.reason)
        assertTrue(notes.onIntent(NoteIntent.ConsumeTaskFailure(failure)))
        assertNull(notes.taskMutationFailureEvent.value)
    }

    @Test
    fun completingLinkedSeriesFinishesTheRecurringTask() = runTest(dispatcher) {
        val recurring = testTask(id = "daily", recurrenceType = RecurrenceType.DAILY, deadline = 100L)
            .copy(sourceNoteId = "note")
        val tasks = FakeTaskRepository(listOf(recurring))
        val notes = viewModel(FakeNoteRepository(), tasks)
        notes.onIntent(NoteIntent.Select("note"))
        backgroundScope.launch { notes.linkedTaskRead.collect() }
        notes.linkedTaskRead.first { it.state == NoteLoadState.READY }
        notes.onIntent(NoteIntent.ToggleLinkedTask(recurring))
        notes.onIntent(NoteIntent.CompleteSeries(assertNotNull(notes.taskPendingSeriesChoice.value)))
        val finished = tasks.getAllTasks().first { it.single().status == TaskStatus.DONE }.single()
        assertEquals(RecurrenceType.NONE, finished.recurrenceType)
        notes.taskPendingSeriesChoice.first { it == null }
    }

    private fun viewModel(
        repository: NoteRepository,
        tasks: TaskRepository = FakeTaskRepository(),
    ): NoteViewModel {
        return NoteViewModel(
            toggleTaskCompleteAction = ToggleTaskCompleteAction(tasks, ScheduleTaskRemindersAction(NotificationScheduler(), tasks)),
            observeNoteTaskLinks = ObserveNoteTaskLinksUseCase(tasks),
            observeLinkedTasks = ObserveLinkedTasksUseCase(tasks),
            observeAllNotes = ObserveAllNotesUseCase(repository),
            observeNoteById = ObserveNoteByIdUseCase(repository),
            addNoteAction = AddNoteAction(repository),
            updateNoteAction = UpdateNoteAction(repository),
            deleteNoteAction = DeleteNoteAction(repository),
        )
    }
}
