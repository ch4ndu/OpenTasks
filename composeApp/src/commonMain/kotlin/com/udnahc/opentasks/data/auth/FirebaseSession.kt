package com.udnahc.opentasks.data.auth

import com.udnahc.opentasks.data.sync.FirebaseImageStore
import com.udnahc.opentasks.data.sync.FirebaseNamespace
import com.udnahc.opentasks.data.sync.FirebaseRecordGateway
import com.udnahc.opentasks.data.sync.FirebaseTransaction
import com.udnahc.opentasks.data.sync.SyncBackend
import io.ktor.http.ContentType
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

internal class FirebaseTokens(val idToken: String, val refreshToken: String, expiresIn: String) {
    private val issued = TimeSource.Monotonic.markNow()
    private val lifetime = expiresIn.toLongOrNull()?.takeIf { it > 0 }?.seconds ?: malformed()

    init {
        if (idToken.any { it.code !in 33..126 }) malformed()
    }

    fun fresh(): Boolean = issued.elapsedNow() + 60.seconds < lifetime
}

internal class FirebaseSession(
    private val auth: FirebaseAccountAuthenticator,
    private val identity: FirebaseIdentity,
    initial: FirebaseTokens? = null,
) : BackendSession {
    val options = auth.client.options
    override val binding = options.config.binding(requireNotNull(identity.uid), identity.generation)
    override val namespace: FirebaseNamespace = FirebaseNamespace(this)
    private val pending = identity.slot == FirebaseSlot.PENDING
    private val refreshLock = Mutex()
    private var cached = initial
    private var refreshCredential = initial?.refreshToken
    private var rejected = false

    init {
        require(identity.projectId == options.projectId)
    }

    override fun stores(importId: String?, unclaimed: Boolean) = SyncBackend(
        FirebaseRecordGateway(this, unclaimed), FirebaseTransaction(this), FirebaseImageStore(this),
    )

    override fun ownsCredential(raw: String?): Boolean {
        val credential = FirebaseCredential.decode(raw) ?: return false
        return credential.owner.projectId == identity.projectId && credential.owner.uid == uid &&
            credential.owner.epoch == epoch && credential.refreshToken == refreshCredential
    }

    internal fun asActive(): FirebaseSession =
        if (pending) FirebaseSession(auth, identity.copy(slot = FirebaseSlot.ACTIVE), cached) else this

    override suspend fun refresh() = auth.guarded(identity) {
        refreshLock.withLock {
            if (rejected) throw FirebaseException(FirebaseFailure.REJECTED)
            renew()
            Unit
        }
    }

    suspend fun request(
        service: FirebaseService,
        path: String,
        body: ByteArray? = null,
        type: ContentType = ContentType.Application.Json,
        limit: Int = 64 * 1024,
        delete: Boolean = false,
        retryRead: Boolean = false,
    ): FirebaseReply = auth.guarded(identity) {
        require(service == FirebaseService.FIRESTORE || service == FirebaseService.STORAGE)
        val query = service == FirebaseService.FIRESTORE && path.endsWith(":runQuery")
        require(!retryRead || (!delete && (body == null || query)))
        // Keep credential rotation outside the read retry. The caller already holds the account gate.
        suspend fun token() = refreshLock.withLock {
            if (rejected) throw FirebaseException(FirebaseFailure.REJECTED)
            cached?.takeIf { it.fresh() }?.idToken ?: renew()
        }
        suspend fun send(idToken: String): FirebaseReply {
            val reply = auth.guarded(identity) {
                auth.client.request(service, path, idToken, body, type, limit, delete)
            }
            if (reply.status == 401) refreshLock.withLock {
                if (cached?.idToken == idToken) cached = null
            }
            return reply
        }
        val initial = token()
        try {
            val reply = send(initial)
            if (!retryRead || reply.status != 401) return@guarded reply
        } catch (error: FirebaseException) {
            if (!retryRead || (error.failure != FirebaseFailure.CONNECTIVITY && error.failure != FirebaseFailure.TEMPORARY)) {
                throw error
            }
        }
        send(token())
    }

    private suspend fun renew(): String {
        val store = auth.store
        val credential = auth.guarded(identity) {
            auth.readCredential(identity)
        }?.takeIf { it.isNotBlank() } ?: throw FirebaseException(FirebaseFailure.REJECTED)

        if (refreshCredential != null && refreshCredential != credential) throw FirebaseException(FirebaseFailure.STALE)
        val renewed = try {
            auth.refresh(identity, credential)
        } catch (error: FirebaseException) {
            if (error.failure == FirebaseFailure.REJECTED) {
                auth.guarded(identity) {
                    if (auth.readCredential(identity) != credential) throw FirebaseException(FirebaseFailure.STALE)
                    rejected = true
                    cached = null
                    if (pending) store.clearPendingToken() else store.clearActiveToken()
                }
            }
            throw error
        }
        auth.guarded(identity) {
            if (auth.readCredential(identity) != credential) throw FirebaseException(FirebaseFailure.STALE)
            if (credential != renewed.refreshToken) auth.writeCredential(identity, renewed.refreshToken)
        }
        refreshCredential = renewed.refreshToken
        cached = renewed
        return renewed.idToken
    }
}
