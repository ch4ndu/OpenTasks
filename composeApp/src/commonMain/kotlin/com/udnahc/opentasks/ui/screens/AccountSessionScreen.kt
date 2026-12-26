package com.udnahc.opentasks.ui.screens

import com.udnahc.opentasks.data.auth.TokenStorageWarning
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextFieldColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import com.udnahc.opentasks.data.auth.AccountReauthenticationReason
import com.udnahc.opentasks.data.auth.AccountSessionState
import com.udnahc.opentasks.data.auth.AuthenticatedAccount
import com.udnahc.opentasks.data.auth.BackendConfig
import com.udnahc.opentasks.data.auth.CacheMode
import com.udnahc.opentasks.data.auth.isValidRemoteBinding
import com.udnahc.opentasks.ui.theme.OpenTasksTheme
import com.udnahc.opentasks.ui.theme.isReimagined
import com.udnahc.opentasks.viewmodel.AccountOperation
import com.udnahc.opentasks.viewmodel.AccountUiError
import com.udnahc.opentasks.viewmodel.displayLabel
import opentasks.composeapp.generated.resources.*
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

internal enum class AccountSessionEntryMode {
    SIGN_IN,
    REAUTHENTICATE,
    UPLOAD,
    SWITCH,
}

@Composable
internal fun AccountSessionScreen(
    reauthentication: AccountSessionState.ReauthenticationRequired?,
    operation: AccountOperation?,
    error: AccountUiError?,
    storageWarning: TokenStorageWarning?,
    loadConfig: suspend () -> BackendConfig?,
    testBackend: suspend (String) -> BackendConfig.PocketBase,
    onSubmit: (BackendConfig, String, String) -> Unit,
    onUseWithoutSync: () -> Unit,
    onRetry: () -> Unit,
    onClearError: () -> Unit,
) {
    val pin = reauthentication?.binding?.takeIf { it.isValidRemoteBinding() }
    val isBusy = operation != null
    var connecting by rememberSaveable(reauthentication) { mutableStateOf(false) }
    if (connecting && (reauthentication == null || pin != null)) {
        BackendSetup(
            reauthentication = reauthentication,
            isBusy = isBusy,
            error = error,
            storageWarning = storageWarning,
            loadConfig = loadConfig,
            testBackend = testBackend,
            onSubmit = onSubmit,
            onClearError = onClearError,
            onCancel = { connecting = false },
        )
        return
    }

    val dimens = OpenTasksTheme.dimens
    val button = Modifier.fillMaxWidth().heightIn(min = dimens.minimumInteractiveTargetSize)
    fun connect() {
        onClearError()
        connecting = true
    }

    AccountWelcomeLayout(showWelcome = reauthentication == null) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(dimens.spacerXLarge)) {
            if (reauthentication == null) {
                if (accountSessionLayoutFor(OpenTasksTheme.windowSizeCategory) == AccountSessionLayout.LARGER) {
                    Text(stringResource(Res.string.account_welcome_title), style = MaterialTheme.typography.headlineSmall)
                }
                Button(onClick = onUseWithoutSync, enabled = !isBusy, modifier = button) {
                    Text(stringResource(if (isBusy) Res.string.loading else Res.string.get_started))
                }
                Text(
                    text = stringResource(Res.string.account_local_description),
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(onClick = ::connect, enabled = !isBusy, modifier = button) {
                    Text(stringResource(Res.string.connect_backend))
                }
            } else {
                Text(stringResource(Res.string.account_reauthenticate), style = MaterialTheme.typography.headlineSmall)
                Text(reauthenticationReasonText(reauthentication.reason))
                if (pin != null) {
                    BackendDestination(pin.mode, pin.canonicalEndpoint)
                    Text(stringResource(Res.string.backend_repair_help))
                    Button(onClick = ::connect, enabled = !isBusy, modifier = button) {
                        Text(stringResource(Res.string.backend_review_settings))
                    }
                } else {
                    Text(stringResource(Res.string.backend_missing_binding))
                }
                TextButton(onClick = onRetry, enabled = !isBusy, modifier = button) {
                    Text(stringResource(if (isBusy) Res.string.loading else Res.string.account_retry))
                }
            }
            if (error != null) AccountErrorMessage(error, onClearError)
        }
    }
}

