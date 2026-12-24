package com.udnahc.opentasks.data.auth

import com.udnahc.opentasks.data.auth.AccountTransitionPhase.CLAIM_PENDING
import com.udnahc.opentasks.data.auth.AccountTransitionPhase.EXACT_SEED_PENDING
import com.udnahc.opentasks.data.auth.AccountTransitionPhase.FILES_PENDING
import com.udnahc.opentasks.data.auth.AccountTransitionPhase.NEEDS_ACTIVATION
import com.udnahc.opentasks.data.auth.AccountTransitionPhase.PRE_RESET
import com.udnahc.opentasks.data.auth.AccountTransitionPurpose.FIREBASE_CHANGE
import com.udnahc.opentasks.data.auth.AccountTransitionPurpose.LEGACY_RESET
import com.udnahc.opentasks.data.auth.AccountTransitionPurpose.LOCAL_CLEAR
import com.udnahc.opentasks.data.auth.AccountTransitionPurpose.LOCAL_UPLOAD
import com.udnahc.opentasks.data.extensions.uuid4
import com.udnahc.opentasks.data.model.SyncOwner
import com.udnahc.opentasks.data.settings.AccountStateStore
import com.udnahc.opentasks.data.sync.FirebaseNamespaceState
import com.udnahc.opentasks.data.sync.ServerSeedExecutor
import com.udnahc.opentasks.data.sync.SyncPassContext
import com.udnahc.opentasks.data.sync.SyncService
import com.udnahc.opentasks.data.sync.findSyncAuthenticationRejected
import com.udnahc.opentasks.data.sync.hasBackendFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlin.time.Clock

private class PreparedUpload(
    val source: CacheBinding,
    val destination: CacheBinding,
    val config: BackendConfig,
    val digest: String,
    val provider: BackendSessionProvider,
)

private class StoredAccount(
    val binding: CacheBinding?,
    val transition: AccountTransition?,
    val active: SyncOwner?,
    val pending: SyncOwner?,
    val lastEpoch: Long,
    val settings: BackendSettings,
) {
    val target = if (transition == null) binding?.takeIf { it.mode.isRemote } else transition.destination()

    fun permits(config: BackendConfig): Boolean =
        target != null && config.matches(target) &&
            settings.active?.sameDestination(config) != false && settings.pending?.sameDestination(config) != false

    fun config(): BackendConfig? = when {
        transition != null -> settings.pending?.takeIf(::permits)
        target != null -> settings.active?.takeIf { settings.pending == null && permits(it) }
        else -> settings.remembered
    }

    fun requireConfig(): BackendConfig = config() ?: accountFailure(AccountFailure.UNCONFIGURED)

    fun nextEpoch(): Long {
        if (lastEpoch == Long.MAX_VALUE) accountFailure(AccountFailure.STORAGE)
        return lastEpoch + 1
    }
}

private fun AccountTransition.destination(): CacheBinding? {
    if (destinationAccountId.isEmpty()) return null
    return CacheBinding(canonicalEndpoint, serverInstanceId, destinationAccountId, capabilityVersion,
        boundaryEpoch, remoteMode ?: return null)
}

private fun AccountTransition.remoteSource(): CacheBinding? {
    if (purpose != FIREBASE_CHANGE || sourceAccountId.isEmpty()) return null
    return CacheBinding(canonicalEndpoint, serverInstanceId, sourceAccountId, capabilityVersion,
        sourceEpoch ?: return null, remoteMode ?: return null)
}

private fun Throwable.isDestinationChange(): Boolean =
    this is BackendException && failure == BackendFailure.DENIED && destinationChanged

