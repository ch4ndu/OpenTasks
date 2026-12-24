package com.udnahc.opentasks.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.udnahc.opentasks.data.auth.AccountFailure
import com.udnahc.opentasks.data.auth.AccountProblem
import com.udnahc.opentasks.data.auth.AccountSessionState
import com.udnahc.opentasks.data.auth.AuthenticatedAccount
import com.udnahc.opentasks.data.auth.BackendConfig
import com.udnahc.opentasks.data.auth.CacheBinding
import com.udnahc.opentasks.data.auth.SecureTokenStoreException
import com.udnahc.opentasks.data.auth.TokenStorageWarning
import com.udnahc.opentasks.data.auth.canonicalPocketBaseOrigin
import com.udnahc.opentasks.domain.action.account.CancelLocalUploadAction
import com.udnahc.opentasks.domain.action.account.ConfirmLocalUploadAction
import com.udnahc.opentasks.domain.action.account.LoginAccountAction
import com.udnahc.opentasks.domain.action.account.LogoutAccountAction
import com.udnahc.opentasks.domain.action.account.PrepareLocalUploadAction
import com.udnahc.opentasks.domain.action.account.ResetLegacyCacheAction
import com.udnahc.opentasks.domain.action.account.RestoreSessionAction
import com.udnahc.opentasks.domain.action.account.StartLocalOnlyAction
import com.udnahc.opentasks.domain.action.account.SwitchAccountAction
import com.udnahc.opentasks.domain.action.account.TestBackendAction
import com.udnahc.opentasks.domain.action.settings.ClearLocalDataAction
import com.udnahc.opentasks.domain.usecase.account.GetBackendConfigUseCase
import com.udnahc.opentasks.domain.usecase.account.ObserveAccountSessionUseCase
import com.udnahc.opentasks.domain.usecase.auth.ObserveTokenStorageWarningUseCase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

enum class AccountOperation {
    RESTORING, SIGNING_IN, REAUTHENTICATING, SWITCHING, LOGGING_OUT, STARTING_LOCAL,
    CLEARING_LOCAL, PREPARING_UPLOAD, UPLOADING, CANCELLING_UPLOAD, RESETTING_LEGACY,
}

enum class AccountUiError {
    INVALID_INPUT, AUTHENTICATION_REJECTED, CONNECTION_UNAVAILABLE, UNCONFIGURED,
    INVALID_FIREBASE_SETTINGS, INVALID_CONFIG_FILE, CONFIG_TOO_LARGE, INVALID_ORIGIN, DESTINATION_CHANGED,
    UNSUPPORTED, SETUP_IN_PROGRESS, POPULATED, PENDING_CHANGES, SOURCE_CHANGED, INVALID_FILE, TOO_LARGE,
    CREDENTIAL_STORAGE_UNAVAILABLE, SESSION_RESTORE_FAILED, GENERIC,
}

