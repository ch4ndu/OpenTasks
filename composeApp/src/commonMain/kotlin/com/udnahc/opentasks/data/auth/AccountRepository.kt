package com.udnahc.opentasks.data.auth

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.StateFlow

data class LocalUploadPreview(
    val account: AuthenticatedAccount,
    val counts: Map<String, Int>,
    val populated: Boolean,
    val destination: CacheBinding? = null,
)

interface AccountRepository {
    val sessionState: StateFlow<AccountSessionState>

    /**
     * Synchronously captures the active boundary if already established, or returns a one-shot
     * replayable deferred bound to the single in-flight cold-start restoration attempt.
     */
    fun captureOrAwaitInitialRestoreBoundary(): Deferred<AccountBoundary?> =
        CompletableDeferred(sessionState.value.activeBindingOrNull()?.asAccountBoundary())

    suspend fun restoreSession(): AccountSessionState
    suspend fun restoreForBoundary(expected: AccountBoundary): AccountSessionState? =
        restoreSession().takeIf { it.activeBindingOrNull()?.asAccountBoundary() == expected }

    suspend fun startLocalOnly(): AccountSessionState
    suspend fun clearLocalData(): AccountSessionState
    suspend fun login(email: String, password: String): AccountSessionState
    suspend fun reauthenticate(email: String, password: String): AccountSessionState
    suspend fun switchAccount(email: String, password: String): AccountSessionState
    suspend fun logout(): AccountSessionState

    /** Editable prefill, or the pinned configuration during reauthentication. */
    suspend fun getBackendConfig(): BackendConfig? = null
    suspend fun testBackend(origin: String): BackendConfig.PocketBase = accountFailure(AccountFailure.UNCONFIGURED)

    suspend fun login(config: BackendConfig, email: String, password: String): AccountSessionState =
        accountFailure(AccountFailure.UNCONFIGURED)

    suspend fun reauthenticate(config: BackendConfig, email: String, password: String): AccountSessionState =
        accountFailure(AccountFailure.UNCONFIGURED)

    suspend fun prepareLocalUpload(config: BackendConfig, email: String, password: String): LocalUploadPreview =
        accountFailure(AccountFailure.UNCONFIGURED)

    suspend fun prepareLocalUpload(email: String, password: String): LocalUploadPreview =
        accountFailure(FirebaseAccountFailure.UNAVAILABLE)

    suspend fun confirmLocalUpload(): Unit = accountFailure(FirebaseAccountFailure.UNAVAILABLE)
    suspend fun cancelLocalUpload(): Unit = accountFailure(FirebaseAccountFailure.UNAVAILABLE)
    suspend fun resetLegacyCache(): AccountSessionState = accountFailure(FirebaseAccountFailure.UNAVAILABLE)
}
