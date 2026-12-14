package com.udnahc.opentasks.domain.action.settings

import com.udnahc.opentasks.data.auth.FirebaseException
import com.udnahc.opentasks.data.auth.FirebaseFailure
import com.udnahc.opentasks.data.auth.firebaseTestClient
import com.udnahc.opentasks.data.sync.SyncAuthenticationRejectedException
import com.udnahc.opentasks.data.sync.SyncException
import com.udnahc.opentasks.data.sync.testAdapters
import com.udnahc.opentasks.data.sync.testMarker
import com.udnahc.opentasks.data.sync.testPass
import com.udnahc.opentasks.data.sync.testSyncService
import com.udnahc.opentasks.testutil.testTask
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame

@OptIn(ExperimentalCoroutinesApi::class)
class TriggerSyncActionTest {
    @Test
    fun immediateResolutionAndDebouncedDeletionRebuildTheQueueButResumeOwnsItsRebuild() = runTest {
        firebaseTestClient { respond(testMarker()) }.use { client ->
            val pass = client.testPass()
            var task = testTask(deadline = 100L)
            var deleted = false
            val service = testSyncService({ pass }, testAdapters { operation, _ ->
                if (deleted && operation == "pull:tasks") task = task.copy(isDeleted = true)
                if (!deleted && operation == "push:tasks") task = task.copy(deadline = 200L)
            })
            val scheduled = mutableListOf<Long?>()
            val cancelled = CompletableDeferred<Unit>()
            val trigger = TriggerSyncAction(
                service,
                coroutineDispatcher = StandardTestDispatcher(testScheduler),
                rebuildReminders = {
                    scheduled += task.takeUnless { it.isDeleted }?.deadline
                    if (task.isDeleted) cancelled.complete(Unit)
                },
            )
            trigger.syncNow()
            trigger.syncNow(maintainReminders = false)
            assertEquals(listOf<Long?>(200L), scheduled)
            deleted = true
            trigger.triggerSync()
            cancelled.await()
            assertEquals(listOf(200L, null), scheduled)
        }
    }

    @Test
    fun partialSyncReconcilesUnderTheAccountGateAndPreservesTheOriginalFailure() = runTest {
        firebaseTestClient { respond(testMarker()) }.use { client ->
            val pass = client.testPass()
            val service = testSyncService({ pass }, testAdapters { operation, _ ->
                if (operation == "pull:notes") error("note unavailable")
            })
            val rebuilding = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val trigger = TriggerSyncAction(service, rebuildReminders = {
                rebuilding.complete(Unit)
                release.await()
            })
            val sync = async { assertFailsWith<SyncException> { trigger.syncNow() } }
            rebuilding.await()
            val nextMutation = async { service.withActivePass(pass) {} }
            runCurrent()
            assertFalse(nextMutation.isCompleted)
            release.complete(Unit)
            assertEquals("notes", sync.await().failures.single().collectionName)
            nextMutation.await()
        }
    }

    @Test
    fun staleAttachmentAfterTaskPullRebuildsOnlyForTheSamePassAndRethrowsTheRace() = runTest {
        firebaseTestClient { respond(testMarker()) }.use { client ->
            var active = client.testPass()
            var replace = false
            var deadline = 100L
            val race = FirebaseException(FirebaseFailure.STALE)
            val service = testSyncService({ active }, testAdapters { operation, _ ->
                if (operation == "pull:tasks") deadline += 100L
                if (operation == "pull:attachments") {
                    if (replace) active = client.testPass()
                    throw race
                }
            })
            val scheduled = mutableListOf<Long>()
            val trigger = TriggerSyncAction(service, rebuildReminders = { scheduled += deadline })
            assertSame(race, assertFailsWith<FirebaseException> { trigger.syncNow() })
            assertEquals(listOf(200L), scheduled)
            replace = true
            assertSame(race, assertFailsWith<FirebaseException> { trigger.syncNow() })
            assertEquals(listOf(200L), scheduled)
        }
    }

    @Test
    fun authenticationRejectionAndReplacementSessionsCannotRebuildReminders() = runTest {
        firebaseTestClient { respond(testMarker()) }.use { client ->
            var active = client.testPass()
            var rebuilds = 0
            val service = testSyncService({ active }, testAdapters { _, _ ->
                throw FirebaseException(FirebaseFailure.REJECTED)
            }) { true }
            val rejected = TriggerSyncAction(service, rebuildReminders = { rebuilds++ })
            assertFailsWith<SyncAuthenticationRejectedException> { rejected.syncNow() }
            val cancelled = TriggerSyncAction(
                service,
                runSyncPass = { throw CancellationException() },
                rebuildReminders = { rebuilds++ },
            )
            assertFailsWith<CancellationException> { cancelled.syncNow() }
            val replaced = TriggerSyncAction(
                service,
                runSyncPass = { active = client.testPass() },
                rebuildReminders = { rebuilds++ },
            )
            replaced.syncNow()
            assertEquals(0, rebuilds)
        }
    }

    @Test
    fun syncNowAndCancelPendingNeverCancelAnAlreadyClaimedDelayedPass() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val client = firebaseTestClient { error("unexpected network") }
        val pass = client.testPass()
        val service = testSyncService({ pass })
        val serialSync = Mutex()
        val delayedPassStarted = CompletableDeferred<Unit>()
        val releaseDelayedPass = CompletableDeferred<Unit>()
        var runCount = 0
        var delayedPassCancelled = false
        val trigger = TriggerSyncAction(
            syncService = service,
            runSyncPass = {
                serialSync.withLock {
                    runCount += 1
                    if (runCount == 1) {
                        delayedPassStarted.complete(Unit)
                        try {
                            releaseDelayedPass.await()
                        } catch (error: CancellationException) {
                            delayedPassCancelled = true
                            throw error
                        }
                    }
                }
            },
            coroutineDispatcher = dispatcher,
            waitForDebounce = {},
        )

        trigger.triggerSync()
        runCurrent()
        delayedPassStarted.await()

        trigger.cancelPendingSync()
        assertFalse(delayedPassCancelled)

        val immediate = async { trigger.syncNow() }
        runCurrent()
        assertEquals(1, runCount)

        releaseDelayedPass.complete(Unit)
        advanceUntilIdle()
        immediate.await()

        assertFalse(delayedPassCancelled)
        assertEquals(2, runCount)
        client.close()
    }

    @Test
    fun debounceCoalescesAndCannotSyncAReplacementSession() = runTest {
        var calls = 0
        firebaseTestClient { calls++; respond(testMarker()) }.use { client ->
            var active = client.testPass()
            val service = testSyncService({ active })
            val synced = CompletableDeferred<Unit>()
            val trigger = TriggerSyncAction(
                service,
                runSyncPass = { pass ->
                    service.syncAll(pass)
                    if (pass === active) synced.complete(Unit)
                },
                coroutineDispatcher = StandardTestDispatcher(testScheduler),
            )
            trigger.triggerSync()
            active = client.testPass()
            advanceUntilIdle()
            assertEquals(0, calls)
            repeat(3) { trigger.triggerSync() }
            // The mock HTTP engine also dispatches outside the virtual test clock.
            synced.await()
            advanceUntilIdle()
            assertEquals(1, calls)
            trigger.triggerSync()
            trigger.syncNow()
            advanceUntilIdle()
            assertEquals(2, calls)
        }
    }
}