class AuthViewModel(
    observeAccountSession: ObserveAccountSessionUseCase,
    private val restoreSessionAction: RestoreSessionAction,
    private val loginAccountAction: LoginAccountAction,
    private val getBackendConfig: GetBackendConfigUseCase,
    private val testBackendAction: TestBackendAction,
    private val switchAccountAction: SwitchAccountAction,
    private val logoutAccountAction: LogoutAccountAction,
    private val startLocalOnlyAction: StartLocalOnlyAction,
    private val clearLocalDataAction: ClearLocalDataAction,
    observeTokenStorageWarning: ObserveTokenStorageWarningUseCase,
    private val prepareLocalUploadAction: PrepareLocalUploadAction,
    private val confirmLocalUploadAction: ConfirmLocalUploadAction,
    private val cancelLocalUploadAction: CancelLocalUploadAction,
    private val resetLegacyCacheAction: ResetLegacyCacheAction,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    val sessionState: StateFlow<AccountSessionState> = observeAccountSession()
    val storageWarning: TokenStorageWarning? = observeTokenStorageWarning()
    private val mutableState = MutableStateFlow(AuthUiState())
    internal val uiState = mutableState.asStateFlow()
    private class SetupRequest(val intent: AuthIntent.Setup, val session: AccountSessionState)
    private var setupRequest: SetupRequest? = null

    init {
        viewModelScope.launch {
            sessionState.collect { session ->
                if (setupRequest?.session != session) setupRequest = null
                mutableState.update { it.forSession(session) }
            }
        }
    }

    fun onIntent(intent: AuthIntent.Action) {
        when (intent) {
            AuthIntent.RestoreSession -> runOperation(AccountOperation.RESTORING) { restoreSessionAction() }
            AuthIntent.ClearError -> mutableState.update { it.copy(error = null) }
            AuthIntent.StartLocalOnly -> startLocalOnly()
            AuthIntent.ClearLocalData -> clearLocalData()
            AuthIntent.ResetLegacyCache -> resetLegacyCache()
            AuthIntent.Logout -> logout()
            AuthIntent.ConfirmLocalUpload -> confirmLocalUpload()
            AuthIntent.CancelLocalUpload -> cancelLocalUpload()
            is AuthIntent.Login -> login(intent.config, intent.email, intent.password)
            is AuthIntent.Reauthenticate -> reauthenticate(intent.config, intent.email, intent.password)
            is AuthIntent.SwitchAccount -> switchAccount(intent.binding, intent.email, intent.password)
            is AuthIntent.PrepareLocalUpload -> prepareLocalUpload(intent.config, intent.email, intent.password)
        }
    }

    fun onIntent(intent: AuthIntent.LoadBackendConfig): Deferred<BackendConfig?> =
        requestSetup(intent) { loadBackendConfig() }

    fun onIntent(intent: AuthIntent.TestBackend): Deferred<BackendConfig.PocketBase> =
        requestSetup(intent) { expected -> testBackend(intent.origin, expected) }

    private fun <T : BackendConfig?> requestSetup(
        intent: AuthIntent.Setup,
        read: suspend (AccountSessionState) -> T,
    ): Deferred<T> {
        if (setupRequest?.intent === intent) {
            return CompletableDeferred<T>().apply { cancel() }
        }
        val request = SetupRequest(intent, sessionState.value)
        setupRequest = request
        return viewModelScope.async {
            fun requireCurrent() {
                if (setupRequest !== request || sessionState.value != request.session) {
                    throw CancellationException("Setup request replaced")
                }
            }
            try {
                requireCurrent()
                val result = withContext(ioDispatcher) {
                    if (sessionState.value != request.session) throw CancellationException("Setup session changed")
                    read(request.session)
                }
                requireCurrent()
                result
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                requireCurrent()
                throw failure
            } finally {
                if (setupRequest === request) setupRequest = null
            }
        }
    }

    private suspend fun loadBackendConfig(): BackendConfig? = getBackendConfig().first()

    private suspend fun testBackend(origin: String, expected: AccountSessionState): BackendConfig.PocketBase {
        val canonical = canonicalPocketBaseOrigin(origin)
        val pin = when (expected) {
            AccountSessionState.SignedOut, is AccountSessionState.LocalOnly -> null
            is AccountSessionState.ReauthenticationRequired -> expected.binding?.takeIf { it.canonicalEndpoint == canonical }
                ?: throw AccountProblem(AccountFailure.UNSUPPORTED)
            else -> throw AccountProblem(AccountFailure.UNSUPPORTED)
        }
        val tested = testBackendAction(canonical)
        if (pin != null && !tested.matches(pin)) {
            throw AccountProblem(AccountFailure.UNSUPPORTED)
        }
        return tested
    }

    private fun login(config: BackendConfig?, email: String, password: String) {
        if (sessionState.value != AccountSessionState.SignedOut) return
        runOperation(AccountOperation.SIGNING_IN) {
            if (config == null) throw AccountProblem(AccountFailure.UNCONFIGURED)
            loginAccountAction(config, email, password)
        }
    }

    private fun startLocalOnly() {
        if (sessionState.value != AccountSessionState.SignedOut) return
        runOperation(AccountOperation.STARTING_LOCAL) { startLocalOnlyAction() }
    }

    private fun clearLocalData() {
        if (sessionState.value !is AccountSessionState.LocalOnly || uiState.value.candidate != null) return
        runOperation(AccountOperation.CLEARING_LOCAL) { clearLocalDataAction() }
    }

    private fun resetLegacyCache() {
        if (sessionState.value !is AccountSessionState.LegacyBlocked) return
        runOperation(AccountOperation.RESETTING_LEGACY) { resetLegacyCacheAction() }
    }

    private fun prepareLocalUpload(config: BackendConfig, email: String, password: String) {
        val session = sessionState.value as? AccountSessionState.LocalOnly ?: return
        if (uiState.value.candidate != null) return
        runOperation(AccountOperation.PREPARING_UPLOAD) {
            val preview = prepareLocalUploadAction(config, email, password)
            if (sessionState.value != session) return@runOperation
            val destination = preview.destination
            if (destination == null || !config.matches(destination) || destination.accountId != preview.account.accountId) {
                cancelLocalUploadAction()
                throw AccountProblem(AccountFailure.UNSUPPORTED)
            }
            mutableState.update { it.copy(candidate = UploadCandidate(session, preview)) }
        }
    }

    private fun confirmLocalUpload() {
        val (session, preview) = uiState.value.candidate ?: return
        if (preview.populated || sessionState.value != session) return
        runOperation(AccountOperation.UPLOADING) {
            try {
                confirmLocalUploadAction()
                mutableState.update { it.copy(candidate = null) }
            } catch (failure: AccountProblem) {
                // A competing first writer may have claimed the account since preview.
                val occupied = failure.reason == AccountFailure.POPULATED ||
                    failure.reason == AccountFailure.SETUP_IN_PROGRESS
                if (sessionState.value == session && occupied) {
                    mutableState.update { it.copy(candidate = UploadCandidate(session, preview.copy(populated = true))) }
                } else {
                    mutableState.update { it.copy(candidate = null) }
                }
                throw failure
            }
        }
    }

    private fun cancelLocalUpload() {
        if (sessionState.value !is AccountSessionState.LocalOnly) return
        runOperation(AccountOperation.CANCELLING_UPLOAD) {
            cancelLocalUploadAction()
            mutableState.update { it.copy(candidate = null) }
        }
    }

    private fun reauthenticate(config: BackendConfig, email: String, password: String) {
        val session = sessionState.value
        val pin = when (session) {
            is AccountSessionState.ReauthenticationRequired -> session.binding
            is AccountSessionState.Authenticated -> session.binding
            else -> return
        }
        runOperation(AccountOperation.REAUTHENTICATING) {
            if (pin == null || !config.matches(pin) || getBackendConfig().first()?.sameDestination(config) == false) {
                throw AccountProblem(AccountFailure.UNSUPPORTED)
            }
            if (sessionState.value == session) loginAccountAction.reauthenticate(config, email, password)
        }
    }

    private fun switchAccount(binding: CacheBinding, email: String, password: String) {
        val session = sessionState.value as? AccountSessionState.Authenticated ?: return
        if (session.binding != binding) return
        runOperation(AccountOperation.SWITCHING) { switchAccountAction(email, password) }
    }

    private fun logout() {
        if (sessionState.value !is AccountSessionState.Authenticated) return
        runOperation(AccountOperation.LOGGING_OUT) { logoutAccountAction() }
    }

    private fun runOperation(operation: AccountOperation, block: suspend () -> Unit) {
        val expected = sessionState.value
        if (mutableState.getAndUpdate { it.start(operation) }.operation != null) return
        viewModelScope.launch(ioDispatcher) {
            var error: AccountUiError? = null
            try {
                if (operation != AccountOperation.RESTORING && sessionState.value != expected) return@launch
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.accountUiError(operation)
            } finally {
                mutableState.update { it.forSession(sessionState.value).copy(operation = null, error = error) }
            }
        }
    }
}

