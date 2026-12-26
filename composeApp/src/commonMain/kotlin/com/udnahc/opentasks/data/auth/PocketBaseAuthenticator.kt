package com.udnahc.opentasks.data.auth

import com.udnahc.opentasks.data.extensions.nowUtcMillis
import com.udnahc.opentasks.data.settings.AccountStateStore
import com.udnahc.opentasks.data.sync.FirebaseMarker
import com.udnahc.opentasks.data.sync.pocketBaseMarker
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

// Keep the observed lower bound with this exact credential across process death and slot promotion.
internal class PocketBaseToken(val token: String, val sequence: Long, val marker: FirebaseMarker? = null) {
    private val expUtcMillis: Long? = parseJwtExpUtcMillis(token)

    init {
        if (token.isEmpty() || token.any { it.code !in 33..126 } || sequence < 0) malformed()
    }

    fun fresh(nowMillis: Long = nowUtcMillis()): Boolean =
        expUtcMillis == null || nowMillis + REFRESH_LEAD_MILLIS < expUtcMillis

    fun encode(binding: CacheBinding) = BackendCredential(binding.syncOwner(), "$sequence\n$token").encode()

    companion object {
        private const val REFRESH_LEAD_MILLIS = 60_000L

        fun read(binding: CacheBinding, raw: String): PocketBaseToken {
            val stored = BackendCredential.decode(raw) ?: stalePocketBase()
            if (stored.owner != binding.syncOwner()) stalePocketBase()
            val value = stored.refreshToken
            if ('\n' !in value) stalePocketBase()
            return PocketBaseToken(value.substringAfter('\n'), decimal(value.substringBefore('\n')))
        }

        @OptIn(ExperimentalEncodingApi::class)
        private fun parseJwtExpUtcMillis(token: String): Long? {
            val parts = token.split('.')
            if (parts.size != 3) return null
            val expSeconds = try {
                val decoded = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)
                    .decode(parts[1])
                    .decodeToString()
                val obj = Json.parseToJsonElement(decoded) as? JsonObject ?: return null
                (obj["exp"] as? JsonPrimitive)?.longOrNull ?: return null
            } catch (_: Exception) {
                return null
            }
            if (expSeconds <= 0L || expSeconds > Long.MAX_VALUE / 1000L) return null
            return expSeconds * 1000L
        }
    }
}

internal data class PocketBaseIdentity(val uid: String?, val epoch: Long, val slot: BackendSlot)

