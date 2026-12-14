package com.udnahc.opentasks.data.auth

import com.udnahc.opentasks.data.model.SyncOwner
import io.ktor.client.engine.config
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

internal fun firebaseTestClient(handler: MockRequestHandler) = FirebaseClient(
    FirebaseClientOptions("test-project", "test-api-key", "test-project.firebasestorage.app"),
    MockEngine.config { addHandler(handler) },
)

internal fun FirebaseClient.testSession(
    epoch: Long = 1,
    isCurrent: (FirebaseIdentity) -> Boolean = { true },
): FirebaseSession = FirebaseSession(
    FirebaseAccountAuthenticator(
        this,
        TestFirebaseTokenStore(FirebaseCredential(SyncOwner(options.projectId, "owner", epoch), "refresh").encode()),
        MutexAccountMutationGate(),
    ) { isCurrent(it) },
    FirebaseIdentity(options.projectId, "owner", epoch, FirebaseSlot.ACTIVE),
    FirebaseTokens("test-id-token", "refresh", "3600"),
)

class FirebaseClientOptionsTest {
    @Test
    fun rejectsUnsafeSegmentsAndUntrustedOptions() {
        for (value in listOf("", "..", "a/b", "%2F", "a\\b", "x?y", "a#b", "__reserved__")) {
            assertFailsWith<IllegalArgumentException> { firebaseSegment(value) }
        }
        assertFailsWith<IllegalArgumentException> { FirebaseClientOptions("project", "key", "a/b") }
        assertFailsWith<IllegalArgumentException> { FirebaseClientOptions("project", "key", "other.appspot.com") }
        assertFailsWith<IllegalArgumentException> { FirebaseClientOptions("project", "key", "project.firebasestorage.app.bad") }
        assertEquals("project.appspot.com", FirebaseClientOptions("project", "key", "project.appspot.com").bucket)
        assertEquals("task:123", firebaseSegment("task:123"))
    }

    @Test
    fun credentialsNeverFollowRedirectsAndEngineFailuresAreRedacted() = runTest {
        var calls = 0
        firebaseTestClient { request ->
            calls++
            assertEquals("firestore.googleapis.com", request.url.host)
            if (calls == 1) {
                respond("", HttpStatusCode.TemporaryRedirect, headersOf(HttpHeaders.Location, "https://other.test"))
            } else {
                throw IOException("https://test.test/test-api-key/test-id-token")
            }
        }.use { client ->
            assertFalse(client.options.toString().contains("test-api-key"))
            val session = client.testSession()
            for (expected in listOf(FirebaseFailure.DENIED, FirebaseFailure.CONNECTIVITY)) {
                val error = assertFailsWith<FirebaseException> {
                    session.request(FirebaseService.FIRESTORE, "v1/test")
                }
                assertEquals(expected, error.failure)
                assertNull(error.cause)
                assertFalse(error.toString().contains("test-"))
            }
            assertEquals(2, calls)
        }
    }
}
