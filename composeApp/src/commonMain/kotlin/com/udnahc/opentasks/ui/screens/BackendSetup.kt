package com.udnahc.opentasks.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.udnahc.opentasks.ExternalInputFailure
import com.udnahc.opentasks.data.auth.AccountFailure
import com.udnahc.opentasks.data.auth.AccountProblem
import com.udnahc.opentasks.data.auth.TokenStorageWarning
import com.udnahc.opentasks.data.auth.AccountSessionState
import com.udnahc.opentasks.data.auth.BackendConfig
import com.udnahc.opentasks.data.auth.CacheBinding
import com.udnahc.opentasks.data.auth.CacheMode
import com.udnahc.opentasks.data.auth.canonicalPocketBaseOrigin
import com.udnahc.opentasks.data.auth.parseFirebaseJson
import com.udnahc.opentasks.ui.theme.OpenTasksTheme
import com.udnahc.opentasks.ui.theme.minimumInteractiveTargetSize
import com.udnahc.opentasks.ui.util.FileImportResult
import com.udnahc.opentasks.ui.util.ImportFileType
import com.udnahc.opentasks.ui.util.PlatformBackHandler
import com.udnahc.opentasks.ui.util.rememberFileImportLauncher
import com.udnahc.opentasks.viewmodel.AccountUiError
import com.udnahc.opentasks.viewmodel.AuthIntent
import com.udnahc.opentasks.viewmodel.BackendSetupState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import opentasks.composeapp.generated.resources.*
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun BackendSetup(
    isBusy: Boolean,
    error: AccountUiError?,
    storageWarning: TokenStorageWarning?,
    loadConfig: suspend () -> BackendConfig?,
    testBackend: suspend (String) -> BackendConfig.PocketBase,
    onSubmit: (BackendConfig, String, String) -> Unit,
    onClearError: () -> Unit,
    onCancel: () -> Unit,
    reauthentication: AccountSessionState.ReauthenticationRequired? = null,
    upload: Boolean = false,
    retryConfig: BackendConfig? = null,
) {
    val pin = reauthentication?.binding
    var setup by rememberSaveable(
        pin, retryConfig,
        stateSaver = Saver<BackendSetupState, String>(
            save = { it.choice?.name },
            restore = { BackendSetupState(pin, choice = CacheMode.valueOf(it)) },
        ),
    ) {
        mutableStateOf(
            if (retryConfig == null) BackendSetupState(pin)
            else BackendSetupState(
                pin = pin,
                choice = retryConfig.mode,
                saved = retryConfig,
                draft = retryConfig,
                selected = retryConfig,
                request = null,
                configLoaded = true,
            )
        )
    }
    val provider = setup.provider
    val request = setup.request
    LaunchedEffect(request) {
        if (request == null || setup.request !== request) return@LaunchedEffect
        try {
            when (request) {
                is AuthIntent.LoadBackendConfig -> {
                    val loaded = loadConfig()
                    setup = setup.loaded(request, loaded)
                }
                is AuthIntent.TestBackend -> {
                    val tested = testBackend(request.origin)
                    setup = setup.tested(request, tested)
                }
            }
        } catch (cancelled: CancellationException) {
            setup = setup.cancelled(request)
            throw cancelled
        } catch (failure: Exception) {
            setup = setup.failed(request, failure)
        }
    }

    fun cancel() {
        if (isBusy) return
        setup = setup.copy(request = null)
        onClearError()
        onCancel()
    }

    fun back() {
        if (isBusy) return
        val previous = setup.back() ?: return cancel()
        onClearError()
        setup = previous
    }

    val content: @Composable () -> Unit = {
        val config = setup.selected
        if (config != null) {
            AccountCredentials(
                mode = when {
                    upload -> AccountSessionEntryMode.UPLOAD
                    pin != null -> AccountSessionEntryMode.REAUTHENTICATE
                    else -> AccountSessionEntryMode.SIGN_IN
                },
                provider = config.mode,
                destination = config.canonicalEndpoint,
                account = reauthentication?.account,
                isBusy = isBusy,
                error = error,
                storageWarning = storageWarning,
                onSubmit = { email, password -> onSubmit(config, email, password) },
                onClearError = onClearError,
                onBack = ::back,
                onCancel = ::cancel,
            )
        } else {
            AccountWelcomeLayout(showWelcome = false) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(OpenTasksTheme.dimens.spacerLarge)) {
                    val title = when (provider) {
                        CacheMode.FIREBASE -> Res.string.backend_firebase
                        CacheMode.POCKETBASE_V1 -> Res.string.backend_pocketbase
                        else -> Res.string.connect_backend
                    }
                    Text(stringResource(title), Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
                    when {
                        request is AuthIntent.LoadBackendConfig -> SetupProgress()
                        !setup.configLoaded -> {
                            setup.loadError?.let { AccountErrorMessage(it, onClear = null) }
                            Button(onClick = { setup = setup.retry() }) {
                                Text(stringResource(Res.string.retry))
                            }
                        }
                        provider == CacheMode.FIREBASE -> FirebaseSettings(
                            saved = setup.saved as? BackendConfig.Firebase,
                            draft = setup.draft as? BackendConfig.Firebase,
                            pin = pin,
                            busy = isBusy,
                            onContinue = { setup = setup.reviewFirebase(it) },
                        )
                        provider == CacheMode.POCKETBASE_V1 -> PocketBaseSettings(
                            saved = setup.saved as? BackendConfig.PocketBase,
                            draft = setup.draft as? BackendConfig.PocketBase,
                            pin = pin,
                            busy = isBusy,
                            testing = request is AuthIntent.TestBackend,
                            failure = setup.testError,
                            onClearFailure = { setup = setup.clearTest() },
                            onTest = { setup = setup.test(it) },
                        )
                        else -> {
                            Text(stringResource(Res.string.backend_choice_help))
                            val button = Modifier.fillMaxWidth().heightIn(min = OpenTasksTheme.dimens.minimumInteractiveTargetSize)
                            OutlinedButton(onClick = { setup = setup.choose(CacheMode.FIREBASE) }, enabled = !isBusy, modifier = button) {
                                Text(stringResource(Res.string.backend_firebase))
                            }
                            OutlinedButton(onClick = { setup = setup.choose(CacheMode.POCKETBASE_V1) }, enabled = !isBusy, modifier = button) {
                                Text(stringResource(Res.string.backend_pocketbase))
                            }
                        }
                    }
                    SetupNavigation(isBusy, if (provider != null && pin == null) ::back else null, ::cancel)
                }
            }
        }
    }
    if (upload) {
        Dialog(
            onDismissRequest = ::back,
            properties = DialogProperties(dismissOnClickOutside = false, usePlatformDefaultWidth = false),
            content = content,
        )
    } else {
        PlatformBackHandler(onBack = ::back)
        content()
    }
}

