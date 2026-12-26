package com.udnahc.opentasks.viewmodel

import kotlinx.coroutines.currentCoroutineContext
import kotlin.coroutines.ContinuationInterceptor
import com.udnahc.opentasks.domain.usecase.auth.ObserveTokenStorageWarningUseCase
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.CoroutineDispatcher
import com.udnahc.opentasks.data.auth.AccountReauthenticationReason
import com.udnahc.opentasks.data.auth.AccountRepository
import com.udnahc.opentasks.data.auth.AccountSessionFreshness
import com.udnahc.opentasks.data.auth.AccountSessionState
import com.udnahc.opentasks.data.auth.AuthTokenStore
import com.udnahc.opentasks.data.auth.TokenStorageWarning
import com.udnahc.opentasks.data.auth.AuthenticatedAccount
import com.udnahc.opentasks.data.auth.BackendConfig
import com.udnahc.opentasks.data.auth.CacheBinding
import com.udnahc.opentasks.data.auth.CacheMode
import com.udnahc.opentasks.data.auth.AccountFailure
import com.udnahc.opentasks.data.auth.AccountProblem
import com.udnahc.opentasks.data.auth.LOCAL_CACHE_OWNER_ID
import com.udnahc.opentasks.data.auth.LocalUploadPreview
import com.udnahc.opentasks.domain.action.account.*
import com.udnahc.opentasks.domain.action.settings.ClearLocalDataAction
import com.udnahc.opentasks.domain.usecase.account.GetBackendConfigUseCase
import com.udnahc.opentasks.domain.usecase.account.ObserveAccountSessionUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AuthViewModelTest : MainDispatcherRule() {
    private val firebase = BackendConfig.Firebase("project", "client", "project.appspot.com")
    private val server = BackendConfig.PocketBase("https://tasks.example.com", "original")

    @Test
    fun concurrentAccountOperationsKeepOnlyTheFirstRequest() = runTest(dispatcher) {
        val releaseLogin = CompletableDeferred<Unit>()
        val repository = FakeAccountRepository(loginGate = releaseLogin)
        val viewModel = authViewModel(repository)

        viewModel.onIntent(AuthIntent.Login(firebase, "first@example.com", "first-password"))
        runCurrent()
        viewModel.onIntent(AuthIntent.Login(firebase, "second@example.com", "second-password"))

        assertEquals(1, repository.loginRequests.size)
        assertEquals("first@example.com", repository.loginRequests.single().email)
        assertEquals(AccountOperation.SIGNING_IN, viewModel.uiState.value.operation)

        releaseLogin.complete(Unit)
        advanceUntilIdle()

        assertNull(viewModel.uiState.value.operation)
    }

    @Test
    fun sameAccountReauthenticationUsesTheReauthenticationAction() = runTest(dispatcher) {
        val repository = FakeAccountRepository(initialState = authenticatedState())
        val viewModel = authViewModel(repository)

        viewModel.onIntent(AuthIntent.Reauthenticate(firebase, "a@example.com", "fresh-password"))
        advanceUntilIdle()

        assertEquals(
            listOf(AccountRequest(email = "a@example.com", password = "fresh-password")),
            repository.reauthenticateRequests,
        )
        assertTrue(repository.switchRequests.isEmpty())
        assertEquals("account-a", (viewModel.sessionState.value as AccountSessionState.Authenticated).account.accountId)
        assertNull(viewModel.uiState.value.operation)
    }

    @Test
    fun accountControlsForwardSwitchCredentialsAndLogout() = runTest(dispatcher) {
        val repository = FakeAccountRepository(initialState = authenticatedState())
        val viewModel = authViewModel(repository)

        viewModel.onIntent(AuthIntent.SwitchAccount(authenticatedState().binding, "b@example.com", "destination-password"))
        advanceUntilIdle()
        viewModel.onIntent(AuthIntent.Logout)
        advanceUntilIdle()

        assertEquals(
            listOf(
                AccountRequest(
                    email = "b@example.com",
                    password = "destination-password",
                ),
            ),
            repository.switchRequests,
        )
        assertEquals(1, repository.logoutCalls)
    }

    @Test
    fun failedRestoreRemainsFailClosedAndExposesTheRestoreError() = runTest(dispatcher) {
        val repository = FakeAccountRepository(
            initialState = AccountSessionState.Restoring,
            restoreFailure = IllegalStateException("restore failed"),
        )
        val viewModel = authViewModel(repository)

        viewModel.onIntent(AuthIntent.RestoreSession)
        advanceUntilIdle()

        assertEquals(AccountSessionState.Restoring, viewModel.sessionState.value)
        assertEquals(AccountUiError.SESSION_RESTORE_FAILED, viewModel.uiState.value.error)
        assertNull(viewModel.uiState.value.operation)
    }

    @Test
    fun noSelectionKeepsLocalUseAndRejectsSignInWithoutAuthenticating() = runTest(dispatcher) {
        val repository = FakeAccountRepository()
        val model = authViewModel(repository)
        model.onIntent(AuthIntent.Login(null, "user@example.com", "password"))
        advanceUntilIdle()
        assertEquals(AccountUiError.UNCONFIGURED, model.uiState.value.error)
        assertTrue(repository.loginRequests.isEmpty())
        model.onIntent(AuthIntent.StartLocalOnly)
        advanceUntilIdle()
        assertEquals(localState(), model.sessionState.value)
    }

    @Test
    fun failedConfigLoadRequiresAFreshRetryAndThePinnedDestination() {
        val loading = BackendSetupState(pin = server.binding("user", 7))
        val first = assertIs<AuthIntent.LoadBackendConfig>(loading.request)
        val failed = loading.failed(first, AccountProblem(AccountFailure.UNAVAILABLE))
        assertEquals(AccountUiError.CONNECTION_UNAVAILABLE, failed.loadError)
        assertNull(failed.request)
        assertSame(failed, failed.test(server.origin))

        val retry = failed.retry()
        val second = assertIs<AuthIntent.LoadBackendConfig>(retry.request)
        assertNull(retry.loadError)
        assertSame(retry, retry.retry())
        assertSame(retry, retry.loaded(first, server))
        val changed = retry.loaded(second, server.copy(instanceId = "replacement"))
        assertEquals(AccountUiError.DESTINATION_CHANGED, changed.loadError)
        assertNull(changed.saved)
        assertNull(changed.selected)

        val recovery = changed.retry()
        val loaded = recovery.loaded(assertIs<AuthIntent.LoadBackendConfig>(recovery.request), server)
        assertTrue(loaded.configLoaded)
        assertEquals(server, loaded.saved)
        assertNull(loaded.loadError)
        assertSame(loaded, loaded.choose(CacheMode.FIREBASE))
    }

    @Test
    fun backThenRetestOfSameOriginIgnoresEveryOutcomeFromTheOldRequest() {
        val loading = BackendSetupState(pin = null)
        val loaded = loading.loaded(assertIs<AuthIntent.LoadBackendConfig>(loading.request), server)
        val testing = loaded.choose(CacheMode.POCKETBASE_V1).test(server.origin)
        val first = assertIs<AuthIntent.TestBackend>(testing.request)
        assertSame(testing, testing.test(server.origin))
        val back = assertNotNull(testing.back())
        assertNull(back.request)
        assertNull(back.provider)

        val retry = back.choose(CacheMode.POCKETBASE_V1).test(server.origin)
        val second = assertIs<AuthIntent.TestBackend>(retry.request)
        assertSame(retry, retry.tested(first, server))
        assertSame(retry, retry.failed(first, AccountProblem(AccountFailure.UNAVAILABLE)))
        assertSame(retry, retry.cancelled(first))
        assertEquals(loaded.choose(CacheMode.POCKETBASE_V1), retry.cancelled(second))
        val reviewed = retry.tested(second, server)
        assertEquals(server, reviewed.selected)
        assertNull(reviewed.request)
        assertNull(assertNotNull(reviewed.back()).selected)
    }

    @Test
    fun duplicateSetupIsRejectedAndANewerTestSupersedesTheInFlightResult() = runTest(dispatcher) {
        val repository = FakeAccountRepository()
        val release = CompletableDeferred<Unit>()
        val model = authViewModel(object : AccountRepository by repository {
            override suspend fun testBackend(origin: String): BackendConfig.PocketBase {
                val result = repository.testBackend(origin)
                if (repository.origins.size == 1) release.await()
                return result
            }
        })
        val intent = AuthIntent.TestBackend(server.origin)
        val first = model.onIntent(intent)
        runCurrent()
        assertTrue(model.onIntent(intent).isCancelled)
        assertEquals(listOf(server.origin), repository.origins)
        assertEquals(server, model.onIntent(AuthIntent.TestBackend(server.origin)).awaitSetup())
        release.complete(Unit)
        assertFailsWith<CancellationException> { first.awaitSetup() }
        assertEquals(listOf(server.origin, server.origin), repository.origins)
        assertNull(model.uiState.value.error)
    }

    @Test
    fun setupCapturesTheSessionBeforeDispatchAndRejectsFailureAfterEpochChange() = runTest(dispatcher) {
        val repository = FakeAccountRepository(initialState = localState())
        val config = CompletableDeferred<BackendConfig?>()
        var reads = 0
        val model = authViewModel(object : AccountRepository by repository {
            override suspend fun getBackendConfig(): BackendConfig? {
                reads++
                return config.await()
            }
        })
        val queued = model.onIntent(AuthIntent.LoadBackendConfig())
        repository.state.value = localState(epoch = 8)
        assertFailsWith<CancellationException> { queued.awaitSetup() }
        assertEquals(0, reads)

        val reading = model.onIntent(AuthIntent.LoadBackendConfig())
        runCurrent()
        assertEquals(1, reads)
        repository.state.value = localState(epoch = 9)
        config.completeExceptionally(AccountProblem(AccountFailure.UNAVAILABLE))
        assertFailsWith<CancellationException> { reading.awaitSetup() }
        assertNull(model.uiState.value.error)
    }

    @Test
    fun leavingSetupCancelsTheOwnedConnectionTestAndAllowsRetry() = runTest(dispatcher) {
        val repository = FakeAccountRepository()
        val cancelled = CompletableDeferred<Unit>()
        val model = authViewModel(object : AccountRepository by repository {
            override suspend fun testBackend(origin: String): BackendConfig.PocketBase {
                val result = repository.testBackend(origin)
                if (repository.origins.size == 1) {
                    try {
                        awaitCancellation()
                    } finally {
                        cancelled.complete(Unit)
                    }
                }
                return result
            }
        })
        val request = model.onIntent(AuthIntent.TestBackend(server.origin))
        val screen = launch { request.awaitSetup() }
        runCurrent()
        assertEquals(listOf(server.origin), repository.origins)
        screen.cancelAndJoin()
        runCurrent()
        assertTrue(request.isCancelled)
        assertTrue(cancelled.isCompleted)
        assertNull(model.uiState.value.error)
        assertEquals(server, model.onIntent(AuthIntent.TestBackend(server.origin)).awaitSetup())
        assertEquals(listOf(server.origin, server.origin), repository.origins)
    }

    @Test
    fun pocketBaseRequiresCanonicalTestAndForwardsTheTestedInstance() = runTest(dispatcher) {
        val repository = FakeAccountRepository(saved = firebase)
        val model = authViewModel(repository)
        assertEquals(firebase, model.onIntent(AuthIntent.LoadBackendConfig()).awaitSetup())
        assertFailsWith<IllegalArgumentException> {
            model.onIntent(AuthIntent.TestBackend("http://tasks.example.com")).awaitSetup()
        }
        assertTrue(repository.origins.isEmpty())
        val config = model.onIntent(AuthIntent.TestBackend("HTTPS://TASKS.example.com:443/")).awaitSetup()
        assertEquals(listOf(server.origin), repository.origins)
        assertEquals(server, config)
        assertTrue(repository.loginRequests.isEmpty())
        model.onIntent(AuthIntent.Login(config, "user@example.com", "password"))
        advanceUntilIdle()
        assertEquals(listOf<BackendConfig>(server), repository.configs)
        assertEquals("user@example.com", repository.loginRequests.single().email)
    }

    @Test
    fun repairPinsProjectStoredBucketAndServerInstanceBeforeCredentials() = runTest(dispatcher) {
        val original = authenticatedState()
        val repair = AccountSessionState.ReauthenticationRequired(
            original.account, AccountReauthenticationReason.TOKEN_UNAVAILABLE, binding = original.binding,
        )
        val repository = FakeAccountRepository(initialState = repair, saved = firebase)
        val model = authViewModel(repository)
        model.onIntent(AuthIntent.Reauthenticate(firebase.copy(storageBucket = "project.firebasestorage.app"), "a@example.com", "password"))
        advanceUntilIdle()
        assertEquals(AccountUiError.UNSUPPORTED, model.uiState.value.error)
        repository.saved = null
        model.onIntent(AuthIntent.Reauthenticate(BackendConfig.Firebase("another", "client", "another.appspot.com"), "a@example.com", "password"))
        advanceUntilIdle()
        assertTrue(repository.reauthenticateRequests.isEmpty())
        val rotated = firebase.copy(apiKey = "rotated")
        model.onIntent(AuthIntent.Reauthenticate(rotated, "a@example.com", "password"))
        advanceUntilIdle()
        assertEquals(listOf<BackendConfig>(rotated), repository.configs)
        assertNull(model.uiState.value.error)

        repository.state.value = repair.copy(binding = server.binding(original.account.accountId, 7))
        val wrongOrigin = assertFailsWith<AccountProblem> {
            model.onIntent(AuthIntent.TestBackend("https://other.example.com")).awaitSetup()
        }
        assertEquals(AccountFailure.UNSUPPORTED, wrongOrigin.reason)
        assertTrue(repository.origins.isEmpty())
        repository.instance = "changed"
        val wrongInstance = assertFailsWith<AccountProblem> {
            model.onIntent(AuthIntent.TestBackend(server.origin)).awaitSetup()
        }
        assertEquals(AccountFailure.UNSUPPORTED, wrongInstance.reason)
        assertEquals(listOf(server.origin), repository.origins)
        model.onIntent(AuthIntent.Reauthenticate(server.copy(instanceId = "changed"), "a@example.com", "password"))
        advanceUntilIdle()
        assertEquals(AccountUiError.UNSUPPORTED, model.uiState.value.error)
        assertEquals(1, repository.reauthenticateRequests.size)
    }

    @Test
    fun pocketBasePreviewPreservesDestinationAcrossClaimLossAndCancel() = runTest(dispatcher) {
        val repository = FakeAccountRepository(
            initialState = localState(),
            confirmationFailure = AccountProblem(AccountFailure.SETUP_IN_PROGRESS),
        )
        val model = authViewModel(repository)
        val tested = model.onIntent(AuthIntent.TestBackend(server.origin)).awaitSetup()
        model.onIntent(AuthIntent.PrepareLocalUpload(tested, "user@example.com", "password"))
        advanceUntilIdle()
        val destination = server.binding("destination", 8)
        assertEquals(destination, model.uiState.value.uploadPreviewFor(localState().binding)?.destination)
        model.onIntent(AuthIntent.ConfirmLocalUpload)
        advanceUntilIdle()
        assertEquals(destination, model.uiState.value.uploadPreviewFor(localState().binding)?.destination)
        assertEquals(true, model.uiState.value.uploadPreviewFor(localState().binding)?.populated)
        model.onIntent(AuthIntent.ConfirmLocalUpload)
        model.onIntent(AuthIntent.CancelLocalUpload)
        advanceUntilIdle()
        assertEquals(1, repository.confirmations)
        assertEquals(1, repository.cancellations)
        assertEquals(localState(), model.sessionState.value)
        assertNull(model.uiState.value.candidate)
    }

    @Test
    fun rejectedCredentialsAndInterruptedSwitchKeepTheCurrentAccount() = runTest(dispatcher) {
        val repository = FakeAccountRepository(initialState = authenticatedState())
        val model = authViewModel(repository)
        repository.switchFailure = AccountFailure.INVALID_CREDENTIALS
        model.onIntent(AuthIntent.SwitchAccount(authenticatedState().binding, "user@example.com", "wrong"))
        advanceUntilIdle()
        assertEquals(AccountUiError.AUTHENTICATION_REJECTED, model.uiState.value.error)
        assertEquals(authenticatedState(), model.sessionState.value)
        repository.switchFailure = AccountFailure.UNAVAILABLE
        model.onIntent(AuthIntent.SwitchAccount(authenticatedState().binding, "user@example.com", "retry"))
        advanceUntilIdle()
        assertEquals(AccountUiError.CONNECTION_UNAVAILABLE, model.uiState.value.error)
        assertEquals(authenticatedState(), model.sessionState.value)
        assertNull(model.uiState.value.operation)
    }

    @Test
    fun emptyUploadRequiresOneConfirmationBeforeActivation() = runTest(dispatcher) {
        val repository = FakeAccountRepository(initialState = localState())
        val model = authViewModel(repository)
        model.onIntent(AuthIntent.PrepareLocalUpload(firebase, "user@example.com", "password"))
        advanceUntilIdle()
        assertEquals(false, model.uiState.value.uploadPreviewFor(localState().binding)?.populated)
        assertEquals(0, repository.confirmations)
        model.onIntent(AuthIntent.ConfirmLocalUpload)
        model.onIntent(AuthIntent.ConfirmLocalUpload)
        advanceUntilIdle()
        assertEquals(1, repository.confirmations)
        assertNull(model.uiState.value.candidate)
        assertEquals(authenticatedState(), model.sessionState.value)
    }

    @Test
    fun populatedDestinationAndLostClaimNeverAllowOverwrite() = runTest(dispatcher) {
        for (populated in listOf(true, false)) {
            val repository = FakeAccountRepository(
                initialState = localState(), populated = populated,
                confirmationFailure = AccountProblem(AccountFailure.POPULATED),
            )
            val model = authViewModel(repository)
            model.onIntent(AuthIntent.PrepareLocalUpload(firebase, "user@example.com", "password"))
            advanceUntilIdle()
            assertEquals(mapOf("tasks" to 3), model.uiState.value.uploadPreviewFor(localState().binding)?.counts)
            model.onIntent(AuthIntent.ConfirmLocalUpload)
            advanceUntilIdle()
            assertEquals(true, model.uiState.value.uploadPreviewFor(localState().binding)?.populated)
            model.onIntent(AuthIntent.ConfirmLocalUpload)
            advanceUntilIdle()
            assertEquals(if (populated) 0 else 1, repository.confirmations)
            assertEquals(localState(), model.sessionState.value)
            model.onIntent(AuthIntent.CancelLocalUpload)
            advanceUntilIdle()
            assertEquals(1, repository.cancellations)
            assertNull(model.uiState.value.candidate)
        }
    }

    @Test
    fun newLocalEpochInvalidatesPreviewAndLegacyResetNeedsBlockedState() = runTest(dispatcher) {
        val repository = FakeAccountRepository(initialState = localState())
        val model = authViewModel(repository)
        model.onIntent(AuthIntent.PrepareLocalUpload(firebase, "user@example.com", "password"))
        advanceUntilIdle()
        assertNull(model.uiState.value.uploadPreviewFor(localState(9).binding))
        repository.state.value = localState(9)
        model.onIntent(AuthIntent.ConfirmLocalUpload)
        model.onIntent(AuthIntent.ResetLegacyCache)
        advanceUntilIdle()
        assertNull(model.uiState.value.candidate)
        assertEquals(0, repository.confirmations)
        assertEquals(0, repository.resets)
        repository.state.value = AccountSessionState.LegacyBlocked(4, null)
        model.onIntent(AuthIntent.StartLocalOnly)
        model.onIntent(AuthIntent.ResetLegacyCache)
        advanceUntilIdle()
        assertEquals(1, repository.resets)
        assertEquals(AccountSessionState.SignedOut, model.sessionState.value)
    }

    @Test
    fun oversizedItemLeavesTheLocalLibraryAvailableWithoutAConfirmablePreview() = runTest(dispatcher) {
        for (duringPreview in listOf(true, false)) {
            val failure = AccountProblem(AccountFailure.TOO_LARGE)
            val repository = FakeAccountRepository(
                initialState = localState(),
                previewFailure = if (duringPreview) failure else null,
                confirmationFailure = failure,
            )
            val model = authViewModel(repository)
            model.onIntent(AuthIntent.PrepareLocalUpload(firebase, "user@example.com", "password"))
            advanceUntilIdle()
            if (!duringPreview) {
                model.onIntent(AuthIntent.ConfirmLocalUpload)
                advanceUntilIdle()
            }
            assertEquals(AccountUiError.TOO_LARGE, model.uiState.value.error)
            assertEquals(localState(), model.sessionState.value)
            assertNull(model.uiState.value.candidate)
            assertNull(model.uiState.value.operation)
            model.onIntent(AuthIntent.ConfirmLocalUpload)
            advanceUntilIdle()
            assertEquals(if (duringPreview) 0 else 1, repository.confirmations)
        }
    }

    @Test
    fun failedLocalSourceAndBlockedLogoutExposeSpecificRecoveryPaths() = runTest(dispatcher) {
        val repository = FakeAccountRepository(
            initialState = localState(),
            confirmationFailure = AccountProblem(AccountFailure.INVALID_FILE),
        )
        val model = authViewModel(repository)
        model.onIntent(AuthIntent.PrepareLocalUpload(firebase, "user@example.com", "password"))
        advanceUntilIdle()
        model.onIntent(AuthIntent.ConfirmLocalUpload)
        advanceUntilIdle()
        assertEquals(AccountUiError.INVALID_FILE, model.uiState.value.error)
        assertNull(model.uiState.value.candidate)
        repository.state.value = authenticatedState()
        repository.blockLogout = true
        model.onIntent(AuthIntent.Logout)
        advanceUntilIdle()
        assertEquals(AccountUiError.PENDING_CHANGES, model.uiState.value.error)
        assertEquals(authenticatedState(), model.sessionState.value)
    }

    @Test
    fun restoreUsesIoAndExposesSetupInProgress() {
        val ioScheduler = TestCoroutineScheduler()
        val repository = FakeAccountRepository(
            initialState = AccountSessionState.Restoring,
            restoreFailure = AccountProblem(AccountFailure.SETUP_IN_PROGRESS),
        )
        val ioDispatcher = StandardTestDispatcher(ioScheduler)
        val viewModel = authViewModel(repository, ioDispatcher)
        dispatcher.scheduler.runCurrent()
        viewModel.onIntent(AuthIntent.RestoreSession)
        ioScheduler.runCurrent()
        assertEquals(ioDispatcher, repository.restoreDispatcher)
        assertEquals(AccountUiError.SETUP_IN_PROGRESS, viewModel.uiState.value.error)
        assertNull(viewModel.uiState.value.operation)
    }

    @Test
    fun exposesWarningFromTokenStorageUseCase() {
        val store = object : AuthTokenStore by NoOpAuthTokenStore {
            override val storageWarning = TokenStorageWarning.OWNER_ONLY_FILE
        }
        assertEquals(store.storageWarning, authViewModel(FakeAccountRepository(), tokenStore = store).storageWarning)
    }

    private fun authViewModel(
        repository: AccountRepository,
        ioDispatcher: CoroutineDispatcher = dispatcher,
        tokenStore: AuthTokenStore = NoOpAuthTokenStore,
    ): AuthViewModel = AuthViewModel(
        observeAccountSession = ObserveAccountSessionUseCase(repository),
        restoreSessionAction = RestoreSessionAction(repository),
        loginAccountAction = LoginAccountAction(repository),
        getBackendConfig = GetBackendConfigUseCase(repository),
        testBackendAction = TestBackendAction(repository),
        switchAccountAction = SwitchAccountAction(repository),
        logoutAccountAction = LogoutAccountAction(repository),
        startLocalOnlyAction = StartLocalOnlyAction(repository),
        clearLocalDataAction = ClearLocalDataAction(repository),
        observeTokenStorageWarning = ObserveTokenStorageWarningUseCase(tokenStore),
        ioDispatcher = ioDispatcher,
        prepareLocalUploadAction = PrepareLocalUploadAction(repository),
        confirmLocalUploadAction = ConfirmLocalUploadAction(repository),
        cancelLocalUploadAction = CancelLocalUploadAction(repository),
        resetLegacyCacheAction = ResetLegacyCacheAction(repository),
    )
}

