package com.udnahc.opentasks.viewmodel

import androidx.compose.runtime.saveable.SaveableStateRegistry
import com.udnahc.opentasks.data.auth.MutexAccountMutationGate
import com.udnahc.opentasks.data.extensions.MILLIS_PER_HOUR
import com.udnahc.opentasks.data.extensions.computeLocalMillis
import com.udnahc.opentasks.data.extensions.localToUtc
import com.udnahc.opentasks.data.model.RecurrenceType
import com.udnahc.opentasks.data.model.TaskCompletion
import com.udnahc.opentasks.data.model.TaskStatus
import com.udnahc.opentasks.data.notification.NotificationScheduler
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
import com.udnahc.opentasks.domain.action.task.UpdateTaskAction
import com.udnahc.opentasks.domain.usecase.attachment.ObserveTaskImagesUseCase
import com.udnahc.opentasks.domain.usecase.category.ObserveAllCategoriesUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveTaskByIdUseCase
import com.udnahc.opentasks.testutil.FakeAttachmentFileStorage
import com.udnahc.opentasks.testutil.FakeAttachmentRepository
import com.udnahc.opentasks.testutil.FakeCategoryRepository
import com.udnahc.opentasks.testutil.testTask
import com.udnahc.opentasks.ui.screens.tapTaskFormDone
import com.udnahc.opentasks.ui.screens.toTaskFormData
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TaskFormViewModelTest : MainDispatcherRule() {
    @Test
    fun creditedOccurrenceClearsTheSeriesChoiceAndCanAdvanceWithoutRewritingHistory() = runTest(dispatcher) {
        withRecords { db ->
            val gate = MutexAccountMutationGate()
            val tasks = db.taskWriter(gate)
            val scheduler = ScheduleTaskRemindersAction(NotificationScheduler(), tasks)
            val categories = FakeCategoryRepository()
            val attachments = FakeAttachmentRepository()
            val files = FakeAttachmentFileStorage()
            val model = TaskFormViewModel(
                ObserveTaskByIdUseCase(tasks), ObserveAllCategoriesUseCase(categories),
                AddTaskAction(tasks, scheduler), UpdateTaskAction(tasks, scheduler),
                DeleteTaskAction(tasks, files, scheduler, mutationGate = gate),
                ObserveTaskImagesUseCase(attachments), AddTaskImageAction(attachments, files, gate),
                RemoveTaskImageAction(attachments, files, gate), AddCategoryAction(categories),
                ioDispatcher = dispatcher, setTaskShortlistedAction = SetTaskShortlistedAction(tasks),
            )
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
            model.saveExistingTask(task.id, form)
            model.isSaving.first { !it }
            assertEquals(january, model.pendingFormCompletion.value?.expectedOccurrence)
            model.confirmPendingFormSeries()
            model.isSaving.first { !it }
            assertEquals(null, model.pendingFormCompletion.value)
            assertEquals(form, model.retainedFormDraft.value)
            assertTrue(model.consumeSaveEvent(TaskFormSaveEvent.StaleOccurrence(form)))
            assertEquals(opening, tasks.getTaskById(task.id))

            model.saveExistingTask(task.id, form)
            model.isSaving.first { !it }
            model.confirmPendingFormOccurrence()
            model.isSaving.first { !it }
            assertEquals(null, model.pendingFormCompletion.value)
            val saved = assertNotNull((model.saveEvent.value as TaskFormSaveEvent.Saved).committedTask)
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
}
