package com.udnahc.opentasks.ui.screens

import com.udnahc.opentasks.data.auth.AccountReauthenticationReason
import com.udnahc.opentasks.data.auth.AccountSessionFreshness
import com.udnahc.opentasks.data.auth.AccountSessionState
import com.udnahc.opentasks.data.auth.AccountTransition
import com.udnahc.opentasks.data.auth.AccountTransitionPhase
import com.udnahc.opentasks.data.auth.AuthenticatedAccount
import com.udnahc.opentasks.data.auth.BackendConfig
import com.udnahc.opentasks.data.auth.CacheBinding
import com.udnahc.opentasks.data.auth.CacheMode
import com.udnahc.opentasks.data.auth.LOCAL_CACHE_OWNER_ID
import com.udnahc.opentasks.ui.theme.WindowSizeCategory
import com.udnahc.opentasks.viewmodel.AccountOperation
import com.udnahc.opentasks.viewmodel.AccountUiError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AccountSessionUiContractTest {
    private val account = AuthenticatedAccount(
        accountId = "account-a",
        email = "a@example.com",
        displayName = "Account A",
    )
    private val binding = CacheBinding(
        canonicalEndpoint = "project",
        serverInstanceId = "project",
        accountId = account.accountId,
        capabilityVersion = 1,
        mode = CacheMode.FIREBASE,
        boundaryEpoch = 7,
    )

    @Test
    fun startupSessionStatesRouteToTheCorrectAccountSurface() {
        val transition = AccountTransition(
            sourceAccountId = account.accountId,
            destinationAccountId = "account-b",
            canonicalEndpoint = binding.canonicalEndpoint,
            serverInstanceId = binding.serverInstanceId,
            capabilityVersion = binding.capabilityVersion,
            boundaryEpoch = binding.boundaryEpoch + 1,
            phase = AccountTransitionPhase.PREPARED,
        )

        val server = BackendConfig.PocketBase("https://tasks.example.com", "original").binding(account.accountId, 7)
        val routes = listOf(
            AccountSessionState.Restoring to AccountSessionRoute.RESTORING,
            AccountSessionState.SignedOut to AccountSessionRoute.SIGN_IN,
            AccountSessionState.LegacyBlocked(null, 3) to AccountSessionRoute.LEGACY_BLOCKED,
            AccountSessionState.ReauthenticationRequired(
                account = null,
                reason = AccountReauthenticationReason.CACHE_BINDING_MISSING,
            ) to AccountSessionRoute.SIGN_IN,
            AccountSessionState.ReauthenticationRequired(
                account = account,
                reason = AccountReauthenticationReason.AUTHENTICATION_REJECTED,
                canonicalEndpoint = binding.canonicalEndpoint,
            ) to AccountSessionRoute.REAUTHENTICATE,
            AccountSessionState.Transitioning(transition) to AccountSessionRoute.TRANSITIONING,
            AccountSessionState.Authenticated(
                account = account,
                binding = binding,
                freshness = AccountSessionFreshness.ONLINE,
            ) to AccountSessionRoute.ACTIVE,
            AccountSessionState.Authenticated(
                account = account,
                binding = binding.copy(mode = CacheMode.POCKETBASE),
                freshness = AccountSessionFreshness.OFFLINE,
            ) to AccountSessionRoute.RESTORING,
            AccountSessionState.Authenticated(
                account, server, AccountSessionFreshness.OFFLINE,
            ) to AccountSessionRoute.ACTIVE,
            AccountSessionState.Authenticated(
                account, server.copy(accountId = "another"), AccountSessionFreshness.ONLINE,
            ) to AccountSessionRoute.RESTORING,
            AccountSessionState.Authenticated(
                account, server.copy(boundaryEpoch = 0), AccountSessionFreshness.ONLINE,
            ) to AccountSessionRoute.RESTORING,
            AccountSessionState.ReauthenticationRequired(
                null, AccountReauthenticationReason.TOKEN_UNAVAILABLE, binding = server,
            ) to AccountSessionRoute.REAUTHENTICATE,
            AccountSessionState.LocalOnly(
                CacheBinding(
                    canonicalEndpoint = "",
                    serverInstanceId = "",
                    accountId = LOCAL_CACHE_OWNER_ID,
                    capabilityVersion = 0,
                    boundaryEpoch = 9L,
                    mode = CacheMode.LOCAL_ONLY,
                )
            ) to AccountSessionRoute.ACTIVE,
        )

        routes.forEach { (state, expectedRoute) ->
            assertEquals(expectedRoute, accountSessionRoute(state))
        }
    }

    @Test
    fun credentialsRequireASelectedDestinationAndIdleForm() {
        assertFalse(canSubmitAccountSession(null, "a@example.com", "password", false))
        assertFalse(canSubmitAccountSession("project", "", "password", false))
        assertFalse(canSubmitAccountSession("project", "a@example.com", "", false))
        assertFalse(canSubmitAccountSession("project", "a@example.com", "password", true))
        assertTrue(canSubmitAccountSession("project", "a@example.com", "password", false))
    }

    @Test
    fun acceptedSubmissionClearsPasswordAndRejectedSubmissionRetainsIt() {
        val accepted = submitAccountSession(
            mode = AccountSessionEntryMode.SIGN_IN,
            destination = "project",
            emailInput = "a@example.com",
            passwordInput = "secret",
            isBusy = false,
        )

        assertEquals("", accepted.passwordInput)
        assertEquals("a@example.com", accepted.submission?.email)
        assertEquals("secret", accepted.submission?.password)

        val reauthentication = submitAccountSession(
            mode = AccountSessionEntryMode.REAUTHENTICATE,
            destination = "project",
            emailInput = "a@example.com",
            passwordInput = "secret",
            isBusy = false,
        )
        assertEquals(AccountSessionEntryMode.REAUTHENTICATE, reauthentication.submission?.mode)
        assertEquals("", reauthentication.passwordInput)

        val rejected = submitAccountSession(
            mode = AccountSessionEntryMode.SIGN_IN,
            destination = null,
            emailInput = "a@example.com",
            passwordInput = "secret",
            isBusy = false,
        )
        assertNull(rejected.submission)
        assertEquals("secret", rejected.passwordInput)
    }

    @Test
    fun accountSessionUsesSplitWelcomeOnlyForExpandedWindows() {
        assertEquals(AccountSessionLayout.COMPACT, accountSessionLayoutFor(WindowSizeCategory.COMPACT))
        assertEquals(AccountSessionLayout.COMPACT, accountSessionLayoutFor(WindowSizeCategory.MEDIUM))
        assertEquals(AccountSessionLayout.LARGER, accountSessionLayoutFor(WindowSizeCategory.EXPANDED))
    }

    @Test
    fun accountControlsExposeSameAccountActionsAndDisableThemDuringTransitions() {
        val noAccount = accountControlAvailability(null, isLocalOnly = false, operation = null, hasDestination = true)
        assertFalse(noAccount.canSwitchAccount)
        assertFalse(noAccount.canLogout)
        assertFalse(noAccount.canClearLocalData)
        assertFalse(noAccount.canConnectBackend)

        val available = accountControlAvailability(account, isLocalOnly = false, operation = null, hasDestination = true)
        assertTrue(available.canSwitchAccount)
        assertTrue(available.canLogout)
        assertFalse(available.canClearLocalData)
        assertFalse(available.canConnectBackend)

        val busy = accountControlAvailability(account, false, AccountOperation.SWITCHING, hasDestination = true)
        assertFalse(busy.canSwitchAccount)
        assertFalse(busy.canLogout)

        val local = accountControlAvailability(null, isLocalOnly = true, operation = null, hasDestination = true)
        assertFalse(local.canSwitchAccount)
        assertFalse(local.canLogout)
        assertTrue(local.canClearLocalData)
        assertTrue(local.canConnectBackend)
        val unconfigured = accountControlAvailability(null, true, null, hasDestination = false)
        assertTrue(unconfigured.canClearLocalData)
        assertTrue(unconfigured.canConnectBackend)
        val preparing = accountControlAvailability(null, true, AccountOperation.PREPARING_UPLOAD, hasDestination = false)
        assertFalse(preparing.canConnectBackend)
        assertFalse(preparing.canClearLocalData)
    }

    @Test
    fun retryIsShownOnlyAfterAnAccountOperationFails() {
        assertFalse(shouldShowAccountRetry(operation = null, error = null))
        assertFalse(
            shouldShowAccountRetry(
                operation = AccountOperation.RESTORING,
                error = null,
            )
        )
        assertFalse(
            shouldShowAccountRetry(
                operation = AccountOperation.RESTORING,
                error = AccountUiError.SESSION_RESTORE_FAILED,
            )
        )
        assertTrue(
            shouldShowAccountRetry(
                operation = null,
                error = AccountUiError.SESSION_RESTORE_FAILED,
            )
        )
    }

    @Test
    fun idleTransitionKeepsRetryAfterDismissingOfflineErrorUntilRestoreStarts() {
        assertTrue(shouldShowAccountRetry(null, AccountUiError.CONNECTION_UNAVAILABLE, hasPendingTransition = true))
        assertTrue(shouldShowAccountRetry(null, null, hasPendingTransition = true))
        assertFalse(shouldShowAccountRetry(AccountOperation.RESTORING, null, hasPendingTransition = true))
    }
}
