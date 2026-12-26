package com.udnahc.opentasks.data.auth

import com.udnahc.opentasks.data.settings.AccountStateStore
import com.udnahc.opentasks.data.sync.PocketBaseImageStore
import com.udnahc.opentasks.data.sync.PocketBaseNamespace
import com.udnahc.opentasks.data.sync.PocketBaseRecordGateway
import com.udnahc.opentasks.data.sync.PocketBaseTransaction
import com.udnahc.opentasks.data.sync.SyncBackend
import com.udnahc.opentasks.data.sync.SyncPassContext
import com.udnahc.opentasks.data.sync.pocketBaseMarker
import io.ktor.client.HttpClient
import kotlinx.serialization.json.JsonObject

internal class PocketBaseSessionFactory(
    private val stateStore: AccountStateStore,
    private val tokenStore: AuthTokenStore,
    private val gate: AccountMutationGate,
    private val clientFactory: () -> HttpClient,
) : BackendSessionFactory, BackendSetup {
    override suspend fun testConnection(origin: String): BackendConfig.PocketBase {
        val canonical = try {
            canonicalPocketBaseOrigin(origin)
        } catch (_: IllegalArgumentException) {
            accountFailure(AccountFailure.UNSUPPORTED)
        }
        return try {
            PocketBaseClient(canonical, clientFactory()).use { it.capabilities() }
        } catch (error: BackendException) {
            when (error.failure) {
                BackendFailure.CONNECTIVITY, BackendFailure.TEMPORARY -> accountFailure(AccountFailure.UNAVAILABLE)
                else -> accountFailure(AccountFailure.UNSUPPORTED)
            }
        }
    }

    override fun open(
        config: BackendConfig, epoch: Long, slot: BackendSlot, binding: CacheBinding?,
        transition: AccountTransition?, uid: String?,
    ): PocketBaseSessionProvider {
        require(config is BackendConfig.PocketBase && config.instanceId.length == 32 && epoch > 0)
        require(if (uid == null) slot == BackendSlot.PENDING else config.binding(uid, epoch).isValidPocketBaseBinding())
        config.checkBoundary(binding, transition, epoch, uid)
        return PocketBaseSessionProvider(
            config, PocketBaseClient(config.origin, clientFactory()), stateStore, tokenStore, gate,
            epoch, slot, binding, transition, uid,
        )
    }
}

internal fun AccountTransition.targetsPocketBase(owner: CacheBinding): Boolean =
    remoteMode == owner.mode && canonicalEndpoint == owner.canonicalEndpoint &&
        serverInstanceId == owner.serverInstanceId && capabilityVersion == owner.capabilityVersion &&
        boundaryEpoch == owner.boundaryEpoch && destinationAccountId == owner.accountId

private fun BackendConfig.PocketBase.checkBoundary(
    binding: CacheBinding?, transition: AccountTransition?, epoch: Long, uid: String?,
) {
    if (binding != null && !binding.isValidLocalBinding()) {
        require(matches(binding))
        if (binding.boundaryEpoch == epoch) require(binding.accountId == uid)
    }
    if (transition != null) {
        require(transition.targetsPocketBase(this.binding(requireNotNull(uid), epoch)))
        if (transition.purpose == AccountTransitionPurpose.LOCAL_UPLOAD) {
            require(!transition.importId.isNullOrBlank() && !transition.sourceDigest.isNullOrBlank())
        } else {
            require(transition.importId == null && transition.sourceDigest == null)
        }
    }
}

internal class PocketBaseSessionProvider(
    private val config: BackendConfig.PocketBase,
    private val client: PocketBaseClient,
    private val stateStore: AccountStateStore,
    tokenStore: AuthTokenStore,
    gate: AccountMutationGate,
    private val epoch: Long,
    private var slot: BackendSlot,
    private var binding: CacheBinding?,
    private var transition: AccountTransition?,
    private var uid: String?,
) : BackendSessionProvider {
    private var closed = false
    private val auth = PocketBaseAuthenticator(config, client, tokenStore, gate, stateStore, { this.transition }) { identity ->
        !closed && identity.epoch == epoch && identity.slot == slot && (uid == null || identity.uid == uid) &&
            stateStore.readCacheBinding() == binding && stateStore.readTransition() == transition
    }
    override lateinit var session: PocketBaseSession
        private set

    override suspend fun signIn(email: String, password: String) {
        check(!closed && slot == BackendSlot.PENDING && !this::session.isInitialized)
        session = auth.signIn(email, password, epoch, uid)
        uid = session.uid
    }

    override fun restore() {
        check(!closed && !this::session.isInitialized)
        session = auth.restore(requireNotNull(uid), epoch, slot)
    }

    override fun ownsPending(raw: String?): Boolean =
        !closed && slot == BackendSlot.PENDING && this::session.isInitialized && session.ownsCredential(raw)

    override fun advance(binding: CacheBinding?, transition: AccountTransition?) {
        check(!closed)
        config.checkBoundary(binding, transition, epoch, uid)
        this.binding = binding
        this.transition = transition
        if (this::session.isInitialized) session.advance(transition)
    }

    override fun activate(destination: CacheBinding): SyncPassContext {
        require(!closed && destination == session.binding)
        session.checkActivation()
        advance(destination, null)
        slot = BackendSlot.ACTIVE
        session = session.asActive()
        return SyncPassContext(session, destination.syncOwner())
    }

    override fun close() {
        if (closed) return
        closed = true
        client.close()
    }
}

