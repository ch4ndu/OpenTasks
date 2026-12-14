package com.udnahc.opentasks.data.auth

import com.udnahc.opentasks.viewmodel.QuickAddTaskIntent
import com.udnahc.opentasks.quickAddCategoryFallback
import com.udnahc.opentasks.data.model.AppConstants
import com.udnahc.opentasks.viewmodel.QuickAddCategoryLookup
import opentasks.composeapp.generated.resources.Res
import opentasks.composeapp.generated.resources.inbox
import opentasks.composeapp.generated.resources.loading
import opentasks.composeapp.generated.resources.task_list_unavailable
import kotlinx.coroutines.flow.flow
import com.udnahc.opentasks.testutil.testCategory
import app.cash.turbine.test
import com.udnahc.opentasks.data.repository.CategoryRepository
import com.udnahc.opentasks.testutil.FakeCategoryRepository
import com.udnahc.opentasks.domain.usecase.category.ObserveAllCategoriesUseCase
import com.udnahc.opentasks.data.extensions.localMillisToLocalDateTime
import com.udnahc.opentasks.data.model.TaskPriority
import com.udnahc.opentasks.data.model.NotifyBeforeUnit
import com.udnahc.opentasks.data.notification.NotificationScheduler
import com.udnahc.opentasks.data.repository.PostCommitWarningPhase
import com.udnahc.opentasks.domain.action.task.AddTaskAction
import com.udnahc.opentasks.domain.action.task.ScheduleTaskRemindersAction
import com.udnahc.opentasks.domain.usecase.task.ParseQuickTaskInputUseCase
import com.udnahc.opentasks.domain.usecase.task.QuickTaskCreationContext
import com.udnahc.opentasks.testutil.FakeTaskRepository
import com.udnahc.opentasks.viewmodel.QuickAddTaskSaveEvent
import com.udnahc.opentasks.viewmodel.QuickAddTaskViewModel
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.setMain
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime

@OptIn(ExperimentalCoroutinesApi::class)
class QuickAddTaskViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun savesThroughAddTaskActionWithContextAndParsedFieldPrecedence() = runTest(dispatcher) {
        val fixture = fixture(
            context = QuickTaskCreationContext(
                categoryId = "work",
                priority = TaskPriority.HIGH,
                fallbackDate = LocalDate(2030, 6, 10),
            ),
        )
        fixture.viewModel.onIntent(QuickAddTaskIntent.InputChanged("Submit report tomorrow at 3pm weekly"))

        fixture.viewModel.onIntent(QuickAddTaskIntent.Save)
        advanceUntilIdle()