@Composable
internal fun AccountCredentials(
    mode: AccountSessionEntryMode,
    provider: CacheMode,
    destination: String,
    account: AuthenticatedAccount?,
    isBusy: Boolean,
    error: AccountUiError?,
    storageWarning: TokenStorageWarning?,
    onSubmit: (String, String) -> Unit,
    onClearError: () -> Unit,
    onBack: (() -> Unit)?,
    onCancel: () -> Unit,
) {
    val dimens = OpenTasksTheme.dimens
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    var emailInput by rememberSaveable(mode, provider, destination, account?.accountId) {
        mutableStateOf(account?.email.orEmpty())
    }
    // Keep credentials above the responsive branches. Never save a password.
    var passwordInput by remember(mode, provider, destination, account?.accountId) { mutableStateOf("") }
    var passwordVisible by remember(mode, provider, destination, account?.accountId) { mutableStateOf(false) }

    fun submit() {
        val result = submitAccountSession(mode, destination, emailInput, passwordInput, isBusy)
        passwordInput = result.passwordInput
        val submission = result.submission ?: return
        passwordVisible = false
        onSubmit(submission.email, submission.password)
    }

    val submitLabel = when (mode) {
        AccountSessionEntryMode.REAUTHENTICATE -> Res.string.account_reauthenticate
        AccountSessionEntryMode.SWITCH -> Res.string.account_switch
        else -> Res.string.account_sign_in
    }
    AccountWelcomeLayout(showWelcome = mode == AccountSessionEntryMode.SIGN_IN) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(dimens.spacerLarge)) {
            BackendDestination(provider, destination)
            Text(
                when (mode) {
                    AccountSessionEntryMode.SIGN_IN -> stringResource(Res.string.account_sign_in_description)
                    AccountSessionEntryMode.REAUTHENTICATE -> if (account == null) {
                        stringResource(Res.string.backend_repair_help)
                    } else {
                        stringResource(Res.string.account_reauthenticate_description, account.displayLabel())
                    }
                    AccountSessionEntryMode.UPLOAD -> stringResource(Res.string.firebase_check_account)
                    AccountSessionEntryMode.SWITCH -> stringResource(Res.string.account_switch_description)
                },
                style = MaterialTheme.typography.bodyMedium,
            )
            OutlinedTextField(
                value = emailInput,
                onValueChange = { emailInput = it },
                label = { Text(stringResource(Res.string.account_email)) },
                singleLine = true,
                enabled = !isBusy,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Email,
                    imeAction = ImeAction.Next,
                ),
                keyboardActions = KeyboardActions(onNext = { focusManager.moveFocus(FocusDirection.Next) }),
                modifier = Modifier.fillMaxWidth(),
                colors = accountTextFieldColors(filled = true),
                shape = RoundedCornerShape(dimens.cornerXLarge),
            )
            OutlinedTextField(
                value = passwordInput,
                onValueChange = { passwordInput = it },
                label = { Text(stringResource(Res.string.account_password)) },
                singleLine = true,
                enabled = !isBusy,
                visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    IconButton(onClick = { passwordVisible = !passwordVisible }, enabled = !isBusy) {
                        Icon(
                            painterResource(if (passwordVisible) Res.drawable.ic_visibility_off else Res.drawable.ic_visibility),
                            contentDescription = stringResource(
                                if (passwordVisible) Res.string.account_hide_password else Res.string.account_show_password,
                            ),
                        )
                    }
                },
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(
                    onDone = {
                        focusManager.clearFocus()
                        submit()
                    },
                ),
                modifier = Modifier.fillMaxWidth(),
                colors = accountTextFieldColors(filled = true),
                shape = RoundedCornerShape(dimens.cornerXLarge),
            )
            if (storageWarning != null) {
                val detail = when (storageWarning) {
                    TokenStorageWarning.OWNER_ONLY_FILE ->
                        stringResource(Res.string.account_storage_warning_owner_only_file)
                }
                Text(stringResource(Res.string.account_storage_warning, detail), style = MaterialTheme.typography.bodySmall)
            }
            if (error != null) AccountErrorMessage(error, onClearError)
            Button(
                onClick = ::submit,
                enabled = canSubmitAccountSession(destination, emailInput, passwordInput, isBusy),
                modifier = Modifier.fillMaxWidth().heightIn(min = dimens.minimumInteractiveTargetSize),
                shape = RoundedCornerShape(dimens.cornerXLarge),
            ) {
                if (isBusy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(dimens.iconDefault),
                        color = MaterialTheme.colorScheme.onPrimary,
                        strokeWidth = dimens.dividerThick,
                    )
                    Spacer(Modifier.width(dimens.spacerLarge))
                }
                Text(stringResource(if (isBusy) Res.string.loading else submitLabel))
            }
            SetupNavigation(isBusy, onBack, onCancel)
        }
    }
}

