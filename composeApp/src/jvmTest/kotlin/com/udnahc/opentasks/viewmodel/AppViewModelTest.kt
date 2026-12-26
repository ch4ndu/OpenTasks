package com.udnahc.opentasks.viewmodel

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.udnahc.opentasks.SharedTaskPayload
import com.udnahc.opentasks.claimSharedIcsPayload
import com.udnahc.opentasks.claimSharedIcsPayloadForReview
import com.udnahc.opentasks.claimSharedTaskPayloadForReview
import com.udnahc.opentasks.clearSharedTaskPayload
import com.udnahc.opentasks.completeSharedTaskReview
import com.udnahc.opentasks.deactivateSharedTaskIntake
import com.udnahc.opentasks.detachSharedTaskIntakeHost
import com.udnahc.opentasks.nextSharedTaskIntakeHostId
import com.udnahc.opentasks.publishSharedTaskPayload
import com.udnahc.opentasks.sharedTaskIntakeStatus
import com.udnahc.opentasks.updateSharedTaskIntakeAppActive
import com.udnahc.opentasks.updateSharedTaskIntakeReadiness
import com.udnahc.opentasks.data.auth.AccountSessionFreshness
import com.udnahc.opentasks.data.auth.AccountBoundaryExecutor
import com.udnahc.opentasks.data.auth.AccountBoundaryGuard
import com.udnahc.opentasks.data.auth.AccountSessionState
import com.udnahc.opentasks.data.auth.AuthenticatedAccount
import com.udnahc.opentasks.data.auth.CacheBinding
import com.udnahc.opentasks.data.auth.activeBindingOrNull
import com.udnahc.opentasks.data.auth.FakeAccountRepository
import com.udnahc.opentasks.data.auth.WidgetFakeAccountStateStore
import com.udnahc.opentasks.data.auth.MutexAccountMutationGate
import com.udnahc.opentasks.data.auth.CacheMode
import com.udnahc.opentasks.data.notification.NotificationScheduler
import com.udnahc.opentasks.data.sync.testSyncService
import com.udnahc.opentasks.domain.action.settings.TriggerSyncAction
import com.udnahc.opentasks.domain.action.tag.AddTagAction
import com.udnahc.opentasks.domain.action.task.ImportCalendarEventsAction
import com.udnahc.opentasks.domain.action.task.ScheduleTaskRemindersAction
import com.udnahc.opentasks.domain.usecase.task.ParseIcsUseCase
import com.udnahc.opentasks.testutil.FakeCategoryRepository
import com.udnahc.opentasks.testutil.FakeTagRepository
import com.udnahc.opentasks.testutil.FakeTaskRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AppViewModelTest : MainDispatcherRule() {
    @Test
    fun sharedIcsImportPublishesOneCommittedResultAndSuppressesDuplicateDispatch() = runTest(dispatcher) {
        val taskRepository = FakeTaskRepository()
        val fixture = fixture(taskRepository)
        val viewModel = fixture.viewModel
        val payload = SharedTaskPayload(id = 7L, icsContent = validIcs())

        assertTrue(viewModel.onIntent(AppIntent.RequestSharedIcsImport(payload)))
        assertFalse(viewModel.onIntent(AppIntent.RequestSharedIcsImport(payload)))
        assertTrue(viewModel.onIntent(AppIntent.ConfirmSharedIcsImport(payload.id)))

        val result = assertIs<SharedIcsImportResult.Success>(viewModel.sharedIcs.first { it.result != null }.result)
        assertEquals(7L, result.payloadId)
        assertEquals(1, result.importedCount)
        assertEquals(1, taskRepository.inserted.size)
        assertFalse(viewModel.onIntent(AppIntent.ConsumeSharedIcsImportResult(result.copy())))
        assertTrue(viewModel.onIntent(AppIntent.ConsumeSharedIcsImportResult(result)))
        assertFalse(viewModel.onIntent(AppIntent.ConsumeSharedIcsImportResult(result)))
        assertNull(viewModel.sharedIcs.value.result)
    }

    @Test
    fun sharedIcsFailureRemainsPendingUntilTheHostConsumesIt() = runTest(dispatcher) {
        val viewModel = fixture(FakeTaskRepository()).viewModel
        val payload = SharedTaskPayload(id = 8L, icsContent = "not an ics document")

        viewModel.onIntent(AppIntent.RequestSharedIcsImport(payload))
        assertTrue(viewModel.onIntent(AppIntent.ConfirmSharedIcsImport(payload.id)))
        advanceUntilIdle()

        val result = assertIs<SharedIcsImportResult.Failed>(viewModel.sharedIcs.value.result)
        assertEquals(payload.id, result.payloadId)
        assertTrue(viewModel.onIntent(AppIntent.ConsumeSharedIcsImportResult(result)))
        assertNull(viewModel.sharedIcs.value.result)
    }

    @Test
    fun sharedIcsBoundaryRejectionPublishesTheExistingImportFailureOutcome() = runTest(dispatcher) {
        val gate = MutexAccountMutationGate()
        val accountRepository = FakeAccountRepository(AccountSessionState.SignedOut, gate)
        val executor = AccountBoundaryExecutor(
            accountRepository = accountRepository,
            accountBoundaryGuard = AccountBoundaryGuard(WidgetFakeAccountStateStore(null)),
            mutationGate = gate,
        )
        val viewModel = AppViewModel(
            triggerSyncAction = triggerSyncAction(),
            parseIcsUseCase = ParseIcsUseCase(),
            importCalendarEventsAction = importCalendarEventsAction(
                taskRepository = FakeTaskRepository(),
                accountBoundaryExecutor = executor,
            ),
            accountBoundaryExecutor = executor,
            ioDispatcher = dispatcher,
        )

        viewModel.onIntent(AppIntent.RequestSharedIcsImport(SharedTaskPayload(id = 9L, icsContent = validIcs())))
        assertTrue(viewModel.onIntent(AppIntent.ConfirmSharedIcsImport(9L)))

        val result = assertIs<SharedIcsImportResult.Failed>(viewModel.sharedIcs.value.result)
        assertEquals(9L, result.payloadId)
    }

    @Test
    fun distinctClaimedPayloadWaitsForTheFirstTerminalResultToBeConsumed() = runTest(dispatcher) {
        val taskRepository = FakeTaskRepository()
        val viewModel = fixture(taskRepository).viewModel

        viewModel.onIntent(AppIntent.RequestSharedIcsImport(SharedTaskPayload(id = 10L, icsContent = validIcs("first"))))
        assertTrue(viewModel.onIntent(AppIntent.ConfirmSharedIcsImport(10L)))
        viewModel.onIntent(AppIntent.RequestSharedIcsImport(SharedTaskPayload(id = 11L, icsContent = validIcs("second"))))
        assertTrue(viewModel.onIntent(AppIntent.ConfirmSharedIcsImport(11L)))

        val first = assertIs<SharedIcsImportResult.Success>(viewModel.sharedIcs.first { it.result != null }.result)
        assertEquals(10L, first.payloadId)
        assertEquals(1, taskRepository.inserted.size)
        assertTrue(viewModel.onIntent(AppIntent.ConsumeSharedIcsImportResult(first)))

        val second = assertIs<SharedIcsImportResult.Success>(viewModel.sharedIcs.first { it.result != null }.result)
        assertEquals(11L, second.payloadId)
        assertEquals(2, taskRepository.inserted.size)
        assertTrue(viewModel.onIntent(AppIntent.ConsumeSharedIcsImportResult(second)))
        assertNull(viewModel.sharedIcs.value.result)
    }

    @Test
    fun sharedIcsReviewStaysBusyThroughConfirmationAndTerminalResult() = runTest(dispatcher) {
        val payloadId = 90_201L
        val taskRepository = FakeTaskRepository()
        val viewModel = fixture(taskRepository).viewModel
        try {
            val claimed = claimIcsForReview(payloadId, "review-result")
            assertTrue(viewModel.onIntent(AppIntent.RequestSharedIcsImport(claimed)))
            assertTrue(viewModel.sharedIcs.value.isBusy)
            assertEquals(payloadId, sharedTaskIntakeStatus.value.activeReviewId)

            assertTrue(viewModel.onIntent(AppIntent.ConfirmSharedIcsImport(payloadId)))
            // Resource loading can suspend outside the virtual test dispatcher.
            val result = assertIs<SharedIcsImportResult.Success>(viewModel.sharedIcs.first { it.result != null }.result)
            assertTrue(viewModel.sharedIcs.value.isBusy)
            assertEquals(payloadId, sharedTaskIntakeStatus.value.activeReviewId)

            assertTrue(viewModel.onIntent(AppIntent.ConsumeSharedIcsImportResult(result)))
            assertFalse(viewModel.sharedIcs.value.isBusy)
            assertNull(sharedTaskIntakeStatus.value.activeReviewId)
        } finally {
            completeSharedTaskReview(payloadId)
            clearSharedTaskPayload(payloadId)
            deactivateSharedTaskIntake("shared-ics-account", 1L)
        }
    }

    @Test
    fun dismissingSharedIcsConfirmationReleasesItsReview() = runTest(dispatcher) {
        val payloadId = 90_202L
        val viewModel = fixture(FakeTaskRepository()).viewModel
        try {
            assertTrue(viewModel.onIntent(AppIntent.RequestSharedIcsImport(claimIcsForReview(payloadId, "dismiss"))))
            assertEquals(payloadId, viewModel.sharedIcs.value.confirmationId)

            assertTrue(viewModel.onIntent(AppIntent.DismissSharedIcsImport(payloadId)))
            assertFalse(viewModel.sharedIcs.value.isBusy)
            assertNull(sharedTaskIntakeStatus.value.activeReviewId)
        } finally {
            completeSharedTaskReview(payloadId)
            clearSharedTaskPayload(payloadId)
            deactivateSharedTaskIntake("shared-ics-account", 1L)
        }
    }

    @Test
    fun clearingViewModelReleasesAClaimedConfirmationReview() = runTest(dispatcher) {
        val payloadId = 90_204L
        val viewModel = fixture(FakeTaskRepository()).viewModel
        var store: ViewModelStore? = null
        try {
            assertTrue(viewModel.onIntent(AppIntent.RequestSharedIcsImport(claimIcsForReview(payloadId, "clear-review"))))
            store = ViewModelStore().also { it.put("shared-review", viewModel) }

            store.clear()

            assertFalse(viewModel.sharedIcs.value.isBusy)
            assertNull(sharedTaskIntakeStatus.value.activeReviewId)
        } finally {
            store?.clear()
            completeSharedTaskReview(payloadId)
            clearSharedTaskPayload(payloadId)
            deactivateSharedTaskIntake("shared-ics-account", 1L)
        }
    }

    @Test
    fun cancelledSharedIcsImportReleasesItsReviewWithoutFailure() = runTest(dispatcher) {
        val payloadId = 90_203L
        val taskRepository = FakeTaskRepository().also {
            it.insertError = CancellationException("cancel shared import")
        }
        val viewModel = fixture(taskRepository).viewModel
        try {
            assertTrue(viewModel.onIntent(AppIntent.RequestSharedIcsImport(claimIcsForReview(payloadId, "cancel-review"))))
            assertTrue(viewModel.onIntent(AppIntent.ConfirmSharedIcsImport(payloadId)))
            viewModel.sharedIcs.first { !it.isBusy }

            assertNull(viewModel.sharedIcs.value.result)
            assertFalse(viewModel.sharedIcs.value.isBusy)
            assertNull(sharedTaskIntakeStatus.value.activeReviewId)
        } finally {
            completeSharedTaskReview(payloadId)
            clearSharedTaskPayload(payloadId)
            deactivateSharedTaskIntake("shared-ics-account", 1L)
        }
    }

    @Test
    fun cancelledChildDoesNotPublishFailureAndAllowsTheNextClaimedPayload() = runTest(dispatcher) {
        val taskRepository = FakeTaskRepository()
        val fixture = fixture(taskRepository)
        taskRepository.insertError = CancellationException("cancel this import")

        fixture.viewModel.onIntent(AppIntent.RequestSharedIcsImport(SharedTaskPayload(id = 12L, icsContent = validIcs("cancelled"))))
        assertTrue(fixture.viewModel.onIntent(AppIntent.ConfirmSharedIcsImport(12L)))
        fixture.viewModel.sharedIcs.first { !it.isBusy }
        assertNull(fixture.viewModel.sharedIcs.value.result)

        taskRepository.insertError = null
        fixture.viewModel.onIntent(AppIntent.RequestSharedIcsImport(SharedTaskPayload(id = 13L, icsContent = validIcs("retry"))))
        assertTrue(fixture.viewModel.onIntent(AppIntent.ConfirmSharedIcsImport(13L)))
        val result = assertIs<SharedIcsImportResult.Success>(fixture.viewModel.sharedIcs.first { it.result != null }.result)
        assertEquals(13L, result.payloadId)
    }

    @Test
    fun clearingAnEpochRetiresAnInFlightClaimedPayloadWithoutReplay() = runTest(dispatcher) {
        val payloadId = 90_101L
        val gate = MutexAccountMutationGate()
        val enteredGate = CompletableDeferred<Unit>()
        val releaseGate = CompletableDeferred<Unit>()
        val gateHolder = launch {
            gate.withExclusive {
                enteredGate.complete(Unit)
                releaseGate.await()
            }
        }
        var store: ViewModelStore? = null
        try {
            enteredGate.await()
            publishSharedTaskPayload(payloadId, icsContent = validIcs("in-flight"))
            val claimed = assertNotNull(claimSharedIcsPayload(payloadId))
            assertNull(com.udnahc.opentasks.sharedTaskPayload.value)

            val taskRepository = FakeTaskRepository()
            val fixture = fixture(taskRepository, mutationGate = gate)
            fixture.viewModel.onIntent(AppIntent.RequestSharedIcsImport(claimed))
            assertTrue(fixture.viewModel.onIntent(AppIntent.ConfirmSharedIcsImport(claimed.id)))
            runCurrent()

            store = ViewModelStore().also { it.put("shared-ics-in-flight", fixture.viewModel) }
            store.clear()
            releaseGate.complete(Unit)
            gateHolder.join()
            advanceUntilIdle()

            assertTrue(taskRepository.inserted.isEmpty())
            assertNull(fixture.viewModel.sharedIcs.value.result)
            assertNull(com.udnahc.opentasks.sharedTaskPayload.value)
            assertNull(claimSharedIcsPayload(payloadId))

            val newEpochRepository = FakeTaskRepository()
            fixture(newEpochRepository).also {
                assertNull(claimSharedIcsPayload(payloadId))
                assertTrue(newEpochRepository.inserted.isEmpty())
            }
        } finally {
            releaseGate.complete(Unit)
            gateHolder.cancel()
            gateHolder.join()
            store?.clear()
            clearSharedTaskPayload(payloadId)
        }
    }

    @Test
    fun clearingAnEpochDiscardsAClaimedPendingSuccessWithoutGlobalReplay() = runTest(dispatcher) {
        val payloadId = 90_102L
        var store: ViewModelStore? = null
        try {
            publishSharedTaskPayload(payloadId, icsContent = validIcs("pending-result"))
            val claimed = assertNotNull(claimSharedIcsPayload(payloadId))
            assertNull(com.udnahc.opentasks.sharedTaskPayload.value)

            val taskRepository = FakeTaskRepository()
            val fixture = fixture(taskRepository)
            fixture.viewModel.onIntent(AppIntent.RequestSharedIcsImport(claimed))
            assertTrue(fixture.viewModel.onIntent(AppIntent.ConfirmSharedIcsImport(claimed.id)))
            assertIs<SharedIcsImportResult.Success>(fixture.viewModel.sharedIcs.first { it.result != null }.result)

            store = ViewModelStore().also { it.put("shared-ics-pending-result", fixture.viewModel) }
            store.clear()

            assertNull(fixture.viewModel.sharedIcs.value.result)
            assertNull(com.udnahc.opentasks.sharedTaskPayload.value)
            assertNull(claimSharedIcsPayload(payloadId))

            val newEpochRepository = FakeTaskRepository()
            fixture(newEpochRepository).also {
                assertNull(claimSharedIcsPayload(payloadId))
                assertTrue(newEpochRepository.inserted.isEmpty())
            }
        } finally {
            store?.clear()
            clearSharedTaskPayload(payloadId)
        }
    }

    @Test
    fun terminalActivityDestructionReleasesClaimedTextReviewForNextShareOnSameAccount() {
        val host1 = nextSharedTaskIntakeHostId()
        val host2 = nextSharedTaskIntakeHostId()
        val store = ViewModelStore()
        val firstId = 92_506L
        val secondId = 92_507L
        try {
            val appVm = ViewModelProvider.create(
                store = store,
                factory = viewModelFactory {
                    initializer { fixture(FakeTaskRepository()).viewModel }
                },
            )[AppViewModel::class]

            updateSharedTaskIntakeAppActive(true)
            updateSharedTaskIntakeReadiness("account-a", 1L, isMounted = true, isUiBusy = false, hostId = host1)
            publishSharedTaskPayload(firstId, description = "First text share", accountId = "account-a", boundaryEpoch = 1L)
            val claimed = assertNotNull(claimSharedTaskPayloadForReview(firstId, "account-a", 1L, hostId = host1))
            appVm.onIntent(AppIntent.TrackSharedTaskReview(claimed.id))
            assertEquals(firstId, sharedTaskIntakeStatus.value.activeReviewId)

            // Permanent Activity destruction detaches host1 AND clears its retained ViewModelStore.
            detachSharedTaskIntakeHost(host1, "account-a", 1L)
            store.clear()
            assertNull(sharedTaskIntakeStatus.value.activeReviewId)

            // Replacement Activity on the same account can immediately claim the next share.
            updateSharedTaskIntakeReadiness("account-a", 1L, isMounted = true, isUiBusy = false, hostId = host2)
            publishSharedTaskPayload(secondId, description = "Second text share", accountId = "account-a", boundaryEpoch = 1L)
            val nextClaimed = assertNotNull(claimSharedTaskPayloadForReview(secondId, "account-a", 1L, hostId = host2))
            assertEquals(secondId, nextClaimed.id)
            assertTrue(completeSharedTaskReview(secondId))
        } finally {
            store.clear()
            completeSharedTaskReview(firstId)
            completeSharedTaskReview(secondId)
            clearSharedTaskPayload(firstId)
            clearSharedTaskPayload(secondId)
            deactivateSharedTaskIntake("account-a", 1L)
            updateSharedTaskIntakeAppActive(true)
        }
    }

    private data class Fixture(
        val viewModel: AppViewModel,
    )

    private fun fixture(
        taskRepository: FakeTaskRepository,
        state: AccountSessionState = authenticatedState(),
        mutationGate: MutexAccountMutationGate = MutexAccountMutationGate(),
    ): Fixture {
        val binding = state.activeBindingOrNull()
        val accountRepository = FakeAccountRepository(state, mutationGate)
        val executor = AccountBoundaryExecutor(
            accountRepository = accountRepository,
            accountBoundaryGuard = AccountBoundaryGuard(WidgetFakeAccountStateStore(binding)),
            mutationGate = mutationGate,
        )
        return Fixture(
            viewModel = AppViewModel(
                triggerSyncAction = triggerSyncAction(),
                parseIcsUseCase = ParseIcsUseCase(),
                importCalendarEventsAction = importCalendarEventsAction(taskRepository, executor),
                accountBoundaryExecutor = executor,
                ioDispatcher = dispatcher,
            ),
        )
    }

    private fun authenticatedState(): AccountSessionState = AccountSessionState.Authenticated(
        account = AuthenticatedAccount("shared-ics-account"),
        binding = CacheBinding(
            canonicalEndpoint = "test-project",
            serverInstanceId = "test-project",
            accountId = "shared-ics-account",
            capabilityVersion = 1,
            boundaryEpoch = 1L,
            mode = CacheMode.FIREBASE,
        ),
        freshness = AccountSessionFreshness.ONLINE,
    )

    private fun claimIcsForReview(payloadId: Long, uid: String): SharedTaskPayload {
        updateSharedTaskIntakeReadiness(
            accountId = "shared-ics-account",
            boundaryEpoch = 1L,
            isMounted = true,
            isUiBusy = false,
        )
        publishSharedTaskPayload(payloadId, icsContent = validIcs(uid))
        return assertNotNull(
            claimSharedIcsPayloadForReview(
                payloadId,
                accountId = "shared-ics-account",
                boundaryEpoch = 1L,
            )
        )
    }

    private fun importCalendarEventsAction(
        taskRepository: FakeTaskRepository,
        accountBoundaryExecutor: AccountBoundaryExecutor,
    ): ImportCalendarEventsAction {
        val tagRepository = FakeTagRepository()
        return ImportCalendarEventsAction(
            taskRepository = taskRepository,
            categoryRepository = FakeCategoryRepository(),
            tagRepository = tagRepository,
            addTagAction = AddTagAction(tagRepository),
            scheduleTaskRemindersAction = ScheduleTaskRemindersAction(
                scheduler = NotificationScheduler(),
                taskRepository = taskRepository,
            ),
            accountBoundaryExecutor = accountBoundaryExecutor,
        )
    }

    private fun triggerSyncAction(): TriggerSyncAction {
        return TriggerSyncAction(
            testSyncService({ null }),
        )
    }

    private fun validIcs(uid: String = "shared-event"): String = """
        BEGIN:VCALENDAR
        VERSION:2.0
        BEGIN:VEVENT
        UID:$uid
        SUMMARY:Shared event
        DTSTART;VALUE=DATE:20260504
        END:VEVENT
        END:VCALENDAR
    """.trimIndent()
}
