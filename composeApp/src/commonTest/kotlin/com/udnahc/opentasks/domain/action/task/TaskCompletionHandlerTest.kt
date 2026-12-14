package com.udnahc.opentasks.domain.action.task

import com.udnahc.opentasks.data.model.RecurrenceType
import com.udnahc.opentasks.data.model.TaskStatus
import com.udnahc.opentasks.data.notification.ReminderRequest
import com.udnahc.opentasks.data.notification.ReminderScheduler
import com.udnahc.opentasks.testutil.FakeTaskRepository
import com.udnahc.opentasks.testutil.testTask
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TaskCompletionHandlerTest {
    @Test
    fun queuedCheckboxClickAcceptsAnAlreadySatisfiedRequestWithoutWritingOrReportingFailure() = runTest {
        for ((displayedStatus, currentStatus) in listOf(
            TaskStatus.TODO to TaskStatus.DONE,
            TaskStatus.DONE to TaskStatus.IN_PROGRESS,
        )) {
            val displayed = testTask(status = displayedStatus)
            val repository = FakeTaskRepository(listOf(displayed))
            var pendingAction: (suspend () -> Unit)? = null
            val handler = TaskCompletionHandler(
                ToggleTaskCompleteAction(repository, ScheduleTaskRemindersAction(NoOpReminderScheduler, repository)),
                scope = this,
                launchMutationDelegate = { _, _, action -> pendingAction = action },
                onMutationRejected = { error("Already satisfied") },
            )

            handler.toggleComplete(displayed.id, displayed.status, displayed.recurrenceType, displayed.deadline)
            val synced = displayed.copy(status = currentStatus, title = "Synced", isSynced = true)
            repository.replaceTasks(listOf(synced))
            checkNotNull(pendingAction).invoke()

            assertEquals(synced, repository.tasks.single())
            assertEquals(0, repository.updated.size)
            assertEquals(0, repository.getTaskByIdUtcCalls)
            assertEquals(null, handler.taskPendingSeriesChoice.value)
        }
    }

    @Test
    fun queuedCompletionRequiresAChoiceIfSyncMadeTheTaskRecurring() = runTest {
        val displayed = testTask()
        val repository = FakeTaskRepository(listOf(displayed))
        var pendingAction: (suspend () -> Unit)? = null
        val handler = handler(repository, { _, _, action -> pendingAction = action }, this)

        handler.toggleComplete(displayed.id, displayed.status, displayed.recurrenceType, displayed.deadline)
        val recurring = displayed.copy(recurrenceType = RecurrenceType.DAILY, deadline = 1_000L)
        repository.replaceTasks(listOf(recurring))
        checkNotNull(pendingAction).invoke()
        assertEquals(TaskCompletionChoice(displayed.id, 1_000L), handler.taskPendingSeriesChoice.value)

        pendingAction = null
        handler.completeSeries()
        val advanced = recurring.copy(deadline = 2_000L)
        repository.replaceTasks(listOf(advanced))
        checkNotNull(pendingAction).invoke()
        assertEquals(null, handler.taskPendingSeriesChoice.value)
        assertEquals(advanced, repository.tasks.single())
        assertEquals(0, repository.updated.size)
    }

    @Test
    fun rejectedSeriesCompletionKeepsChoiceForRetry() = runTest {
        val launcher: TaskMutationLauncher = { _, onFailure, _ ->
            onFailure(IllegalStateException("boundary changed"))
        }
        val handler = TaskCompletionHandler(
            toggleTaskCompleteAction = ToggleTaskCompleteAction(
                repository = FakeTaskRepository(),
                scheduleTaskRemindersAction = ScheduleTaskRemindersAction(
                    scheduler = NoOpReminderScheduler,
                    taskRepository = FakeTaskRepository(),
                ),
            ),
            scope = this,
            launchMutationDelegate = launcher,
        )

        handler.toggleComplete(
            taskId = "task",
            status = TaskStatus.TODO,
            recurrenceType = RecurrenceType.DAILY,
            occurrenceDeadlineLocalMillis = 1_000L,
        )
        handler.completeOccurrence()

        assertEquals(TaskCompletionChoice("task", 1_000L), handler.taskPendingSeriesChoice.value)
    }

    @Test
    fun duplicateSeriesCompletionIsIgnoredWhileFirstSubmissionIsInFlight() = runTest {
        var launchCount = 0
        var pendingAction: (suspend () -> Unit)? = null
        val launcher: TaskMutationLauncher = { _, _, action ->
            launchCount += 1
            pendingAction = action
        }
        val handler = handler(
            repository = FakeTaskRepository(listOf(testTask(id = "task", deadline = 1_000L))),
            launcher = launcher,
            scope = this,
        )

        handler.toggleComplete(
            taskId = "task",
            status = TaskStatus.TODO,
            recurrenceType = RecurrenceType.DAILY,
            occurrenceDeadlineLocalMillis = 1_000L,
        )
        handler.completeOccurrence()
        handler.completeOccurrence()

        assertEquals(1, launchCount)
        checkNotNull(pendingAction).invoke()
        assertEquals(null, handler.taskPendingSeriesChoice.value)
    }

    @Test
    fun cancellationKeepsChoiceAndUnlocksRetry() = runTest {
        val repository = FakeTaskRepository(
            listOf(testTask(id = "task", deadline = 1_000L)),
        )
        var launchCount = 0
        var pendingAction: (suspend () -> Unit)? = null
        val launcher: TaskMutationLauncher = { _, _, action ->
            launchCount += 1
            pendingAction = action
        }
        val handler = handler(repository, launcher, this)
        handler.toggleComplete(
            taskId = "task",
            status = TaskStatus.TODO,
            recurrenceType = RecurrenceType.DAILY,
            occurrenceDeadlineLocalMillis = 1_000L,
        )

        repository.mutationError = CancellationException("cancelled")
        handler.completeOccurrence()
        val cancelledAction = checkNotNull(pendingAction)
        assertFailsWith<CancellationException> { cancelledAction() }
        assertEquals(TaskCompletionChoice("task", 1_000L), handler.taskPendingSeriesChoice.value)

        repository.mutationError = null
        handler.completeOccurrence()
        assertEquals(2, launchCount)
        checkNotNull(pendingAction).invoke()
        assertEquals(null, handler.taskPendingSeriesChoice.value)
    }

    @Test
    fun explicitChoiceCannotReplacePendingChoiceDuringConfirmation() = runTest {
        var pendingAction: (suspend () -> Unit)? = null
        var rejections = 0
        val repository = FakeTaskRepository(listOf(testTask(id = "first", deadline = 1_000L)))
        val handler = TaskCompletionHandler(
            ToggleTaskCompleteAction(repository, ScheduleTaskRemindersAction(NoOpReminderScheduler, repository)),
            this,
            launchMutationDelegate = { _, _, action -> pendingAction = action },
            onMutationRejected = { rejections += 1 },
        )
        handler.requestSeriesChoice("first", 1_000L)
        handler.requestSeriesChoice("second", 2_000L)
        assertEquals(TaskCompletionChoice("first", 1_000L), handler.taskPendingSeriesChoice.value)
        handler.completeOccurrence()
        handler.requestSeriesChoice("third", 3_000L)
        handler.dismissSeriesChoice()
        assertEquals(TaskCompletionChoice("first", 1_000L), handler.taskPendingSeriesChoice.value)
        assertEquals(2, rejections)
        checkNotNull(pendingAction).invoke()
        assertEquals(null, handler.taskPendingSeriesChoice.value)
        handler.requestSeriesChoice("second", 2_000L)
        assertEquals(TaskCompletionChoice("second", 2_000L), handler.taskPendingSeriesChoice.value)
    }

    @Test
    fun missingTaskAndChangedDeadlineClearConfirmedSeriesChoice() = runTest {
        val repository = FakeTaskRepository(listOf(testTask(id = "changed", deadline = 2_000L)))
        var pendingAction: (suspend () -> Unit)? = null
        val handler = handler(repository, { _, _, action -> pendingAction = action }, this)
        for (id in listOf("missing", "changed")) {
            handler.requestSeriesChoice(id, 1_000L)
            assertEquals(TaskCompletionChoice(id, 1_000L), handler.taskPendingSeriesChoice.value)
            handler.completeOccurrence()
            checkNotNull(pendingAction).invoke()
            assertEquals(null, handler.taskPendingSeriesChoice.value)
        }
    }

    private fun handler(
        repository: FakeTaskRepository,
        launcher: TaskMutationLauncher,
        scope: CoroutineScope,
    ): TaskCompletionHandler {
        return TaskCompletionHandler(
            toggleTaskCompleteAction = ToggleTaskCompleteAction(
                repository = repository,
                scheduleTaskRemindersAction = ScheduleTaskRemindersAction(
                    scheduler = NoOpReminderScheduler,
                    taskRepository = repository,
                ),
            ),
            scope = scope,
            launchMutationDelegate = launcher,
        )
    }
}

private object NoOpReminderScheduler : ReminderScheduler {
    override suspend fun schedule(request: ReminderRequest) = Unit
    override suspend fun cancel(semanticKey: String) = Unit
    override suspend fun cancelPendingReminders(eventId: String) = Unit
    override suspend fun cancelReminders(eventId: String) = Unit
    override suspend fun cancelAll(eventId: String) = Unit
    override suspend fun startOngoing(
        identity: com.udnahc.opentasks.data.notification.ReminderIdentity,
        title: String,
    ) = Unit
    override suspend fun stopOngoing(eventId: String) = Unit
    override suspend fun cancelAllAccountReminders() = Unit
}
