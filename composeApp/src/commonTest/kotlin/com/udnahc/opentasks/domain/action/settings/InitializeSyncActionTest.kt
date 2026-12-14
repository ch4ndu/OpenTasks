package com.udnahc.opentasks.domain.action.settings

import com.udnahc.opentasks.data.auth.firebaseTestClient
import com.udnahc.opentasks.data.sync.SyncOutcome
import com.udnahc.opentasks.data.sync.SyncPassContext
import com.udnahc.opentasks.data.sync.testMarker
import com.udnahc.opentasks.data.sync.testPass
import com.udnahc.opentasks.data.sync.testSyncService
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class InitializeSyncActionTest {
    @Test
    fun authenticatedStartupSyncUsesTheAlreadyActiveAccountBoundary() = runTest {
        var calls = 0
        firebaseTestClient { calls++; respond(testMarker()) }.use { client ->
            var active: SyncPassContext? = null
            val service = testSyncService({ active })
            val initialize = InitializeSyncAction(service)
            initialize()
            assertEquals(0, calls)
            assertEquals(SyncOutcome.Idle, service.outcome.value)
            active = client.testPass()
            initialize()
            assertEquals(1, calls)
            assertEquals(SyncOutcome.Success, service.outcome.value)
        }
    }
}
