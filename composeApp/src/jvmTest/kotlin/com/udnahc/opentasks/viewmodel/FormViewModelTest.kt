package com.udnahc.opentasks.viewmodel

import com.udnahc.opentasks.data.model.TaskCompletion
import com.udnahc.opentasks.data.repository.TaskMutationResult
import com.udnahc.opentasks.domain.action.task.FormCompletionScope
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.use
import androidx.lifecycle.viewModelScope
import app.cash.turbine.test
import com.udnahc.opentasks.data.attachment.AttachmentFilePolicy
import com.udnahc.opentasks.data.attachment.AttachmentFileStorage
import com.udnahc.opentasks.data.auth.asAccountBoundary
import com.udnahc.opentasks.data.model.Attachment
import com.udnahc.opentasks.data.model.Category
import com.udnahc.opentasks.data.repository.AttachmentRepository
import com.udnahc.opentasks.data.repository.CategoryRepository
import com.udnahc.opentasks.data.repository.CategoryRepositoryImpl
import com.udnahc.opentasks.data.sync.SyncTrigger
import com.udnahc.opentasks.testutil.testAttachment
import com.udnahc.opentasks.ui.util.TaskImageRead
import kotlinx.coroutines.CompletableDeferred
import com.udnahc.opentasks.data.attachment.PickedImage
import com.udnahc.opentasks.data.model.StoredTaskRange
import com.udnahc.opentasks.data.model.TaskEditorSnapshot
import com.udnahc.opentasks.data.extensions.localToUtc
import com.udnahc.opentasks.data.extensions.computeLocalMillis
import com.udnahc.opentasks.data.model.NotifyBeforeUnit
import com.udnahc.opentasks.domain.usecase.task.TaskReminderEligibilityUseCase
import com.udnahc.opentasks.ui.screens.CreateTaskContent
import com.udnahc.opentasks.ui.screens.clickLabel
import com.udnahc.opentasks.ui.screens.initialTaskEditorDateState
import com.udnahc.opentasks.ui.screens.toTaskFormData
import com.udnahc.opentasks.ui.theme.OpenTasksTheme
import com.udnahc.opentasks.data.model.Countdown
import com.udnahc.opentasks.data.model.UiExperience
import com.udnahc.opentasks.data.repository.CommittedMutation
import com.udnahc.opentasks.data.repository.CountdownRepository
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.repository.TaskRepository
import com.udnahc.opentasks.data.model.TaskFormData
import com.udnahc.opentasks.data.model.TaskPriority
import com.udnahc.opentasks.data.model.TaskStatus
import com.udnahc.opentasks.data.model.RecurrenceType
import com.udnahc.opentasks.data.extensions.MILLIS_PER_DAY
import com.udnahc.opentasks.data.notification.NotificationScheduler
import com.udnahc.opentasks.data.auth.AccountBoundaryExecutor
import com.udnahc.opentasks.data.auth.AccountBoundaryGuard
import com.udnahc.opentasks.data.auth.AccountBoundaryRejectedException
import com.udnahc.opentasks.data.auth.AccountSessionFreshness
import com.udnahc.opentasks.data.auth.AccountSessionState
import com.udnahc.opentasks.data.auth.AuthenticatedAccount
import com.udnahc.opentasks.data.auth.CacheBinding
import com.udnahc.opentasks.data.auth.CacheMode
import com.udnahc.opentasks.data.auth.FakeAccountRepository as BoundaryAccountRepository
import com.udnahc.opentasks.data.auth.MutexAccountMutationGate
import com.udnahc.opentasks.data.auth.WidgetFakeAccountStateStore
import com.udnahc.opentasks.data.auth.syncOwner
import com.udnahc.opentasks.data.settings.RoomAccountStateStore
import com.udnahc.opentasks.data.sync.adapters.receiveTask
import com.udnahc.opentasks.data.sync.adapters.recordOwner
import com.udnahc.opentasks.data.sync.adapters.taskWriter
import com.udnahc.opentasks.data.sync.adapters.withRecords
import com.udnahc.opentasks.data.sync.records.toTaskRecord
import com.udnahc.opentasks.domain.action.category.AddCategoryAction
import com.udnahc.opentasks.domain.action.attachment.AddTaskImageAction
import com.udnahc.opentasks.domain.action.attachment.RemoveTaskImageAction
import com.udnahc.opentasks.domain.action.countdown.AddCountdownAction
import com.udnahc.opentasks.domain.action.countdown.DeleteCountdownAction
import com.udnahc.opentasks.domain.action.countdown.ScheduleCountdownRemindersAction
import com.udnahc.opentasks.domain.action.countdown.UpdateCountdownAction
import com.udnahc.opentasks.domain.action.task.AddTaskAction
import com.udnahc.opentasks.domain.action.task.DeleteTaskAction
import com.udnahc.opentasks.domain.action.task.ScheduleTaskRemindersAction
import com.udnahc.opentasks.domain.action.task.SetTaskShortlistedAction
import com.udnahc.opentasks.domain.action.task.TaskReviewRequiredException
import com.udnahc.opentasks.domain.action.task.UpdateTaskAction
import com.udnahc.opentasks.domain.attachment.PendingTaskImageHandoff
import com.udnahc.opentasks.domain.time.LocalDaySignal
import com.udnahc.opentasks.domain.usecase.category.ObserveAllCategoriesUseCase
import com.udnahc.opentasks.domain.usecase.attachment.ObserveTaskImagesUseCase
import com.udnahc.opentasks.domain.usecase.countdown.ObserveCountdownByIdUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveTaskByIdUseCase
import com.udnahc.opentasks.testutil.FakeCategoryRepository
import com.udnahc.opentasks.testutil.FakeAttachmentFileStorage
import com.udnahc.opentasks.testutil.FakeAttachmentRepository
import com.udnahc.opentasks.testutil.FakeCountdownRepository
import com.udnahc.opentasks.testutil.FakeTaskRepository
import com.udnahc.opentasks.testutil.testCategory
import com.udnahc.opentasks.testutil.testCountdown
import com.udnahc.opentasks.testutil.testTask
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration

@OptIn(ExperimentalCoroutinesApi::class)
class FormViewModelTest : MainDispatcherRule() {
    @Test
    fun editUsesSyncedReminderUntilExplicitlyReplacedOrCleared() = runTest(dispatcher) {
        val deadline = localToUtc(computeLocalMillis(2026, 3, 12, 9))
        val original = testTask(id = "legacy", deadline = deadline).copy(
            notifyBeforeValue = 1, notifyBeforeUnit = NotifyBeforeUnit.DAYS,
        )
        val repository = FakeTaskRepository(listOf(original))
        val viewModel = taskFormViewModel(taskRepository = repository)
        val draft = original.toTaskFormData().copy(title = "Renamed")
        var nowUtc = localToUtc(computeLocalMillis(2026, 3, 5, 9))
        val eligibility = TaskReminderEligibilityUseCase(
            repository, ScheduleTaskRemindersAction(NotificationScheduler(), repository, nowUtcMillisProvider = { nowUtc }),
        )
        assertTrue(eligibility(original.id))
        val synced = original.copy(notifyBeforeUnit = NotifyBeforeUnit.WEEKS)
        repository.replaceTasks(listOf(synced))
        val warning = IllegalStateException("post-commit sync")
        repository.mutationPostCommitWarning = warning
        viewModel.onIntent(TaskFormIntent.SaveExistingTask(original.id, draft))
        advanceUntilIdle()

        val event = viewModel.uiState.value.saveEvent as TaskFormSaveEvent.Saved
        val committed = assertNotNull(event.committedTask)
        assertEquals(repository.tasks.single(), committed)
        assertEquals(warning, event.postCommitWarning?.cause)
        assertEquals(NotifyBeforeUnit.WEEKS, committed.notifyBeforeUnit)
        assertFalse(eligibility(committed.id))
        nowUtc--
        assertTrue(eligibility(committed.id))

        assertTrue(viewModel.onIntent(TaskFormIntent.ConsumeSaveEvent(event)))
        val changed = draft.copy(dateReminders = "5", reminderDays = 0, remindersEdited = true)
        viewModel.onIntent(TaskFormIntent.SaveExistingTask(original.id, changed))
        advanceUntilIdle()
        assertEquals("5", repository.tasks.single().dateReminders)
        assertEquals(NotifyBeforeUnit.NONE, repository.tasks.single().notifyBeforeUnit)
        val edited = assertIs<TaskFormSaveEvent.Saved>(viewModel.uiState.value.saveEvent)
        assertTrue(viewModel.onIntent(TaskFormIntent.ConsumeSaveEvent(edited)))
        viewModel.onIntent(TaskFormIntent.SaveExistingTask(original.id, changed.copy(dateReminders = "")))
        advanceUntilIdle()
        assertEquals("", repository.tasks.single().dateReminders)
        assertEquals(0, repository.tasks.single().notifyBeforeValue)
    }

