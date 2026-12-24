package com.udnahc.opentasks.viewmodel

import com.udnahc.opentasks.domain.action.task.FormCompletionScope
import androidx.compose.runtime.saveable.SaveableStateRegistry
import com.udnahc.opentasks.data.attachment.PickedImage
import com.udnahc.opentasks.data.auth.MutexAccountMutationGate
import com.udnahc.opentasks.data.extensions.MILLIS_PER_HOUR
import com.udnahc.opentasks.data.extensions.computeLocalMillis
import com.udnahc.opentasks.data.extensions.localToUtc
import com.udnahc.opentasks.data.model.RecurrenceType
import com.udnahc.opentasks.data.model.SubtaskDecodeResult
import com.udnahc.opentasks.data.model.TaskCompletion
import com.udnahc.opentasks.data.model.TaskStatus
import com.udnahc.opentasks.data.model.decodeSubtaskItems
import com.udnahc.opentasks.data.notification.NotificationScheduler
import com.udnahc.opentasks.data.repository.TaskRepository
import com.udnahc.opentasks.data.sync.TaskSyncJournal
import com.udnahc.opentasks.data.sync.adapters.receiveTask
import com.udnahc.opentasks.data.sync.adapters.recordOwner
import com.udnahc.opentasks.data.sync.adapters.taskWriter
import com.udnahc.opentasks.data.sync.adapters.withRecords
import com.udnahc.opentasks.data.sync.records.toTaskRecord
import com.udnahc.opentasks.domain.action.attachment.AddTaskImageAction
import com.udnahc.opentasks.domain.action.attachment.RemoveTaskImageAction
import com.udnahc.opentasks.domain.action.category.AddCategoryAction
import com.udnahc.opentasks.domain.action.task.AddTaskAction
import com.udnahc.opentasks.domain.action.task.DeleteTaskAction
import com.udnahc.opentasks.domain.action.task.ScheduleTaskRemindersAction
import com.udnahc.opentasks.domain.action.task.SetTaskShortlistedAction
import com.udnahc.opentasks.domain.action.task.TaskWriteNormalizer
import com.udnahc.opentasks.domain.action.task.UpdateTaskAction
import com.udnahc.opentasks.domain.usecase.attachment.ObserveTaskImagesUseCase
import com.udnahc.opentasks.domain.usecase.category.ObserveAllCategoriesUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveTaskByIdUseCase
import com.udnahc.opentasks.testutil.FakeAttachmentFileStorage
import com.udnahc.opentasks.testutil.FakeAttachmentRepository
import com.udnahc.opentasks.testutil.FakeCategoryRepository
import com.udnahc.opentasks.testutil.testTask
import com.udnahc.opentasks.ui.screens.resolveTaskEditorTextForSave
import com.udnahc.opentasks.ui.screens.tapTaskFormDone
import com.udnahc.opentasks.ui.screens.toTaskFormData
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TaskFormViewModelTest : MainDispatcherRule() {
    private fun editor(
        tasks: TaskRepository,
        gate: MutexAccountMutationGate,
        attachments: FakeAttachmentRepository,
    ): TaskFormViewModel {
        val scheduler = ScheduleTaskRemindersAction(NotificationScheduler(), tasks)
        val categories = FakeCategoryRepository()
        val files = FakeAttachmentFileStorage()
        return TaskFormViewModel(
            ObserveTaskByIdUseCase(tasks), ObserveAllCategoriesUseCase(categories),
            AddTaskAction(tasks, scheduler), UpdateTaskAction(tasks, scheduler),
            DeleteTaskAction(tasks, files, scheduler, mutationGate = gate),
            ObserveTaskImagesUseCase(attachments), AddTaskImageAction(attachments, files, gate),
            RemoveTaskImageAction(attachments, files, gate), AddCategoryAction(categories),
            ioDispatcher = dispatcher, setTaskShortlistedAction = SetTaskShortlistedAction(tasks),
        )
    }

    @Test
    fun unchangedFormStillPersistsAnImageThroughTheRoomTaskWriter() = runTest(dispatcher) {
        withRecords { db ->
            val gate = MutexAccountMutationGate()
            val tasks = db.taskWriter(gate)
            val attachments = FakeAttachmentRepository()
            val model = editor(tasks, gate, attachments)
            val task = testTask()
            db.receiveTask(task.toTaskRecord(), 1)
            val opening = assertNotNull(tasks.getTaskById(task.id))
            val image = PickedImage("only.jpg", byteArrayOf(1))
            model.onIntent(TaskFormIntent.OpenTask(task.id))
            model.onIntent(TaskFormIntent.AddPendingImage(image))
            model.onIntent(TaskFormIntent.SaveExistingTask(task.id, opening.toTaskFormData().copy(pendingImages = listOf(image))))
            model.uiState.first { !it.isSaving }
            assertTrue(model.uiState.value.saveEvent is TaskFormSaveEvent.Saved)
            val inserted = attachments.inserted.single()
            assertEquals(task.id, inserted.ownerId)
            assertEquals(inserted, attachments.getByIdAnyState(inserted.id))
            assertTrue(model.uiState.value.pendingImages.isEmpty())
        }
    }

    @Test
    fun creditedOccurrenceClearsTheSeriesChoiceAndCanAdvanceWithoutRewritingHistory() = runTest(dispatcher) {
        withRecords { db ->
            val gate = MutexAccountMutationGate()
            val tasks = db.taskWriter(gate)
            val model = editor(tasks, gate, FakeAttachmentRepository())
            val january = computeLocalMillis(2026, 1, 31, 9)
            val february = computeLocalMillis(2026, 2, 28, 9)
            val march = computeLocalMillis(2026, 3, 31, 9)
            val task = testTask(
                deadline = localToUtc(january), endDeadline = localToUtc(january + MILLIS_PER_HOUR),
                recurrenceType = RecurrenceType.MONTHLY, recurrenceInterval = 1,
            ).copy(recurrenceAnchorDay = 31)
            val credits = listOf(january, february).map { day ->
                val utc = localToUtc(day)
                TaskCompletion(
                    id = "${task.id}:$utc", taskId = task.id, title = task.title, categoryId = task.categoryId,
                    occurrenceAt = utc, completedAt = utc, createdAt = utc, updatedAt = utc, isSynced = true,
                )
            }
            db.receiveTask(task.toTaskRecord(credits.first().id), 1)
            for (credit in credits) db.taskCompletionDao().insert(credit)
            val opening = assertNotNull(tasks.getTaskById(task.id))
            val draft = opening.toTaskFormData().copy(title = "Keep my edit", status = TaskStatus.DONE)
            val form = assertNotNull(tapTaskFormDone(opening, draft))
            model.onIntent(TaskFormIntent.SaveExistingTask(task.id, form))
            model.uiState.first { !it.isSaving }
            assertEquals(january, model.uiState.value.pendingFormCompletion?.expectedOccurrence)
            model.onIntent(TaskFormIntent.ConfirmCompletion(assertNotNull(model.uiState.value.pendingFormCompletion), FormCompletionScope.SERIES))
            model.uiState.first { !it.isSaving }
            assertEquals(null, model.uiState.value.pendingFormCompletion)
            assertEquals(form, model.uiState.value.retainedFormDraft)
            val stale = assertIs<TaskFormSaveEvent.StaleOccurrence>(model.uiState.value.saveEvent)
            assertEquals(form, stale.formData)
            assertTrue(model.onIntent(TaskFormIntent.ConsumeSaveEvent(stale)))
            assertEquals(opening, tasks.getTaskById(task.id))

            model.onIntent(TaskFormIntent.SaveExistingTask(task.id, form))
            model.uiState.first { !it.isSaving }
            model.onIntent(TaskFormIntent.ConfirmCompletion(assertNotNull(model.uiState.value.pendingFormCompletion), FormCompletionScope.OCCURRENCE))
            model.uiState.first { !it.isSaving }
            assertEquals(null, model.uiState.value.pendingFormCompletion)
            val saved = assertNotNull((model.uiState.value.saveEvent as TaskFormSaveEvent.Saved).committedTask)
            assertEquals(draft.title, saved.title)
            assertEquals(march, saved.deadline)
            assertEquals(march + MILLIS_PER_HOUR, saved.endDeadline)
            assertEquals(31, saved.recurrenceAnchorDay)
            assertEquals(credits.toSet(), db.taskCompletionDao().getAllTaskCompletionsOnce().toSet())
            val state = assertNotNull(db.syncStateDao().record(recordOwner, "tasks", task.id))
            val repair = TaskSyncJournal(db).proposal(state)
            assertEquals(null, repair.event)
            assertEquals(null, repair.record.advanceFrom)
            assertEquals(credits.first().id, repair.record.lifecycleId)
        }
    }

    @Test
    fun restoredDraftKeepsTheOpeningTaskAcrossRemoteEditAndDeletion() {
        val opening = testTask(title = "First", content = "Original", dateReminders = "15")
        val draft = opening.toTaskFormData().copy(title = "Proposed", dateReminders = "30", remindersEdited = true)
        val registry = SaveableStateRegistry(null) { true }
        var saved: Map<String, List<Any?>> = emptyMap()
        tapTaskFormDone(opening, draft, registry = registry) { saved = registry.performSave() }
        val latest = opening.copy(content = "Remote", dateReminders = "60")
        val deleted = TaskFormDestinationState.Ready(latest).afterDeletion()
        assertTrue(deleted.task.isDeleted)
        val submitted = assertNotNull(tapTaskFormDone(
            deleted.task, null, registry = SaveableStateRegistry(saved) { true },
        ))
        assertEquals(opening, submitted.openingTask)
        assertEquals("Proposed", submitted.title)
        assertEquals("Original", submitted.content)
        assertEquals("30", submitted.dateReminders)
        assertTrue(submitted.remindersEdited)
    }

    @Test
    fun titleOnlyEditPreservesMalformedStructurallyInvalidAndNoncanonicalSubtasks() {
        val malformedPayloads = listOf(
            "{not-valid-subtask-json",
            """[{"id":"x","text":"Buy","isChecked":true,"future":7}]""",
            """[{"id":"x","text":"Buy"}]""",
            """[{"id":"dup","text":"A","isChecked":false},{"id":"dup","text":"B","isChecked":true}]""",
        )
        for (raw in malformedPayloads) {
            val stored = testTask(id = "malformed-subtasks-task", title = "Old Title", content = "<p>Original notes</p>").copy(subtasks = raw)
            val seeded = stored.toTaskFormData()
            assertEquals(SubtaskDecodeResult.Malformed(raw), seeded.subtasks.decodeSubtaskItems())

            val resolved = resolveTaskEditorTextForSave(
                preserveMalformedSubtasks = true, isSubtaskMode = false, subtasks = emptyList(),
                openingSubtasks = emptyList(), openedInSubtaskMode = false, seededSubtasks = seeded.subtasks,
                initialContent = seeded.content, initialHtml = "<p>Original notes</p>", currentHtml = "<p>Original notes</p>",
            )
            val overlaid = TaskWriteNormalizer().overlayForm(
                stored,
                seeded.copy(title = "Renamed Title", content = resolved.content, subtasks = resolved.subtasks, openingTask = stored),
            )
            assertEquals("Renamed Title", overlaid.title)
            assertEquals(raw, overlaid.subtasks)
            assertEquals("<p>Original notes</p>", overlaid.content)
        }

        val reorderedValid = """[ { "text" : "Buy" , "isChecked" : true , "id" : "x" } ]"""
        val storedValid = testTask(id = "reordered-valid-subtasks", title = "Old Title", content = "<p>Original notes</p>").copy(subtasks = reorderedValid)
        val seededValid = storedValid.toTaskFormData()
        val decodedValid = assertIs<SubtaskDecodeResult.Valid>(seededValid.subtasks.decodeSubtaskItems())
        val resolvedValid = resolveTaskEditorTextForSave(
            preserveMalformedSubtasks = false, isSubtaskMode = true, subtasks = decodedValid.items,
            openingSubtasks = decodedValid.items, openedInSubtaskMode = true, seededSubtasks = seededValid.subtasks,
            initialContent = seededValid.content, initialHtml = "<p>Original notes</p>", currentHtml = "<p>Original notes</p>",
        )
        val overlaidValid = TaskWriteNormalizer().overlayForm(
            storedValid,
            seededValid.copy(title = "Renamed Title", content = resolvedValid.content, subtasks = resolvedValid.subtasks, openingTask = storedValid),
        )
        assertEquals("Renamed Title", overlaidValid.title)
        assertEquals(reorderedValid, overlaidValid.subtasks)
        assertEquals("<p>Original notes</p>", overlaidValid.content)
    }
}
