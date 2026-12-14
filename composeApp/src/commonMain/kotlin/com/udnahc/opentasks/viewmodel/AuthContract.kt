package com.udnahc.opentasks.viewmodel

import com.udnahc.opentasks.data.auth.AccountSessionState
import com.udnahc.opentasks.data.auth.BackendConfig
import com.udnahc.opentasks.data.auth.CacheBinding
import com.udnahc.opentasks.data.auth.CacheMode
import com.udnahc.opentasks.data.auth.LocalUploadPreview
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

sealed interface AuthIntent {
    sealed interface Setup : AuthIntent
    class LoadBackendConfig : Setup
    class TestBackend(val origin: String) : Setup

    sealed interface Action : AuthIntent
    data object RestoreSession : Action
    data object ClearError : Action
    data object StartLocalOnly : Action
    data object ClearLocalData : Action
    data object ResetLegacyCache : Action
    data object Logout : Action
    data object ConfirmLocalUpload : Action
    data object CancelLocalUpload : Action

    // Ordinary classes keep credentials out of generated string representations.
    class Login(val config: BackendConfig?, val email: String, val password: String) : Action
    class Reauthenticate(val config: BackendConfig, val email: String, val password: String) : Action
    class SwitchAccount(val binding: CacheBinding, val email: String, val password: String) : Action
    class PrepareLocalUpload(val config: BackendConfig, val email: String, val password: String) : Action
}

// Setup work belongs to the invoking screen even though Auth outlives both entry points.
internal suspend fun <T : BackendConfig?> Deferred<T>.awaitSetup(): T = try {
    await().also { currentCoroutineContext().ensureActive() }
} finally {
    cancel()
}

internal data class BackendSetupState(
    val pin: CacheBinding?,
    val choice: CacheMode? = null,
    val saved: BackendConfig? = null,
    val draft: BackendConfig? = null,
    val selected: BackendConfig? = null,
    val request: AuthIntent.Setup? = AuthIntent.LoadBackendConfig(),
    val configLoaded: Boolean = false,
    val loadError: AccountUiError? = null,
    val testError: AccountUiError? = null,
) {
    val provider get() = pin?.mode ?: choice

    fun retry(): BackendSetupState =
        if (configLoaded || request != null) this
        else copy(request = AuthIntent.LoadBackendConfig(), loadError = null)

    fun choose(mode: CacheMode): BackendSetupState =
        if (provider != null || !configLoaded) this else copy(choice = mode)

    fun reviewFirebase(config: BackendConfig.Firebase): BackendSetupState {
        if (provider != config.mode || request != null || selected != null || !configLoaded) return this
        if (pin != null && (!config.matches(pin) || saved?.sameDestination(config) == false)) return this
        return copy(draft = config, selected = config)
    }

    fun test(origin: String?): BackendSetupState = when {
        provider != CacheMode.POCKETBASE_V1 || request != null || selected != null || !configLoaded -> this
        origin == null -> copy(testError = AccountUiError.INVALID_ORIGIN)
        else -> copy(request = AuthIntent.TestBackend(origin), testError = null)
    }

    fun clearTest(): BackendSetupState =
        if (request is AuthIntent.LoadBackendConfig) this else copy(request = null, testError = null)

    fun cancelled(expected: AuthIntent.Setup): BackendSetupState =
        if (request === expected) copy(request = null) else this

    fun failed(expected: AuthIntent.Setup, failure: Exception): BackendSetupState {
        val error = if (expected is AuthIntent.TestBackend && failure is IllegalArgumentException) {
            AccountUiError.INVALID_ORIGIN
        } else failure.accountUiError()
        return failed(expected, error)
    }

    private fun failed(expected: AuthIntent.Setup, error: AccountUiError): BackendSetupState {
        if (request !== expected) return this
        return when (expected) {
            is AuthIntent.LoadBackendConfig -> copy(request = null, loadError = error)
            is AuthIntent.TestBackend -> copy(request = null, testError = error)
        }
    }

    fun loaded(expected: AuthIntent.LoadBackendConfig, config: BackendConfig?): BackendSetupState {
        if (request !== expected) return this
        if (pin != null && config != null && !config.matches(pin)) {
            return failed(expected, AccountUiError.DESTINATION_CHANGED)
        }
        return copy(saved = config, request = null, configLoaded = true)
    }

    fun tested(expected: AuthIntent.TestBackend, config: BackendConfig.PocketBase): BackendSetupState {
        if (request !== expected) return this
        val known = (saved as? BackendConfig.PocketBase)?.takeIf { it.origin == expected.origin }
            ?: (draft as? BackendConfig.PocketBase)?.takeIf { it.origin == expected.origin }
        if (config.origin != expected.origin || (pin != null && !config.matches(pin)) ||
            (known != null && !known.sameDestination(config))
        ) return failed(expected, AccountUiError.DESTINATION_CHANGED)
        return copy(request = null, draft = config, selected = config)
    }

    fun back(): BackendSetupState? = when {
        selected != null -> copy(selected = null)
        pin == null && choice != null -> copy(
            choice = null,
            request = request as? AuthIntent.LoadBackendConfig,
            testError = null,
        )
        else -> null
    }
}

internal data class UploadCandidate(val source: AccountSessionState.LocalOnly, val preview: LocalUploadPreview)

internal data class AuthUiState(
    val operation: AccountOperation? = null,
    val error: AccountUiError? = null,
    val candidate: UploadCandidate? = null,
) {
    fun uploadPreviewFor(binding: CacheBinding): LocalUploadPreview? =
        candidate?.takeIf { it.source.binding == binding }?.preview

    fun forSession(session: AccountSessionState): AuthUiState =
        if (candidate == null || candidate.source == session) this else copy(candidate = null)

    fun start(next: AccountOperation): AuthUiState =
        if (operation == null) copy(operation = next, error = null) else this
}
