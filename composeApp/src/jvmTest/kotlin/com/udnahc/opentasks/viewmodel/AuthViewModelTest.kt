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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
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

        viewModel.login(firebase, "first@example.com", "first-password")
        runCurrent()
        viewModel.login(firebase, "second@example.com", "second-password")

        assertEquals(1, repository.loginRequests.size)
        assertEquals("first@example.com", repository.loginRequests.single().email)
        assertEquals(AccountOperation.SIGNING_IN, viewModel.operation.value)

        releaseLogin.complete(Unit)
        advanceUntilIdle()

        assertNull(viewModel.operation.value)
    }

    @Test
    fun sameAccountReauthenticationUsesTheReauthenticationAction() = runTest(dispatcher) {
        val repository = FakeAccountRepository(initialState = authenticatedState())
        val viewModel = authViewModel(repository)

        viewModel.reauthenticate(firebase, "a@example.com", "fresh-password")
        advanceUntilIdle()

        assertEquals(
            listOf(AccountRequest(email = "a@example.com", password = "fresh-password")),
            repository.reauthenticateRequests,
        )
        assertTrue(repository.switchRequests.isEmpty())
        assertEquals("account-a", (viewModel.sessionState.value as AccountSessionState.Authenticated).account.accountId)
        assertNull(viewModel.operation.value)
    }

    @Test
    fun accountControlsForwardSwitchCredentialsAndLogout() = runTest(dispatcher) {
        val repository = FakeAccountRepository(initialState = authenticatedState())
        val viewModel = authViewModel(repository)

        viewModel.switchAccount(authenticatedState().binding, "b@example.com", "destination-password")
        advanceUntilIdle()
        viewModel.logout()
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

        viewModel.restoreSession()
        advanceUntilIdle()

        assertEquals(AccountSessionState.Restoring, viewModel.sessionState.value)
        assertEquals(AccountUiError.SESSION_RESTORE_FAILED, viewModel.error.value)
        assertNull(viewModel.operation.value)
    }

    @Test
    fun noSelectionKeepsLocalUseAndRejectsSignInWithoutAuthenticating() = runTest(dispatcher) {
        val repository = FakeAccountRepository()
        val model = authViewModel(repository)
        model.login(null, "user@example.com", "password")
        advanceUntilIdle()
        assertEquals(AccountUiError.UNCONFIGURED, model.error.value)
        assertTrue(repository.loginRequests.isEmpty())
        model.startLocalOnly()
        advanceUntilIdle()
        assertEquals(localState(), model.sessionState.value)
    }

    @Test
    fun pocketBaseRequiresCanonicalTestAndForwardsTheTestedInstance() = runTest(dispatcher) {
        val repository = FakeAccountRepository(saved = firebase)
        val model = authViewModel(repository)
        assertEquals(firebase, model.loadBackendConfig())
        assertFailsWith<IllegalArgumentException> { model.testBackend("http://tasks.example.com") }
        assertTrue(repository.origins.isEmpty())
        val config = model.testBackend("HTTPS://TASKS.example.com:443/")
        assertEquals(listOf(server.origin), repository.origins)
        assertEquals(server, config)
        assertTrue(repository.loginRequests.isEmpty())
        model.login(config, "user@example.com", "password")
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
        model.reauthenticate(firebase.copy(storageBucket = "project.firebasestorage.app"), "a@example.com", "password")
        advanceUntilIdle()
        assertEquals(AccountUiError.UNSUPPORTED, model.error.value)
        repository.saved = null
        model.reauthenticate(BackendConfig.Firebase("another", "client", "another.appspot.com"), "a@example.com", "password")
        advanceUntilIdle()
        assertTrue(repository.reauthenticateRequests.isEmpty())
        val rotated = firebase.copy(apiKey = "rotated")
        model.reauthenticate(rotated, "a@example.com", "password")
        advanceUntilIdle()
        assertEquals(listOf<BackendConfig>(rotated), repository.configs)
        assertNull(model.error.value)

        repository.state.value = repair.copy(binding = server.binding(original.account.accountId, 7))
        assertFailsWith<AccountProblem> { model.testBackend("https://other.example.com") }
        assertTrue(repository.origins.isEmpty())
        repository.instance = "changed"
        assertFailsWith<AccountProblem> { model.testBackend(server.origin) }
        model.reauthenticate(server.copy(instanceId = "changed"), "a@example.com", "password")
        advanceUntilIdle()
        assertEquals(AccountUiError.UNSUPPORTED, model.error.value)
        assertEquals(1, repository.reauthenticateRequests.size)
    }

    @Test
    fun pocketBasePreviewPreservesDestinationAcrossClaimLossAndCancel() = runTest(dispatcher) {
        val repository = FakeAccountRepository(
            initialState = localState(),
            confirmationFailure = AccountProblem(AccountFailure.SETUP_IN_PROGRESS),
        )
        val model = authViewModel(repository)
        model.prepareLocalUpload(model.testBackend(server.origin), "user@example.com", "password")
        advanceUntilIdle()
        val destination = server.binding("destination", 8)
        assertEquals(destination, model.uploadPreview.value?.destination)
        model.confirmLocalUpload()
        advanceUntilIdle()
        assertEquals(destination, model.uploadPreview.value?.destination)
        assertEquals(true, model.uploadPreview.value?.populated)
        model.confirmLocalUpload()
        model.cancelLocalUpload()
        advanceUntilIdle()
        assertEquals(1, repository.confirmations)
        assertEquals(1, repository.cancellations)
        assertEquals(localState(), model.sessionState.value)
        assertNull(model.uploadPreview.value)
    }

    @Test
    fun rejectedCredentialsAndInterruptedSwitchKeepTheCurrentAccount() = runTest(dispatcher) {
        val repository = FakeAccountRepository(initialState = authenticatedState())
        val model = authViewModel(repository)
        repository.switchFailure = AccountFailure.INVALID_CREDENTIALS
        model.switchAccount(authenticatedState().binding, "user@example.com", "wrong")
        advanceUntilIdle()
        assertEquals(AccountUiError.AUTHENTICATION_REJECTED, model.error.value)
        assertEquals(authenticatedState(), model.sessionState.value)
        repository.switchFailure = AccountFailure.UNAVAILABLE
        model.switchAccount(authenticatedState().binding, "user@example.com", "retry")
        advanceUntilIdle()
        assertEquals(AccountUiError.CONNECTION_UNAVAILABLE, model.error.value)
        assertEquals(authenticatedState(), model.sessionState.value)
        assertNull(model.operation.value)
    }

    @Test
    fun emptyUploadRequiresOneConfirmationBeforeActivation() = runTest(dispatcher) {
        val repository = FakeAccountRepository(initialState = localState())
        val model = authViewModel(repository)
        model.prepareLocalUpload(firebase, "user@example.com", "password")
        advanceUntilIdle()
        assertEquals(false, model.uploadPreview.value?.populated)
        assertEquals(0, repository.confirmations)
        model.confirmLocalUpload()
        model.confirmLocalUpload()
        advanceUntilIdle()
        assertEquals(1, repository.confirmations)
        assertNull(model.uploadPreview.value)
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
            model.prepareLocalUpload(firebase, "user@example.com", "password")
            advanceUntilIdle()
            assertEquals(mapOf("tasks" to 3), model.uploadPreview.value?.counts)
            model.confirmLocalUpload()
            advanceUntilIdle()
            assertEquals(true, model.uploadPreview.value?.populated)
            model.confirmLocalUpload()
            advanceUntilIdle()
            assertEquals(if (populated) 0 else 1, repository.confirmations)
            assertEquals(localState(), model.sessionState.value)
            model.cancelLocalUpload()
            advanceUntilIdle()
            assertEquals(1, repository.cancellations)
            assertNull(model.uploadPreview.value)
        }
    }

    @Test
    fun newLocalEpochInvalidatesPreviewAndLegacyResetNeedsBlockedState() = runTest(dispatcher) {
        val repository = FakeAccountRepository(initialState = localState())
        val model = authViewModel(repository)
        model.prepareLocalUpload(firebase, "user@example.com", "password")
        advanceUntilIdle()
        repository.state.value = localState(9)
        model.confirmLocalUpload()
        model.resetLegacyCache()
        advanceUntilIdle()
        assertNull(model.uploadPreview.value)
        assertEquals(0, repository.confirmations)
        assertEquals(0, repository.resets)
        repository.state.value = AccountSessionState.LegacyBlocked(4, null)
        model.startLocalOnly()
        model.resetLegacyCache()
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
            model.prepareLocalUpload(firebase, "user@example.com", "password")
            advanceUntilIdle()
            if (!duringPreview) {
                model.confirmLocalUpload()
                advanceUntilIdle()
            }
            assertEquals(AccountUiError.TOO_LARGE, model.error.value)
            assertEquals(localState(), model.sessionState.value)
            assertNull(model.uploadPreview.value)
            assertNull(model.operation.value)
            model.confirmLocalUpload()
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
        model.prepareLocalUpload(firebase, "user@example.com", "password")
        advanceUntilIdle()
        model.confirmLocalUpload()
        advanceUntilIdle()
        assertEquals(AccountUiError.INVALID_FILE, model.error.value)
        assertNull(model.uploadPreview.value)
        repository.state.value = authenticatedState()
        repository.blockLogout = true
        model.logout()
        advanceUntilIdle()
        assertEquals(AccountUiError.PENDING_CHANGES, model.error.value)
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
        viewModel.restoreSession()
        ioScheduler.runCurrent()
        assertEquals(ioDispatcher, repository.restoreDispatcher)
        assertEquals(AccountUiError.SETUP_IN_PROGRESS, viewModel.error.value)
        assertNull(viewModel.operation.value)
    }

    @Test
    fun exposesWarningFromTokenStorageUseCase() {
        val store = object : AuthTokenStore by NoOpAuthTokenStore {
            override val storageWarning = "credential storage unavailable"
        }
        assertEquals(store.storageWarning, authViewModel(FakeAccountRepository(), tokenStore = store).storageWarning)
    }

    private fun authViewModel(
        repository: FakeAccountRepository,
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