@Composable
internal fun BackendDestination(provider: CacheMode, endpoint: String, modifier: Modifier = Modifier) {
    val label = if (provider == CacheMode.FIREBASE) Res.string.firebase_project_value else Res.string.pocketbase_server_value
    Column(modifier, verticalArrangement = Arrangement.spacedBy(OpenTasksTheme.dimens.spacerSmall)) {
        Text(
            stringResource(label, endpoint),
            modifier = Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleMedium,
        )
        if (provider == CacheMode.POCKETBASE_V1 && endpoint.startsWith("http://")) {
            PocketBaseHttpWarning()
        }
    }
}

@Composable
internal fun PocketBaseHttpWarning() {
    Text(
        stringResource(Res.string.pocketbase_http_warning),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.error,
    )
}

@Composable
internal fun accountTextFieldColors(filled: Boolean = false): TextFieldColors = OutlinedTextFieldDefaults.colors(
    focusedContainerColor = if (filled || isReimagined) MaterialTheme.colorScheme.surface else androidx.compose.ui.graphics.Color.Transparent,
    unfocusedContainerColor = if (filled || isReimagined) MaterialTheme.colorScheme.surface else androidx.compose.ui.graphics.Color.Transparent,
    focusedTextColor = MaterialTheme.colorScheme.onSurface,
    unfocusedTextColor = MaterialTheme.colorScheme.onSurface,
    disabledTextColor = MaterialTheme.colorScheme.onSurface,
    cursorColor = MaterialTheme.colorScheme.primary,
    focusedLabelColor = MaterialTheme.colorScheme.onSurfaceVariant,
    unfocusedLabelColor = MaterialTheme.colorScheme.onSurfaceVariant,
    disabledLabelColor = MaterialTheme.colorScheme.onSurfaceVariant,
    focusedPlaceholderColor = MaterialTheme.colorScheme.onSurfaceVariant,
    unfocusedPlaceholderColor = MaterialTheme.colorScheme.onSurfaceVariant,
    disabledPlaceholderColor = MaterialTheme.colorScheme.onSurfaceVariant,
)

@Composable
internal fun AccountSessionStatusScreen(
    operation: AccountOperation?,
    error: AccountUiError?,
    onRetry: () -> Unit,
    onClearError: () -> Unit,
    hasPendingTransition: Boolean = false,
) {
    AccountStatusPanel(
        title = stringResource(Res.string.account_restore),
        message = stringResource(Res.string.account_restoring),
        operation = operation,
        error = error,
        hasPendingTransition = hasPendingTransition,
        onRetry = onRetry,
        onClearError = onClearError,
    )
}

@Composable
internal fun AccountTransitionScreen(
    operation: AccountOperation?,
    error: AccountUiError?,
    onRetry: () -> Unit,
    onClearError: () -> Unit,
) {
    AccountStatusPanel(
        title = stringResource(Res.string.account_session_transitioning),
        message = stringResource(Res.string.account_finish_setup),
        operation = operation,
        error = error,
        hasPendingTransition = true,
        onRetry = onRetry,
        onClearError = onClearError,
    )
}

@Composable
internal fun LegacyBlockedScreen(
    state: AccountSessionState.LegacyBlocked,
    operation: AccountOperation?,
    error: AccountUiError?,
    onReset: () -> Unit,
    onClearError: () -> Unit,
) {
    var confirming by remember(state) { mutableStateOf(false) }
    val idle = operation == null
    AccountWelcomeLayout(showWelcome = false) {
        val unknown = stringResource(Res.string.legacy_unknown)
        Text(stringResource(Res.string.legacy_title), style = MaterialTheme.typography.headlineSmall)
        Text(stringResource(Res.string.legacy_explanation))
        Text(stringResource(Res.string.legacy_counts, state.unsyncedRows?.toString() ?: unknown,
            state.pendingFiles?.toString() ?: unknown))
        Text(stringResource(Res.string.legacy_loss), color = MaterialTheme.colorScheme.error)
        if (error != null) AccountErrorMessage(error, onClearError)
        Button(onClick = { confirming = true }, enabled = idle) {
            Text(stringResource(if (idle) Res.string.legacy_start else Res.string.loading))
        }
    }
    if (confirming && idle) {
        ConfirmDestructiveDialog(
            title = stringResource(Res.string.legacy_confirm_title),
            message = stringResource(Res.string.legacy_loss),
            confirmLabel = stringResource(Res.string.legacy_confirm),
            onConfirm = {
                confirming = false
                onReset()
            },
            onDismiss = { confirming = false },
        )
    }
}

