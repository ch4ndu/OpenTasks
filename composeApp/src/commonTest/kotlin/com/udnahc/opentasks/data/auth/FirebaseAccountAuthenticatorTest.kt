package com.udnahc.opentasks.data.auth

import com.udnahc.opentasks.data.model.SyncOwner
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

internal fun firebaseTestIdToken(
    uid: String = "owner", projectId: String = "test-project", issuerProjectId: String = projectId,
): String {
    val claims = """{"aud":"$projectId","iss":"https://securetoken.google.com/$issuerProjectId","sub":"$uid"}"""
    return "e30." + Base64.UrlSafe.encode(claims.encodeToByteArray()).trimEnd('=') + ".signature"
}

internal class TestFirebaseTokenStore(var active: String? = null, var pending: String? = null) : AuthTokenStore {
    override suspend fun readActiveToken() = active
    override suspend fun readPendingToken() = pending
    override suspend fun writeActiveToken(token: String) { active = token }
    override suspend fun writePendingToken(token: String) { pending = token }
    override suspend fun clearActiveToken() { active = null }
    override suspend fun clearPendingToken() { pending = null }
    override suspend fun promotePendingToken() {
        active = pending ?: return
        pending = null
    }
    override suspend fun clearAllTokens() {
        active = null
        pending = null
    }
}

class FirebaseAccountAuthenticatorTest {
    @Test
    fun verifiesIdentityBeforeStagingOnlyTheCandidateRefreshCredential() = runTest {
        val store = TestFirebaseTokenStore("active-refresh")
        var lookupUid = "other"
        val token = firebaseTestIdToken()
        firebaseTestClient { request ->
            assertEquals("identitytoolkit.googleapis.com", request.url.host)
            assertEquals("test-api-key", request.headers["X-Goog-Api-Key"])
            assertNull(request.headers[HttpHeaders.Authorization])
            val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString())
            when (request.url.encodedPath) {
                "/v1/accounts:signInWithPassword" -> {
                    assertEquals(Json.parseToJsonElement(
                        """{"email":"a@example.test","password":"password","returnSecureToken":true}"""
                    ), body)
                    respond("""{"localId":"owner","idToken":"$token","refreshToken":"candidate","expiresIn":"3600"}""")
                }
                "/v1/accounts:lookup" -> {
                    assertEquals(Json.parseToJsonElement("""{"idToken":"$token"}"""), body)
                    respond("""{"users":[{"localId":"$lookupUid"}]}""")
                }
                else -> error("Unexpected auth route")
            }
        }.use { client ->
            val auth = FirebaseAccountAuthenticator(client, store, MutexAccountMutationGate()) {
                it.projectId == "test-project" && it.generation == 2L && it.slot == FirebaseSlot.PENDING
            }
            val mismatch = assertFailsWith<FirebaseException> { auth.signIn("a@example.test", "password", 2) }
            assertEquals(FirebaseFailure.MALFORMED, mismatch.failure)
            assertNull(store.pending)
            lookupUid = "owner"
            assertEquals("owner", auth.signIn("a@example.test", "password", 2).uid)
            val credential = FirebaseCredential.decode(store.pending)
            assertEquals(SyncOwner("test-project", "owner", 2), credential?.owner)
            assertEquals("candidate", credential?.refreshToken)
            assertEquals("active-refresh", store.active)
        }
    }

    @Test
    fun wrongProjectIssuerSubjectOrExpectedOwnerCannotStageCredentials() = runTest {
        val store = TestFirebaseTokenStore("active", "pending")
        var token = ""
        firebaseTestClient { request ->
            assertEquals("/v1/accounts:signInWithPassword", request.url.encodedPath)
            respond("""{"localId":"owner","idToken":"$token","refreshToken":"candidate","expiresIn":"3600"}""")
        }.use { client ->
            val auth: BackendAuthenticator = FirebaseAccountAuthenticator(client, store, MutexAccountMutationGate()) { true }
            for (invalid in listOf("opaque", "e30.e30.signature", firebaseTestIdToken(projectId = "other-project"),
                firebaseTestIdToken(issuerProjectId = "other-project"), firebaseTestIdToken("other"))) {
                token = invalid
                val failure = assertFailsWith<BackendException> { auth.signIn("a@example.test", "password", 2) }
                assertEquals(BackendFailure.MALFORMED, failure.failure)
            }
            token = firebaseTestIdToken()
            val wrongOwner = assertFailsWith<AccountProblem> { auth.signIn("a@example.test", "password", 2, "other") }
            assertEquals(AccountFailure.INVALID_CREDENTIALS, wrongOwner.reason)
            assertEquals("active", store.active)
            assertEquals("pending", store.pending)
        }
    }
}