private fun localState(epoch: Long = 7) = AccountSessionState.LocalOnly(
    CacheBinding("", "", LOCAL_CACHE_OWNER_ID, 0, epoch, CacheMode.LOCAL_ONLY),
)

private fun authenticatedState(): AccountSessionState.Authenticated {
    val account = AuthenticatedAccount(
        accountId = "account-a",
        email = "a@example.com",
    )
    return AccountSessionState.Authenticated(
        account = account,
        binding = CacheBinding(
            canonicalEndpoint = "project",
            serverInstanceId = "project",
            mode = CacheMode.FIREBASE,
            accountId = account.accountId,
            capabilityVersion = 1,
            boundaryEpoch = 4,
        ),
        freshness = AccountSessionFreshness.ONLINE,
    )
}

private data class AccountRequest(
    val email: String,
    val password: String,
)

private class FakeAccountRepository(
    initialState: AccountSessionState = AccountSessionState.SignedOut,
    var saved: BackendConfig? = null,
    private val loginGate: CompletableDeferred<Unit>? = null,
    private val populated: Boolean = false,
    private val restoreFailure: Throwable? = null,
    private val previewFailure: Throwable? = null,
    private val confirmationFailure: Throwable? = null,
) : AccountRepository {
    val state = MutableStateFlow(initialState)
    override val sessionState: StateFlow<AccountSessionState> = state.asStateFlow()

    val origins = mutableListOf<String>()
    val configs = mutableListOf<BackendConfig>()
    var instance = "original"
    val loginRequests = mutableListOf<AccountRequest>()
    val reauthenticateRequests = mutableListOf<AccountRequest>()
    val switchRequests = mutableListOf<AccountRequest>()
    var confirmations = 0
    var cancellations = 0
    var resets = 0
    var blockLogout = false
    var switchFailure: AccountFailure? = null
    var restoreDispatcher: ContinuationInterceptor? = null
    var logoutCalls = 0

    override suspend fun restoreSession(): AccountSessionState {
        restoreDispatcher = currentCoroutineContext()[ContinuationInterceptor]
        restoreFailure?.let { throw it }
        return state.value
    }

    override suspend fun startLocalOnly() = localState().also { state.value = it }

    override suspend fun clearLocalData(): AccountSessionState = state.value

    override suspend fun getBackendConfig() = saved

    override suspend fun testBackend(origin: String): BackendConfig.PocketBase {
        origins += origin
        return BackendConfig.PocketBase(origin, instance)
    }

    override suspend fun prepareLocalUpload(config: BackendConfig, email: String, password: String): LocalUploadPreview {
        previewFailure?.let { throw it }
        configs += config
        return LocalUploadPreview(
            AuthenticatedAccount("destination", email), mapOf("tasks" to 3), populated, config.binding("destination", 8),
        )
    }

    override suspend fun confirmLocalUpload() {
        confirmations++
        confirmationFailure?.let { throw it }
        state.value = authenticatedState()
    }

    override suspend fun cancelLocalUpload() { cancellations++ }

    override suspend fun resetLegacyCache(): AccountSessionState {
        resets++
        state.value = AccountSessionState.SignedOut
        return state.value
    }

    override suspend fun login(email: String, password: String): AccountSessionState = error("Missing configuration")

    override suspend fun login(
        config: BackendConfig,
        email: String,
        password: String,
    ): AccountSessionState {
        configs += config
        loginRequests += AccountRequest(email, password)
        loginGate?.await()
        return state.value
    }

    override suspend fun reauthenticate(email: String, password: String): AccountSessionState = error("Missing configuration")

    override suspend fun reauthenticate(
        config: BackendConfig,
        email: String,
        password: String,
    ): AccountSessionState {
        configs += config
        reauthenticateRequests += AccountRequest(email, password)
        return state.value
    }

    override suspend fun switchAccount(
        email: String,
        password: String,
    ): AccountSessionState {
        switchRequests += AccountRequest(email, password)
        switchFailure?.let { throw AccountProblem(it) }
        return state.value
    }

    override suspend fun logout(): AccountSessionState {
        if (blockLogout) throw AccountProblem(AccountFailure.PENDING_CHANGES)
        logoutCalls += 1
        return state.value
    }
}

private object NoOpAuthTokenStore : AuthTokenStore {
    override suspend fun readActiveToken(): String? = null

    override suspend fun writeActiveToken(token: String) = Unit

    override suspend fun clearActiveToken() = Unit

    override suspend fun readPendingToken(): String? = null

    override suspend fun writePendingToken(token: String) = Unit

    override suspend fun clearPendingToken() = Unit

    override suspend fun promotePendingToken() = Unit

    override suspend fun clearAllTokens() = Unit
}
