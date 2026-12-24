package com.udnahc.opentasks.data.sync

import com.udnahc.opentasks.data.auth.AccountBoundary
import com.udnahc.opentasks.data.auth.AccountBoundaryExecutor
import com.udnahc.opentasks.data.auth.AccountBoundaryGuard
import com.udnahc.opentasks.data.auth.AccountBoundaryRejectedException
import com.udnahc.opentasks.data.auth.AccountSessionFreshness
import com.udnahc.opentasks.data.auth.AccountSessionState
import com.udnahc.opentasks.data.auth.ActiveBoundaryResult
import com.udnahc.opentasks.data.auth.AuthenticatedAccount
import com.udnahc.opentasks.data.auth.CacheBinding
import com.udnahc.opentasks.data.auth.CacheMode
import com.udnahc.opentasks.data.auth.FakeAccountRepository
import com.udnahc.opentasks.data.auth.LOCAL_CACHE_OWNER_ID
import com.udnahc.opentasks.data.auth.MutexAccountMutationGate
import com.udnahc.opentasks.data.auth.WidgetFakeAccountStateStore
import com.udnahc.opentasks.data.auth.asAccountBoundary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class ScheduledSyncMaintenanceTest {
    private val binding = CacheBinding(
        canonicalEndpoint = "test-project",
        serverInstanceId = "test-project",
        accountId = "account-a",
        capabilityVersion = 1,
        mode = CacheMode.FIREBASE,
        boundaryEpoch = 7L,
    )
    private val boundary = binding.asAccountBoundary()

    @Test
    fun localOnlySkipsNetworkAndRunsEachMaintenanceStep() = runTest {
        val localBoundary = AccountBoundary(
            canonicalEndpoint = "",
            serverInstanceId = "",
            accountId = LOCAL_CACHE_OWNER_ID,
            capabilityVersion = 0,
            boundaryEpoch = 11L,
            mode = CacheMode.LOCAL_ONLY,
        )
        val calls = mutableListOf<String>()

        runMaintenance(
            capturedBoundary = localBoundary,
            syncNetwork = { calls += "network" },
            maintenanceSteps = listOf(
                { calls += "reminders" },
                { calls += "task-widget" },
                { calls += "calendar-widget" },
                { calls += "week-widget" },
            ),
        )

        assertEquals(
            listOf("reminders", "task-widget", "calendar-widget", "week-widget"),
            calls,
        )
    }

    @Test
    fun pocketBaseUsesTheSameBoundaryForNetworkAndMaintenanceAndRejectsLegacyMode() = runTest {
        val remote = boundary.copy(
            canonicalEndpoint = "https://sync.example:8443", serverInstanceId = "instance-a",
            mode = CacheMode.POCKETBASE_V1,
        )
        val calls = mutableListOf<Pair<String, AccountBoundary>>()
        suspend fun runFor(expected: AccountBoundary) = runMaintenance(
            capturedBoundary = expected,
            syncNetwork = { calls += "network" to it },
            maintenanceSteps = listOf({ calls += "maintenance" to it }),
        )
        runFor(remote)
        assertFailsWith<AccountBoundaryRejectedException> { runFor(remote.copy(mode = CacheMode.POCKETBASE)) }
        assertEquals(listOf("network" to remote, "maintenance" to remote), calls)
    }

    @Test
    fun ordinaryNetworkFailureRunsEveryStepAndRemainsThePrimaryFailure() = runTest {
        val calls = mutableListOf<String>()
        val networkFailure = IllegalStateException("network")
        val reminderFailure = IllegalArgumentException("reminders")
        val taskWidgetFailure = IllegalArgumentException("task-widget")
        val weekWidgetFailure = IllegalArgumentException("week-widget")

        val thrown = assertFailsWith<IllegalStateException> {
            runMaintenance(
                syncNetwork = {
                    calls += "network"
                    throw networkFailure
                },
                maintenanceSteps = listOf(
                    {
                        calls += "reminders"
                        throw reminderFailure
                    },
                    {
                        calls += "task-widget"
                        throw taskWidgetFailure
                    },
                    { calls += "calendar-widget" },
                    {
                        calls += "week-widget"
                        throw weekWidgetFailure
                    },
                ),
            )
        }

        assertSame(networkFailure, thrown)
        assertEquals(
            listOf("network", "reminders", "task-widget", "calendar-widget", "week-widget"),
            calls,
        )
        assertEquals(
            listOf(reminderFailure, taskWidgetFailure, weekWidgetFailure),
            thrown.suppressedExceptions,
        )
    }

    @Test
    fun authenticationRejectionStopsBeforeMaintenance() = runTest {
        val rejection = SyncAuthenticationRejectedException()
        var validations = 0
        var maintenanceCalls = 0

        val thrown = assertFailsWith<SyncAuthenticationRejectedException> {
            runScheduledSyncMaintenance(
                capturedBoundary = boundary,
                syncNetwork = { throw IllegalStateException("wrapped", rejection) },
                withRevalidatedBoundary = { expected, block ->
                    validations += 1
                    block(expected)
                },
                maintenanceSteps = listOf({ maintenanceCalls += 1 }),
            )
        }

        assertSame(rejection, thrown)
        assertEquals(1, validations)
        assertEquals(0, maintenanceCalls)
    }

    @Test
    fun staleBoundaryAfterNetworkStopsBeforeMaintenanceWithRealExecutor() = runTest {
        val mutationGate = MutexAccountMutationGate()
        val stateStore = WidgetFakeAccountStateStore(binding)
        val repository = FakeAccountRepository(
            state = authenticatedState(binding),
            mutationGate = mutationGate,
        )
        val executor = AccountBoundaryExecutor(
            accountRepository = repository,
            accountBoundaryGuard = AccountBoundaryGuard(stateStore),
            mutationGate = mutationGate,
        )
        val replacement = binding.copy(accountId = "account-b", boundaryEpoch = 8L)
        var maintenanceCalls = 0

        assertFailsWith<AccountBoundaryRejectedException> {
            runScheduledSyncMaintenance(
                capturedBoundary = boundary,
                syncNetwork = {
                    repository.publishState(authenticatedState(replacement))
                    stateStore.setBinding(replacement)
                },
                withRevalidatedBoundary = { expected, block ->
                    executor.withForegroundBoundary(expected, block)
                },
                maintenanceSteps = listOf({ maintenanceCalls += 1 }),
            )
        }

        assertEquals(0, maintenanceCalls)
        assertEquals(0, repository.restoreCalls)
    }

    @Test
    fun boundaryRejectionBeforeNetworkRunsNoEffects() = runTest {
        var networkCalls = 0
        var maintenanceCalls = 0

        assertFailsWith<AccountBoundaryRejectedException> {
            runScheduledSyncMaintenance(
                capturedBoundary = boundary,
                syncNetwork = { networkCalls += 1 },
                withRevalidatedBoundary = { _, _ -> throw AccountBoundaryRejectedException() },
                maintenanceSteps = listOf({ maintenanceCalls += 1 }),
            )
        }

        assertEquals(0, networkCalls)
        assertEquals(0, maintenanceCalls)
    }

    @Test
    fun cancellationFromNetworkOrRevalidationStopsBeforeMaintenance() = runTest {
        val networkCancellation = CancellationException("network")
        var maintenanceCalls = 0
        val networkThrown = assertFailsWith<CancellationException> {
            runMaintenance(
                syncNetwork = { throw networkCancellation },
                maintenanceSteps = listOf({ maintenanceCalls += 1 }),
            )
        }
        assertSame(networkCancellation, networkThrown)
        assertEquals(0, maintenanceCalls)

        val revalidationCancellation = CancellationException("revalidation")
        var validations = 0
        val revalidationThrown = assertFailsWith<CancellationException> {
            runScheduledSyncMaintenance(
                capturedBoundary = boundary,
                syncNetwork = {},
                withRevalidatedBoundary = { expected, block ->
                    validations += 1
                    if (validations == 2) throw revalidationCancellation
                    block(expected)
                },
                maintenanceSteps = listOf({ maintenanceCalls += 1 }),
            )
        }
        assertSame(revalidationCancellation, revalidationThrown)
        assertEquals(0, maintenanceCalls)
    }

    @Test
    fun cancellationFromEachMaintenancePhaseStopsLaterSteps() = runTest {
        repeat(4) { cancelledIndex ->
            val cancellation = CancellationException("maintenance-$cancelledIndex")
            val calls = mutableListOf<Int>()
            val steps: List<suspend (AccountBoundary) -> Unit> = (0..3).map { index ->
                {
                    calls += index
                    if (index == cancelledIndex) throw cancellation
                }
            }

            val thrown = assertFailsWith<CancellationException> {
                runMaintenance(maintenanceSteps = steps)
            }

            assertSame(cancellation, thrown)
            assertEquals((0..cancelledIndex).toList(), calls)
        }
    }

    @Test
    fun laterBoundaryRejectionKeepsEarlierMaintenanceFailureBehindOriginalSyncFailure() = runTest {
        val networkFailure = IllegalStateException("network")
        val maintenanceFailure = IllegalArgumentException("reminders")
        val boundaryRejection = AccountBoundaryRejectedException()
        val calls = mutableListOf<String>()

        val thrown = assertFailsWith<IllegalStateException> {
            runMaintenance(
                syncNetwork = { throw networkFailure },
                maintenanceSteps = listOf(
                    {
                        calls += "reminders"
                        throw maintenanceFailure
                    },
                    {
                        calls += "task-widget"
                        throw boundaryRejection
                    },
                    { calls += "calendar-widget" },
                ),
            )
        }

        assertSame(networkFailure, thrown)
        assertEquals(listOf("reminders", "task-widget"), calls)
        assertEquals(listOf(maintenanceFailure, boundaryRejection), thrown.suppressedExceptions)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun backgroundRefreshReschedulesBeforeCompletingEvenWhenBoundaryResolutionIsDelayed() = runTest {
        val boundaryGate = CompletableDeferred<AccountBoundary?>()
        val events = mutableListOf<String>()

        val job = async {
            val ran = executeBackgroundRefreshWithReschedule(
                withActiveBoundaryAndReschedule = { scheduleNext ->
                    val resolved = boundaryGate.await() ?: return@executeBackgroundRefreshWithReschedule null
                    events += "boundary_held"
                    scheduleNext()
                    resolved
                },
                onActiveBoundary = { events += "rescheduled" },
                runMaintenance = { events += "maintenance" },
            )
            events += "completed:$ran"
        }
        runCurrent()
        assertEquals(emptyList(), events)

        boundaryGate.complete(boundary)
        job.await()
        assertEquals(listOf("boundary_held", "rescheduled", "maintenance", "completed:true"), events)
    }

    @Test
    fun backgroundRefreshResultRetriesIndeterminateAndPropagatesSchedulingFailure() = runTest {
        val localBoundary = AccountBoundary("", "", LOCAL_CACHE_OWNER_ID, 0, 1L, CacheMode.LOCAL_ONLY)

        var attempts = 0
        var maintenanceRuns = 0
        assertEquals(
            BackgroundRefreshOutcome.EXECUTED,
            executeBackgroundRefreshWithRescheduleResult(
                withActiveBoundaryAndReschedule = { scheduleNext ->
                    if (++attempts == 1) ActiveBoundaryResult.Indeterminate(IllegalStateException("transient"))
                    else ActiveBoundaryResult.Active(localBoundary to scheduleNext())
                },
                onActiveBoundary = { true },
                runMaintenance = { maintenanceRuns++ },
            ),
        )
        assertEquals(2, attempts)
        assertEquals(1, maintenanceRuns)

        var persistentAttempts = 0
        assertEquals(
            BackgroundRefreshOutcome.FAILED,
            executeBackgroundRefreshWithRescheduleResult(
                withActiveBoundaryAndReschedule = {
                    persistentAttempts++
                    ActiveBoundaryResult.Indeterminate(IllegalStateException("still broken"))
                },
                onActiveBoundary = { true },
                runMaintenance = { error("must not run maintenance") },
            ),
        )
        assertEquals(2, persistentAttempts)

        var scheduleFailMaintenance = 0
        assertEquals(
            BackgroundRefreshOutcome.FAILED,
            executeBackgroundRefreshWithRescheduleResult(
                withActiveBoundaryAndReschedule = { scheduleNext -> ActiveBoundaryResult.Active(localBoundary to scheduleNext()) },
                onActiveBoundary = { false },
                runMaintenance = { scheduleFailMaintenance++ },
            ),
        )
        assertEquals(1, scheduleFailMaintenance)

        var inactiveAttempts = 0
        assertEquals(
            BackgroundRefreshOutcome.CONFIRMED_INACTIVE,
            executeBackgroundRefreshWithRescheduleResult(
                withActiveBoundaryAndReschedule = {
                    inactiveAttempts++
                    ActiveBoundaryResult.ConfirmedInactive
                },
                onActiveBoundary = { error("must not schedule when inactive") },
                runMaintenance = { error("must not run maintenance when inactive") },
            ),
        )
        assertEquals(1, inactiveAttempts)
    }

    private suspend fun runMaintenance(
        capturedBoundary: AccountBoundary = boundary,
        syncNetwork: suspend (AccountBoundary) -> Unit = {},
        maintenanceSteps: List<suspend (AccountBoundary) -> Unit>,
    ) {
        runScheduledSyncMaintenance(
            capturedBoundary = capturedBoundary,
            syncNetwork = syncNetwork,
            withRevalidatedBoundary = { expected, block -> block(expected) },
            maintenanceSteps = maintenanceSteps,
        )
    }

    private fun authenticatedState(binding: CacheBinding) = AccountSessionState.Authenticated(
        account = AuthenticatedAccount(binding.accountId),
        binding = binding,
        freshness = AccountSessionFreshness.ONLINE,
    )
}