internal class PocketBaseAuthenticator(
    val config: BackendConfig.PocketBase,
    val client: PocketBaseClient,
    private val store: AuthTokenStore,
    private val gate: AccountMutationGate,
    private val stateStore: AccountStateStore,
    private val transition: () -> AccountTransition?,
    private val isCurrent: suspend (PocketBaseIdentity) -> Boolean,
) : BackendAuthenticator {
    override suspend fun signIn(
        email: String, password: String, generation: Long, expectedUid: String?,
    ): PocketBaseSession {
        val candidate = PocketBaseIdentity(expectedUid, generation, BackendSlot.PENDING)
        return guarded(candidate) {
            val previous = store.readPendingToken()
            checkDestination(candidate)
            val response = exchange(candidate, previous) { client.password(email, password) }
            val uid = response.userId()
            if (expectedUid != null && uid != expectedUid) accountFailure(AccountFailure.INVALID_CREDENTIALS)
            val identity = candidate.copy(uid = uid)
            val binding = config.binding(uid, generation)
            val lowerBound = listOfNotNull(previous, store.readActiveToken())
                .filter { BackendCredential.decode(it)?.owner == binding.syncOwner() }
                .maxOfOrNull { PocketBaseToken.read(binding, it).sequence } ?: 0L
            val verified = verify(identity, previous, response, lowerBound)
            replace(identity, previous, verified)
            PocketBaseSession(this, identity, transition(), verified)
        }
    }

    override fun restore(uid: String, generation: Long, slot: BackendSlot) =
        PocketBaseSession(this, PocketBaseIdentity(uid, generation, slot), transition())

    suspend fun renew(identity: PocketBaseIdentity, previous: String, token: PocketBaseToken): PocketBaseToken {
        checkDestination(identity)
        val response = exchange(identity, previous) { client.refresh(token.token) }
        if (response.userId() != identity.uid) stalePocketBase()
        return verify(identity, previous, response, token.sequence)
    }

    suspend fun checkDestination(identity: PocketBaseIdentity) {
        val destination = guarded(identity) { client.capabilities() }
        if (destination.origin != config.origin) throw BackendException(BackendFailure.DENIED)
        if (destination.instanceId != config.instanceId) {
            throw BackendException(BackendFailure.DENIED, destinationChanged = true)
        }
    }

    private fun JsonObject.userId(): String {
        if ("error" in this) malformed()
        val record = get("record") as? JsonObject ?: malformed()
        if ("collectionName" in record && record["collectionName"] != JsonPrimitive("users")) malformed()
        return record.requiredString("id").takeIf { it.matches(pocketBaseIdPattern) && it != LOCAL_CACHE_OWNER_ID }
            ?: malformed()
    }

    private suspend fun verify(
        identity: PocketBaseIdentity, previous: String?, response: JsonObject, lowerBound: Long,
    ): PocketBaseToken {
        val binding = config.binding(requireNotNull(identity.uid), identity.epoch)
        val settings = stateStore.readBackendSettings()
        val pending = transition()
        val floor = if (settings.rejectedBinding == binding &&
            (stateStore.readCacheBinding() == binding || pending?.targetsPocketBase(binding) == true)
        ) settings.rejectedSequence else 0L
        val token = PocketBaseToken(response.requiredString("token"), maxOf(lowerBound, floor))
        val state = exchange(identity, previous) {
            client.sync(binding, token, "state", pending?.importId)
        }
        val marker = pocketBaseMarker(state, pending?.importId, pending?.sourceDigest)
        return PocketBaseToken(token.token, decimal(state.requiredString("sequence")), marker)
    }

    suspend fun raw(identity: PocketBaseIdentity): String? =
        if (identity.slot == BackendSlot.PENDING) store.readPendingToken() else store.readActiveToken()

    suspend fun replace(identity: PocketBaseIdentity, previous: String?, next: PocketBaseToken?) = guarded(identity) {
        checkSlot(identity, previous)
        val owner = config.binding(requireNotNull(identity.uid), identity.epoch)
        if (next == null && previous != null) {
            rememberRejectedSequence(owner, PocketBaseToken.read(owner, previous).sequence)
            checkSlot(identity, previous)
        }
        val encoded = next?.encode(owner)
        if (previous != encoded) {
            if (identity.slot == BackendSlot.PENDING) {
                if (encoded == null) store.clearPendingToken() else store.writePendingToken(encoded)
            } else {
                if (encoded == null) store.clearActiveToken() else store.writeActiveToken(encoded)
            }
        }
    }

    private suspend fun rememberRejectedSequence(owner: CacheBinding, sequence: Long) {
        val binding = stateStore.readCacheBinding()
        val pending = transition()
        // A detached preview has no durable ownership and cannot replace another library's lower bound.
        if (binding != owner && pending?.targetsPocketBase(owner) != true) return
        val settings = stateStore.readBackendSettings()
        if (settings.rejectedBinding == owner && settings.rejectedSequence >= sequence) return
        stateStore.persistBindingAndTransition(
            binding, pending, settings.copy(rejectedBinding = owner, rejectedSequence = sequence),
        )
    }

    private suspend fun checkSlot(identity: PocketBaseIdentity, previous: String?) {
        if (raw(identity) != previous) stalePocketBase()
        checkCurrent(identity)
    }

    // A late failure has no authority to invalidate a replacement credential either.
    suspend fun <T> exchange(identity: PocketBaseIdentity, previous: String?, block: suspend () -> T): T =
        guarded(identity) {
            checkSlot(identity, previous)
            val result = try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                checkSlot(identity, previous)
                throw error
            }
            checkSlot(identity, previous)
            result
        }

    suspend fun <T> guarded(identity: PocketBaseIdentity, block: suspend () -> T): T = gate.withExclusive {
        checkCurrent(identity)
        val result = try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            checkCurrent(identity)
            if (error is SecureTokenStoreException) throw SecureTokenStoreException("PocketBase credential storage failed")
            throw error
        }
        checkCurrent(identity)
        result
    }

    private suspend fun checkCurrent(identity: PocketBaseIdentity) {
        currentCoroutineContext().ensureActive()
        if (!isCurrent(identity)) stalePocketBase()
        currentCoroutineContext().ensureActive()
    }
}
