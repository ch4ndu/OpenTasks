package com.udnahc.opentasks.viewmodel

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
import com.udnahc.opentasks.domain.usecase.task.ObserveAllTasksUseCase
import com.udnahc.opentasks.testutil.FakeNoteRepository
import com.udnahc.opentasks.testutil.testNote
import com.udnahc.opentasks.ui.screens.noteForOpenEditor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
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
            viewModel.selectNote("restored")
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
            viewModel.selectNote(note.id)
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
            model.selectNote(note.id)
            assertEquals(NoteSelectionState.Loading(note.id), awaitItem())
            reads.send(Result.failure(IllegalStateException("first read")))
            assertEquals(NoteSelectionState.ReadError(note.id), awaitItem())
            model.retryLoad()
            assertEquals(NoteSelectionState.Loading(note.id), awaitItem())
            reads.send(Result.success(note))
            assertEquals(NoteSelectionState.Ready(note), awaitItem())
            reads.send(Result.failure(IllegalStateException("refresh")))
            assertEquals(NoteSelectionState.Ready(note, readFailed = true), awaitItem())
            model.retryLoad()
            assertEquals(NoteSelectionState.Ready(note), awaitItem())
            val refreshed = note.copy(title = "New persisted title")
            reads.send(Result.success(refreshed))
            assertEquals(NoteSelectionState.Ready(refreshed), awaitItem())
            reads.send(Result.success(null))
            assertEquals(NoteSelectionState.Missing(note.id), awaitItem())
            reads.send(Result.failure(CancellationException("cancelled read")))
            reads.close()
            model.selectNote(null)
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
            viewModel.selectNote(first.id)
            assertEquals(NoteSelectionState.Loading(first.id), awaitItem())
            firstRead.emit(first)
            assertEquals(NoteSelectionState.Ready(first), awaitItem())
            viewModel.selectNote(second.id)
            assertEquals(NoteSelectionState.Loading(second.id), awaitItem())
            assertNull(noteForOpenEditor(second.id, first, first, isMissing = false))
            firstRead.emit(null)
            secondRead.emit(second)
            assertEquals(NoteSelectionState.Ready(second), awaitItem())
            viewModel.selectNote(null)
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
            viewModel.addNote(requestToken, "Draft title", "<p>Draft body</p>", recoveryNoteId = "deleted")
            assertIs<NoteMutationState.Busy>(awaitItem())
            insertOutcomes.send(false)
            val error = assertIs<NoteMutationState.Error>(awaitItem())
            assertTrue(error.operation.matchesEditor(requestToken, "deleted"))
            assertTrue(viewModel.consumeMutationState(error))
            assertEquals(NoteMutationState.Idle, awaitItem())
            assertFalse(viewModel.consumeMutationState(error))

            viewModel.addNote(requestToken, "Draft title", "<p>Draft body</p>", recoveryNoteId = "deleted")
            assertIs<NoteMutationState.Busy>(awaitItem())
            insertOutcomes.send(true)
            val success = assertIs<NoteMutationState.Success>(awaitItem())
            assertTrue(success.operation.matchesEditor(requestToken, "deleted"))
            val recovered = assertNotNull(success.committedNote)
            assertNotEquals("deleted", recovered.id)
            assertEquals("Draft title", recovered.title)
            assertEquals("<p>Draft body</p>", recovered.content)
            assertEquals(listOf(recovered), storage.inserted)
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
        val model = viewModel(repository)
        model.selectNote(note.id)
        model.setEditorContext(note.id, NoteOrganization(linkedNoteIds = listOf(target.id)))
        model.selectedNoteState.test {
            while (awaitItem() != NoteSelectionState.Ready(note)) Unit
            model.relationRead.test {
                assertEquals(NoteLoadState.LOADING, awaitItem().state)
                reads.send(Result.failure(IllegalStateException("relations")))
                val failed = awaitItem()
                assertEquals(NoteLoadState.ERROR, failed.state)
                assertNull(failed.value)
                assertEquals(NoteLoadState.ERROR, model.libraryRead.first { it.state != NoteLoadState.LOADING }.state)
                model.retryRelations()
                assertEquals(NoteLoadState.LOADING, awaitItem().state)
                reads.send(Result.success(listOf(note, target)))
                val ready = awaitItem()
                assertEquals(NoteLoadState.READY, ready.state)
                assertEquals(target, ready.value?.linked?.single()?.note)
                reads.send(Result.failure(IllegalStateException("refresh")))
                assertEquals(ready.copy(state = NoteLoadState.ERROR), awaitItem())
                model.retryRelations()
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
    }

    @Test
    fun linkedPreviewKeepsCurrentTasksAndRetryCannotShowAnotherNotesRows() = runTest(dispatcher) {
        val reads = Channel<Result<List<Task>>>()
        val tasks = object : TaskRepository by FakeTaskRepository() {
            override fun getAllTasks() = reads.receiveAsFlow().map { it.getOrThrow() }
        }
        val model = viewModel(FakeNoteRepository(), tasks)
        val first = testTask().copy(sourceNoteId = "a")
        val edited = first.copy(title = "Edited")
        model.selectNote("a")
        model.linkedTaskRead.test {
            assertEquals(NoteLoadState.LOADING, awaitItem().state)
            reads.send(Result.success(listOf(first)))
            assertEquals(first, awaitItem().value?.preview?.single())
            reads.send(Result.success(listOf(edited)))
            val ready = awaitItem()
            assertEquals(edited, ready.value?.preview?.single())
            reads.send(Result.failure(IllegalStateException("tasks")))
            assertEquals(ready.copy(state = NoteLoadState.ERROR), awaitItem())
            assertEquals(NoteLoadState.ERROR, model.libraryRead.first { it.state != NoteLoadState.LOADING }.state)
            model.selectNote("b")
            val switched = awaitItem()
            assertEquals(NoteLoadState.ERROR, switched.state)
            assertEquals("b", switched.value?.noteId)
            assertTrue(assertNotNull(switched.value).preview.isEmpty())
            model.retryLinkedTasks()
            assertEquals(switched.copy(state = NoteLoadState.LOADING), awaitItem())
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
            override fun getAllTasks() = reads.receiveAsFlow().map { it.getOrThrow() }
        }
        val model = viewModel(FakeNoteRepository(), tasks)
        model.selectNote("a")
        model.linkedTaskRead.test {
            assertEquals(NoteLoadState.LOADING, awaitItem().state)
            reads.send(Result.success(listOf(recurring)))
            assertEquals(NoteLoadState.READY, awaitItem().state)
            model.toggleLinkedTaskComplete(recurring)
            assertEquals(recurring.id, model.taskPendingSeriesChoice.value?.taskId)

            reads.send(Result.failure(IllegalStateException("tasks")))
            assertEquals(NoteLoadState.ERROR, awaitItem().state)
            assertNull(model.taskPendingSeriesChoice.value)
            model.completeLinkedTaskOccurrence()
            model.toggleLinkedTaskComplete(recurring)
            assertNull(model.taskPendingSeriesChoice.value)
            model.completeLinkedTaskSeries()

            model.retryLinkedTasks()
            assertEquals(NoteLoadState.LOADING, awaitItem().state)
            reads.send(Result.success(listOf(recurring)))
            assertEquals(NoteLoadState.READY, awaitItem().state)
            model.toggleLinkedTaskComplete(recurring)
            assertNotNull(model.taskPendingSeriesChoice.value)
            val moved = recurring.copy(deadline = 200L)
            reads.send(Result.success(listOf(moved)))
            assertEquals(moved, awaitItem().value?.preview?.single())
            assertNull(model.taskPendingSeriesChoice.value)

            model.toggleLinkedTaskComplete(moved)
            assertNotNull(model.taskPendingSeriesChoice.value)
            model.selectNote("b")
            assertNull(model.taskPendingSeriesChoice.value)
            model.completeLinkedTaskSeries()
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
        notes.selectNote("note")
        backgroundScope.launch { notes.linkedTaskRead.collect() }
        notes.linkedTaskRead.first { it.state == NoteLoadState.READY }

        notes.toggleLinkedTaskComplete(single)
        tasks.getAllTasks().first { rows -> rows.any { it.id == single.id && it.status == TaskStatus.DONE } }

        notes.toggleLinkedTaskComplete(recurring)
        assertEquals(recurring.id, notes.taskPendingSeriesChoice.value?.taskId)
        notes.dismissLinkedTaskSeriesChoice()
        assertNull(notes.taskPendingSeriesChoice.value)
        notes.toggleLinkedTaskComplete(recurring)
        notes.completeLinkedTaskOccurrence()
        val advanced = tasks.getAllTasks().first { rows ->
            rows.any { it.id == recurring.id && it.deadline != recurring.deadline }
        }.single { it.id == recurring.id }
        assertEquals(TaskStatus.TODO, advanced.status)
        notes.taskPendingSeriesChoice.first { it == null }

        notes.toggleLinkedTaskComplete(single.copy(id = "missing"))
        val failure = assertNotNull(notes.taskMutationFailureEvent.first { it != null })
        assertEquals(TaskMutationFailureReason.OPERATION_FAILED, failure.reason)
        assertTrue(notes.consumeTaskMutationFailureEvent(failure))
        assertNull(notes.taskMutationFailureEvent.value)
    }

    @Test
    fun completingLinkedSeriesFinishesTheRecurringTask() = runTest(dispatcher) {
        val recurring = testTask(id = "daily", recurrenceType = RecurrenceType.DAILY, deadline = 100L)
            .copy(sourceNoteId = "note")
        val tasks = FakeTaskRepository(listOf(recurring))
        val notes = viewModel(FakeNoteRepository(), tasks)
        notes.selectNote("note")
        backgroundScope.launch { notes.linkedTaskRead.collect() }
        notes.linkedTaskRead.first { it.state == NoteLoadState.READY }
        notes.toggleLinkedTaskComplete(recurring)
        notes.completeLinkedTaskSeries()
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
            observeAllNotes = ObserveAllNotesUseCase(repository),
            observeNoteById = ObserveNoteByIdUseCase(repository),
            addNoteAction = AddNoteAction(repository),
            updateNoteAction = UpdateNoteAction(repository),
            deleteNoteAction = DeleteNoteAction(repository),
            observeAllTasks = ObserveAllTasksUseCase(tasks),
        )
    }
}