internal fun Exception.accountUiError(operation: AccountOperation? = null): AccountUiError = when (this) {
    is CancellationException -> throw this
    is AccountProblem -> reason.uiError()
    is SecureTokenStoreException -> AccountUiError.CREDENTIAL_STORAGE_UNAVAILABLE
    is IllegalArgumentException -> AccountUiError.INVALID_INPUT
    else -> if (operation == AccountOperation.RESTORING) AccountUiError.SESSION_RESTORE_FAILED else AccountUiError.GENERIC
}

private fun AccountFailure.uiError(): AccountUiError = when (this) {
    AccountFailure.INVALID_CREDENTIALS -> AccountUiError.AUTHENTICATION_REJECTED
    AccountFailure.UNAVAILABLE -> AccountUiError.CONNECTION_UNAVAILABLE
    AccountFailure.UNCONFIGURED -> AccountUiError.UNCONFIGURED
    AccountFailure.UNSUPPORTED -> AccountUiError.UNSUPPORTED
    AccountFailure.SETUP_IN_PROGRESS -> AccountUiError.SETUP_IN_PROGRESS
    AccountFailure.POPULATED -> AccountUiError.POPULATED
    AccountFailure.PENDING_CHANGES -> AccountUiError.PENDING_CHANGES
    AccountFailure.SOURCE_CHANGED -> AccountUiError.SOURCE_CHANGED
    AccountFailure.INVALID_FILE -> AccountUiError.INVALID_FILE
    AccountFailure.TOO_LARGE -> AccountUiError.TOO_LARGE
    AccountFailure.STORAGE -> AccountUiError.CREDENTIAL_STORAGE_UNAVAILABLE
    AccountFailure.RETRY -> AccountUiError.GENERIC
}

internal fun AuthenticatedAccount.displayLabel(): String =
    displayName?.takeIf { it.isNotBlank() } ?: email?.takeIf { it.isNotBlank() } ?: accountId
