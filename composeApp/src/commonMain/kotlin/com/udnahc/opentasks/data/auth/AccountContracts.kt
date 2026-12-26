package com.udnahc.opentasks.data.auth

import com.udnahc.opentasks.data.model.SyncOwner
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Non-secret identity for the account UI. */
@Serializable
data class AuthenticatedAccount(
    val accountId: String,
    val email: String? = null,
    val displayName: String? = null,
    @kotlinx.serialization.Transient
    val destinationChanged: Boolean = false,
)

@Serializable
enum class CacheMode {
    POCKETBASE, // Omitted mode on older installations. Never an active cache.
    FIREBASE,
    LOCAL_ONLY,
    POCKETBASE_V1,
}

val CacheMode.isRemote: Boolean get() = this == CacheMode.FIREBASE || this == CacheMode.POCKETBASE_V1

const val LOCAL_CACHE_OWNER_ID = "__opentasks_local__"

/** The durable proof that the one local cache belongs to one account boundary. */
@Serializable
data class CacheBinding(
    val canonicalEndpoint: String,
    val serverInstanceId: String,
    val accountId: String,
    val capabilityVersion: Int,
    val boundaryEpoch: Long,
    val mode: CacheMode = CacheMode.POCKETBASE,
)

/**
 * The non-secret account boundary carried by authenticated data and platform
 * work.  It deliberately contains no access token, password, or other
 * credential material.
 */
@Serializable
data class AccountBoundary(
    val canonicalEndpoint: String,
    val serverInstanceId: String,
    val accountId: String,
    val capabilityVersion: Int,
    val boundaryEpoch: Long,
    val mode: CacheMode = CacheMode.POCKETBASE,
) {
    fun matches(binding: CacheBinding): Boolean =
        canonicalEndpoint == binding.canonicalEndpoint &&
            serverInstanceId == binding.serverInstanceId &&
            accountId == binding.accountId &&
            capabilityVersion == binding.capabilityVersion &&
            boundaryEpoch == binding.boundaryEpoch &&
            mode == binding.mode
}

fun CacheBinding.asAccountBoundary(): AccountBoundary = AccountBoundary(
    canonicalEndpoint = canonicalEndpoint,
    serverInstanceId = serverInstanceId,
    accountId = accountId,
    capabilityVersion = capabilityVersion,
    boundaryEpoch = boundaryEpoch,
    mode = mode,
)

fun CacheBinding.isValidLocalBinding(): Boolean =
    mode == CacheMode.LOCAL_ONLY &&
        canonicalEndpoint.isEmpty() &&
        serverInstanceId.isEmpty() &&
        accountId == LOCAL_CACHE_OWNER_ID &&
        capabilityVersion == 0 &&
        boundaryEpoch > 0L

fun CacheBinding.isValidFirebaseBinding(): Boolean =
    mode == CacheMode.FIREBASE && canonicalEndpoint == serverInstanceId &&
        canonicalEndpoint.matches(firebaseProjectIdPattern) &&
        accountId != LOCAL_CACHE_OWNER_ID && accountId.isFirebaseUid() &&
        capabilityVersion == 1 && boundaryEpoch > 0

internal fun String.isFirebaseUid(): Boolean = length <= 128 &&
    runCatching { firebaseSegment(this) }.isSuccess

fun CacheBinding.isValidPocketBaseBinding(): Boolean =
    mode == CacheMode.POCKETBASE_V1 && capabilityVersion == 1 && boundaryEpoch > 0 &&
        accountId != LOCAL_CACHE_OWNER_ID && accountId.matches(pocketBaseIdPattern) &&
        serverInstanceId.matches(pocketBaseIdPattern) &&
        runCatching { canonicalPocketBaseOrigin(canonicalEndpoint) }.getOrNull() == canonicalEndpoint

fun CacheBinding.isValidRemoteBinding(): Boolean = isValidFirebaseBinding() || isValidPocketBaseBinding()

// Preserve existing HTTPS owners. The HTTP marker contains @, forbidden in a canonical authority.
internal const val POCKETBASE_HTTP_PREFIX = "pb1:http@"

internal fun CacheBinding.syncOwner(): SyncOwner {
    require(isValidRemoteBinding())
    val namespace = when {
        mode == CacheMode.FIREBASE -> canonicalEndpoint
        canonicalEndpoint.startsWith("http://") -> "$POCKETBASE_HTTP_PREFIX${canonicalEndpoint.removePrefix("http://")}|$serverInstanceId"
        else -> "pb1:${canonicalEndpoint.removePrefix("https://")}|$serverInstanceId"
    }
    return SyncOwner(namespace, accountId, boundaryEpoch)
}

internal fun AccountBoundary.syncOwner(): SyncOwner =
    CacheBinding(canonicalEndpoint, serverInstanceId, accountId, capabilityVersion, boundaryEpoch, mode).syncOwner()

fun CacheBinding.isValidActiveBinding(): Boolean =
    isValidLocalBinding() || isValidRemoteBinding()

