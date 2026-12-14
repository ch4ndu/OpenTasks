package com.udnahc.opentasks.data.auth

import com.udnahc.opentasks.data.settings.AccountStateStore
import com.udnahc.opentasks.data.sync.SyncPassContext

internal typealias FirebaseCredential = BackendCredential

internal class FirebaseSessionFactory(
    private val stateStore: AccountStateStore,
    private val tokenStore: AuthTokenStore,
    private val gate: AccountMutationGate,
    private val clientFactory: (FirebaseClientOptions) -> FirebaseClient,
) : BackendSessionFactory {
    override fun open(
        config: BackendConfig, epoch: Long, slot: BackendSlot, binding: CacheBinding?,
        transition: AccountTransition?, uid: String?,
    ): FirebaseSessionProvider {
        require(config is BackendConfig.Firebase && epoch > 0)
        require(if (uid == null) slot == BackendSlot.PENDING else uid.isFirebaseUid())
        if (binding != null && !binding.isValidLocalBinding()) {
            require(config.matches(binding))
            if (binding.boundaryEpoch == epoch) require(binding.accountId == uid)
        }
        if (transition != null) {
            require(transition.remoteMode == config.mode && transition.canonicalEndpoint == config.projectId &&
                transition.serverInstanceId == config.projectId && transition.capabilityVersion == config.capabilityVersion &&
                transition.boundaryEpoch == epoch && transition.destinationAccountId == uid)
        }
        val client = clientFactory(FirebaseClientOptions(config))
        if (client.options.config != config) {
            client.close()
            accountFailure(AccountFailure.UNSUPPORTED)
        }
        return FirebaseSessionProvider(client, stateStore, tokenStore, gate, epoch, slot, binding, transition, uid)
    }
}

// One cancellable client per sign-in attempt or restored session. Only the mutation gate transfers ownership.
internal class FirebaseSessionProvider(
    private val client: FirebaseClient,
    private val stateStore: AccountStateStore,
    tokenStore: AuthTokenStore,
    gate: AccountMutationGate,
    private val epoch: Long,
    private var slot: FirebaseSlot,
    private var binding: CacheBinding?,
    private var transition: AccountTransition?,
    private var uid: String?,
) : BackendSessionProvider {
    private var closed = false
    private val auth = FirebaseAccountAuthenticator(client, tokenStore, gate) { identity ->
        !closed && identity.projectId == client.options.projectId && identity.generation == epoch &&
            identity.slot == slot && (identity.uid == uid || uid == null || identity.uid == null && slot == FirebaseSlot.PENDING) &&
            stateStore.readCacheBinding() == binding && stateStore.readTransition() == transition
    }
    override lateinit var session: FirebaseSession
        private set

    override suspend fun signIn(email: String, password: String) {
        check(slot == BackendSlot.PENDING && !this::session.isInitialized)
        session = auth.signIn(email, password, epoch, uid)
        uid = session.uid
    }

    override fun ownsPending(raw: String?): Boolean =
        slot == FirebaseSlot.PENDING && this::session.isInitialized && session.ownsCredential(raw)

    override fun restore() {
        check(!closed && !this::session.isInitialized)
        session = auth.restore(requireNotNull(uid), epoch, slot)
    }

    override fun advance(binding: CacheBinding?, transition: AccountTransition?) {
        this.binding = binding
        this.transition = transition
    }

    override fun activate(destination: CacheBinding): SyncPassContext {
        require(!closed && destination == session.binding)
        advance(destination, null)
        slot = FirebaseSlot.ACTIVE
        session = session.asActive()
        return SyncPassContext(session, destination.syncOwner())
    }

    override fun close() {
        if (closed) return
        closed = true
        client.close()
    }
}