    @Test
    fun taskFormViewModelLoadsEditTaskAndEmitsSaveEvents() = runTest(dispatcher) {
        val taskRepository = FakeTaskRepository(listOf(testTask(id = "task", title = "Old")))
        val categoryRepository = FakeCategoryRepository(
            listOf(
                testCategory(id = "inbox", name = "Inbox"),
                testCategory(id = "work", name = "Work"),
            )
        )
        val attachmentRepository = FakeAttachmentRepository()
        val attachmentFileStorage = FakeAttachmentFileStorage()
        val scheduler = ScheduleTaskRemindersAction(NotificationScheduler(), taskRepository)
        val viewModel = TaskFormViewModel(
            observeTaskByIdUseCase = ObserveTaskByIdUseCase(taskRepository),
            observeAllCategories = ObserveAllCategoriesUseCase(categoryRepository),
            addTaskAction = AddTaskAction(taskRepository, scheduler),
            updateTaskAction = UpdateTaskAction(taskRepository, scheduler),
            deleteTaskAction = DeleteTaskAction(taskRepository, attachmentFileStorage, scheduler, mutationGate = MutexAccountMutationGate()),
            observeTaskImagesUseCase = ObserveTaskImagesUseCase(attachmentRepository),
            addTaskImageAction = AddTaskImageAction(attachmentRepository, attachmentFileStorage, MutexAccountMutationGate()),
            removeTaskImageAction = RemoveTaskImageAction(attachmentRepository, attachmentFileStorage, MutexAccountMutationGate()),
            addCategoryAction = AddCategoryAction(categoryRepository),
            ioDispatcher = dispatcher,
            setTaskShortlistedAction = SetTaskShortlistedAction(taskRepository),
        )

        viewModel.onIntent(TaskFormIntent.OpenTask("task"))
        viewModel.destinationState.map { (it as? TaskFormDestinationState.Ready)?.task }.test {
            assertEquals("task", awaitMatching { it?.id == "task" }?.id)
            cancelAndIgnoreRemainingEvents()
        }

        val formData = TaskFormData(
            title = "New",
            content = "Body",
            priority = TaskPriority.MEDIUM,
            categoryId = "inbox",
            status = TaskStatus.IN_PROGRESS,
        )
        val create = taskFormViewModel(taskRepository = taskRepository, categoryRepository = categoryRepository)
        create.saveEvent.test {
            assertEquals(null, awaitItem())
            create.onIntent(TaskFormIntent.SaveNewTask(formData))
            advanceUntilIdle()
            assertEquals(formData, (awaitItem() as TaskFormSaveEvent.Saved).formData)
            cancelAndIgnoreRemainingEvents()
        }
        assertEquals("New", taskRepository.inserted.single().title)
        assertEquals(TaskStatus.IN_PROGRESS, taskRepository.inserted.single().status)
        assertEquals(null, taskRepository.inserted.single().completedAt)

        viewModel.categories.test {
            viewModel.onIntent(TaskFormIntent.AddCategory("Projects"))
            awaitMatching { categories -> categories.any { it.name == "Projects" } }
            cancelAndIgnoreRemainingEvents()
        }
        viewModel.onIntent(TaskFormIntent.DeleteTask("task"))
        advanceUntilIdle()
        assertEquals("Projects", categoryRepository.inserted.single().name)
        assertTrue(taskRepository.updated.last().isDeleted)

        viewModel.onIntent(TaskFormIntent.CategorySearchChanged("wo"))
        viewModel.categoryPickerState.test {
            val picker = awaitMatching { it.query == "wo" && it.loadState == EditorLoadState.READY }
            assertEquals(listOf("work"), picker.categories.map { it.id })
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun editorReadsRetainRowsOnFailureAndRetryToAnEmptySuccess() = runTest(dispatcher) {
        val category = testCategory()
        val image = testAttachment()
        var fail = true
        val lists = object : CategoryRepository by FakeCategoryRepository() {
            override fun getAllCategories() = flow<List<Category>> {
                if (fail) {
                    emit(listOf(category))
                    error("lists")
                }
                emit(emptyList())
            }
        }
        val images = object : AttachmentRepository by FakeAttachmentRepository() {
            override fun observeForOwner(ownerType: String, ownerId: String, kind: String) = flow<List<Attachment>> {
                if (fail) {
                    emit(listOf(image))
                    error("images")
                }
                emit(emptyList())
            }
        }
        val model = taskFormViewModel(categoryRepository = lists, attachmentRepository = images)
        model.onIntent(TaskFormIntent.OpenTask(image.ownerId))
        assertEquals(EditorLoadState.LOADING, model.categoryLoadState.value)
        assertEquals(EditorLoadState.LOADING, model.images.value.loadState)
        // Sample at publication, before the scheduler can drain any queued row updates.
        val observer = UnconfinedTestDispatcher(testScheduler)
        backgroundScope.launch(observer) {
            model.categoryLoadState.collect { state ->
                if (state != EditorLoadState.LOADING) {
                    assertEquals(if (fail) listOf(category) else emptyList(), model.categories.value)
                }
            }
        }
        backgroundScope.launch(observer) {
            model.images.collect { state ->
                if (state.loadState != EditorLoadState.LOADING) {
                    assertEquals(if (fail) listOf(image) else emptyList(), model.images.value.rows)
                }
            }
        }
        backgroundScope.launch { model.categories.collect() }
        backgroundScope.launch { model.images.collect() }
        runCurrent()
        assertEquals(EditorLoadState.ERROR, model.categoryLoadState.value)
        assertEquals(EditorLoadState.ERROR, model.images.value.loadState)
        assertEquals(listOf(category), model.categories.value)
        assertEquals(listOf(image), model.images.value.rows)
        fail = false
        model.onIntent(TaskFormIntent.RetryCategories)
        model.onIntent(TaskFormIntent.RetryImages)
        runCurrent()
        assertEquals(EditorLoadState.READY, model.categoryLoadState.value)
        assertEquals(EditorLoadState.READY, model.images.value.loadState)
        assertTrue(model.categories.value.isEmpty())
        assertTrue(model.images.value.rows.isEmpty())
    }

    @Test
    fun categoryCreationReleasesCancellationAndRetriesOnlyAnUncommittedInsert() = runTest(dispatcher) {
        withRecords { db ->
            val trigger = object : SyncTrigger {
                override suspend fun triggerSync(): Unit = error("after commit")
            }
            val stored = CategoryRepositoryImpl(db.categoryDao(), trigger, dispatcher, MutexAccountMutationGate(), db)
            var attempts = 0
            val lists = object : CategoryRepository by stored {
                override suspend fun insert(category: Category): Long = when (++attempts) {
                    1 -> throw CancellationException()
                    2 -> error("before commit")
                    else -> stored.insert(category)
                }
            }
            val model = taskFormViewModel(categoryRepository = lists)
            model.onIntent(TaskFormIntent.AddCategory("Work"))
            runCurrent()
            assertEquals(CategoryCreationState.IDLE, model.categoryCreationState.value)
            model.onIntent(TaskFormIntent.AddCategory("Work"))
            model.onIntent(TaskFormIntent.AddCategory("Work"))
            assertEquals(CategoryCreationState.SAVING, model.categoryCreationState.value)
            runCurrent()
            assertEquals(CategoryCreationState.FAILED, model.categoryCreationState.value)
            model.onIntent(TaskFormIntent.AddCategory("Work"))
            assertEquals(CategoryCreationState.CREATED, model.categoryCreationState.first { it != CategoryCreationState.SAVING })
            assertEquals(1, db.categoryDao().getAllCategoriesOnce().count { it.name == "Work" })
            model.onIntent(TaskFormIntent.AcknowledgeCategoryCreation(model.categoryCreation.first().revision))
            assertEquals(CategoryCreationState.IDLE, model.categoryCreationState.value)
        }
    }

    @Test
    fun removingAnImageCanRetryAfterRejectionAndKeepsTheTombstoneOnCleanupError() = runTest(dispatcher) {
        val image = testAttachment()
        val stored = FakeAttachmentRepository(listOf(image))
        var reject = true
        val images = object : AttachmentRepository by stored {
            override suspend fun tombstone(id: String): Attachment? {
                if (reject) error("before commit")
                return stored.tombstone(id)
            }
        }
        val files = object : AttachmentFileStorage by FakeAttachmentFileStorage() {
            override suspend fun delete(path: String): Unit = error("after commit")
        }
        val model = taskFormViewModel(attachmentRepository = images, attachmentFileStorage = files)
        model.onIntent(TaskFormIntent.OpenTask(image.ownerId))
        model.images.first { it.loadState == EditorLoadState.READY }
        model.onIntent(TaskFormIntent.RemoveTaskImage(image.copy(id = "stale")))
        runCurrent()
        assertEquals(null, model.taskMutationFailureEvent.value)
        model.onIntent(TaskFormIntent.RemoveTaskImage(image))
        runCurrent()
        val failure = assertNotNull(model.taskMutationFailureEvent.value)
        assertEquals(TaskMutationFailureReason.OPERATION_FAILED, failure.reason)
        assertTrue(model.onIntent(TaskFormIntent.ConsumeTaskMutationFailure(failure)))
        assertEquals(image, stored.getByIdAnyState(image.id))
        reject = false
        model.onIntent(TaskFormIntent.RemoveTaskImage(image))
        runCurrent()
        assertTrue(stored.updated.single().isDeleted)
        assertEquals(null, model.taskMutationFailureEvent.value)
    }

    @Test
    fun imageReadOwnsAdmissionThroughDeliveryAndIgnoresCancelledResults() = runTest(dispatcher) {
        val read = TaskImageRead(this)
        val late = CompletableDeferred<PickedImage>()
        val current = CompletableDeferred<PickedImage>()
        val delivered = mutableListOf<String>()
        val picked: (PickedImage) -> Unit = {
            assertTrue(read.isBusy)
            delivered += it.id
        }
        val failed: () -> Unit = { delivered += "error" }
        read.start(picked, failed) { late.await() }
        assertTrue(read.isBusy)
        read.start(picked, failed) { error("duplicate") }
        read.cancel()
        assertFalse(read.isBusy)
        read.start(picked, failed) { current.await() }
        late.complete(PickedImage("old.jpg", byteArrayOf(1), "old"))
        runCurrent()
        assertTrue(read.isBusy)
        current.complete(PickedImage("new.jpg", byteArrayOf(2), "new"))
        runCurrent()
        assertFalse(read.isBusy)
        read.start(picked, failed) { null }
        assertFalse(read.isBusy)
        read.start(picked, failed) { error("read failed") }
        assertFalse(read.isBusy)
        assertEquals(listOf("new", "error"), delivered)
    }

    @Test
    fun imageHandoffIsOneShotAndCannotSurviveAnUnmatchedEntryOrAccountChange() {
        val handoff = PendingTaskImageHandoff()
        val owner = CacheBinding("project", "project", "owner", 1, 7, CacheMode.FIREBASE).asAccountBoundary()
        val changed = owner.copy(boundaryEpoch = 8)
        val images = listOf(PickedImage("test.jpg", byteArrayOf(1)))
        handoff.put("task", images, owner)
        assertTrue(handoff.take("task", changed).isEmpty())
        assertTrue(handoff.take("task", owner).isEmpty())
        handoff.put("task", images, owner)
        assertTrue(handoff.take("other", owner).isEmpty())
        assertTrue(handoff.take("task", owner).isEmpty())
        handoff.put("task", images, owner)
        handoff.retireUnlessOwner(changed)
        assertTrue(handoff.take("task", owner).isEmpty())
        handoff.put("task", images, owner)
        handoff.retireUnlessOwner(owner)
        assertEquals(images, handoff.take("task", owner))
        assertTrue(handoff.take("task", owner).isEmpty())
    }

    @Test
    fun taskFormViewModelKeepsFailedImagesPendingAfterNewTaskPartialSuccess() = runTest(dispatcher) {
        val taskRepository = FakeTaskRepository()
        val attachmentRepository = FakeAttachmentRepository()
        val viewModel = taskFormViewModel(
            taskRepository = taskRepository,
            attachmentRepository = attachmentRepository,
        )
        val goodImage = PickedImage("good.jpg", ByteArray(16), id = "good")
        val largeImage = PickedImage(
            "large.jpg",
            ByteArray(AttachmentFilePolicy.MAX_UPLOAD_BYTES.toInt() + 1),
            id = "large",
        )
        viewModel.onIntent(TaskFormIntent.AddPendingImage(goodImage))
        viewModel.onIntent(TaskFormIntent.AddPendingImage(largeImage))

        viewModel.saveEvent.test {
            assertEquals(null, awaitItem())
            viewModel.onIntent(TaskFormIntent.SaveNewTask(TaskFormData(title = "New", content = "")))
            advanceUntilIdle()

            val event = awaitItem()
            assertTrue(event is TaskFormSaveEvent.TaskCreatedWithImageError)
            assertEquals(taskRepository.inserted.single().id, event.taskId)
            assertEquals(taskRepository.inserted.single(), event.committedTask)
            assertEquals(listOf("large"), event.failedImages.map { it.id })
            assertEquals(1, attachmentRepository.inserted.size)
            assertEquals(listOf("large"), viewModel.uiState.value.pendingImages.map { it.id })
            assertFalse(viewModel.uiState.value.isSaving)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun taskFormViewModelTransfersFailedCreateImagesToEditTaskOnce() = runTest(dispatcher) {
        val handoff = PendingTaskImageHandoff()
        val taskRepository = FakeTaskRepository()
        val attachmentRepository = FakeAttachmentRepository()
        val createViewModel = taskFormViewModel(
            taskRepository = taskRepository,
            attachmentRepository = attachmentRepository,
            pendingTaskImageHandoff = handoff,
        )
        val failedImage = PickedImage(
            "large.jpg",
            ByteArray(AttachmentFilePolicy.MAX_UPLOAD_BYTES.toInt() + 1),
            id = "large",
        )
        createViewModel.onIntent(TaskFormIntent.AddPendingImage(failedImage))

        lateinit var taskId: String
        createViewModel.saveEvent.test {
            assertEquals(null, awaitItem())
            createViewModel.onIntent(TaskFormIntent.SaveNewTask(TaskFormData(title = "New", content = "")))
            advanceUntilIdle()

            val event = awaitItem()
            assertTrue(event is TaskFormSaveEvent.TaskCreatedWithImageError)
            taskId = event.taskId
            cancelAndIgnoreRemainingEvents()
        }

        val firstEditViewModel = taskFormViewModel(
            taskRepository = taskRepository,
            attachmentRepository = attachmentRepository,
            pendingTaskImageHandoff = handoff,
        )
        firstEditViewModel.onIntent(TaskFormIntent.OpenTask(taskId))
        advanceUntilIdle()

        assertEquals(listOf("large"), firstEditViewModel.uiState.value.pendingImages.map { it.id })

        val secondEditViewModel = taskFormViewModel(
            taskRepository = taskRepository,
            attachmentRepository = attachmentRepository,
            pendingTaskImageHandoff = handoff,
        )
        secondEditViewModel.onIntent(TaskFormIntent.OpenTask(taskId))
        advanceUntilIdle()

        assertTrue(secondEditViewModel.uiState.value.pendingImages.isEmpty())
    }

    @Test
    fun taskFormViewModelKeepsFailedImagesPendingAfterEditPartialSuccess() = runTest(dispatcher) {
        val existingTask = testTask(id = "task", title = "Old")
        val taskRepository = FakeTaskRepository(listOf(existingTask))
        val attachmentRepository = FakeAttachmentRepository()
        val viewModel = taskFormViewModel(
            taskRepository = taskRepository,
            attachmentRepository = attachmentRepository,
        )
        val goodImage = PickedImage("good.jpg", ByteArray(16), id = "good")
        val largeImage = PickedImage(
            "large.jpg",
            ByteArray(AttachmentFilePolicy.MAX_UPLOAD_BYTES.toInt() + 1),
            id = "large",
        )
        viewModel.onIntent(TaskFormIntent.AddPendingImage(goodImage))
        viewModel.onIntent(TaskFormIntent.AddPendingImage(largeImage))

        viewModel.saveEvent.test {
            assertEquals(null, awaitItem())
            viewModel.onIntent(TaskFormIntent.SaveExistingTask(existingTask.id, TaskFormData(title = "Updated", content = "")))
            advanceUntilIdle()

            val event = awaitItem()
            assertTrue(event is TaskFormSaveEvent.ImagesFailed)
            assertEquals(taskRepository.updated.single(), event.committedTask)
            assertEquals(listOf("large"), event.failedImages.map { it.id })
            assertEquals("Updated", taskRepository.updated.single().title)
            assertEquals(1, attachmentRepository.inserted.size)
            assertEquals(listOf("large"), viewModel.uiState.value.pendingImages.map { it.id })
            assertFalse(viewModel.uiState.value.isSaving)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun taskFormViewModelIgnoresDuplicateSavesWhileInFlight() = runTest(dispatcher) {
        val createTaskRepository = FakeTaskRepository()
        val createViewModel = taskFormViewModel(taskRepository = createTaskRepository)
        val createFormData = TaskFormData(title = "New", content = "")

        createViewModel.saveEvent.test {
            assertEquals(null, awaitItem())
            createViewModel.onIntent(TaskFormIntent.SaveNewTask(createFormData))
            createViewModel.onIntent(TaskFormIntent.SaveNewTask(createFormData))
            assertTrue(createViewModel.uiState.value.isSaving)
            advanceUntilIdle()

            assertEquals(1, createTaskRepository.inserted.size)
            assertFalse(createViewModel.uiState.value.isSaving)
            assertTrue(awaitItem() is TaskFormSaveEvent.Saved)
            cancelAndIgnoreRemainingEvents()
        }

        val existingTask = testTask(id = "task", title = "Old")
        val editTaskRepository = FakeTaskRepository(listOf(existingTask))
        val editViewModel = taskFormViewModel(taskRepository = editTaskRepository)
        val editFormData = TaskFormData(title = "Updated", content = "")

        editViewModel.saveEvent.test {
            assertEquals(null, awaitItem())
            editViewModel.onIntent(TaskFormIntent.SaveExistingTask(existingTask.id, editFormData))
            editViewModel.onIntent(TaskFormIntent.SaveExistingTask(existingTask.id, editFormData))
            assertTrue(editViewModel.uiState.value.isSaving)
            advanceUntilIdle()

            assertEquals(1, editTaskRepository.updated.size)
            assertFalse(editViewModel.uiState.value.isSaving)
            assertTrue(awaitItem() is TaskFormSaveEvent.Saved)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun taskFormCarriesCommittedWarningThroughSavedEvent() = runTest(dispatcher) {
        val repository = FakeTaskRepository()
        val warning = IllegalStateException("sync warning")
        repository.insertPostCommitWarning = warning
        val viewModel = taskFormViewModel(taskRepository = repository)

        viewModel.onIntent(TaskFormIntent.SaveNewTask(TaskFormData(title = "Warning", content = "")))
        advanceUntilIdle()

        val event = viewModel.uiState.value.saveEvent as TaskFormSaveEvent.Saved
        assertEquals(warning, event.postCommitWarning?.cause)
    }

    @Test
    fun taskFormSaveResultSurvivesCollectorRecreationAndIsConsumedOnce() = runTest(dispatcher) {
        val viewModel = taskFormViewModel()
        val form = TaskFormData(title = "Durable", content = "")

        viewModel.onIntent(TaskFormIntent.SaveNewTask(form))
        advanceUntilIdle()

        viewModel.saveEvent.test {
            assertEquals(form, (awaitItem() as TaskFormSaveEvent.Saved).formData)
            cancelAndIgnoreRemainingEvents()
        }
        viewModel.saveEvent.test {
            assertEquals(form, (awaitItem() as TaskFormSaveEvent.Saved).formData)
            cancelAndIgnoreRemainingEvents()
        }

        val event = viewModel.uiState.value.saveEvent
        assertTrue(event is TaskFormSaveEvent.Saved)
        assertTrue(viewModel.onIntent(TaskFormIntent.ConsumeSaveEvent(event)))
        assertFalse(viewModel.onIntent(TaskFormIntent.ConsumeSaveEvent(event)))
        assertEquals(null, viewModel.uiState.value.saveEvent)

        viewModel.saveEvent.test {
            assertEquals(null, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun taskFormViewModelRemovesPendingImagesByStableId() = runTest(dispatcher) {
        val viewModel = taskFormViewModel()
        val first = PickedImage("same.jpg", ByteArray(8), id = "first")
        val second = PickedImage("same.jpg", ByteArray(8), id = "second")

        viewModel.onIntent(TaskFormIntent.AddPendingImage(first))
        viewModel.onIntent(TaskFormIntent.AddPendingImage(first.copy(fileName = "duplicate.jpg")))
        assertEquals(listOf(first), viewModel.uiState.value.pendingImages)
        val rejected = viewModel.uiState.value.addImage(second, limit = 15)
        assertTrue(rejected.pendingImageLimitReached)
        assertEquals(listOf(first), rejected.pendingImages)
        val accepted = viewModel.uiState.value.addImage(second, limit = 16)
        assertEquals(listOf(first, second), accepted.pendingImages)
        viewModel.onIntent(TaskFormIntent.AddPendingImage(second))
        assertFalse(viewModel.uiState.value.pendingImageLimitReached)
        assertEquals(listOf(first, second), viewModel.uiState.value.pendingImages)
        viewModel.onIntent(TaskFormIntent.RemovePendingImage(first))
        assertEquals(listOf(second), viewModel.uiState.value.pendingImages)
        viewModel.onIntent(TaskFormIntent.AddPendingImage(first))
        assertEquals(listOf(second, first), viewModel.uiState.value.pendingImages)
    }

    @Test
    fun taskFormViewModelDiscardsPendingImages() = runTest(dispatcher) {
        val viewModel = taskFormViewModel()
        viewModel.onIntent(TaskFormIntent.AddPendingImage(PickedImage("first.jpg", ByteArray(8), id = "first")))
        viewModel.onIntent(TaskFormIntent.AddPendingImage(PickedImage("second.jpg", ByteArray(8), id = "second")))

        viewModel.onIntent(TaskFormIntent.DiscardPendingImages)

        assertTrue(viewModel.uiState.value.pendingImages.isEmpty())
    }

    @Test
    fun taskFormViewModelDiscardsPendingImagesWhenDeletingTask() = runTest(dispatcher) {
        val task = testTask(id = "task")
        val taskRepository = FakeTaskRepository(listOf(task))
        val viewModel = taskFormViewModel(taskRepository = taskRepository)
        viewModel.onIntent(TaskFormIntent.AddPendingImage(PickedImage("first.jpg", ByteArray(8), id = "first")))
        viewModel.onIntent(TaskFormIntent.AddPendingImage(PickedImage("second.jpg", ByteArray(8), id = "second")))

        viewModel.onIntent(TaskFormIntent.DeleteTask(task.id))
        advanceUntilIdle()

        assertTrue(viewModel.uiState.value.pendingImages.isEmpty())
        assertTrue(taskRepository.updated.single().isDeleted)
    }

    @Test
    fun taskFormDeleteFailureRetainsImagesDraftAndPendingCompletionChoice() = runTest(dispatcher) {
        val deadline = 1_778_918_400_000L
        val task = testTask(
            id = "delete-failure",
            deadline = deadline,
            recurrenceType = RecurrenceType.DAILY,
        )
        val taskRepository = FakeTaskRepository(listOf(task))
        val viewModel = taskFormViewModel(taskRepository = taskRepository)
        val form = TaskFormData(
            title = "Keep this draft",
            content = "",
            deadline = deadline,
            recurrence = RecurrenceType.DAILY,
            status = TaskStatus.DONE,
        )
        val image = PickedImage("pending.jpg", ByteArray(8), id = "pending")
        viewModel.onIntent(TaskFormIntent.AddPendingImage(image))
        viewModel.onIntent(TaskFormIntent.SaveExistingTask(task.id, form))
        advanceUntilIdle()
        val expectedChoice = assertNotNull(viewModel.uiState.value.pendingFormCompletion)
        assertEquals(task.id, expectedChoice.taskId)
        assertEquals(form, expectedChoice.formData)
        assertEquals(deadline, expectedChoice.expectedOccurrence)

        val error = IllegalStateException("delete failed")
        taskRepository.graphDeletionError = error
        viewModel.saveEvent.test {
            assertEquals(null, awaitItem())
            viewModel.onIntent(TaskFormIntent.DeleteTask(task.id))
            advanceUntilIdle()

            val event = awaitItem()
            assertTrue(event is TaskFormSaveEvent.DeleteError)
            assertEquals(error.message, event.error.message)
            assertFalse(viewModel.uiState.value.isSaving)
            assertEquals(listOf(image), viewModel.uiState.value.pendingImages)
            assertEquals(form, viewModel.uiState.value.retainedFormDraft)
            assertEquals(expectedChoice, viewModel.uiState.value.pendingFormCompletion)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun recurringFormCompletionKeepsPendingDraftAcrossDismissalFailureRetryAndDuplicateConfirmation() = runTest(dispatcher) {
        val deadline = 1_778_918_400_000L
        val task = testTask(
            id = "recurring-form",
            deadline = deadline,
            recurrenceType = RecurrenceType.DAILY,
        )
        val repository = FakeTaskRepository(listOf(task))
        val viewModel = taskFormViewModel(taskRepository = repository)
        val form = TaskFormData(
            title = "Typed title",
            content = "Typed body",
            deadline = deadline,
            recurrence = RecurrenceType.DAILY,
            status = TaskStatus.DONE,
        )

        viewModel.onIntent(TaskFormIntent.SaveExistingTask(task.id, form))
        advanceUntilIdle()
        val dismissed = assertNotNull(viewModel.uiState.value.pendingFormCompletion)
        assertEquals(task.id, dismissed.taskId)
        assertEquals(form, dismissed.formData)
        assertEquals(deadline, dismissed.expectedOccurrence)
        assertEquals(form, viewModel.uiState.value.retainedFormDraft)
        assertEquals(null, viewModel.uiState.value.saveEvent)
        assertTrue(repository.updated.isEmpty())

        viewModel.onIntent(TaskFormIntent.DismissCompletion(dismissed))
        assertEquals(null, viewModel.uiState.value.pendingFormCompletion)
        assertEquals(form, viewModel.uiState.value.retainedFormDraft)

        viewModel.onIntent(TaskFormIntent.SaveExistingTask(task.id, form))
        advanceUntilIdle()
        val current = assertNotNull(viewModel.uiState.value.pendingFormCompletion)
        viewModel.onIntent(TaskFormIntent.ConfirmCompletion(dismissed, FormCompletionScope.SERIES))
        viewModel.onIntent(TaskFormIntent.DismissCompletion(dismissed))
        assertTrue(current === viewModel.uiState.value.pendingFormCompletion)
        assertFalse(viewModel.uiState.value.isSaving)
        repository.mutationError = IllegalStateException("temporary database failure")
        viewModel.onIntent(TaskFormIntent.ConfirmCompletion(assertNotNull(viewModel.uiState.value.pendingFormCompletion), FormCompletionScope.OCCURRENCE))
        advanceUntilIdle()
        assertEquals(current, viewModel.uiState.value.pendingFormCompletion)
        assertEquals(form, viewModel.uiState.value.retainedFormDraft)
        assertTrue(repository.updated.isEmpty())

        val failed = assertIs<TaskFormSaveEvent.Error>(viewModel.uiState.value.saveEvent)
        assertTrue(viewModel.onIntent(TaskFormIntent.ConsumeSaveEvent(failed)))
        repository.mutationError = null
        viewModel.onIntent(TaskFormIntent.ConfirmCompletion(assertNotNull(viewModel.uiState.value.pendingFormCompletion), FormCompletionScope.OCCURRENCE))
        viewModel.onIntent(TaskFormIntent.ConfirmCompletion(assertNotNull(viewModel.uiState.value.pendingFormCompletion), FormCompletionScope.OCCURRENCE))
        advanceUntilIdle()
        assertEquals(null, viewModel.uiState.value.pendingFormCompletion)
        assertEquals(null, viewModel.uiState.value.retainedFormDraft)
        assertEquals(1, repository.updated.size)
        assertEquals(deadline + MILLIS_PER_DAY, repository.tasks.single().deadline)
    }

    @Test
    fun recurringFormCompletionRetainsFailedImagesAndDraftAfterCoreMutation() = runTest(dispatcher) {
        val deadline = computeLocalMillis(2026, 5, 4, 9)
        val end = computeLocalMillis(2026, 5, 4, 10)
        val task = testTask(id = "recurring-image", deadline = deadline, recurrenceType = RecurrenceType.DAILY)
            .copy(endDeadline = end, dateReminders = " 37,60 ", notifyBeforeValue = 2, notifyBeforeUnit = NotifyBeforeUnit.MONTHS)
        val repository = FakeTaskRepository(listOf(task))
        val storage = FakeAttachmentFileStorage().apply {
            storePickedImageError = IllegalStateException("image storage unavailable")
        }
        val viewModel = taskFormViewModel(taskRepository = repository, attachmentFileStorage = storage)
        val form = TaskFormData(
            title = "Updated",
            content = "",
            deadline = deadline,
            endDeadline = end,
            recurrence = RecurrenceType.DAILY,
            status = TaskStatus.DONE,
            remindersEdited = false,
        )
        val image = PickedImage("retry.jpg", ByteArray(16), id = "retry")
        viewModel.onIntent(TaskFormIntent.AddPendingImage(image))

        viewModel.onIntent(TaskFormIntent.SaveExistingTask(task.id, form))
        advanceUntilIdle()
        viewModel.onIntent(TaskFormIntent.ConfirmCompletion(assertNotNull(viewModel.uiState.value.pendingFormCompletion), FormCompletionScope.OCCURRENCE))
        advanceUntilIdle()

        val failed = assertIs<TaskFormSaveEvent.ImagesFailed>(viewModel.uiState.value.saveEvent)
        val committed = failed.committedTask
        assertEquals(repository.tasks.single(), committed)
        assertEquals(task.dateReminders, committed.dateReminders)
        assertEquals(task.notifyBeforeUnit, committed.notifyBeforeUnit)
        assertEquals(null, viewModel.uiState.value.pendingFormCompletion)
        assertEquals(form, viewModel.uiState.value.retainedFormDraft)
        assertEquals(listOf(image), viewModel.uiState.value.pendingImages)
        assertEquals(deadline + MILLIS_PER_DAY, repository.tasks.single().deadline)
        assertTrue(viewModel.onIntent(TaskFormIntent.ConsumeSaveEvent(failed)))
        val writes = repository.mutateExistingCalls
        val editor = assertNotNull(viewModel.uiState.value.imageRetry).editorForm
        viewModel.onIntent(TaskFormIntent.SaveExistingTask(task.id, editor))
        advanceUntilIdle()
        assertEquals(writes, repository.mutateExistingCalls)
        val retried = assertIs<TaskFormSaveEvent.ImagesFailed>(viewModel.uiState.value.saveEvent)
        assertFalse(viewModel.onIntent(TaskFormIntent.ConsumeSaveEvent(failed)))
        assertTrue(viewModel.onIntent(TaskFormIntent.ConsumeSaveEvent(retried)))
        val retry = assertNotNull(viewModel.uiState.value.imageRetry)
        val dates = initialTaskEditorDateState(retry.editorForm, 0, 0, 0)
        val earlier = dates.selectStartTime(8, 0)
        val changedStart = retry.updateAfterCommit(retry.editorForm.copy(
            deadline = earlier.deadline, endDeadline = earlier.endDeadline,
        ))
        assertEquals(computeLocalMillis(2026, 5, 5, 8), changedStart.deadline)
        assertEquals(computeLocalMillis(2026, 5, 5, 10), changedStart.endDeadline)
        val later = dates.selectEndTime(11, 0)
        assertTrue(later.isValidRange())
        storage.storePickedImageError = null
        viewModel.onIntent(TaskFormIntent.SaveExistingTask(task.id, retry.editorForm.copy(
            title = "After completion", deadline = later.deadline, endDeadline = later.endDeadline,
        )))
        advanceUntilIdle()
        assertIs<TaskFormSaveEvent.Saved>(viewModel.uiState.value.saveEvent)
        assertTrue(viewModel.uiState.value.pendingImages.isEmpty())
        assertEquals("After completion", repository.tasks.single().title)
        assertEquals(TaskStatus.TODO, repository.tasks.single().status)
        assertEquals(deadline + MILLIS_PER_DAY, repository.tasks.single().deadline)
        assertEquals(computeLocalMillis(2026, 5, 5, 11), repository.tasks.single().endDeadline)
    }

    @Test
    fun seriesCompletionWithFailedImageStaysCompleteAfterDateEditAndRetry() = runTest(dispatcher) {
        withRecords { db ->
            val start = computeLocalMillis(2026, 5, 4, 9)
            val task = testTask(
                id = "series-image", deadline = localToUtc(start),
                recurrenceType = RecurrenceType.DAILY, recurrenceInterval = 1,
            )
            db.receiveTask(task.toTaskRecord(), 1)
            val tasks = db.taskWriter()
            val opening = assertNotNull(tasks.getTaskById(task.id))
            val attachments = FakeAttachmentRepository()
            val files = FakeAttachmentFileStorage().apply {
                storePickedImageError = IllegalStateException("Image storage unavailable")
            }
            val model = taskFormViewModel(
                taskRepository = tasks, attachmentRepository = attachments, attachmentFileStorage = files,
            )
            try {
                val image = PickedImage("retry.jpg", ByteArray(16), id = "retry")
                val form = opening.toTaskFormData().copy(status = TaskStatus.DONE, pendingImages = listOf(image))
                model.onIntent(TaskFormIntent.OpenTask(task.id))
                model.onIntent(TaskFormIntent.AddPendingImage(image))
                model.onIntent(TaskFormIntent.SaveExistingTask(task.id, form))
                val choice = assertNotNull(model.uiState.first { !it.isSaving }.pendingFormCompletion)
                model.onIntent(TaskFormIntent.ConfirmCompletion(choice, FormCompletionScope.SERIES))

                val failed = model.uiState.first { !it.isSaving }
                val event = assertIs<TaskFormSaveEvent.ImagesFailed>(failed.saveEvent)
                assertEquals(TaskStatus.DONE, event.committedTask.status)
                assertEquals(RecurrenceType.NONE, event.committedTask.recurrenceType)
                assertEquals(listOf(image), failed.pendingImages)
                val credit = db.taskCompletionDao().getAllTaskCompletionsOnce().single()
                assertEquals(task.id, credit.taskId)
                assertEquals(task.deadline, credit.occurrenceAt)
                val draft = assertNotNull(failed.retainedFormDraft)
                assertEquals(RecurrenceType.DAILY, draft.recurrence)
                val explicit = assertNotNull(failed.imageRetry)
                    .updateAfterCommit(draft.copy(recurrence = RecurrenceType.WEEKLY))
                assertEquals(RecurrenceType.WEEKLY, explicit.recurrence)
                assertEquals(RecurrenceType.NONE, explicit.openingTask?.recurrenceType)

                assertTrue(model.onIntent(TaskFormIntent.ConsumeSaveEvent(event)))
                files.storePickedImageError = null
                model.onIntent(TaskFormIntent.SaveExistingTask(task.id, draft.copy(deadline = start + MILLIS_PER_DAY)))
                val retried = model.uiState.first { !it.isSaving }
                assertIs<TaskFormSaveEvent.Saved>(retried.saveEvent)
                val saved = assertNotNull(tasks.getTaskById(task.id))
                assertEquals(start + MILLIS_PER_DAY, saved.deadline)
                assertEquals(TaskStatus.DONE, saved.status)
                assertEquals(RecurrenceType.NONE, saved.recurrenceType)
                assertEquals(0, saved.recurrenceInterval)
                assertEquals(null, saved.recurrenceAnchorDay)
                assertEquals(listOf(credit), db.taskCompletionDao().getAllTaskCompletionsOnce())
                assertTrue(retried.pendingImages.isEmpty())
                assertEquals(task.id, attachments.inserted.single().ownerId)
            } finally {
                model.viewModelScope.coroutineContext.job.cancelAndJoin()
            }
        }
    }

    @Test
    fun disputedSaveRequestsTheMatchingReviewOnceAndKeepsTheDraft() = runTest(dispatcher) {
        val task = testTask(id = "disputed", title = "Earlier title")
        val repository = FakeTaskRepository(listOf(task))
        repository.mutationError = TaskReviewRequiredException(task.id)
        val model = taskFormViewModel(taskRepository = repository)
        val image = PickedImage("new.jpg", ByteArray(8), id = "pending")
        model.onIntent(TaskFormIntent.AddPendingImage(image))
        val draft = task.toTaskFormData().copy(title = "New title", pendingImages = listOf(image))
        model.onIntent(TaskFormIntent.SaveExistingTask(task.id, draft))
        advanceUntilIdle()

        val event = assertIs<TaskFormSaveEvent.ReviewRequired>(model.uiState.value.saveEvent)
        assertEquals(task.id, event.taskId)
        assertFalse(model.onIntent(TaskFormIntent.ConsumeSaveEvent(TaskFormSaveEvent.ReviewRequired(task.id))))
        assertTrue(model.onIntent(TaskFormIntent.ConsumeSaveEvent(event)))
        assertFalse(model.onIntent(TaskFormIntent.ConsumeSaveEvent(event)))
        assertEquals(draft, model.uiState.value.retainedFormDraft)
        assertEquals(listOf(image), model.uiState.value.pendingImages)
        assertFalse(model.uiState.value.isSaving)
        assertTrue(repository.updated.isEmpty())
    }

    @Test
    fun deletedEditorKeepsPendingImagesUntilConfirmedAndReportsRetentionOnlyOnce() = runTest(dispatcher) {
        for (experience in UiExperience.entries) {
            val original = testTask(id = "deleted", title = "Original")
            val draft = original.toTaskFormData().copy(title = "Proposed")
            val repository = object : TaskRepository by FakeTaskRepository(listOf(original)) {
                override suspend fun mutateFromEditor(
                    id: String,
                    form: TaskFormData?,
                    completion: ((Task, Task) -> TaskCompletion?)?,
                    transform: (Task) -> Task?,
                ): CommittedMutation<TaskMutationResult> = CommittedMutation(TaskMutationResult.DraftRetained)
            }
            val model = taskFormViewModel(taskRepository = repository)
            val image = PickedImage("new.jpg", ByteArray(8), id = "new")
            model.onIntent(TaskFormIntent.AddPendingImage(image))
            var submission: TaskFormData? = null
            val save = if (experience == UiExperience.CLASSIC) "Done" else "Save"
            ImageComposeScene(width = 480, height = 900) {
                OpenTasksTheme(uiExperience = experience) {
                    CreateTaskContent(
                        currentDate = LocalDate(2026, 12, 11),
                        editTask = original.copy(isDeleted = true),
                        retainedFormData = draft,
                        pendingImages = model.uiState.value.pendingImages,
                        onBack = {}, onSave = { submission = it },
                    )
                }
            }.use { scene ->
                scene.render().close()
                scene.clickLabel(save)
                scene.clickLabel("Cancel")
                assertEquals(null, submission)
                scene.clickLabel(save)
                scene.clickLabel("Save edit without new images")
            }
            val form = assertNotNull(submission)
            assertEquals(original, form.openingTask)
            assertEquals("Proposed", form.title)
            assertTrue(form.pendingImages.isEmpty())
            assertEquals(listOf(image), model.uiState.value.pendingImages)
            model.onIntent(TaskFormIntent.SaveExistingTask(original.id, form))
            advanceUntilIdle()
            assertTrue(model.uiState.value.pendingImages.isEmpty())
            assertEquals(null, model.uiState.value.retainedFormDraft)
            val retained = assertIs<TaskFormSaveEvent.DraftRetained>(model.uiState.value.saveEvent)
            assertTrue(model.onIntent(TaskFormIntent.ConsumeSaveEvent(retained)))
            assertFalse(model.onIntent(TaskFormIntent.ConsumeSaveEvent(retained)))
        }
    }

    @Test
    fun deletionDuringCompletionRetainsUnconfirmedImagesAndClosesTheChoice() = runTest(dispatcher) {
        val original = testTask(id = "series", deadline = 1_778_918_400_000L, recurrenceType = RecurrenceType.DAILY)
        val model = taskFormViewModel(taskRepository = FakeTaskRepository(listOf(original)))
        val image = PickedImage("pending.jpg", ByteArray(8), id = "pending")
        model.onIntent(TaskFormIntent.AddPendingImage(image))
        val form = original.toTaskFormData().copy(status = TaskStatus.DONE, pendingImages = listOf(image))
        model.onIntent(TaskFormIntent.SaveExistingTask(original.id, form))
        advanceUntilIdle()
        assertNotNull(model.uiState.value.pendingFormCompletion)
        assertEquals(null, model.uiState.value.saveEvent)
        val retained = TaskFormSaveEvent.DraftRetained()
        val finished = model.uiState.value.finish(retained)
        assertEquals(null, finished.pendingFormCompletion)
        assertEquals(null, finished.retainedFormDraft)
        assertEquals(listOf(image), finished.pendingImages)
        assertEquals(retained, finished.saveEvent)
    }

    @Test
    fun missingRecurringFormTaskRetainsTheSubmittedDraftForAResubmission() = runTest(dispatcher) {
        val viewModel = taskFormViewModel()
        val form = TaskFormData(
            title = "Still typed",
            content = "",
            deadline = 1_778_918_400_000L,
            recurrence = RecurrenceType.DAILY,
            status = TaskStatus.DONE,
        )

        viewModel.onIntent(TaskFormIntent.SaveExistingTask("missing", form))
        advanceUntilIdle()

        assertIs<TaskFormSaveEvent.Missing>(viewModel.uiState.value.saveEvent)
        assertEquals(form, viewModel.uiState.value.retainedFormDraft)
        assertEquals(null, viewModel.uiState.value.pendingFormCompletion)
        assertFalse(viewModel.uiState.value.isSaving)
    }

    @Test
    fun recurringFormCompletionReplaysAcrossCollectorRecreationAndSeriesConfirmationIsIdempotent() = runTest(dispatcher) {
        val deadline = 1_778_918_400_000L
        val task = testTask(id = "series-form", deadline = deadline, recurrenceType = RecurrenceType.DAILY)
            .copy(durationReminders = " -1,37 ", notifyBeforeValue = 4, notifyBeforeUnit = NotifyBeforeUnit.WEEKS)
        val repository = FakeTaskRepository(listOf(task))
        val viewModel = taskFormViewModel(taskRepository = repository)
        val form = TaskFormData(
            title = "Complete the series",
            content = "",
            deadline = deadline,
            recurrence = RecurrenceType.DAILY,
            status = TaskStatus.DONE,
            remindersEdited = false,
        )

        viewModel.onIntent(TaskFormIntent.SaveExistingTask(task.id, form))
        advanceUntilIdle()

        val expected = assertNotNull(viewModel.uiState.value.pendingFormCompletion)
        assertEquals(task.id, expected.taskId)
        assertEquals(form, expected.formData)
        assertEquals(deadline, expected.expectedOccurrence)
        viewModel.completionDialog.test {
            val dialog = assertNotNull(awaitItem())
            assertTrue(dialog.enabled)
            assertEquals(expected, dialog.choice)
            cancelAndIgnoreRemainingEvents()
        }
        viewModel.completionDialog.test {
            val dialog = assertNotNull(awaitItem())
            assertTrue(dialog.enabled)
            assertEquals(expected, dialog.choice)
            cancelAndIgnoreRemainingEvents()
        }

        viewModel.onIntent(TaskFormIntent.ConfirmCompletion(expected, FormCompletionScope.SERIES))
        viewModel.onIntent(TaskFormIntent.ConfirmCompletion(expected, FormCompletionScope.SERIES))
        advanceUntilIdle()

        assertEquals(null, viewModel.uiState.value.pendingFormCompletion)
        val committed = assertNotNull((viewModel.uiState.value.saveEvent as TaskFormSaveEvent.Saved).committedTask)
        assertEquals(repository.tasks.single(), committed)
        assertEquals(task.durationReminders, committed.durationReminders)
        assertEquals(task.notifyBeforeValue, committed.notifyBeforeValue)
        assertEquals(task.notifyBeforeUnit, committed.notifyBeforeUnit)
        assertEquals(TaskStatus.DONE, committed.status)
        assertEquals(1, repository.updated.size)
    }

    @Test
    fun staleRecurringFormCompletionClearsChoiceAndRetainsDraftWithOneResult() = runTest(dispatcher) {
        val deadline = 1_778_918_400_000L
        val task = testTask(id = "stale-form", deadline = deadline, recurrenceType = RecurrenceType.DAILY)
        val repository = FakeTaskRepository(listOf(task))
        val viewModel = taskFormViewModel(taskRepository = repository)
        val form = TaskFormData(
            title = "Keep this draft",
            content = "",
            deadline = deadline,
            recurrence = RecurrenceType.DAILY,
            status = TaskStatus.DONE,
        )

        viewModel.onIntent(TaskFormIntent.SaveExistingTask(task.id, form))
        advanceUntilIdle()
        repository.replaceTasks(listOf(task.copy(deadline = deadline + MILLIS_PER_DAY)))

        viewModel.onIntent(TaskFormIntent.ConfirmCompletion(assertNotNull(viewModel.uiState.value.pendingFormCompletion), FormCompletionScope.OCCURRENCE))
        advanceUntilIdle()

        assertEquals(null, viewModel.uiState.value.pendingFormCompletion)
        assertEquals(form, viewModel.uiState.value.retainedFormDraft)
        val event = viewModel.uiState.value.saveEvent
        assertTrue(event is TaskFormSaveEvent.StaleOccurrence)
        assertEquals(form, event.formData)
        viewModel.onIntent(TaskFormIntent.ConsumeSaveEvent(event))
        assertEquals(null, viewModel.uiState.value.saveEvent)
    }

    @Test
    fun countdownFormViewModelLoadsAndWritesCountdowns() = runTest(dispatcher) {
        val countdown = testCountdown(id = "countdown", title = "Launch")
        val repository = FakeCountdownRepository(listOf(countdown))
        val scheduler = ScheduleCountdownRemindersAction(NotificationScheduler(), repository)
        val viewModel = CountdownFormViewModel(
            addCountdownAction = AddCountdownAction(repository, scheduler),
            updateCountdownAction = UpdateCountdownAction(repository, scheduler),
            deleteCountdownAction = DeleteCountdownAction(repository, scheduler),
            observeCountdownByIdUseCase = ObserveCountdownByIdUseCase(repository),
            localDaySignal = LocalDaySignal(),
            ioDispatcher = dispatcher,
            projectionDispatcher = dispatcher,
        )

        viewModel.onIntent(CountdownFormIntent.Add(testCountdown(id = "new")))
        advanceUntilIdle()
        val added = assertIs<CountdownMutationEvent.Saved>(viewModel.mutation.value.event)
        assertFalse(viewModel.onIntent(CountdownFormIntent.Open(countdown.id)))
        assertTrue(viewModel.onIntent(CountdownFormIntent.Consume(added)))
        viewModel.onIntent(CountdownFormIntent.Open("countdown"))
        viewModel.state.map { (it.destination as? CountdownDestinationState.Ready)?.countdown }.test {
            assertEquals("Launch", awaitMatching { it?.id == "countdown" }?.title)
            cancelAndIgnoreRemainingEvents()
        }

        assertFalse(viewModel.onIntent(CountdownFormIntent.Update(countdown.copy(id = "wrong"))))
        assertTrue(viewModel.onIntent(CountdownFormIntent.Update(countdown.copy(title = "Updated"))))
        advanceUntilIdle()
        val updated = assertIs<CountdownMutationEvent.Saved>(viewModel.mutation.value.event)
        assertFalse(viewModel.onIntent(CountdownFormIntent.Consume(added)))
        assertTrue(viewModel.onIntent(CountdownFormIntent.Consume(updated)))
        viewModel.onIntent(CountdownFormIntent.Delete(countdown))
        advanceUntilIdle()

        assertEquals("new", repository.inserted.single().id)
        assertEquals("Updated", repository.updated.first().title)
        assertEquals(1, repository.updated.size)
        assertEquals("countdown", repository.deleted.single().id)
        assertTrue(repository.deleted.single().isDeleted)
    }

    @Test
    fun firebaseEditorKeepsOneOpeningGraphWhileCoveredUntilItsScopeEnds() = runTest(dispatcher) {
        val task = testTask(id = "retained", deadline = computeLocalMillis(2026, 3, 12, 9))
        val range = StoredTaskRange(localToUtc(requireNotNull(task.deadline)), null)
        val reads = MutableSharedFlow<TaskEditorSnapshot?>()
        var starts = 0
        val repository = object : TaskRepository by FakeTaskRepository() {
            override fun observeTaskForEditor(id: String) = flow<TaskEditorSnapshot?> {
                starts++
                emitAll(reads)
            }
        }
        val binding = CacheBinding("project", "project", "owner", 1, 7, CacheMode.FIREBASE)
        val session = AccountSessionState.Authenticated(
            account = AuthenticatedAccount("owner", "owner@example.com"),
            binding = binding,
            freshness = AccountSessionFreshness.ONLINE,
        )
        val gate = MutexAccountMutationGate()
        val boundary = AccountBoundaryExecutor(
            BoundaryAccountRepository(session, gate), AccountBoundaryGuard(WidgetFakeAccountStateStore(binding)), gate,
        )
        val model = taskFormViewModel(taskRepository = repository, accountBoundaryExecutor = boundary)
        model.onIntent(TaskFormIntent.OpenTask(task.id))
        runCurrent()
        assertEquals(0, starts)
        val editor = backgroundScope.launch { model.destinationState.collect() }
        runCurrent()
        reads.emit(TaskEditorSnapshot(task, range))
        runCurrent()
        val opening = TaskFormDestinationState.Ready(task, storedRange = range)
        assertEquals(opening, model.destinationState.value)
        editor.cancel()
        advanceTimeBy(6_000)
        runCurrent()
        assertEquals(1, reads.subscriptionCount.value)
        val revised = computeLocalMillis(2026, 3, 13, 9)
        reads.emit(TaskEditorSnapshot(task.copy(title = "Remote edit", deadline = revised), StoredTaskRange(localToUtc(revised), null)))
        reads.emit(null)
        runCurrent()
        backgroundScope.launch { model.destinationState.collect() }
        runCurrent()
        assertEquals(1, starts)
        assertEquals(opening.afterDeletion(), model.destinationState.value)
        model.viewModelScope.cancel()
        runCurrent()
        assertEquals(0, reads.subscriptionCount.value)
    }

    @Test
    fun pocketBaseDeletionRetainsTheOpenEditAsADraftOnlyForItsOriginalServer() = runTest(dispatcher) {
        withRecords { db ->
            val binding = CacheBinding("https://sync.example", "instance-a", "owner", 1, 7, CacheMode.POCKETBASE_V1)
            val owner = binding.syncOwner()
            RoomAccountStateStore(db).writeCacheBinding(binding)
            val task = testTask(title = "Original")
            db.receiveTask(task.toTaskRecord(), 1, owner = owner)
            val gate = MutexAccountMutationGate()
            val session = AccountSessionState.Authenticated(
                AuthenticatedAccount(binding.accountId), binding, AccountSessionFreshness.ONLINE,
            )
            val account = BoundaryAccountRepository(session, gate)
            val store = WidgetFakeAccountStateStore(binding)
            val executor = AccountBoundaryExecutor(account, AccountBoundaryGuard(store), gate)
            val model = taskFormViewModel(taskRepository = db.taskWriter(gate), accountBoundaryExecutor = executor)
            try {
                model.onIntent(TaskFormIntent.OpenTask(task.id))
                val opening = model.destinationState.first { it !is TaskFormDestinationState.Loading }
                assertTrue(opening is TaskFormDestinationState.Ready)
                val form = opening.task.toTaskFormData().copy(title = "Local draft", openingTask = opening.task)
                db.receiveTask(task.copy(isDeleted = true).toTaskRecord(), 2, owner = owner)
                assertEquals(opening.afterDeletion(), model.destinationState.first { it != opening })
                model.onIntent(TaskFormIntent.SaveExistingTask(task.id, form))
                val saved = model.saveEvent.filterNotNull().first()
                assertIs<TaskFormSaveEvent.DraftRetained>(saved)
                assertTrue(model.onIntent(TaskFormIntent.ConsumeSaveEvent(saved)))
                val draft = db.syncStateDao().conflicts(owner, task.id).single().review()
                assertTrue(draft.conflict.deleted)
                assertEquals("Local draft", draft.conflict.mine.title)
                assertEquals(null, db.taskDao().getTaskById(task.id))
                assertEquals(0, db.syncStateDao().reviewCount(recordOwner))

                val replacement = binding.copy(serverInstanceId = "instance-b")
                account.publishState(session.copy(binding = replacement))
                store.setBinding(replacement)
                model.onIntent(TaskFormIntent.AddCategory("Stale"))
                runCurrent()
                assertEquals(CategoryCreationState.FAILED, model.categoryCreationState.value)
                model.onIntent(TaskFormIntent.RemoveTaskImage(testAttachment()))
                runCurrent()
                assertEquals(TaskMutationFailureReason.BOUNDARY_CHANGED, model.taskMutationFailureEvent.value?.reason)
                model.onIntent(TaskFormIntent.SaveExistingTask(task.id, form.copy(title = "Stale callback")))
                val rejected = model.saveEvent.filterNotNull().first()
                assertTrue(rejected is TaskFormSaveEvent.Error && rejected.error is AccountBoundaryRejectedException)
                assertEquals(draft, db.syncStateDao().conflicts(owner, task.id).single().review())
                assertEquals(0, db.syncStateDao().reviewCount(replacement.syncOwner()))
            } finally {
                model.viewModelScope.coroutineContext.job.cancelAndJoin()
            }
        }
    }

    @Test
    fun taskReadRetriesCurrentIdAndKeepsTheEditorUntilSuccessfulNull() = runTest(dispatcher) {
        val task = testTask(id = "first", deadline = computeLocalMillis(2026, 3, 12, 9))
        val range = StoredTaskRange(localToUtc(requireNotNull(task.deadline)), null)
        val ready = TaskFormDestinationState.Ready(task, storedRange = range)
        val reads = MutableSharedFlow<Result<Task?>>()
        val nextReads = MutableSharedFlow<Result<Task?>>()
        val repository = object : TaskRepository by FakeTaskRepository() {
            override fun observeTaskForEditor(id: String) =
                (if (id == task.id) reads else nextReads).map { result ->
                    result.getOrThrow()?.let { TaskEditorSnapshot(it, range) }
                }
        }
        val model = taskFormViewModel(taskRepository = repository)
        backgroundScope.launch { model.destinationState.collect() }
        model.onIntent(TaskFormIntent.OpenTask(task.id))
        runCurrent()
        reads.emit(Result.failure(IllegalStateException("first read")))
        runCurrent()
        assertEquals(TaskFormDestinationState.ReadError, model.destinationState.value)
        model.onIntent(TaskFormIntent.RetryLoad)
        runCurrent()
        reads.emit(Result.success(task))
        runCurrent()
        assertEquals(ready, model.destinationState.value)
        reads.emit(Result.failure(IllegalStateException("refresh")))
        runCurrent()
        assertEquals(ready.copy(readFailed = true), model.destinationState.value)
        model.onIntent(TaskFormIntent.RetryLoad)
        runCurrent()
        assertEquals(ready, model.destinationState.value)
        reads.emit(Result.success(null))
        runCurrent()
        assertEquals(TaskFormDestinationState.Missing, model.destinationState.value)

        model.onIntent(TaskFormIntent.OpenTask("next"))
        runCurrent()
        assertEquals(0, reads.subscriptionCount.value)
        reads.emit(Result.success(task))
        assertEquals(TaskFormDestinationState.Loading, model.destinationState.value)
        nextReads.emit(Result.failure(CancellationException("cancelled read")))
        runCurrent()
        assertEquals(TaskFormDestinationState.Loading, model.destinationState.value)
        assertEquals(0, nextReads.subscriptionCount.value)
        model.onIntent(TaskFormIntent.OpenTask(task.id))
        runCurrent()
        reads.emit(Result.success(task))
        runCurrent()
        assertEquals(ready, model.destinationState.value)
    }

    @Test
    fun countdownReadRetryRetainsReadyUntilSuccessfulMissingAndCancelsOldId() = runTest(dispatcher) {
        val countdown = testCountdown(id = "countdown", title = "Loaded")
        val reads = MutableSharedFlow<Result<Countdown?>>()
        val nextReads = MutableSharedFlow<Result<Countdown?>>()
        val cancelledIds = mutableListOf<String>()
        val backing = FakeCountdownRepository(listOf(countdown))
        val repository = object : CountdownRepository by backing {
            override fun observeCountdownById(id: String): Flow<Countdown?> = flow {
                try {
                    emitAll((if (id == countdown.id) reads else nextReads).map { it.getOrThrow() })
                } finally {
                    cancelledIds.add(id)
                }
            }
        }
        val scheduler = ScheduleCountdownRemindersAction(NotificationScheduler(), repository)
        val viewModel = CountdownFormViewModel(
            addCountdownAction = AddCountdownAction(repository, scheduler),
            updateCountdownAction = UpdateCountdownAction(repository, scheduler),
            deleteCountdownAction = DeleteCountdownAction(repository, scheduler),
            observeCountdownByIdUseCase = ObserveCountdownByIdUseCase(repository),
            localDaySignal = LocalDaySignal(),
            ioDispatcher = dispatcher,
            projectionDispatcher = dispatcher,
        )
        viewModel.onIntent(CountdownFormIntent.Open(countdown.id))
        viewModel.state.map { it.destination }.test {
            assertEquals(CountdownDestinationState.Loading, awaitItem())
            runCurrent()
            assertEquals(CountdownLoadState.LOADING, viewModel.state.value.loadState)
            reads.emit(Result.success(countdown))
            val ready = awaitMatching { it is CountdownDestinationState.Ready }
            assertEquals(countdown, (ready as CountdownDestinationState.Ready).countdown)
            assertEquals(CountdownLoadState.READY, viewModel.state.value.loadState)

            reads.emit(Result.failure(IllegalStateException("read failed")))
            runCurrent()
            assertEquals(CountdownLoadState.ERROR, viewModel.state.value.loadState)
            assertEquals(ready, viewModel.state.value.destination)
            assertFalse(viewModel.mutation.value.isSaving)
            assertEquals(null, viewModel.mutation.value.event)

            viewModel.onIntent(CountdownFormIntent.Retry)
            runCurrent()
            assertEquals(CountdownLoadState.LOADING, viewModel.state.value.loadState)
            assertEquals(ready, viewModel.state.value.destination)
            reads.emit(Result.success(countdown.copy(title = "Reloaded")))
            assertEquals("Reloaded", (awaitMatching {
                it is CountdownDestinationState.Ready && it.countdown.title == "Reloaded"
            } as CountdownDestinationState.Ready).countdown.title)
            assertEquals(CountdownLoadState.READY, viewModel.state.value.loadState)

            reads.emit(Result.success(null))
            assertEquals(CountdownDestinationState.Missing, awaitMatching { it == CountdownDestinationState.Missing })
            assertEquals(CountdownLoadState.READY, viewModel.state.value.loadState)
            reads.emit(Result.failure(IllegalStateException("read failed after missing")))
            runCurrent()
            assertEquals(CountdownDestinationState.Missing, viewModel.state.value.destination)
            assertEquals(CountdownLoadState.ERROR, viewModel.state.value.loadState)

            viewModel.onIntent(CountdownFormIntent.Retry)
            runCurrent()
            assertEquals(CountdownLoadState.LOADING, viewModel.state.value.loadState)
            reads.emit(Result.success(countdown))
            assertEquals(countdown, (awaitMatching {
                it is CountdownDestinationState.Ready
            } as CountdownDestinationState.Ready).countdown)
            assertEquals(CountdownLoadState.READY, viewModel.state.value.loadState)

            cancelledIds.clear()
            viewModel.onIntent(CountdownFormIntent.Open("next"))
            assertEquals(CountdownDestinationState.Loading, awaitMatching { it == CountdownDestinationState.Loading })
            assertTrue(countdown.id in cancelledIds)
            runCurrent()
            nextReads.emit(Result.success(null))
            assertEquals(CountdownDestinationState.Missing, awaitMatching { it == CountdownDestinationState.Missing })
            assertEquals(CountdownLoadState.READY, viewModel.state.value.loadState)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun countdownInitialReadErrorStaysUnresolvedAndCancellationIsNotReadFailure() = runTest(dispatcher) {
        val reads = MutableSharedFlow<Result<Countdown?>>()
        val backing = FakeCountdownRepository()
        val repository = object : CountdownRepository by backing {
            override fun observeCountdownById(id: String): Flow<Countdown?> = reads.map { it.getOrThrow() }
        }
        val scheduler = ScheduleCountdownRemindersAction(NotificationScheduler(), repository)
        val viewModel = CountdownFormViewModel(
            addCountdownAction = AddCountdownAction(repository, scheduler),
            updateCountdownAction = UpdateCountdownAction(repository, scheduler),
            deleteCountdownAction = DeleteCountdownAction(repository, scheduler),
            observeCountdownByIdUseCase = ObserveCountdownByIdUseCase(repository),
            localDaySignal = LocalDaySignal(),
            ioDispatcher = dispatcher,
            projectionDispatcher = dispatcher,
        )
        viewModel.onIntent(CountdownFormIntent.Open("unresolved"))
        viewModel.state.map { it.destination }.test {
            assertEquals(CountdownDestinationState.Loading, awaitItem())
            runCurrent()
            reads.emit(Result.failure(IllegalStateException("initial read failed")))
            runCurrent()
            assertEquals(CountdownLoadState.ERROR, viewModel.state.value.loadState)
            assertEquals(CountdownDestinationState.Loading, viewModel.state.value.destination)
            viewModel.onIntent(CountdownFormIntent.Retry)
            runCurrent()
            reads.emit(Result.failure(CancellationException("read cancelled")))
            runCurrent()
            assertEquals(CountdownLoadState.LOADING, viewModel.state.value.loadState)
            assertEquals(CountdownDestinationState.Loading, viewModel.state.value.destination)
            assertEquals(null, viewModel.mutation.value.event)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun countdownFormPublishesCommittedWarningOnceAndRejectsDuplicateDispatch() = runTest(dispatcher) {
        val repository = FakeCountdownRepository()
        val warning = IllegalStateException("sync warning")
        repository.insertPostCommitWarning = warning
        val scheduler = ScheduleCountdownRemindersAction(NotificationScheduler(), repository)
        val viewModel = CountdownFormViewModel(
            addCountdownAction = AddCountdownAction(repository, scheduler),
            updateCountdownAction = UpdateCountdownAction(repository, scheduler),
            deleteCountdownAction = DeleteCountdownAction(repository, scheduler),
            observeCountdownByIdUseCase = ObserveCountdownByIdUseCase(repository),
            localDaySignal = LocalDaySignal(),
            ioDispatcher = dispatcher,
            projectionDispatcher = dispatcher,
        )

        viewModel.onIntent(CountdownFormIntent.Add(testCountdown(id = "countdown")))
        viewModel.onIntent(CountdownFormIntent.Add(testCountdown(id = "duplicate")))
        advanceUntilIdle()

        assertEquals(1, repository.inserted.size)
        val event = viewModel.mutation.value.event as CountdownMutationEvent.Saved
        assertEquals(warning, event.postCommitWarning?.cause)
        assertTrue(viewModel.onIntent(CountdownFormIntent.Consume(event)))
        assertFalse(viewModel.onIntent(CountdownFormIntent.Consume(event)))
    }

    @Test
    fun countdownFormFailureEmitsFailedKeepsRouteStateAndCanRetry() = runTest(dispatcher) {
        val countdown = testCountdown(id = "countdown", title = "Launch")
        val repository = FakeCountdownRepository(listOf(countdown))
        val scheduler = ScheduleCountdownRemindersAction(NotificationScheduler(), repository)
        val viewModel = CountdownFormViewModel(
            addCountdownAction = AddCountdownAction(repository, scheduler),
            updateCountdownAction = UpdateCountdownAction(repository, scheduler),
            deleteCountdownAction = DeleteCountdownAction(repository, scheduler),
            observeCountdownByIdUseCase = ObserveCountdownByIdUseCase(repository),
            localDaySignal = LocalDaySignal(),
            ioDispatcher = dispatcher,
            projectionDispatcher = dispatcher,
        )
        viewModel.onIntent(CountdownFormIntent.Open(countdown.id))
        viewModel.state.first { it.loadState == CountdownLoadState.READY }
        val error = IllegalStateException("update failed")
        repository.updateError = error

        viewModel.onIntent(CountdownFormIntent.Update(countdown.copy(title = "Changed")))
        advanceUntilIdle()

        val failed = viewModel.mutation.value.event
        assertTrue(failed is CountdownMutationEvent.Failed)
        assertEquals(error, failed.error)
        assertFalse(viewModel.mutation.value.isSaving)
        assertTrue(viewModel.onIntent(CountdownFormIntent.Consume(failed)))
        assertEquals(emptyList(), repository.updated)

        repository.updateError = null
        viewModel.onIntent(CountdownFormIntent.Update(countdown.copy(title = "Retried")))
        advanceUntilIdle()

        val saved = viewModel.mutation.value.event
        assertTrue(saved is CountdownMutationEvent.Saved)
        assertEquals("Retried", saved.countdown.title)
        assertFalse(viewModel.mutation.value.isSaving)
    }

    @Test
    fun countdownFormCancellationRethrowsWithoutFailedEventAndAllowsRetry() = runTest(dispatcher) {
        val countdown = testCountdown(id = "countdown", title = "Launch")
        val repository = FakeCountdownRepository(listOf(countdown))
        val scheduler = ScheduleCountdownRemindersAction(NotificationScheduler(), repository)
        val viewModel = CountdownFormViewModel(
            addCountdownAction = AddCountdownAction(repository, scheduler),
            updateCountdownAction = UpdateCountdownAction(repository, scheduler),
            deleteCountdownAction = DeleteCountdownAction(repository, scheduler),
            observeCountdownByIdUseCase = ObserveCountdownByIdUseCase(repository),
            localDaySignal = LocalDaySignal(),
            ioDispatcher = dispatcher,
            projectionDispatcher = dispatcher,
        )
        viewModel.onIntent(CountdownFormIntent.Open(countdown.id))
        viewModel.state.first { it.loadState == CountdownLoadState.READY }
        val cancellation = CancellationException("cancelled")
        repository.updateError = cancellation

        viewModel.onIntent(CountdownFormIntent.Update(countdown.copy(title = "Cancelled")))
        advanceUntilIdle()

        assertFalse(viewModel.mutation.value.isSaving)
        assertEquals(null, viewModel.mutation.value.event)

        repository.updateError = null
        viewModel.onIntent(CountdownFormIntent.Update(countdown.copy(title = "Retried")))
        advanceUntilIdle()

        val saved = viewModel.mutation.value.event
        assertTrue(saved is CountdownMutationEvent.Saved)
        assertEquals("Retried", saved.countdown.title)
        assertFalse(viewModel.mutation.value.isSaving)
    }

    @Test
    fun countdownFormDeletePublishesCommittedWarningOnce() = runTest(dispatcher) {
        val countdown = testCountdown(id = "countdown", title = "Launch")
        val repository = FakeCountdownRepository(listOf(countdown))
        val warning = IllegalStateException("sync warning")
        repository.deletePostCommitWarning = warning
        val scheduler = ScheduleCountdownRemindersAction(NotificationScheduler(), repository)
        val viewModel = CountdownFormViewModel(
            addCountdownAction = AddCountdownAction(repository, scheduler),
            updateCountdownAction = UpdateCountdownAction(repository, scheduler),
            deleteCountdownAction = DeleteCountdownAction(repository, scheduler),
            observeCountdownByIdUseCase = ObserveCountdownByIdUseCase(repository),
            localDaySignal = LocalDaySignal(),
            ioDispatcher = dispatcher,
            projectionDispatcher = dispatcher,
        )

        viewModel.onIntent(CountdownFormIntent.Open(countdown.id))
        viewModel.state.first { it.loadState == CountdownLoadState.READY }
        viewModel.onIntent(CountdownFormIntent.Delete(countdown))
        advanceUntilIdle()

        val event = viewModel.mutation.value.event
        assertTrue(event is CountdownMutationEvent.Deleted)
        assertEquals(warning, event.postCommitWarning?.cause)
        assertTrue(viewModel.onIntent(CountdownFormIntent.Consume(event)))
        assertFalse(viewModel.onIntent(CountdownFormIntent.Consume(event)))
        assertTrue(repository.deleted.single().isDeleted)
        assertFalse(viewModel.mutation.value.isSaving)
    }

    @Test
    fun countdownFormDeleteFailureKeepsSourceStateAndCanRetry() = runTest(dispatcher) {
        val countdown = testCountdown(id = "countdown", title = "Launch")
        val repository = FakeCountdownRepository(listOf(countdown))
        val scheduler = ScheduleCountdownRemindersAction(NotificationScheduler(), repository)
        val viewModel = CountdownFormViewModel(
            addCountdownAction = AddCountdownAction(repository, scheduler),
            updateCountdownAction = UpdateCountdownAction(repository, scheduler),
            deleteCountdownAction = DeleteCountdownAction(repository, scheduler),
            observeCountdownByIdUseCase = ObserveCountdownByIdUseCase(repository),
            localDaySignal = LocalDaySignal(checkInterval = Duration.INFINITE),
            ioDispatcher = dispatcher,
            projectionDispatcher = dispatcher,
        )
        viewModel.onIntent(CountdownFormIntent.Open(countdown.id))
        viewModel.state.map { (it.destination as? CountdownDestinationState.Ready)?.countdown }.test {
            assertEquals(countdown.id, awaitMatching { it?.id == countdown.id }?.id)
            val error = IllegalStateException("delete failed")
            repository.deleteError = error

            viewModel.onIntent(CountdownFormIntent.Delete(countdown))
            advanceUntilIdle()

            val failed = viewModel.mutation.value.event
            assertTrue(failed is CountdownMutationEvent.Failed)
            assertEquals(error, failed.error)
            assertFalse(viewModel.mutation.value.isSaving)
            assertEquals(countdown.id, (viewModel.state.value.destination as? CountdownDestinationState.Ready)?.countdown?.id)
            assertTrue(repository.deleted.isEmpty())
            assertTrue(viewModel.onIntent(CountdownFormIntent.Consume(failed)))
            cancelAndIgnoreRemainingEvents()

            repository.deleteError = null
            viewModel.onIntent(CountdownFormIntent.Delete(countdown))
            advanceUntilIdle()
        }

        val deleted = viewModel.mutation.value.event
        assertTrue(deleted is CountdownMutationEvent.Deleted)
        assertTrue(repository.deleted.single().isDeleted)
        assertFalse(viewModel.mutation.value.isSaving)
    }

    private suspend fun <T> app.cash.turbine.ReceiveTurbine<T>.awaitMatching(predicate: (T) -> Boolean): T {
        repeat(20) {
            val item = awaitItem()
            if (predicate(item)) return item
        }
        error("No matching item emitted")
    }

    private fun taskFormViewModel(
        taskRepository: TaskRepository = FakeTaskRepository(),
        categoryRepository: CategoryRepository = FakeCategoryRepository(),
        attachmentRepository: AttachmentRepository = FakeAttachmentRepository(),
        attachmentFileStorage: AttachmentFileStorage = FakeAttachmentFileStorage(),
        pendingTaskImageHandoff: PendingTaskImageHandoff = PendingTaskImageHandoff(),
        accountBoundaryExecutor: AccountBoundaryExecutor? = null,
    ): TaskFormViewModel {
        val scheduler = ScheduleTaskRemindersAction(NotificationScheduler(), taskRepository)
        return TaskFormViewModel(
            observeTaskByIdUseCase = ObserveTaskByIdUseCase(taskRepository),
            observeAllCategories = ObserveAllCategoriesUseCase(categoryRepository),
            addTaskAction = AddTaskAction(taskRepository, scheduler),
            updateTaskAction = UpdateTaskAction(taskRepository, scheduler),
            deleteTaskAction = DeleteTaskAction(taskRepository, attachmentFileStorage, scheduler, mutationGate = MutexAccountMutationGate()),
            observeTaskImagesUseCase = ObserveTaskImagesUseCase(attachmentRepository),
            addTaskImageAction = AddTaskImageAction(attachmentRepository, attachmentFileStorage, MutexAccountMutationGate()),
            removeTaskImageAction = RemoveTaskImageAction(attachmentRepository, attachmentFileStorage, MutexAccountMutationGate()),
            addCategoryAction = AddCategoryAction(categoryRepository),
            pendingTaskImageHandoff = pendingTaskImageHandoff,
            ioDispatcher = dispatcher,
            accountBoundaryExecutor = accountBoundaryExecutor,
            setTaskShortlistedAction = SetTaskShortlistedAction(taskRepository),
        )
    }
}
