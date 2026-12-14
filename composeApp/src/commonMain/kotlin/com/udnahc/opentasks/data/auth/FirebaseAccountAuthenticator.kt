package com.udnahc.opentasks.data.auth

import com.udnahc.opentasks.data.model.SyncOwner
import io.ktor.http.ContentType
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64

internal typealias FirebaseSlot = BackendSlot

// Only the first password exchange has an unknown UID.
internal data class FirebaseIdentity(
    val projectId: String,
    val uid: String?,
    val generation: Long,
    val slot: FirebaseSlot,
)

internal class FirebaseAccountAuthenticator(
    internal val client: FirebaseClient,
    internal val store: AuthTokenStore,
    private val gate: AccountMutationGate,
    private val isCurrent: suspend (FirebaseIdentity) -> Boolean,
) : BackendAuthenticator {
    override suspend fun signIn(
        email: String, password: String, generation: Long, expectedUid: String?,
    ): FirebaseSession {
        val candidate = FirebaseIdentity(client.options.projectId, null, generation, FirebaseSlot.PENDING)
        return gate.withExclusive {
            val result = guarded(candidate) {
                identityRequest("signInWithPassword", buildJsonObject {
                    put("email", email)
                    put("password", password)
                    put("returnSecureToken", true)
                })
            }
            val uid = result.requiredString("localId")
            if (!uid.isFirebaseUid()) malformed()
            if (expectedUid != null && uid != expectedUid) accountFailure(FirebaseAccountFailure.INVALID_CREDENTIALS)
            val identity = candidate.copy(uid = uid)
            val tokens = FirebaseTokens(
                result.requiredString("idToken"),
                result.requiredString("refreshToken"),
                result.requiredString("expiresIn"),
            )
            verify(identity, tokens.idToken)
            val session = FirebaseSession(this, identity, tokens)
            guarded(identity) { writeCredential(identity, tokens.refreshToken) }
            session
        }
    }

    override fun restore(uid: String, generation: Long, slot: FirebaseSlot): FirebaseSession =
        FirebaseSession(this, FirebaseIdentity(client.options.projectId, uid, generation, slot))

    internal suspend fun readCredential(identity: FirebaseIdentity): String? {
        val raw = if (identity.slot == FirebaseSlot.PENDING) store.readPendingToken() else store.readActiveToken()
        if (raw == null) return null
        val credential = FirebaseCredential.decode(raw)
        if (credential == null || credential.owner != identity.owner()) throw FirebaseException(FirebaseFailure.STALE)
        return credential.refreshToken
    }

    internal suspend fun writeCredential(identity: FirebaseIdentity, token: String) {
        val encoded = FirebaseCredential(identity.owner(), token).encode()
        if (identity.slot == FirebaseSlot.PENDING) store.writePendingToken(encoded) else store.writeActiveToken(encoded)
    }

    private fun FirebaseIdentity.owner() = SyncOwner(projectId, requireNotNull(uid), generation)

    internal suspend fun refresh(identity: FirebaseIdentity, credential: String): FirebaseTokens =
        guarded(identity) {
            val result = client.request(
                FirebaseService.TOKEN,
                "v1/token",
                payload = "grant_type=refresh_token&refresh_token=${credential.encodeURLParameter()}".encodeToByteArray(),
                type = ContentType.Application.FormUrlEncoded,
            ).authResult()
            if (result.requiredString("user_id") != identity.uid) malformed()
            val tokens = FirebaseTokens(
                result.requiredString("id_token"),
                result.requiredString("refresh_token"),
                result.requiredString("expires_in"),
            )
            checkCurrent(identity)
            if (readCredential(identity) != credential) throw FirebaseException(FirebaseFailure.STALE)
            verify(identity, tokens.idToken)
            tokens
        }

    // Claims constrain the destination. Only Firebase's authenticated lookup verifies the token.
    private suspend fun verify(identity: FirebaseIdentity, idToken: String) = guarded(identity) {
        val parts = idToken.split('.')
        if (parts.size != 3 || parts.any { !it.matches(tokenPart) }) malformed()
        val claims = try {
            val bytes = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL).decode(parts[1])
            Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)) as? JsonObject ?: malformed()
        } catch (_: Exception) {
            malformed()
        }
        if (claims.requiredString("aud") != identity.projectId ||
            claims.requiredString("iss") != "https://securetoken.google.com/${identity.projectId}" ||
            claims.requiredString("sub") != identity.uid ||
            "user_id" in claims && claims.requiredString("user_id") != identity.uid
        ) malformed()
        val lookup = identityRequest("lookup", buildJsonObject { put("idToken", idToken) })
        val user = (lookup["users"] as? JsonArray)?.singleOrNull() as? JsonObject ?: malformed()
        if (user.requiredString("localId") != identity.uid) malformed()
    }

    // Use the caller's gate context, including during a nested sync or restore.
    internal suspend fun <T> guarded(identity: FirebaseIdentity, block: suspend () -> T): T =
        gate.withExclusive {
            checkCurrent(identity)
            val result = try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                checkCurrent(identity)
                if (error is SecureTokenStoreException) {
                    throw SecureTokenStoreException("Firebase credential storage failed")
                }
                throw error
            }
            checkCurrent(identity)
            result
        }

    private suspend fun checkCurrent(identity: FirebaseIdentity) {
        currentCoroutineContext().ensureActive()
        if (!isCurrent(identity)) throw FirebaseException(FirebaseFailure.STALE)
        currentCoroutineContext().ensureActive()
    }

    private suspend fun identityRequest(action: String, body: JsonObject): JsonObject =
        client.request(
            FirebaseService.IDENTITY,
            "v1/accounts:$action",
            payload = body.toString().encodeToByteArray(),
        ).authResult()

    private fun FirebaseReply.authResult(): JsonObject {
        if (status in 200..299) return json()
        if (status != 400 && status != 401) throw FirebaseException(FirebaseFailure.DENIED)
        val error = json()["error"] as? JsonObject ?: malformed()
        val failure = when (error.requiredString("message").substringBefore(" :")) {
            "INVALID_LOGIN_CREDENTIALS", "INVALID_EMAIL", "EMAIL_NOT_FOUND", "INVALID_PASSWORD", "USER_DISABLED",
            "INVALID_ID_TOKEN", "TOKEN_EXPIRED", "INVALID_REFRESH_TOKEN", "USER_NOT_FOUND",
            "CREDENTIAL_TOO_OLD_LOGIN_AGAIN", "INVALID_GRANT" -> FirebaseFailure.REJECTED
            "TOO_MANY_ATTEMPTS_TRY_LATER", "INTERNAL_ERROR" -> FirebaseFailure.TEMPORARY
            else -> FirebaseFailure.DENIED
        }
        throw FirebaseException(failure)
    }
}

private val tokenPart = Regex("[A-Za-z0-9_-]+")