@Composable
private fun AccountStatusPanel(
    title: String,
    message: String,
    operation: AccountOperation?,
    error: AccountUiError?,
    hasPendingTransition: Boolean,
    onRetry: () -> Unit,
    onClearError: () -> Unit,
) {
    val dimens = OpenTasksTheme.dimens
    var dismissedFailure by remember(operation) { mutableStateOf(false) }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = dimens.authPanelMaxWidth)
                .padding(dimens.paddingXXLarge),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(dimens.spacerXLarge),
        ) {
            val showRetry = shouldShowAccountRetry(operation, error, hasPendingTransition || dismissedFailure)
            if (!showRetry) {
                CircularProgressIndicator()
            }
            Text(
                text = title,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
            )
            if (error == null && !dismissedFailure) {
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (error != null) {
                AccountErrorMessage(error = error, onClear = {
                    dismissedFailure = true
                    onClearError()
                })
            }
            if (showRetry) {
                TextButton(onClick = onRetry) {
                    Text(stringResource(Res.string.account_retry))
                }
            }
        }
    }
}

internal fun shouldShowAccountRetry(
    operation: AccountOperation?,
    error: AccountUiError?,
    hasPendingTransition: Boolean = false,
): Boolean = operation == null && (error != null || hasPendingTransition)

@Composable
internal fun AccountErrorMessage(
    error: AccountUiError,
    onClear: (() -> Unit)?,
) {
    val message = stringResource(when (error) {
        AccountUiError.INVALID_INPUT -> Res.string.account_session_invalid_input
        AccountUiError.AUTHENTICATION_REJECTED -> Res.string.account_session_credentials_rejected
        AccountUiError.CONNECTION_UNAVAILABLE -> Res.string.account_session_connection_failed
        AccountUiError.UNCONFIGURED -> Res.string.backend_unconfigured
        AccountUiError.INVALID_FIREBASE_SETTINGS -> Res.string.firebase_invalid_settings
        AccountUiError.INVALID_CONFIG_FILE -> Res.string.firebase_invalid_config
        AccountUiError.CONFIG_TOO_LARGE -> Res.string.firebase_config_too_large
        AccountUiError.INVALID_ORIGIN -> Res.string.pocketbase_invalid_origin
        AccountUiError.DESTINATION_CHANGED -> Res.string.backend_changed
        AccountUiError.UNSUPPORTED -> Res.string.firebase_unsupported
        AccountUiError.SETUP_IN_PROGRESS -> Res.string.firebase_setup_in_progress
        AccountUiError.POPULATED -> Res.string.firebase_populated
        AccountUiError.PENDING_CHANGES -> Res.string.firebase_pending_changes
        AccountUiError.SOURCE_CHANGED -> Res.string.firebase_source_changed
        AccountUiError.INVALID_FILE -> Res.string.firebase_invalid_file
        AccountUiError.TOO_LARGE -> Res.string.firebase_too_large
        AccountUiError.CREDENTIAL_STORAGE_UNAVAILABLE -> Res.string.account_session_storage_failed
        AccountUiError.SESSION_RESTORE_FAILED -> Res.string.account_restore_failed
        AccountUiError.GENERIC -> Res.string.account_session_generic_error
    })
    Column(verticalArrangement = Arrangement.spacedBy(OpenTasksTheme.dimens.spacerSmall)) {
        Text(
            text = message,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
        )
        if (onClear != null) {
            TextButton(onClick = onClear) {
                Text(stringResource(Res.string.account_dismiss))
            }
        }
    }
}

@Composable
private fun reauthenticationReasonText(reason: AccountReauthenticationReason): String = when (reason) {
    AccountReauthenticationReason.AUTHENTICATION_REJECTED -> stringResource(
        Res.string.account_reauthentication_reason_authentication_rejected
    )
    AccountReauthenticationReason.TOKEN_UNAVAILABLE -> stringResource(
        Res.string.account_reauthentication_reason_token_unavailable
    )
    AccountReauthenticationReason.CACHE_BINDING_MISSING -> stringResource(
        Res.string.account_reauthentication_reason_cache_binding_missing
    )
    AccountReauthenticationReason.CACHE_BINDING_MISMATCH -> stringResource(
        Res.string.account_reauthentication_reason_cache_binding_mismatch
    )
    AccountReauthenticationReason.CAPABILITY_MISMATCH -> stringResource(
        Res.string.account_reauthentication_reason_capability_mismatch
    )
    AccountReauthenticationReason.DESTINATION_CHANGED -> stringResource(Res.string.backend_changed)
    AccountReauthenticationReason.LEGACY_CACHE_OWNERSHIP_UNPROVEN -> stringResource(
        Res.string.account_reauthentication_reason_legacy_cache
    )
    AccountReauthenticationReason.PERSISTED_STATE_INVALID -> stringResource(
        Res.string.account_reauthentication_reason_persisted_state
    )
}