        val task = fixture.taskRepository.inserted.single()
        assertEquals("Submit report", task.title)
        assertEquals("", task.content)
        assertEquals("", task.subtasks)
        assertEquals("work", task.categoryId)
        assertEquals(TaskPriority.HIGH, task.priority)
        assertEquals(LocalDateTime(2028, 2, 28, 15, 0), localMillisToLocalDateTime(task.deadline ?: 0L))
        assertFalse(task.isAllDay)
        assertEquals("WEEKLY", task.recurrenceType.name)
        assertEquals(0, task.recurrenceInterval)
        assertEquals(0, task.notifyBeforeValue)
        assertEquals(NotifyBeforeUnit.NONE, task.notifyBeforeUnit)
        assertEquals("", task.dateReminders)
        assertEquals("", task.durationReminders)
        assertFalse(task.isUrgent)
        assertFalse(task.isImportant)
        val event = assertIs<QuickAddTaskSaveEvent.Saved>(fixture.viewModel.uiState.value.saveEvent)
        assertTrue(fixture.viewModel.onIntent(QuickAddTaskIntent.ConsumeSaveEvent(event)))
        assertFalse(fixture.viewModel.onIntent(QuickAddTaskIntent.ConsumeSaveEvent(event)))
    }

    @Test
    fun chipDismissalKeepsPhraseLiteralAndEditingMakesChangedPhraseEligibleAgain() = runTest(dispatcher) {
        val fixture = fixture()
        fixture.viewModel.onIntent(QuickAddTaskIntent.InputChanged("Plan tomorrow"))
        val token = fixture.viewModel.uiState.value.activeTokens.single()

        fixture.viewModel.onIntent(QuickAddTaskIntent.DismissToken(token.signature))

        assertEquals("Plan tomorrow", fixture.viewModel.uiState.value.parseResult.cleanedTitle)
        assertTrue(fixture.viewModel.uiState.value.activeTokens.isEmpty())

        fixture.viewModel.onIntent(QuickAddTaskIntent.InputChanged("Plan Monday"))
        assertEquals("Plan", fixture.viewModel.uiState.value.parseResult.cleanedTitle)
        assertEquals(1, fixture.viewModel.uiState.value.activeTokens.size)
    }

    @Test
    fun rapidButtonAndImeSubmissionsCreateOnlyOneTask() = runTest(dispatcher) {
        val fixture = fixture()
        fixture.viewModel.onIntent(QuickAddTaskIntent.InputChanged("One task"))

        fixture.viewModel.onIntent(QuickAddTaskIntent.Save)
        fixture.viewModel.onIntent(QuickAddTaskIntent.Save)
        advanceUntilIdle()
        fixture.viewModel.onIntent(QuickAddTaskIntent.Save)
        advanceUntilIdle()

        assertEquals(1, fixture.taskRepository.inserted.size)
        assertTrue(fixture.viewModel.uiState.value.isSaved)
        assertFalse(fixture.viewModel.uiState.value.canSave)
    }

    @Test
    fun transferReturnsParsedSeedOnceAndPreventsDuplicateCreation() = runTest(dispatcher) {
        val fixture = fixture()
        val model = fixture.viewModel
        model.onIntent(QuickAddTaskIntent.InputChanged("Plan tomorrow"))
        val deadline = requireNotNull(model.uiState.value.parseResult.deadline)
        val seed = requireNotNull(model.onIntent(QuickAddTaskIntent.OpenFullEditor))
        assertEquals("Plan", seed.title)
        assertEquals(deadline, seed.deadline)
        assertNull(model.onIntent(QuickAddTaskIntent.OpenFullEditor))
        model.onIntent(QuickAddTaskIntent.Save)
        advanceUntilIdle()
        assertTrue(fixture.taskRepository.inserted.isEmpty())
    }

    @Test
    fun tokenDismissalCannotResetPendingOrCompletedSave() = runTest(dispatcher) {
        val fixture = fixture()
        val release = CompletableDeferred<Unit>()
        val gateHolder = launch { fixture.gate.withExclusive { release.await() } }
        runCurrent()
        fixture.viewModel.onIntent(QuickAddTaskIntent.InputChanged("Plan tomorrow"))
        val token = fixture.viewModel.uiState.value.activeTokens.single()

        fixture.viewModel.onIntent(QuickAddTaskIntent.Save)
        runCurrent()
        val pending = fixture.viewModel.uiState.value
        assertTrue(pending.isSaving)
        assertTrue(fixture.taskRepository.inserted.isEmpty())

        fixture.viewModel.onIntent(QuickAddTaskIntent.DismissToken(token.signature))
        fixture.viewModel.onIntent(QuickAddTaskIntent.Save)
        runCurrent()
        assertEquals(pending, fixture.viewModel.uiState.value)

        release.complete(Unit)
        gateHolder.join()
        advanceUntilIdle()
        val saved = fixture.viewModel.uiState.value
        fixture.viewModel.onIntent(QuickAddTaskIntent.DismissToken(token.signature))
        fixture.viewModel.onIntent(QuickAddTaskIntent.Save)
        advanceUntilIdle()

        assertEquals(saved, fixture.viewModel.uiState.value)
        assertEquals("Plan", fixture.taskRepository.inserted.single().title)
        assertTrue(saved.isSaved)
    }

    @Test
    fun committedAddWarningIsCarriedByTheOneShotSavedEvent() = runTest(dispatcher) {
        val fixture = fixture()
        val warning = IllegalStateException("sync warning")
        fixture.taskRepository.insertPostCommitWarning = warning
        fixture.viewModel.onIntent(QuickAddTaskIntent.InputChanged("Saved task"))

        fixture.viewModel.onIntent(QuickAddTaskIntent.Save)
        advanceUntilIdle()

        val event = assertIs<QuickAddTaskSaveEvent.Saved>(fixture.viewModel.uiState.value.saveEvent)
        assertEquals(warning, event.postCommitWarning?.cause)
        assertEquals(PostCommitWarningPhase.SYNC, event.postCommitWarning?.phase)
    }

    @Test
    fun failureRetainsDraftAndCanRetryWithoutPublishingSuccess() = runTest(dispatcher) {
        val fixture = fixture()
        fixture.taskRepository.insertError = IllegalStateException("write failed")
        fixture.viewModel.onIntent(QuickAddTaskIntent.InputChanged("Keep this tomorrow"))

        fixture.viewModel.onIntent(QuickAddTaskIntent.Save)
        advanceUntilIdle()

        assertEquals("Keep this tomorrow", fixture.viewModel.uiState.value.input)
        assertTrue(fixture.viewModel.uiState.value.saveFailed)
        assertNull(fixture.viewModel.uiState.value.saveEvent)
        assertTrue(fixture.taskRepository.inserted.isEmpty())

        val failure = requireNotNull(fixture.viewModel.uiState.value.failure)
        fixture.viewModel.onIntent(QuickAddTaskIntent.ErrorShown(failure))
        fixture.viewModel.onIntent(QuickAddTaskIntent.Save)
        advanceUntilIdle()
        val replacement = requireNotNull(fixture.viewModel.uiState.value.failure)
        fixture.viewModel.onIntent(QuickAddTaskIntent.ErrorShown(failure))
        assertTrue(replacement === fixture.viewModel.uiState.value.failure)
        fixture.viewModel.onIntent(QuickAddTaskIntent.ErrorShown(replacement))
        fixture.taskRepository.insertError = null
        fixture.viewModel.onIntent(QuickAddTaskIntent.Save)
        advanceUntilIdle()
        assertEquals(1, fixture.taskRepository.inserted.size)
    }

    @Test
    fun cancellationDoesNotBecomeAnErrorOrSuccess() = runTest(dispatcher) {
        val fixture = fixture()
        fixture.viewModel.onIntent(QuickAddTaskIntent.InputChanged("Canceled task"))
        fixture.taskRepository.insertError = CancellationException("canceled")

        fixture.viewModel.onIntent(QuickAddTaskIntent.Save)
        advanceUntilIdle()

        assertFalse(fixture.viewModel.uiState.value.saveFailed)
        assertFalse(fixture.viewModel.uiState.value.isSaving)
        assertNull(fixture.viewModel.uiState.value.saveEvent)
        assertTrue(fixture.taskRepository.inserted.isEmpty())
    }

    @Test
    fun staleOpeningBoundaryRejectsBeforePersistence() = runTest(dispatcher) {
        val fixture = fixture()
        fixture.viewModel.onIntent(QuickAddTaskIntent.InputChanged("Do not save"))
        val replacement = fixture.binding.copy(boundaryEpoch = fixture.binding.boundaryEpoch + 1)
        fixture.accountRepository.publishState(AccountSessionState.LocalOnly(replacement))
        fixture.stateStore.setBinding(replacement)

        fixture.viewModel.onIntent(QuickAddTaskIntent.Save)
        advanceUntilIdle()

        assertTrue(fixture.viewModel.uiState.value.saveFailed)
        assertNull(fixture.viewModel.uiState.value.saveEvent)
        assertTrue(fixture.taskRepository.inserted.isEmpty())
    }

    @Test
    fun categoryLookupDistinguishesLoadingRemovalAndReadFailure() = runTest(dispatcher) {
        val found = CompletableDeferred<Unit>()
        val removed = CompletableDeferred<Unit>()
        val failed = CompletableDeferred<Unit>()
        val categories = object : CategoryRepository by FakeCategoryRepository() {
            override fun getAllCategories() = flow {
                found.await()
                emit(listOf(testCategory(id = "other", name = "Other"), testCategory(id = "work", name = "Work")))
                removed.await()
                emit(emptyList())
                failed.await()
                error("category read failed")
            }
        }
        val viewModel = fixture(categories, QuickTaskCreationContext(categoryId = "work")).viewModel
        viewModel.categoryLookup.test {
            val loading = awaitItem()
            assertEquals(QuickAddCategoryLookup.Loading, loading)
            assertEquals(Res.string.loading, quickAddCategoryFallback(loading, "work"))
            assertEquals(Res.string.inbox, quickAddCategoryFallback(loading, AppConstants.DEFAULT_INBOX_ID))

            found.complete(Unit)
            assertEquals(QuickAddCategoryLookup.Ready("Work"), awaitItem())
            removed.complete(Unit)
            val missing = awaitItem()
            assertEquals(QuickAddCategoryLookup.Ready(null), missing)
            assertEquals(Res.string.task_list_unavailable, quickAddCategoryFallback(missing, "work"))
            assertEquals(Res.string.inbox, quickAddCategoryFallback(missing, AppConstants.DEFAULT_INBOX_ID))

            failed.complete(Unit)
            val failure = awaitItem()
            assertEquals(QuickAddCategoryLookup.Failed, failure)
            assertEquals(Res.string.task_list_unavailable, quickAddCategoryFallback(failure, "work"))
            assertEquals(Res.string.inbox, quickAddCategoryFallback(failure, AppConstants.DEFAULT_INBOX_ID))
            cancelAndIgnoreRemainingEvents()
        }
    }

    private fun fixture(
        categories: CategoryRepository = FakeCategoryRepository(),
        context: QuickTaskCreationContext = QuickTaskCreationContext(),
    ): Fixture {
        val binding = CacheBinding(
            canonicalEndpoint = "",
            serverInstanceId = "",
            accountId = LOCAL_CACHE_OWNER_ID,
            capabilityVersion = 0,
            boundaryEpoch = 7L,
            mode = CacheMode.LOCAL_ONLY,
        )
        val gate = MutexAccountMutationGate()
        val stateStore = WidgetFakeAccountStateStore(binding)
        val accountRepository = FakeAccountRepository(AccountSessionState.LocalOnly(binding), gate)
        val executor = AccountBoundaryExecutor(
            accountRepository = accountRepository,
            accountBoundaryGuard = AccountBoundaryGuard(stateStore),
            mutationGate = gate,
        )
        val taskRepository = FakeTaskRepository()
        val addTaskAction = AddTaskAction(
            repository = taskRepository,
            scheduleTaskRemindersAction = ScheduleTaskRemindersAction(
                scheduler = NotificationScheduler(),
                taskRepository = taskRepository,
            ),
            accountBoundaryExecutor = executor,
        )
        val viewModel = QuickAddTaskViewModel(
            context = context,
            parser = ParseQuickTaskInputUseCase(),
            observeAllCategories = ObserveAllCategoriesUseCase(categories),
            addTaskAction = addTaskAction,
            accountBoundaryExecutor = executor,
            ioDispatcher = dispatcher,
            referenceTimeProvider = { LocalDateTime(2028, 2, 27, 14, 30) },
        )
        return Fixture(
            gate = gate,
            binding = binding,
            accountRepository = accountRepository,
            stateStore = stateStore,
            taskRepository = taskRepository,
            viewModel = viewModel,
        )
    }

    private data class Fixture(
        val gate: MutexAccountMutationGate,
        val binding: CacheBinding,
        val accountRepository: FakeAccountRepository,
        val stateStore: WidgetFakeAccountStateStore,
        val taskRepository: FakeTaskRepository,
        val viewModel: QuickAddTaskViewModel,
    )
}