@Composable
private fun FirebaseSettings(
    saved: BackendConfig.Firebase?,
    draft: BackendConfig.Firebase?,
    pin: CacheBinding?,
    busy: Boolean,
    onContinue: (BackendConfig.Firebase) -> Unit,
) {
    val prefill = draft ?: saved
    var project by remember { mutableStateOf(pin?.canonicalEndpoint ?: prefill?.projectId.orEmpty()) }
    var key by remember { mutableStateOf(prefill?.apiKey.orEmpty()) }
    var bucket by remember { mutableStateOf(prefill?.storageBucket.orEmpty()) }
    var failure by remember { mutableStateOf<AccountUiError?>(null) }
    var importing by remember { mutableStateOf(false) }
    val enabled = !busy && !importing
    val scope = rememberCoroutineScope()

    fun matchesPin(config: BackendConfig.Firebase): Boolean =
        pin == null || (config.matches(pin) && saved?.sameDestination(config) != false)

    val pickFile = rememberFileImportLauncher { result ->
        scope.launch {
            try {
                val config = withContext(Dispatchers.Default) { readFirebaseImport(result) } ?: return@launch
                if (matchesPin(config)) {
                    project = config.projectId
                    key = config.apiKey
                    bucket = config.storageBucket
                    failure = null
                } else {
                    failure = AccountUiError.DESTINATION_CHANGED
                }
            } catch (problem: AccountProblem) {
                failure = if (problem.reason == AccountFailure.TOO_LARGE) AccountUiError.CONFIG_TOO_LARGE
                    else AccountUiError.INVALID_CONFIG_FILE
            } finally {
                importing = false
            }
        }
    }
    Text(stringResource(Res.string.firebase_client_help))
    OutlinedButton(
        onClick = {
            importing = true
            pickFile(ImportFileType.FIREBASE_JSON)
        },
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().heightIn(min = OpenTasksTheme.dimens.minimumInteractiveTargetSize),
    ) { Text(stringResource(Res.string.firebase_import)) }
    SettingsField(project, stringResource(Res.string.firebase_project_id), enabled, readOnly = pin != null) { project = it }
    SettingsField(key, stringResource(Res.string.firebase_web_key), enabled) { key = it }
    SettingsField(bucket, stringResource(Res.string.firebase_bucket), enabled, readOnly = pin != null && saved != null) {
        bucket = it
    }
    if (importing) SetupProgress()
    failure?.let { AccountErrorMessage(it) { failure = null } }
    Button(
        onClick = {
            val config = try {
                BackendConfig.Firebase(project.trim(), key.trim(), bucket.trim())
            } catch (_: IllegalArgumentException) {
                failure = AccountUiError.INVALID_FIREBASE_SETTINGS
                return@Button
            }
            if (matchesPin(config)) onContinue(config) else failure = AccountUiError.DESTINATION_CHANGED
        },
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().heightIn(min = OpenTasksTheme.dimens.minimumInteractiveTargetSize),
    ) { Text(stringResource(Res.string.backend_continue)) }
}