@Serializable
enum class AccountTransitionPurpose {
    ACCOUNT_CHANGE,
    LOCAL_CLEAR,
    LOCAL_AUTHORITATIVE_REPLACEMENT,
    LEGACY_RESET,
    FIREBASE_CHANGE,
    LOCAL_UPLOAD,
}

@Serializable
enum class AccountTransitionPhase {
    PREPARED,
    NEEDS_ACTIVATION,
    PRE_RESET,
    FILES_PENDING,
    REMOTE_DELETE_PENDING,
    EXACT_SEED_PENDING,
    CLAIM_PENDING,
}

/** Durable crash-recovery marker. The marker is never allowed to authorize task UI. */
@Serializable
data class AccountTransition(
    val sourceAccountId: String,
    val destinationAccountId: String,
    val canonicalEndpoint: String,
    val serverInstanceId: String,
    val capabilityVersion: Int,
    val boundaryEpoch: Long,
    val phase: AccountTransitionPhase,
    val purpose: AccountTransitionPurpose = AccountTransitionPurpose.ACCOUNT_CHANGE,
    val sourceEpoch: Long? = null,
    val importId: String? = null,
    val sourceDigest: String? = null,
    val mode: CacheMode? = null,
) {
    // Only these two purposes identified Firebase before the transition carried a mode.
    val remoteMode: CacheMode? get() = when (purpose) {
        AccountTransitionPurpose.FIREBASE_CHANGE, AccountTransitionPurpose.LOCAL_UPLOAD ->
            (mode ?: CacheMode.FIREBASE).takeIf { it.isRemote }
        else -> null
    }
}

enum class AccountSessionFreshness {
    ONLINE,
    OFFLINE,
}

enum class AccountReauthenticationReason {
    AUTHENTICATION_REJECTED,
    TOKEN_UNAVAILABLE,
    CACHE_BINDING_MISSING,
    CACHE_BINDING_MISMATCH,
    CAPABILITY_MISMATCH,
    LEGACY_CACHE_OWNERSHIP_UNPROVEN,
    PERSISTED_STATE_INVALID,
    DESTINATION_CHANGED,
}

sealed interface AccountSessionState {
    data object Restoring : AccountSessionState

    data object SignedOut : AccountSessionState

    data class LegacyBlocked(val unsyncedRows: Int?, val pendingFiles: Int?) : AccountSessionState

    data class Authenticated(
        val account: AuthenticatedAccount,
        val binding: CacheBinding,
        val freshness: AccountSessionFreshness,
    ) : AccountSessionState

    data class LocalOnly(
        val binding: CacheBinding,
    ) : AccountSessionState

    data class Transitioning(val transition: AccountTransition) : AccountSessionState

    data class ReauthenticationRequired(
        val account: AuthenticatedAccount?,
        val reason: AccountReauthenticationReason,
        val canonicalEndpoint: String? = null,
        val binding: CacheBinding? = null,
    ) : AccountSessionState
}

fun AccountSessionState.activeBindingOrNull(): CacheBinding? = when (this) {
    is AccountSessionState.Authenticated -> binding.takeIf { it.isValidRemoteBinding() && account.accountId == it.accountId }
    is AccountSessionState.LocalOnly -> binding.takeIf { it.isValidLocalBinding() }
    else -> null
}

fun AccountSessionState.authenticatedAccountOrNull(): AuthenticatedAccount? =
    (this as? AccountSessionState.Authenticated)?.account

/**
 * Stores only provider credentials and their non-secret boundary. Passwords are never represented by this
 * contract and are therefore never eligible for persistence.
 */
enum class TokenStorageWarning {
    OWNER_ONLY_FILE,
}

interface AuthTokenStore {
    val storageWarning: TokenStorageWarning?
        get() = null

    suspend fun readActiveToken(): String?
    suspend fun writeActiveToken(token: String)
    suspend fun clearActiveToken()

    suspend fun readPendingToken(): String?
    suspend fun writePendingToken(token: String)
    suspend fun clearPendingToken()

    /** Repeating promotion after a crash is safe and has no additional effect. */
    suspend fun promotePendingToken()

    suspend fun clearAllTokens()
}

class SecureTokenStoreException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

interface AccountMutationGate {
    suspend fun <T> withExclusive(block: suspend () -> T): T
}

/** One process-wide serialization boundary for account and cache mutations. */
class MutexAccountMutationGate : AccountMutationGate {
    private val mutex = Mutex()

    override suspend fun <T> withExclusive(block: suspend () -> T): T {
        val heldGate = currentCoroutineContext()[HeldAccountMutationGate]
        if (heldGate?.gate === this) return block()
        return mutex.withLock {
            withContext(HeldAccountMutationGate(this)) { block() }
        }
    }

    private class HeldAccountMutationGate(
        val gate: MutexAccountMutationGate,
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<HeldAccountMutationGate>
    }
}
