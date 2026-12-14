package com.udnahc.opentasks.data.auth

import com.udnahc.opentasks.data.model.SyncOwner
import com.udnahc.opentasks.data.sync.SyncBackend
import com.udnahc.opentasks.data.sync.SyncNamespace
import com.udnahc.opentasks.data.sync.SyncPassContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal enum class BackendSlot { ACTIVE, PENDING }

// Only the secure token store may persist this envelope. Keep the original Firebase wire format.
@Serializable
internal class BackendCredential(val owner: SyncOwner, val refreshToken: String) {
    fun encode(): String {
        require(refreshToken.isNotBlank())
        return owner.prefix() + Json.encodeToString(this)
    }

    companion object {
        private const val FIREBASE = "firebase-v1:"
        private const val POCKETBASE = "pocketbase-v1:"

        private fun SyncOwner.prefix(): String {
            if (projectId.matches(firebaseProjectIdPattern)) {
                require(uid.isFirebaseUid())
                return FIREBASE
            }
            val server = projectId.substringBefore('|')
            val origin = if (server.startsWith(POCKETBASE_HTTP_PREFIX)) {
                "http://" + server.removePrefix(POCKETBASE_HTTP_PREFIX)
            } else {
                "https://" + server.removePrefix("pb1:")
            }
            val instance = projectId.substringAfter('|')
            val binding = CacheBinding(origin, instance, uid, 1, epoch, CacheMode.POCKETBASE_V1)
            require(binding.syncOwner() == this)
            return POCKETBASE
        }

        fun decode(value: String?): BackendCredential? {
            if (value == null || !(value.startsWith(FIREBASE) || value.startsWith(POCKETBASE))) return null
            return try {
                Json.decodeFromString<BackendCredential>(value.substringAfter(':'))
                    .takeIf { it.refreshToken.isNotBlank() && value.startsWith(it.owner.prefix()) }
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}

internal fun interface BackendSetup {
    suspend fun testConnection(origin: String): BackendConfig.PocketBase
}

internal interface BackendAuthenticator {
    suspend fun signIn(email: String, password: String, generation: Long, expectedUid: String? = null): BackendSession
    fun restore(uid: String, generation: Long, slot: BackendSlot): BackendSession
}

internal interface BackendSession {
    val binding: CacheBinding
    val uid: String get() = binding.accountId
    val epoch: Long get() = binding.boundaryEpoch
    val namespace: SyncNamespace
    fun stores(importId: String?, unclaimed: Boolean): SyncBackend
    fun ownsCredential(raw: String?): Boolean
    suspend fun refresh()
}

internal fun interface BackendSessionFactory {
    fun open(
        config: BackendConfig,
        epoch: Long,
        slot: BackendSlot,
        binding: CacheBinding?,
        transition: AccountTransition?,
        uid: String?,
    ): BackendSessionProvider
}

/** One client per candidate or restore. Only activation transfers ownership to the active account. */
internal interface BackendSessionProvider : AutoCloseable {
    val session: BackendSession
    suspend fun signIn(email: String, password: String)
    fun restore()
    fun ownsPending(raw: String?): Boolean
    fun advance(binding: CacheBinding?, transition: AccountTransition?)
    fun activate(destination: CacheBinding): SyncPassContext
}