internal class PocketBaseSession(
    private val auth: PocketBaseAuthenticator,
    private val identity: PocketBaseIdentity,
    transition: AccountTransition?,
    initial: PocketBaseToken? = null,
) : BackendSession {
    override val binding = auth.config.binding(requireNotNull(identity.uid), identity.epoch)
    override var namespace = PocketBaseNamespace(this, transition?.importId, transition?.sourceDigest)
        private set
    private var cached = initial
    private var rejected = false

    fun advance(transition: AccountTransition?) {
        if (namespace.importId != transition?.importId || namespace.digest != transition?.sourceDigest) {
            namespace = PocketBaseNamespace(this, transition?.importId, transition?.sourceDigest)
        }
    }

    fun asActive(): PocketBaseSession =
        if (identity.slot == BackendSlot.ACTIVE) this
        else PocketBaseSession(auth, identity.copy(slot = BackendSlot.ACTIVE), null, cached)

    fun checkActivation() = namespace.checkActivation(cached?.marker)

    override fun stores(importId: String?, unclaimed: Boolean): SyncBackend {
        val gateway = PocketBaseRecordGateway(this, importId, unclaimed)
        return SyncBackend(
            gateway, PocketBaseTransaction(this, gateway, importId), PocketBaseImageStore(this, gateway, importId),
        )
    }

    override fun ownsCredential(raw: String?): Boolean = raw != null && cached?.encode(binding) == raw

    override suspend fun refresh() = auth.guarded(identity) {
        renew()
        Unit
    }

    // The reentrant account gate serializes both token rotation and sequence advancement.
    private suspend fun renew(): PocketBaseToken {
        if (rejected) throw BackendException(BackendFailure.REJECTED)
        val raw = auth.raw(identity) ?: throw BackendException(BackendFailure.REJECTED)
        if (cached != null && !ownsCredential(raw)) stalePocketBase()
        val token = PocketBaseToken.read(binding, raw)
        val verified = rejectIfCurrent(raw) { auth.renew(identity, raw, token) }
        auth.replace(identity, raw, verified)
        cached = verified
        return verified
    }

    private suspend fun <T> rejectIfCurrent(raw: String, block: suspend () -> T): T = try {
        block()
    } catch (error: BackendException) {
        if (error.failure == BackendFailure.REJECTED) {
            auth.replace(identity, raw, null)
            rejected = true
            cached = null
        }
        throw error
    }

    private suspend fun <T> send(
        importId: String?, action: String, block: suspend (PocketBaseToken) -> T,
    ): T {
        if (rejected) throw BackendException(BackendFailure.REJECTED)
        if (namespace.importId != importId) stalePocketBase()
        val current = cached?.takeIf { it.fresh() }
        // Each pass starts with state. A cold or proactive renewal already checks the destination before sending its token.
        if (action == "state" && current != null) auth.checkDestination(identity)
        val token = current ?: renew()
        namespace.checkAccess(action, token.marker)
        val raw = token.encode(binding)
        return rejectIfCurrent(raw) {
            auth.exchange(identity, raw) { block(token) }
        }
    }

    suspend fun sync(
        action: String, importId: String?, fields: JsonObject = JsonObject(emptyMap()), file: ByteArray? = null,
    ): JsonObject = auth.guarded(identity) {
        val result = send(importId, action) { token ->
            auth.client.sync(binding, token, action, importId, fields, file)
        }
        val token = requireNotNull(cached)
        val sequence = decimal(result.requiredString("sequence"))
        val marker = if (action in markerActions) {
            pocketBaseMarker(result, importId, namespace.digest, stateQuery = action == "state")
        } else token.marker
        if (sequence > token.sequence || marker != token.marker) {
            val next = PocketBaseToken(token.token, sequence, marker)
            auth.replace(identity, token.encode(binding), next)
            cached = next
        }
        result
    }

    suspend fun download(importId: String?, fields: JsonObject): FirebaseReply = auth.guarded(identity) {
        send(importId, "download") { token -> auth.client.download(binding, token, importId, fields) }
    }

    private companion object {
        val markerActions = setOf("state", "reserve", "ready")
    }
}