internal fun readFirebaseImport(result: FileImportResult): BackendConfig.Firebase? = when (result) {
    FileImportResult.Cancelled -> null
    is FileImportResult.Selected -> parseFirebaseJson(result.file.content)
    is FileImportResult.Error -> throw AccountProblem(
        if (result.reason == ExternalInputFailure.TOO_LARGE) AccountFailure.TOO_LARGE else AccountFailure.INVALID_FILE,
    )
}

@Composable
private fun PocketBaseSettings(
    saved: BackendConfig.PocketBase?,
    draft: BackendConfig.PocketBase?,
    pin: CacheBinding?,
    busy: Boolean,
    testing: Boolean,
    failure: AccountUiError?,
    onClearFailure: () -> Unit,
    onTest: (String?) -> Unit,
) {
    var origin by remember { mutableStateOf(pin?.canonicalEndpoint ?: draft?.origin ?: saved?.origin.orEmpty()) }
    var allowedHttpOrigin by remember { mutableStateOf<String?>(null) }
    val input = origin
    val canonical = remember(input) { runCatching { canonicalPocketBaseOrigin(input) }.getOrNull() }
    val http = (canonical ?: input.trimStart()).startsWith("http://", ignoreCase = true)
    val enabled = !busy && !testing

    fun canTest() = !busy && !testing && input == origin &&
        (!http || (canonical != null && allowedHttpOrigin == canonical))

    Text(stringResource(Res.string.pocketbase_help))
    SettingsField(input, stringResource(Res.string.pocketbase_server), enabled, readOnly = pin != null) {
        origin = it
        allowedHttpOrigin = null
        onClearFailure()
    }
    if (http && canonical == null) {
        AccountErrorMessage(AccountUiError.INVALID_ORIGIN, onClear = null)
    } else if (http) {
        PocketBaseHttpWarning()
        val checked = allowedHttpOrigin == canonical
        Row(
            Modifier.fillMaxWidth().toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Checkbox,
                onValueChange = {
                    allowedHttpOrigin = if (it) canonical else null
                    if (!it) onClearFailure()
                },
            ).minimumInteractiveTargetSize(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(OpenTasksTheme.dimens.spacerSmall),
        ) {
            Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
            Text(stringResource(Res.string.pocketbase_allow_http))
        }
    }
    failure?.let { AccountErrorMessage(it, onClearFailure) }
    Button(
        onClick = { if (canTest()) onTest(canonical) },
        enabled = canTest(),
        modifier = Modifier.fillMaxWidth().heightIn(min = OpenTasksTheme.dimens.minimumInteractiveTargetSize),
    ) {
        if (testing) SetupProgress() else Text(stringResource(Res.string.pocketbase_test))
    }
}

@Composable
private fun SettingsField(
    value: String,
    label: String,
    enabled: Boolean,
    readOnly: Boolean = false,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        modifier = Modifier.fillMaxWidth(),
        enabled = enabled,
        readOnly = readOnly,
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
        colors = accountTextFieldColors(filled = true),
    )
}

@Composable
private fun SetupProgress() {
    Text(stringResource(Res.string.loading), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}

@Composable
internal fun SetupNavigation(isBusy: Boolean, onBack: (() -> Unit)?, onCancel: () -> Unit) {
    Row(Modifier.fillMaxWidth()) {
        if (onBack != null) {
            TextButton(onClick = onBack, enabled = !isBusy) { Text(stringResource(Res.string.back)) }
        }
        androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
        DialogCancelTextButton(onClick = onCancel, enabled = !isBusy)
    }
}