internal class AccountRepositoryImpl(
    private val tokenStore: AuthTokenStore,
    private val stateStore: AccountStateStore,
    private val cacheInspector: AccountCacheInspectorContract,
    private val cacheResetter: AccountCacheResetterContract,
    private val mutationGate: AccountMutationGate,
    private val syncService: SyncService,
    private val seedExecutor: ServerSeedExecutor,
    private val cancelAccountReminders: suspend () -> Unit,
    private val sessionFactory: BackendSessionFactory,
    private val backendSetup: BackendSetup,
) : AccountRepository {
    private data class SessionSnapshot(
        val session: AccountSessionState,
        val pendingInitialRestore: CompletableDeferred<AccountBoundary?>?,
    )

    private val snapshot = MutableStateFlow(
        SessionSnapshot(AccountSessionState.Restoring, CompletableDeferred()),
    )

    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    override val sessionState: StateFlow<AccountSessionState> = object : StateFlow<AccountSessionState> {
        override val value: AccountSessionState get() = snapshot.value.session
        override val replayCache: List<AccountSessionState> get() = listOf(value)
        override suspend fun collect(collector: FlowCollector<AccountSessionState>): Nothing {
            snapshot.map { it.session }.distinctUntilChanged().collect(collector)
            error("StateFlow collection terminated unexpectedly")
        }
    }
    private val pass = MutableStateFlow<SyncPassContext?>(null)
    private var active: BackendSessionProvider? = null
    private var prepared: PreparedUpload? = null

    override fun captureOrAwaitInitialRestoreBoundary(): Deferred<AccountBoundary?> {
        val current = snapshot.value
        current.session.activeBindingOrNull()?.asAccountBoundary()?.let { return CompletableDeferred(it) }
        if (current.session is AccountSessionState.Restoring) {
            current.pendingInitialRestore?.let { return it }
        }
        return CompletableDeferred(null)
    }

    internal fun activePass(): SyncPassContext? = pass.value?.takeIf {
        val current = snapshot.value.session as? AccountSessionState.Authenticated ?: return@takeIf false
        it.boundary.matches(current.binding)
    }

    internal suspend fun onDestinationChanged(expected: SyncPassContext, changed: Boolean) {
        mutationGate.withExclusive {
            val current = snapshot.value.session as? AccountSessionState.Authenticated ?: return@withExclusive
            if (current.account.destinationChanged == changed || activePass() !== expected ||
                stateStore.readCacheBinding() != current.binding || stateStore.readTransition() != null
            ) return@withExclusive
            val updated = current.copy(account = current.account.copy(destinationChanged = changed))
            snapshot.update { it.copy(session = updated) }
        }
    }

    internal suspend fun onAuthenticationRejected(expected: SyncPassContext): Boolean = mutationGate.withExclusive {
        val current = snapshot.value.session as? AccountSessionState.Authenticated ?: return@withExclusive false
        if (activePass() !== expected || stateStore.readCacheBinding() != current.binding ||
            stateStore.readTransition() != null) return@withExclusive false
        val credential = tokenStore.readActiveToken()
        if (credential != null && !expected.session.ownsCredential(credential)) return@withExclusive false
        reauthentication(current.binding, AccountReauthenticationReason.AUTHENTICATION_REJECTED)
        if (credential != null) tokenStore.clearActiveToken()
        true
    }

    private suspend fun <T : AccountSessionState?> runInitialRestoreAttempt(
        block: suspend () -> T,
    ): T {
        val attempt = snapshot.value.pendingInitialRestore
        var restoredBoundary: AccountBoundary? = null
        return try {
            val result = block()
            restoredBoundary = result?.activeBindingOrNull()?.asAccountBoundary()
            result
        } finally {
            if (attempt != null) {
                snapshot.update { current ->
                    if (current.pendingInitialRestore === attempt) {
                        current.copy(pendingInitialRestore = null)
                    } else {
                        current
                    }
                }
                attempt.complete(restoredBoundary)
            }
        }
    }

    override suspend fun restoreSession(): AccountSessionState = accountAction {
        runInitialRestoreAttempt {
            val stored = classify() ?: return@runInitialRestoreAttempt blockLegacy()
            restore(stored)
        }
    }

    override suspend fun restoreForBoundary(expected: AccountBoundary): AccountSessionState? = accountAction {
        // Repeat inside the gate so a switch between callback validation and restoration cannot start recovery.
        // Stale expected-boundary calls return null without consuming the initial restoration attempt.
        if (AccountBoundaryGuard(stateStore).activeBoundary() != expected) return@accountAction null
        runInitialRestoreAttempt {
            val stored = classify() ?: return@runInitialRestoreAttempt null
            if (stored.transition != null || stored.binding?.asAccountBoundary() != expected) {
                return@runInitialRestoreAttempt null
            }
            restore(stored)
        }
    }

    override suspend fun startLocalOnly(): AccountSessionState = accountAction {
        val stored = requireStable()
        val binding = stored.binding
        if (binding != null && !binding.isValidLocalBinding()) accountFailure(AccountFailure.PENDING_CHANGES)
        if (binding != null) return@accountAction publish(AccountSessionState.LocalOnly(binding))
        val local = CacheBinding("", "", LOCAL_CACHE_OWNER_ID, 0, stored.nextEpoch(), CacheMode.LOCAL_ONLY)
        stateStore.writeCacheBinding(local)
        publish(AccountSessionState.LocalOnly(local))
    }

    override suspend fun clearLocalData(): AccountSessionState = accountAction {
        val stored = requireStable()
        val local = requireLocal(stored)
        val marker = AccountTransition(
            LOCAL_CACHE_OWNER_ID, "", "", "", 0, stored.nextEpoch(), PRE_RESET, LOCAL_CLEAR, local.boundaryEpoch,
        )
        begin(local, marker)
        reset(marker)
    }

    override suspend fun resetLegacyCache(): AccountSessionState = accountAction {
        if (snapshot.value.session !is AccountSessionState.LegacyBlocked || classify() != null) {
            accountFailure(AccountFailure.SOURCE_CHANGED)
        }
        val epoch = try {
            // A foreign credential cannot turn a known remote library or import into a resettable legacy cache.
            val binding = stateStore.readCacheBinding()
            if (binding?.isValidRemoteBinding() == true) accountFailure(AccountFailure.UNSUPPORTED)
            val transition = stateStore.readTransition()
            if (transition?.remoteMode != null) accountFailure(AccountFailure.UNSUPPORTED)
            maxOf(
                stateStore.readLastBoundaryEpoch(),
                binding?.boundaryEpoch ?: 0L,
                transition?.boundaryEpoch ?: 0L,
            )
        } catch (_: SecureTokenStoreException) {
            Clock.System.now().toEpochMilliseconds()
        }
        if (epoch == Long.MAX_VALUE) accountFailure(AccountFailure.STORAGE)
        val marker = AccountTransition("", "", "", "", 0, epoch + 1, PRE_RESET, LEGACY_RESET)
        begin(null, marker, BackendSettings())
        reset(marker)
    }

    override suspend fun getBackendConfig(): BackendConfig? = accountAction { classify()?.config() }

    override suspend fun testBackend(origin: String): BackendConfig.PocketBase = accountAction {
        val canonical = try {
            canonicalPocketBaseOrigin(origin)
        } catch (_: IllegalArgumentException) {
            accountFailure(AccountFailure.UNSUPPORTED)
        }
        val stored = classify() ?: accountFailure(AccountFailure.UNSUPPORTED)
        val target = stored.target
        if (target != null && (!target.isValidPocketBaseBinding() || canonical != target.canonicalEndpoint)) {
            accountFailure(AccountFailure.UNSUPPORTED)
        }
        val tested = backendSetup.testConnection(canonical)
        if (tested.origin != canonical || target != null && !stored.permits(tested)) {
            accountFailure(AccountFailure.UNSUPPORTED)
        }
        tested
    }

    override suspend fun login(email: String, password: String) = signInAccount(null, email, password)

    override suspend fun login(config: BackendConfig, email: String, password: String) =
        signInAccount(config, email, password)

    private suspend fun signInAccount(requested: BackendConfig?, email: String, password: String) = accountAction {
        val stored = requireStable()
        if (stored.binding != null) accountFailure(AccountFailure.PENDING_CHANGES)
        val config = requested ?: stored.requireConfig()
        signIn(stored, config, email, password, stored.nextEpoch()) { candidate ->
            checkNamespace(candidate.session)
            val target = candidate.session.binding
            val marker = change(null, target, target.boundaryEpoch, NEEDS_ACTIVATION)
            begin(target, marker, stored.settings.copy(pending = config))
            activateTransition(target, marker, candidate)
        }
    }

    override suspend fun switchAccount(email: String, password: String): AccountSessionState = accountAction {
        val stored = requireStable()
        val source = requireAuthenticated(stored)
        requireClean(source, final = false)
        val config = stored.requireConfig()
        signIn(stored, config, email, password, stored.nextEpoch()) { candidate ->
            val target = candidate.session.binding
            if (source.accountId == target.accountId) accountFailure(AccountFailure.INVALID_CREDENTIALS)
            checkNamespace(candidate.session)
            finalSync(source)
            val marker = change(source, target, target.boundaryEpoch, PRE_RESET)
            begin(source, marker, stored.settings.copy(pending = config))
            reset(marker, candidate)
        }
    }

    override suspend fun logout(): AccountSessionState = accountAction {
        val stored = requireStable()
        if (stored.binding == null) return@accountAction publish(AccountSessionState.SignedOut)
        val source = requireAuthenticated(stored)
        finalSync(source)
        val marker = change(source, null, stored.nextEpoch(), PRE_RESET)
        begin(source, marker)
        reset(marker)
    }

    override suspend fun reauthenticate(email: String, password: String) = repair(null, email, password)

    override suspend fun reauthenticate(config: BackendConfig, email: String, password: String) =
        repair(config, email, password)

    private suspend fun repair(
        requested: BackendConfig?, email: String, password: String,
    ): AccountSessionState = accountAction {
        val stored = classify() ?: return@accountAction blockLegacy()
        val marker = stored.transition
        val target = stored.target ?: accountFailure(AccountFailure.UNAVAILABLE)
        val config = requested ?: stored.requireConfig()
        if (!stored.permits(config)) accountFailure(AccountFailure.UNSUPPORTED)
        signIn(stored, config, email, password, target.boundaryEpoch, target.accountId) { candidate ->
            if (marker == null) {
                checkNamespace(candidate.session)
                promote(target, null, candidate, config)
            } else {
                begin(stored.binding, marker, stateStore.readBackendSettings().copy(pending = config))
                resume(stored.binding, marker, candidate)
            }
        }
    }

    override suspend fun prepareLocalUpload(email: String, password: String) = previewUpload(null, email, password)

    override suspend fun prepareLocalUpload(config: BackendConfig, email: String, password: String) =
        previewUpload(config, email, password)

    private suspend fun previewUpload(requested: BackendConfig?, email: String, password: String) = accountAction {
        val stored = requireStable()
        val source = requireLocal(stored)
        val config = requested ?: stored.requireConfig()
        signIn(stored, config, email, password, stored.nextEpoch()) { candidate ->
            val destination = candidate.session.binding
            val empty = candidate.session.namespace.isEmpty()
            val inventory = seedExecutor.inventory(config.mode)
            currentCoroutineContext().ensureActive()
            if (empty) prepared = PreparedUpload(source, destination, config, inventory.digest, candidate)
            LocalUploadPreview(AuthenticatedAccount(destination.accountId, email.trim()), inventory.counts, !empty, destination)
        }
    }

    override suspend fun cancelLocalUpload() = accountAction {
        if (stateStore.readTransition() != null) accountFailure(AccountFailure.SETUP_IN_PROGRESS)
        cancelPreview()
    }

    override suspend fun confirmLocalUpload(): Unit = accountAction {
        val upload = prepared ?: accountFailure(AccountFailure.UNAVAILABLE)
        prepared = null
        val candidate = upload.provider
        try {
            val stored = classify() ?: accountFailure(AccountFailure.SOURCE_CHANGED)
            if (stored.transition != null || stored.binding != upload.source ||
                stored.pending != upload.destination.syncOwner() || !candidate.ownsPending(tokenStore.readPendingToken()) ||
                stored.nextEpoch() != upload.destination.boundaryEpoch
            ) accountFailure(AccountFailure.SOURCE_CHANGED)
            seedExecutor.requireSource(upload.digest, upload.destination.mode)
            if (!candidate.session.namespace.isEmpty()) accountFailure(AccountFailure.POPULATED)
            val target = upload.destination
            val marker = AccountTransition(
                LOCAL_CACHE_OWNER_ID, target.accountId, target.canonicalEndpoint, target.serverInstanceId,
                target.capabilityVersion, target.boundaryEpoch, CLAIM_PENDING, LOCAL_UPLOAD,
                upload.source.boundaryEpoch, uuid4(), upload.digest, mode = target.mode,
            )
            begin(upload.source, marker, stored.settings.copy(pending = upload.config, verifiedImportId = null))
            resumeUpload(upload.source, marker, candidate)
        } finally {
            release(candidate)
        }
    }

    private suspend fun restore(stored: StoredAccount): AccountSessionState {
        val binding = stored.binding
        val marker = stored.transition
        if (marker != null) {
            inTransition(marker)
            if (stored.target == null) return reset(marker)
        } else {
            if (stored.pending != null && prepared == null) tokenStore.clearPendingToken()
            if (binding == null) return publish(AccountSessionState.SignedOut)
            if (binding.isValidLocalBinding()) return publish(AccountSessionState.LocalOnly(binding))
        }

        val target = requireNotNull(stored.target)
        val config = stored.config()
            ?: return reauthentication(target, AccountReauthenticationReason.CAPABILITY_MISMATCH)
        val owner = target.syncOwner()
        val slot = when {
            marker != null && stored.pending == owner -> BackendSlot.PENDING
            stored.active == owner -> BackendSlot.ACTIVE
            else -> return reauthentication(target, AccountReauthenticationReason.TOKEN_UNAVAILABLE)
        }
        if (marker == null && activePass()?.owner == owner) return snapshot.value.session
        val provider = sessionFactory.open(config, target.boundaryEpoch, slot, binding, marker, target.accountId)
        return try {
            provider.restore()
            if (provider.session.binding != target) accountFailure(AccountFailure.UNSUPPORTED)
            if (marker != null) return resume(binding, marker, provider)
            val freshness = try {
                checkNamespace(provider.session)
                AccountSessionFreshness.ONLINE
            } catch (error: BackendException) {
                if (error.failure != BackendFailure.CONNECTIVITY) throw error
                AccountSessionFreshness.OFFLINE
            }
            activate(target, provider, freshness)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            when {
                error.isDestinationChange() ->
                    reauthentication(target, AccountReauthenticationReason.DESTINATION_CHANGED)
                error.findSyncAuthenticationRejected() != null ->
                    reauthentication(target, AccountReauthenticationReason.AUTHENTICATION_REJECTED)
                error is BackendException && error.failure == BackendFailure.DENIED ->
                    reauthentication(target, AccountReauthenticationReason.CAPABILITY_MISMATCH)
                else -> throw error
            }
        } finally {
            if (provider !== active) provider.close()
        }
    }

    private suspend fun resume(
        binding: CacheBinding?, marker: AccountTransition, candidate: BackendSessionProvider,
    ): AccountSessionState {
        inTransition(marker)
        return when (marker.purpose) {
            LOCAL_UPLOAD -> resumeUpload(requireNotNull(binding), marker, candidate)
            FIREBASE_CHANGE -> if (marker.phase == NEEDS_ACTIVATION) {
                activateTransition(requireNotNull(binding), marker, candidate)
            } else {
                // A restarted switch must still prove access before replacing the source cache.
                checkNamespace(candidate.session)
                reset(marker, candidate)
            }
            else -> accountFailure(AccountFailure.UNAVAILABLE)
        }
    }

    private suspend fun reset(
        marker: AccountTransition, candidate: BackendSessionProvider? = null,
    ): AccountSessionState {
        val target = marker.destination()
        cancelAccountReminders()
        val files = marker.copy(phase = FILES_PENDING)
        if (marker.phase == PRE_RESET) {
            if (marker.purpose == FIREBASE_CHANGE) {
                val source = stateStore.readCacheBinding() ?: accountFailure(AccountFailure.SOURCE_CHANGED)
                requireClean(source, final = true)
            }
            currentCoroutineContext().ensureActive()
            cacheResetter.replaceCacheWithinMutation(target, files, marker.purpose == LOCAL_CLEAR)
            inTransition(files)
        }
        check(stateStore.readTransition() == files && stateStore.readCacheBinding() == target)
        cacheResetter.clearAttachmentFilesWithinMutation()
        if (target == null) {
            val remembered = if (marker.purpose == FIREBASE_CHANGE) stateStore.readBackendSettings().active else null
            tokenStore.clearAllTokens()
            stateStore.persistBindingAndTransition(null, null, BackendSettings(remembered = remembered))
            return publish(AccountSessionState.SignedOut)
        }
        tokenStore.clearActiveToken()
        val pulling = marker.copy(phase = NEEDS_ACTIVATION)
        begin(target, pulling)
        return activateTransition(target, pulling, requireNotNull(candidate))
    }

    private suspend fun activateTransition(
        target: CacheBinding, marker: AccountTransition, candidate: BackendSessionProvider,
    ): AccountSessionState {
        candidate.advance(target, marker)
        checkNamespace(candidate.session)
        syncService.initialPullWithinMutation(SyncPassContext(candidate.session, target.syncOwner()))
        return promote(target, marker, candidate)
    }

    private suspend fun resumeUpload(
        source: CacheBinding, marker: AccountTransition, candidate: BackendSessionProvider,
    ): AccountSessionState {
        val destination = requireNotNull(marker.destination())
        val operation = requireNotNull(marker.importId)
        val digest = requireNotNull(marker.sourceDigest)
        var current = marker
        candidate.advance(source, current)
        if (marker.phase == CLAIM_PENDING) {
            seedExecutor.requireSource(digest, destination.mode)
            val namespace = candidate.session.namespace
            val remote = namespace.read()
            if (remote == null) {
                try {
                    namespace.reserve(operation)
                } catch (error: BackendException) {
                    if (error.failure !in setOf(BackendFailure.STALE, BackendFailure.CONTENTION, BackendFailure.DENIED)) throw error
                    val observed = namespace.read()
                    if (observed == null && namespace.isEmpty()) throw error
                    if (observed?.importId != operation) lostClaim(source, marker)
                }
            } else if (remote.importId != operation) lostClaim(source, marker)
            current = marker.copy(phase = EXACT_SEED_PENDING)
            begin(source, current)
            candidate.advance(source, current)
        }
        val pass = SyncPassContext(candidate.session, destination.syncOwner(), operation)
        val settings = stateStore.readBackendSettings()
        val config = settings.pending?.takeIf { it.matches(destination) } ?: accountFailure(AccountFailure.SOURCE_CHANGED)
        seedExecutor.resume(pass, digest, verifiedImportId = settings.verifiedImportId) {
            // Keep the proof with the exact frozen source and destination, even if finish loses its reply.
            val stored = classify() ?: accountFailure(AccountFailure.SOURCE_CHANGED)
            if (stored.binding != source || stored.transition != current || stored.target != pass.session.binding ||
                stored.config() != config || candidate.session !== pass.session
            ) accountFailure(AccountFailure.SOURCE_CHANGED)
            val pending = tokenStore.readPendingToken()
            val ownsCredential = if (pending != null) {
                candidate.ownsPending(pending)
            } else {
                pass.session.ownsCredential(tokenStore.readActiveToken())
            }
            if (!ownsCredential) accountFailure(AccountFailure.SOURCE_CHANGED)
            stateStore.persistBindingAndTransition(source, current, stored.settings.copy(verifiedImportId = operation))
        }
        seedExecutor.requireSource(digest, destination.mode)
        cancelAccountReminders()
        return promote(destination, current, candidate)
    }

    private suspend fun lostClaim(source: CacheBinding, marker: AccountTransition): Nothing {
        check(stateStore.readCacheBinding() == source && stateStore.readTransition() == marker)
        tokenStore.clearPendingToken()
        val settings = stateStore.readBackendSettings().copy(pending = null, verifiedImportId = null)
        stateStore.persistBindingAndTransition(source, null, settings)
        publish(AccountSessionState.LocalOnly(source))
        accountFailure(AccountFailure.POPULATED)
    }

    private suspend fun promote(
        target: CacheBinding, marker: AccountTransition?, candidate: BackendSessionProvider,
        repair: BackendConfig? = null,
    ): AccountSessionState {
        val expected = target.syncOwner()
        val binding = stateStore.readCacheBinding()
        val settings = stateStore.readBackendSettings()
        val config = repair ?: requireNotNull(settings.pending)
        check(config.matches(target) && settings.active?.sameDestination(config) != false)
        check(candidate.session.binding == target && stateStore.readTransition() == marker)
        if (marker?.purpose == LOCAL_UPLOAD) {
            check(binding?.isValidLocalBinding() == true && binding.boundaryEpoch == marker.sourceEpoch)
        } else check(binding == target)
        val pending = tokenStore.readPendingToken()
        if (pending != null) {
            check(candidate.ownsPending(pending) && BackendCredential.decode(pending)?.owner == expected)
            tokenStore.promotePendingToken()
            check(tokenStore.readActiveToken() == pending)
        }
        check(candidate.session.ownsCredential(tokenStore.readActiveToken()))
        check(tokenStore.readPendingToken() == null)
        stateStore.persistBindingAndTransition(target, null, BackendSettings(active = config))
        return activate(target, candidate, AccountSessionFreshness.ONLINE)
    }

    private fun activate(
        target: CacheBinding, provider: BackendSessionProvider, freshness: AccountSessionFreshness,
    ): AccountSessionState {
        val next = provider.activate(target)
        disconnect()
        active = provider
        pass.value = next
        return publish(AccountSessionState.Authenticated(AuthenticatedAccount(target.accountId), target, freshness))
    }

    private suspend fun finalSync(source: CacheBinding) {
        requireClean(source, final = false)
        val expected = activePass() ?: accountFailure(AccountFailure.UNAVAILABLE)
        try {
            try {
                expected.session.refresh()
            } catch (error: BackendException) {
                if (error.failure == BackendFailure.DENIED && !error.destinationChanged) {
                    reauthentication(source, AccountReauthenticationReason.CAPABILITY_MISMATCH)
                }
                throw error
            }
            if (!syncService.syncActiveClientWithinMutation()) accountFailure(AccountFailure.RETRY)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            when {
                error.isDestinationChange() ->
                    reauthentication(source, AccountReauthenticationReason.DESTINATION_CHANGED)
                error.findSyncAuthenticationRejected() != null -> onAuthenticationRejected(expected)
            }
            throw error
        }
        if (activePass() !== expected || stateStore.readCacheBinding() != source || stateStore.readTransition() != null) {
            accountFailure(AccountFailure.SOURCE_CHANGED)
        }
        requireClean(source, final = true)
    }

    private suspend fun requireClean(source: CacheBinding, final: Boolean) {
        val snapshot = cacheInspector.inspect(source.syncOwner())
        if (snapshot.reviews != 0 || snapshot.pendingFiles != 0 ||
            final && (snapshot.unsyncedRowCount != 0 || snapshot.pendingOperations != 0)
        ) accountFailure(AccountFailure.PENDING_CHANGES)
    }

    private suspend fun checkNamespace(session: BackendSession) {
        val namespace = session.namespace
        when (namespace.read()?.state) {
            FirebaseNamespaceState.IMPORTING -> accountFailure(AccountFailure.SETUP_IN_PROGRESS)
            FirebaseNamespaceState.READY -> Unit
            null -> if (!namespace.isEmpty()) accountFailure(AccountFailure.UNSUPPORTED)
        }
    }

    // Nothing here may repair, clean or authenticate a cache before its owner is known.
    private suspend fun classify(): StoredAccount? {
        val binding: CacheBinding?
        val marker: AccountTransition?
        val last: Long
        try {
            binding = stateStore.readCacheBinding()
            marker = stateStore.readTransition()
            last = stateStore.readLastBoundaryEpoch()
        } catch (_: SecureTokenStoreException) {
            return null
        }
        if (binding != null && (!binding.isValidActiveBinding() || binding.boundaryEpoch > last)) return null
        if (stateStore.readLegacyCacheIdentity().blocks(binding)) return null
        if (marker != null && (marker.boundaryEpoch != last || !validTransition(binding, marker))) return null
        if (marker?.purpose == LEGACY_RESET) return StoredAccount(null, marker, null, null, last, BackendSettings())
        val activeOwner = tokenStore.readActiveToken()?.let { BackendCredential.decode(it)?.owner ?: return null }
        val pendingOwner = tokenStore.readPendingToken()?.let { BackendCredential.decode(it)?.owner ?: return null }
        if (marker == null) {
            if (binding == null && inspectLegacy()?.isPristineInboxOnly != true) return null
            if (binding?.isValidRemoteBinding() == true) {
                // An intact epoch pins repair to the binding. Restore never opens a foreign owner's credential.
                if (binding.boundaryEpoch != last || activeOwner != null && activeOwner.epoch != last) return null
            } else if (activeOwner != null) return null
            // A verified candidate can outlive a crash between staging and persisting the transition.
            if (pendingOwner != null && pendingOwner.epoch != last + 1 &&
                !(binding?.isValidRemoteBinding() == true && pendingOwner == binding.syncOwner())) return null
        } else {
            val destination = marker.destination()?.syncOwner()
            val source = marker.remoteSource()?.syncOwner()
            if (pendingOwner != null && pendingOwner != destination) return null
            when (marker.phase) {
                PRE_RESET -> if (activeOwner != source) return null
                FILES_PENDING -> if (activeOwner != null && activeOwner != source) return null
                CLAIM_PENDING -> if (activeOwner != null) return null
                else -> if (activeOwner != null && activeOwner != destination) return null
            }
        }
        return StoredAccount(binding, marker, activeOwner, pendingOwner, last, stateStore.readBackendSettings())
    }

    private fun validTransition(binding: CacheBinding?, marker: AccountTransition): Boolean {
        val epoch = marker.boundaryEpoch
        if (epoch <= 0L) return false
        val sourceEpoch = marker.sourceEpoch
        val destination = marker.destination()
        if (marker.destinationAccountId.isNotEmpty() && destination?.isValidRemoteBinding() != true) return false
        val localSource = binding?.isValidLocalBinding() == true && binding.boundaryEpoch < epoch &&
            (sourceEpoch == null || binding.boundaryEpoch == sourceEpoch)
        return when (marker.purpose) {
            AccountTransitionPurpose.ACCOUNT_CHANGE, AccountTransitionPurpose.LOCAL_AUTHORITATIVE_REPLACEMENT -> false
            LEGACY_RESET, LOCAL_CLEAR -> {
                val legacy = marker.purpose == LEGACY_RESET
                val source = if (legacy) "" else LOCAL_CACHE_OWNER_ID
                marker.sourceAccountId == source && destination == null && marker.canonicalEndpoint.isEmpty() &&
                    marker.serverInstanceId.isEmpty() && marker.capabilityVersion == 0 &&
                    marker.importId == null && marker.sourceDigest == null &&
                    when (marker.phase) {
                        PRE_RESET -> if (legacy) binding == null else localSource
                        FILES_PENDING -> binding == null
                        else -> false
                    }
            }
            LOCAL_UPLOAD -> marker.sourceAccountId == LOCAL_CACHE_OWNER_ID && localSource && sourceEpoch != null &&
                destination != null && marker.phase in setOf(CLAIM_PENDING, EXACT_SEED_PENDING) &&
                marker.importId?.matches(Regex("[a-zA-Z0-9_-]+")) == true &&
                marker.sourceDigest?.matches(Regex("[0-9a-f]{64}")) == true
            FIREBASE_CHANGE -> {
                if (marker.importId != null || marker.sourceDigest != null) return false
                if (marker.sourceAccountId.isEmpty()) {
                    return sourceEpoch == null && marker.phase == NEEDS_ACTIVATION && destination != null && binding == destination
                }
                if (sourceEpoch == null || sourceEpoch !in 1L until epoch ||
                    marker.sourceAccountId == marker.destinationAccountId) return false
                val source = marker.remoteSource() ?: return false
                source.isValidRemoteBinding() && when (marker.phase) {
                    PRE_RESET -> binding == source
                    FILES_PENDING -> binding == destination
                    NEEDS_ACTIVATION -> destination != null && binding == destination
                    else -> false
                }
            }
        }
    }

    private suspend fun requireStable(): StoredAccount {
        val stored = classify() ?: run {
            blockLegacy()
            accountFailure(AccountFailure.UNSUPPORTED)
        }
        if (stored.transition != null) accountFailure(AccountFailure.SETUP_IN_PROGRESS)
        cancelPreview()
        if (stored.pending != null) tokenStore.clearPendingToken()
        return stored
    }

    private fun requireLocal(stored: StoredAccount): CacheBinding =
        stored.binding?.takeIf { it.isValidLocalBinding() && snapshot.value.session.activeBindingOrNull() == it }
            ?: accountFailure(AccountFailure.SOURCE_CHANGED)

    private fun requireAuthenticated(stored: StoredAccount): CacheBinding {
        val source = stored.binding?.takeIf { it.isValidRemoteBinding() }
            ?: accountFailure(AccountFailure.UNAVAILABLE)
        if (stored.config() == null || stored.active != source.syncOwner() || activePass()?.owner != stored.active) {
            accountFailure(AccountFailure.UNAVAILABLE)
        }
        return source
    }

    private fun change(
        source: CacheBinding?, target: CacheBinding?, epoch: Long, phase: AccountTransitionPhase,
    ): AccountTransition {
        val remote = requireNotNull(target ?: source)
        return AccountTransition(
            source?.accountId.orEmpty(), target?.accountId.orEmpty(), remote.canonicalEndpoint, remote.serverInstanceId,
            remote.capabilityVersion, epoch, phase, FIREBASE_CHANGE, source?.boundaryEpoch, mode = remote.mode,
        )
    }

    private suspend fun <T> signIn(
        stored: StoredAccount, config: BackendConfig, email: String, password: String, epoch: Long, uid: String? = null,
        block: suspend (BackendSessionProvider) -> T,
    ): T {
        if (email.isBlank() || password.isEmpty()) accountFailure(AccountFailure.INVALID_CREDENTIALS)
        val candidate = sessionFactory.open(config, epoch, BackendSlot.PENDING, stored.binding, stored.transition, uid)
        try {
            candidate.signIn(email.trim(), password)
            val target = candidate.session.binding
            if (!config.matches(target) || target.boundaryEpoch != epoch || uid != null && target.accountId != uid) {
                accountFailure(AccountFailure.UNSUPPORTED)
            }
            val pending = tokenStore.readPendingToken()
            if (!candidate.ownsPending(pending) || BackendCredential.decode(pending)?.owner != target.syncOwner()) {
                accountFailure(AccountFailure.STORAGE)
            }
            return block(candidate)
        } finally {
            release(candidate)
        }
    }

    private suspend fun release(candidate: BackendSessionProvider) {
        if (candidate === active || prepared?.provider === candidate) return
        try {
            closeCandidate(candidate)
        } catch (_: Exception) {
            // Preserve the originating failure or cancellation. Startup can drop an orphan.
        }
    }

    private suspend fun closeCandidate(candidate: BackendSessionProvider) {
        withContext(NonCancellable) {
            try {
                // A durable transition may still need this credential. Closing revokes the ownership check.
                if (stateStore.readTransition() == null && candidate.ownsPending(tokenStore.readPendingToken())) {
                    tokenStore.clearPendingToken()
                }
            } finally {
                candidate.close()
            }
        }
    }

    private suspend fun cancelPreview() {
        val upload = prepared ?: return
        prepared = null
        closeCandidate(upload.provider)
    }

    private suspend fun begin(binding: CacheBinding?, marker: AccountTransition, settings: BackendSettings? = null) {
        currentCoroutineContext().ensureActive()
        inTransition(marker)
        stateStore.persistBindingAndTransition(binding, marker, settings)
    }

    private fun inTransition(marker: AccountTransition) {
        publish(AccountSessionState.Transitioning(marker))
    }

    private fun disconnect() {
        pass.value = null
        active?.close()
        active = null
    }

    private suspend fun inspectLegacy(): LegacyCacheSnapshot? = try {
        cacheInspector.inspect(null)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private suspend fun blockLegacy(): AccountSessionState {
        val snapshot = inspectLegacy()
        return publish(AccountSessionState.LegacyBlocked(snapshot?.unsyncedRowCount, snapshot?.pendingFiles))
    }

    private fun reauthentication(binding: CacheBinding, reason: AccountReauthenticationReason) =
        publish(AccountSessionState.ReauthenticationRequired(AuthenticatedAccount(binding.accountId), reason,
            binding.canonicalEndpoint, binding))

    private fun publish(value: AccountSessionState): AccountSessionState {
        if (value !is AccountSessionState.Authenticated) disconnect()
        snapshot.update { it.copy(session = value) }
        return value
    }

    private suspend fun <T> accountAction(block: suspend () -> T): T = mutationGate.withExclusive {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (problem: AccountProblem) {
            throw problem
        } catch (_: SecureTokenStoreException) {
            accountFailure(AccountFailure.STORAGE)
        } catch (error: BackendException) {
            accountFailure(when (error.failure) {
                BackendFailure.REJECTED -> AccountFailure.INVALID_CREDENTIALS
                BackendFailure.CONNECTIVITY, BackendFailure.TEMPORARY -> AccountFailure.UNAVAILABLE
                BackendFailure.DENIED, BackendFailure.MALFORMED -> AccountFailure.UNSUPPORTED
                BackendFailure.TOO_LARGE -> AccountFailure.TOO_LARGE
                else -> AccountFailure.RETRY
            })
        } catch (error: Exception) {
            if (error.hasBackendFailure(BackendFailure.TOO_LARGE)) accountFailure(AccountFailure.TOO_LARGE)
            accountFailure(AccountFailure.RETRY)
        }
    }
}
