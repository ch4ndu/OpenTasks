package com.udnahc.opentasks.ui.screens

import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.Alignment
import com.udnahc.opentasks.ui.theme.isReimagined
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.FilterChip
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Icon
import androidx.compose.foundation.shape.RoundedCornerShape
import org.jetbrains.compose.resources.painterResource
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarVisuals
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.udnahc.opentasks.data.auth.AuthenticatedAccount
import com.udnahc.opentasks.data.auth.BackendConfig
import com.udnahc.opentasks.data.auth.CacheBinding
import com.udnahc.opentasks.data.auth.LocalUploadPreview
import com.udnahc.opentasks.data.model.TextSizePreference
import com.udnahc.opentasks.data.model.ThemeMode
import com.udnahc.opentasks.data.notification.ExactReminderPermissionStatus
import com.udnahc.opentasks.data.notification.NotificationCapability
import com.udnahc.opentasks.data.model.UiExperience
import com.udnahc.opentasks.ui.theme.OpenTasksTheme
import com.udnahc.opentasks.ui.theme.PrimaryBlue
import com.udnahc.opentasks.ui.util.rememberCalendarPermissionLauncher
import com.udnahc.opentasks.ui.util.rememberFileExportLauncher
import com.udnahc.opentasks.ui.util.rememberNotificationPermissionLauncher
import com.udnahc.opentasks.viewmodel.AccountOperation
import com.udnahc.opentasks.viewmodel.AccountUiError
import com.udnahc.opentasks.viewmodel.ConflictReviewViewModel
import com.udnahc.opentasks.data.calendar.CsvReminderOmission
import com.udnahc.opentasks.viewmodel.ExportNotification
import com.udnahc.opentasks.viewmodel.ExportResult
import com.udnahc.opentasks.viewmodel.SettingsIntent
import com.udnahc.opentasks.viewmodel.SettingsViewModel
import com.udnahc.opentasks.viewmodel.SettingsLaunchFailureEvent
import com.udnahc.opentasks.viewmodel.SettingsLaunchTarget
import com.udnahc.opentasks.viewmodel.SyncStatus
import com.udnahc.opentasks.viewmodel.displayLabel
import opentasks.composeapp.generated.resources.*
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.viewmodel.koinViewModel
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

@Composable
internal fun SettingsScreen(
    onBack: () -> Unit,
    onImportCalendar: () -> Unit = {},
    onImportIcs: () -> Unit = {},
    onImportCsv: () -> Unit = {},
    currentAccount: AuthenticatedAccount? = null,
    binding: CacheBinding,
    storageWarning: String?,
    loadConfig: suspend () -> BackendConfig?,
    testBackend: suspend (String) -> BackendConfig.PocketBase,
    conflictReview: ConflictReviewViewModel?,
    isLocalOnly: Boolean = false,
    accountOperation: AccountOperation? = null,
    accountError: AccountUiError? = null,
    onSwitchAccount: (email: String, password: String) -> Unit = { _, _ -> },
    onClearAccountError: () -> Unit = {},
    onLogout: () -> Unit = {},
    onClearLocalData: () -> Unit,
    uploadPreview: LocalUploadPreview?,
    onPrepareLocalUpload: (BackendConfig, String, String) -> Unit,
    onConfirmLocalUpload: () -> Unit,
    onCancelLocalUpload: () -> Unit,
    onModalBusyChanged: (Boolean) -> Unit = {},
) {
    val viewModel: SettingsViewModel = koinViewModel()
    val syncStatus = if (isLocalOnly) SyncStatus.IDLE
        else viewModel.syncStatus.collectAsState().value
    val uiExperience by viewModel.uiExperience.collectAsState()
    val themePreference by viewModel.themePreference.collectAsState()
    val textSizePreference by viewModel.textSizePreference.collectAsState()
    val permissions by viewModel.permissions.collectAsState()
    val settingsLaunchFailure by viewModel.settingsLaunchFailure.collectAsState()
    val notificationCapability = viewModel.notificationCapability

    val exportState by viewModel.exportState.collectAsState()

    val requestNotification = rememberNotificationPermissionLauncher {
        viewModel.onIntent(SettingsIntent.RecheckPermissions)
    }
    val requestCalendar = rememberCalendarPermissionLauncher { granted ->
        viewModel.onIntent(SettingsIntent.CalendarPermissionResult(granted))
    }
    val exportFile = rememberFileExportLauncher(
        onResult = { viewModel.onIntent(SettingsIntent.ExportFinished(it)) },
        onAbandoned = { viewModel.onIntent(SettingsIntent.AbandonExport) },
    )

    LifecycleResumeEffect(Unit) {
        viewModel.onIntent(SettingsIntent.RecheckPermissions)
        onPauseOrDispose { }
    }

    SettingsContent(
        currentEndpoint = binding.takeUnless { isLocalOnly },
        storageWarning = storageWarning,
        loadConfig = loadConfig,
        testBackend = testBackend,
        conflictReview = conflictReview,
        syncStatus = syncStatus,
        uiExperience = uiExperience,
        onUiExperienceChanged = { viewModel.onIntent(SettingsIntent.SaveUiExperience(it)) },
        themePreference = themePreference,
        textSizePreference = textSizePreference,
        notificationGranted = permissions.notificationGranted,
        notificationCapability = notificationCapability,
        exactReminderStatus = permissions.exactReminderStatus,
        calendarGranted = permissions.calendarGranted,
        settingsLaunchFailure = settingsLaunchFailure,
        exportNotification = exportState.pendingNotifications.firstOrNull(),
        exportInProgress = exportState.inProgress || exportFile.isBusy,
        currentAccount = currentAccount,
        isLocalOnly = isLocalOnly,
        accountOperation = accountOperation,
        accountError = accountError,
        onBack = onBack,
        onSyncNow = { viewModel.onIntent(SettingsIntent.TriggerSync) },
        onThemeChanged = { viewModel.onIntent(SettingsIntent.SaveThemePreference(it)) },
        onTextSizeChanged = { viewModel.onIntent(SettingsIntent.SaveTextSizePreference(it)) },
        onRequestNotificationPermission = {
            if (notificationCapability == NotificationCapability.SUPPORTED) {
                requestNotification()
            }
        },
        onRequestExactReminderSettings = {
            viewModel.onIntent(SettingsIntent.OpenSettings(SettingsLaunchTarget.EXACT_REMINDER_SETTINGS))
        },
        onSettingsLaunchFailureConsumed = { viewModel.onIntent(SettingsIntent.ConsumeSettingsLaunchFailure(it)) },
        onRetrySettingsLaunch = { viewModel.onIntent(SettingsIntent.OpenSettings(it)) },
        onRequestCalendarPermission = requestCalendar,
        onImportCalendar = onImportCalendar,
        onImportIcs = onImportIcs,
        onImportCsv = onImportCsv,
        onExportCsv = {
            viewModel.onIntent(SettingsIntent.PrepareCsvExport(exportFile))
        },
        onExportIcs = {
            viewModel.onIntent(SettingsIntent.PrepareIcsExport(exportFile))
        },
        onExportNotificationConsumed = { viewModel.onIntent(SettingsIntent.ConsumeExportNotification(it)) },
        onClearLocalData = onClearLocalData,
        onSwitchAccount = onSwitchAccount,
        onClearAccountError = onClearAccountError,
        onLogout = onLogout,
        uploadPreview = uploadPreview,
        onPrepareLocalUpload = onPrepareLocalUpload,
        onConfirmLocalUpload = onConfirmLocalUpload,
        onCancelLocalUpload = onCancelLocalUpload,
        onModalBusyChanged = onModalBusyChanged,
    )
}

private class ExportSnackbarVisuals(
    val notification: ExportNotification,
    override val message: String,
) : SnackbarVisuals {
    override val actionLabel: String? = null
    override val withDismissAction = false
    override val duration = SnackbarDuration.Short
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsContent(
    currentEndpoint: CacheBinding?,
    syncStatus: SyncStatus,
    storageWarning: String? = null,
    loadConfig: suspend () -> BackendConfig? = { null },
    testBackend: suspend (String) -> BackendConfig.PocketBase = { error("Missing connection test") },
    uiExperience: UiExperience = UiExperience.CLASSIC,
    onUiExperienceChanged: (UiExperience) -> Unit = {},
    themePreference: ThemeMode = ThemeMode.SYSTEM,
    textSizePreference: TextSizePreference = TextSizePreference.SMALL,
    notificationGranted: Boolean = true,
    notificationCapability: NotificationCapability = NotificationCapability.SUPPORTED,
    exactReminderStatus: ExactReminderPermissionStatus = ExactReminderPermissionStatus.NOT_REQUIRED,
    calendarGranted: Boolean = false,
    settingsLaunchFailure: SettingsLaunchFailureEvent? = null,
    exportNotification: ExportNotification? = null,
    exportInProgress: Boolean = false,
    currentAccount: AuthenticatedAccount? = null,
    isLocalOnly: Boolean = false,
    accountOperation: AccountOperation? = null,
    accountError: AccountUiError? = null,
    onBack: () -> Unit,
    onSyncNow: () -> Unit = {},
    onThemeChanged: (ThemeMode) -> Unit = {},
    onTextSizeChanged: (TextSizePreference) -> Unit = {},
    onRequestNotificationPermission: () -> Unit = {},
    onRequestExactReminderSettings: () -> Unit = {},
    onSettingsLaunchFailureConsumed: (SettingsLaunchFailureEvent) -> Boolean = { true },
    onRetrySettingsLaunch: (SettingsLaunchTarget) -> Unit = {},
    onRequestCalendarPermission: () -> Unit = {},
    onImportCalendar: () -> Unit = {},
    onImportIcs: () -> Unit = {},
    onImportCsv: () -> Unit = {},
    onExportCsv: () -> Unit = {},
    onExportIcs: () -> Unit = {},
    onExportNotificationConsumed: (ExportNotification) -> Boolean = { true },
    onClearLocalData: () -> Unit = {},
    onSwitchAccount: (email: String, password: String) -> Unit = { _, _ -> },
    onClearAccountError: () -> Unit = {},
    onLogout: () -> Unit = {},
    uploadPreview: LocalUploadPreview? = null,
    onPrepareLocalUpload: (BackendConfig, String, String) -> Unit = { _, _, _ -> },
    onConfirmLocalUpload: () -> Unit = {},
    onCancelLocalUpload: () -> Unit = {},
    onModalBusyChanged: (Boolean) -> Unit = {},
    conflictReview: ConflictReviewViewModel? = null,
) {
    val dimens = OpenTasksTheme.dimens
    var showSwitchAccount by remember { mutableStateOf(false) }
    var showThemeDialog by remember { mutableStateOf(false) }
    var showTextSizeDialog by remember { mutableStateOf(false) }
    var showLogoutConfirm by remember { mutableStateOf(false) }
    var showClearLocalDataConfirm by remember { mutableStateOf(false) }
    var showConnect by rememberSaveable { mutableStateOf(false) }
    var submitted by remember { mutableStateOf<BackendConfig?>(null) }
    val destinationBusy = accountError == AccountUiError.POPULATED || accountError == AccountUiError.SETUP_IN_PROGRESS
    val showUpload = isLocalOnly && (uploadPreview != null || destinationBusy)
    ModalBusyEffect(
        exportInProgress || accountOperation != null || showUpload ||
            showSwitchAccount ||
            showThemeDialog ||
            showTextSizeDialog ||
            showLogoutConfirm ||
            showClearLocalDataConfirm ||
            showConnect,
        onModalBusyChanged,
    )
    val snackbarHostState = remember { SnackbarHostState() }
    val snackbarScope = rememberCoroutineScope()
    val accountControls = accountControlAvailability(currentAccount, isLocalOnly, accountOperation, currentEndpoint != null)

    LaunchedEffect(showUpload) {
        if (showUpload) showConnect = false
    }

    LaunchedEffect(exportNotification) {
        val notification = exportNotification ?: return@LaunchedEffect
        val message = when (val result = notification.result) {
            is ExportResult.Success -> buildList {
                add(getString(Res.string.export_success, result.count))
                for (reason in result.omissions) {
                    val resource = when (reason) {
                        CsvReminderOmission.END_RELATIVE -> Res.string.export_omitted_end_reminders
                        CsvReminderOmission.RECURRING_CIVIL -> Res.string.export_omitted_recurring_civil_reminders
                        CsvReminderOmission.UNREPRESENTABLE_OFFSET -> Res.string.export_omitted_offset_reminders
                    }
                    add(getString(resource))
                }
            }.joinToString("\n")
            ExportResult.Error -> getString(Res.string.export_error)
            ExportResult.Idle -> return@LaunchedEffect
        }
        // Acknowledgement advances the pending list while this snackbar is still visible.
        snackbarScope.launch(start = CoroutineStart.UNDISPATCHED) {
            snackbarHostState.showSnackbar(ExportSnackbarVisuals(notification, message))
        }
    }

    LaunchedEffect(settingsLaunchFailure) {
        val failure = settingsLaunchFailure ?: return@LaunchedEffect
        if (!onSettingsLaunchFailureConsumed(failure)) return@LaunchedEffect
        snackbarScope.launch {
            val result = snackbarHostState.showSnackbar(
                message = getString(Res.string.external_launch_failed),
                actionLabel = getString(Res.string.retry),
            )
            if (result == SnackbarResult.ActionPerformed) {
                onRetrySettingsLaunch(failure.target)
            }
        }
    }

    Scaffold(
        snackbarHost = {
            SnackbarHost(snackbarHostState) { data ->
                Snackbar(data)
                val visuals = data.visuals as? ExportSnackbarVisuals
                if (visuals != null && visuals.notification === exportNotification &&
                    data === snackbarHostState.currentSnackbarData
                ) {
                    SideEffect { onExportNotificationConsumed(visuals.notification) }
                }
            }
        },
        topBar = {
            OpenTasksTopBar(
                title = stringResource(Res.string.settings),
                navigationIcon = {
                    OpenTasksBackButton(onClick = onBack)
                },
            )
        },
    ) { innerPadding ->
        androidx.compose.foundation.layout.Box(Modifier.fillMaxSize().padding(innerPadding), contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            modifier = Modifier
                .then(if (isReimagined) Modifier.widthIn(max = dimens.writingMaxWidth) else Modifier)
                .fillMaxSize(),
        ) {
            // ── Appearance ──
            item(key = "appearance_header") {
                SettingsCategoryHeader(stringResource(Res.string.appearance))
            }
            item(key = "ui_experience") {
                SettingsCategoryHeader(stringResource(Res.string.ui_experience))
                Row {
                    UiExperience.entries.forEach { experience ->
                        FilterChip(
                            selected = experience == uiExperience,
                            onClick = { onUiExperienceChanged(experience) },
                            label = { Text(stringResource(if (experience == UiExperience.CLASSIC) Res.string.ui_classic else Res.string.ui_reimagined)) },
                            modifier = Modifier.padding(horizontal = dimens.paddingSmall),
                        )
                    }
                }
            }
            item(key = "theme_preference") {
                val themeName = when (themePreference) {
                    ThemeMode.SYSTEM -> stringResource(Res.string.theme_system)
                    ThemeMode.LIGHT -> stringResource(Res.string.theme_light)
                    ThemeMode.DARK -> stringResource(Res.string.theme_dark)
                }
                SettingsRow(
                    title = stringResource(Res.string.theme),
                    summary = themeName,
                    onClick = { showThemeDialog = true },
                )
            }
            item(key = "text_size_preference") {
                SettingsRow(
                    title = stringResource(Res.string.text_size),
                    summary = textSizePreference.label(),
                    onClick = { showTextSizeDialog = true },
                )
            }

            // ── Permissions ──
            item(key = "permissions_header") {
                SettingsCategoryHeader(stringResource(Res.string.permissions))
            }
            item(key = "perm_notifications") {
                val notificationSupported = notificationCapability == NotificationCapability.SUPPORTED
                SettingsRow(
                    title = stringResource(Res.string.notifications),
                    summary = when {
                        !notificationSupported -> stringResource(Res.string.not_supported)
                        notificationGranted -> stringResource(Res.string.permission_granted)
                        else -> stringResource(Res.string.permission_not_granted)
                    },
                    onClick = {
                        if (notificationSupported && !notificationGranted) {
                            onRequestNotificationPermission()
                        }
                    },
                    enabled = notificationSupported,
                )
            }
            item(key = "perm_exact_reminders") {
                val notificationSupported = notificationCapability == NotificationCapability.SUPPORTED
                val exactSummary = if (!notificationSupported) {
                    stringResource(Res.string.not_supported)
                } else {
                    when (exactReminderStatus) {
                        ExactReminderPermissionStatus.GRANTED -> stringResource(Res.string.exact_reminder_available)
                        ExactReminderPermissionStatus.NOT_GRANTED -> stringResource(Res.string.exact_reminder_permission_needed)
                        ExactReminderPermissionStatus.NOT_REQUIRED -> stringResource(Res.string.exact_reminder_not_required)
                    }
                }
                SettingsRow(
                    title = stringResource(Res.string.exact_reminder_timing),
                    summary = exactSummary,
                    onClick = {
                        if (
                            notificationSupported &&
                            exactReminderStatus == ExactReminderPermissionStatus.NOT_GRANTED
                        ) {
                            onRequestExactReminderSettings()
                        }
                    },
                    enabled = notificationSupported,
                )
            }
            item(key = "perm_calendar") {
                SettingsRow(
                    title = stringResource(Res.string.calendar_access),
                    summary = if (calendarGranted) stringResource(Res.string.permission_granted)
                    else stringResource(Res.string.permission_not_granted),
                    onClick = { if (!calendarGranted) onRequestCalendarPermission() },
                )
            }

            item(key = "sync_header") {
                SettingsCategoryHeader(stringResource(Res.string.sync))
            }
            if (isLocalOnly) {
                item(key = "connect_backend") {
                    SettingsRow(
                        title = stringResource(Res.string.connect_backend),
                        summary = stringResource(Res.string.connect_backend_description),
                        onClick = {
                            onClearAccountError()
                            submitted = null
                            showConnect = true
                        },
                        enabled = accountControls.canConnectBackend && !showUpload,
                    )
                }
            } else {
                if (conflictReview != null) {
                    item(key = "sync_review") { ConflictReviewSettingsRow(conflictReview) }
                }
                if (currentEndpoint != null) {
                    item(key = "sync_destination") {
                        BackendDestination(
                            currentEndpoint.mode,
                            currentEndpoint.canonicalEndpoint,
                            Modifier.padding(horizontal = dimens.paddingXLarge, vertical = dimens.paddingLarge),
                        )
                    }
                }
            }
            if (!isLocalOnly && currentEndpoint != null && currentAccount != null) {
                item(key = "sync_now") {
                    val summary = if (currentAccount.destinationChanged) {
                        stringResource(Res.string.backend_changed)
                    } else when (syncStatus) {
                        SyncStatus.SYNCING -> stringResource(Res.string.syncing)
                        SyncStatus.CHECKING -> stringResource(Res.string.checking_connection)
                        SyncStatus.ERROR -> stringResource(Res.string.connection_failed)
                        SyncStatus.SYNC_ERROR -> stringResource(Res.string.sync_failed)
                        SyncStatus.TOO_LARGE -> stringResource(Res.string.firebase_too_large)
                        SyncStatus.SUCCESS -> stringResource(Res.string.connected)
                        SyncStatus.IDLE -> stringResource(Res.string.configured)
                    }
                    SettingsRow(
                        title = stringResource(Res.string.sync),
                        summary = summary,
                        onClick = onSyncNow,
                        enabled = accountOperation == null && syncStatus != SyncStatus.SYNCING,
                    )
                }
            }

            // ── Import ──
            item(key = "import_header") {
                SettingsCategoryHeader(stringResource(Res.string.import_header))
            }
            item(key = "import_calendar") {
                SettingsRow(
                    title = stringResource(Res.string.import_from_calendar),
                    onClick = onImportCalendar,
                )
            }
            item(key = "import_ics") {
                SettingsRow(
                    title = stringResource(Res.string.import_from_ics),
                    onClick = onImportIcs,
                )
            }
            item(key = "import_csv") {
                SettingsRow(
                    title = stringResource(Res.string.import_csv_ticktick),
                    onClick = onImportCsv,
                )
            }

            // ── Export ──
            item(key = "export_header") {
                SettingsCategoryHeader(stringResource(Res.string.export_header))
            }
            item(key = "export_csv") {
                SettingsRow(
                    title = stringResource(Res.string.export_csv),
                    onClick = onExportCsv,
                    enabled = !exportInProgress,
                )
            }
            item(key = "export_ics") {
                SettingsRow(
                    title = stringResource(Res.string.export_ics),
                    onClick = onExportIcs,
                    enabled = !exportInProgress,
                )
            }

            // ── Account ──
            item(key = "account_header") {
                SettingsCategoryHeader(stringResource(Res.string.account))
            }
            if (currentAccount != null) {
                item(key = "current_account") {
                    SettingsRow(
                        title = stringResource(Res.string.account_current),
                        summary = currentAccount.displayLabel(),
                        onClick = {},
                        enabled = false,
                    )
                }
                currentAccount.email?.takeIf { it.isNotBlank() }?.let { email ->
                    item(key = "current_account_email") {
                        SettingsRow(
                            title = stringResource(Res.string.account_email),
                            summary = email,
                            onClick = {},
                            enabled = false,
                        )
                    }
                }
                item(key = "switch_account") {
                    SettingsRow(
                        title = stringResource(Res.string.account_switch),
                        summary = stringResource(Res.string.account_switch_description),
                        onClick = { showSwitchAccount = true },
                        enabled = accountControls.canSwitchAccount,
                    )
                }
                if (accountError != null) {
                    item(key = "account_error") {
                        AccountErrorMessage(
                            error = accountError,
                            onClear = onClearAccountError,
                        )
                        if (accountError == AccountUiError.PENDING_CHANGES && conflictReview != null) {
                            ConflictReviewSettingsRow(conflictReview)
                        }
                    }
                }
            }
            if (isLocalOnly) {
                item(key = "local_only") {
                    SettingsRow(
                        title = stringResource(Res.string.local_only),
                        summary = stringResource(Res.string.local_only_description),
                        onClick = {},
                        enabled = false,
                    )
                }
                item(key = "clear_local_data") {
                    SettingsRow(
                        title = stringResource(Res.string.clear_local_data),
                        summary = stringResource(Res.string.clear_local_data_description),
                        onClick = { showClearLocalDataConfirm = true },
                        enabled = accountControls.canClearLocalData,
                    )
                }
                if (accountError != null) {
                    item(key = "local_account_error") {
                        AccountErrorMessage(error = accountError, onClear = onClearAccountError)
                    }
                }
            } else {
                item(key = "logout") {
                    SettingsRow(
                        title = stringResource(Res.string.logout),
                        summary = stringResource(Res.string.logout_description),
                        onClick = { showLogoutConfirm = true },
                        enabled = accountControls.canLogout,
                    )
                }
            }
        }
    }

    }

    // Logout confirmation dialog
    if (showLogoutConfirm) {
        AlertDialog(
            onDismissRequest = { showLogoutConfirm = false },
            title = { Text(stringResource(Res.string.logout_confirm_title)) },
            text = { Text(stringResource(Res.string.logout_confirm_message)) },
            confirmButton = {
                TextButton(onClick = {
                    showLogoutConfirm = false
                    onLogout()
                }) {
                    Text(
                        stringResource(Res.string.logout),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showLogoutConfirm = false }) {
                    Text(stringResource(Res.string.cancel))
                }
            },
        )
    }

    if (showClearLocalDataConfirm) {
        AlertDialog(
            onDismissRequest = { showClearLocalDataConfirm = false },
            title = { Text(stringResource(Res.string.clear_local_data_confirm_title)) },
            text = { Text(stringResource(Res.string.clear_local_data_confirm_message)) },
            confirmButton = {
                TextButton(onClick = {
                    showClearLocalDataConfirm = false
                    onClearLocalData()
                }) {
                    Text(
                        stringResource(Res.string.clear_local_data),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearLocalDataConfirm = false }) {
                    Text(stringResource(Res.string.cancel))
                }
            },
        )
    }

    if (showUpload) {
        LocalUploadDialog(
            preview = uploadPreview,
            submitted = submitted,
            isBusy = accountOperation != null,
            error = accountError,
            onClearError = onClearAccountError,
            onConfirm = onConfirmLocalUpload,
            onDismiss = {
                showConnect = false
                submitted = null
                onCancelLocalUpload()
            },
            onTryAnother = {
                showConnect = true
                onCancelLocalUpload()
            },
        )
    } else if (isLocalOnly && showConnect) {
        BackendSetup(
            upload = true,
            retryConfig = submitted,
            isBusy = accountOperation != null,
            error = accountError,
            storageWarning = storageWarning,
            loadConfig = loadConfig,
            testBackend = testBackend,
            onSubmit = { config, email, password ->
                submitted = config
                onPrepareLocalUpload(config, email, password)
            },
            onClearError = onClearAccountError,
            onCancel = {
                showConnect = false
                submitted = null
            },
        )
    }

    if (showSwitchAccount && currentEndpoint != null && !isLocalOnly) {
        Dialog(
            onDismissRequest = { showSwitchAccount = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            AccountCredentials(
                mode = AccountSessionEntryMode.SWITCH,
                provider = currentEndpoint.mode,
                destination = currentEndpoint.canonicalEndpoint,
                account = null,
                isBusy = accountOperation != null,
                error = null,
                storageWarning = storageWarning,
                onClearError = onClearAccountError,
                onSubmit = { email, password ->
                    showSwitchAccount = false
                    onSwitchAccount(email, password)
                },
                onBack = null,
                onCancel = { showSwitchAccount = false },
            )
        }
    }

    // Theme picker dialog
    if (showThemeDialog) {
        ThemePickerDialog(
            currentTheme = themePreference,
            onThemeSelected = { mode ->
                onThemeChanged(mode)
                showThemeDialog = false
            },
            onDismiss = { showThemeDialog = false },
        )
    }

    // Text size picker dialog
    if (showTextSizeDialog) {
        TextSizePickerDialog(
            currentTextSize = textSizePreference,
            onTextSizeSelected = { preference ->
                onTextSizeChanged(preference)
                showTextSizeDialog = false
            },
            onDismiss = { showTextSizeDialog = false },
        )
    }

}

// ── Reusable settings composables ────────────────────────────────────────────

@Composable
private fun LocalUploadDialog(
    preview: LocalUploadPreview?,
    submitted: BackendConfig?,
    isBusy: Boolean,
    error: AccountUiError?,
    onClearError: () -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    onTryAnother: () -> Unit,
) {
    val occupied = preview == null || preview.destination == null || preview.populated ||
        error == AccountUiError.POPULATED || error == AccountUiError.SETUP_IN_PROGRESS
    AlertDialog(
        onDismissRequest = { if (!isBusy) onDismiss() },
        properties = DialogProperties(dismissOnBackPress = !isBusy, dismissOnClickOutside = !isBusy),
        title = { Text(stringResource(if (occupied) Res.string.firebase_in_use else Res.string.firebase_upload_title)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(OpenTasksTheme.dimens.spacerSmall),
            ) {
                preview?.account?.let { Text(it.email?.takeIf { email -> email.isNotBlank() } ?: it.displayLabel()) }
                val destination = preview?.destination
                if (destination != null) {
                    BackendDestination(destination.mode, destination.canonicalEndpoint)
                } else if (submitted != null) {
                    BackendDestination(submitted.mode, submitted.canonicalEndpoint)
                }
                Text(stringResource(when {
                    error == AccountUiError.SETUP_IN_PROGRESS -> Res.string.firebase_setup_in_progress
                    occupied -> Res.string.firebase_populated
                    else -> Res.string.firebase_upload_help
                }))
                if (occupied) Text(stringResource(Res.string.firebase_clean_install))
                if (error != null && error != AccountUiError.SETUP_IN_PROGRESS && error != AccountUiError.POPULATED) {
                    AccountErrorMessage(error, onClearError)
                }
                if (preview != null) {
                    Text(stringResource(Res.string.firebase_local_counts), style = MaterialTheme.typography.titleSmall)
                    for ((collection, count) in preview.counts) {
                        Text(stringResource(Res.string.firebase_collection_count, uploadCollectionLabel(collection), count))
                    }
                }
                if (isBusy) Text(stringResource(Res.string.loading))
            }
        },
        confirmButton = {
            if (occupied) {
                TextButton(onClick = onTryAnother, enabled = !isBusy) {
                    Text(stringResource(Res.string.firebase_try_another))
                }
            } else {
                Button(onClick = onConfirm, enabled = !isBusy) {
                    Text(stringResource(Res.string.firebase_upload))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !isBusy) {
                Text(stringResource(if (occupied) Res.string.firebase_keep_local else Res.string.cancel))
            }
        },
    )
}

@Composable
private fun uploadCollectionLabel(collection: String): String = stringResource(when (collection) {
    "categories" -> Res.string.upload_categories
    "tags" -> Res.string.tags
    "tasks" -> Res.string.tasks
    "attachments" -> Res.string.upload_attachments
    "task_tags" -> Res.string.upload_task_tags
    "task_completions" -> Res.string.completion_logbook
    "notes" -> Res.string.notes
    "countdowns" -> Res.string.upload_countdowns
    else -> Res.string.firebase_other
})

@Composable
internal fun SettingsCategoryHeader(title: String) {
    val dimens = OpenTasksTheme.dimens
    Text(
        text = title,
        style = MaterialTheme.typography.labelLarge,
        color = if (isReimagined) MaterialTheme.colorScheme.onSurfaceVariant else PrimaryBlue,
        modifier = Modifier.padding(
            start = dimens.paddingXLarge,
            end = dimens.paddingXLarge,
            top = dimens.paddingXLarge,
            bottom = dimens.paddingSmall,
        ),
    )
}

@Composable
internal fun SettingsRow(
    title: String,
    summary: String? = null,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    val dimens = OpenTasksTheme.dimens
    if (isReimagined) {
        Surface(Modifier.fillMaxWidth().padding(horizontal = dimens.paddingXLarge, vertical = dimens.paddingTiny).clickable(enabled = enabled, onClick = onClick), color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(dimens.cornerXLarge)) {
            Row(Modifier.heightIn(min = dimens.minimumInteractiveTargetSize).padding(dimens.paddingLarge), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.38f))
                    if (summary != null) Text(summary, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.38f))
                }
                Icon(painterResource(opentasks.composeapp.generated.resources.Res.drawable.ic_chevron_right), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        return
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = dimens.paddingXLarge, vertical = dimens.paddingLarge),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onBackground.copy(alpha = if (enabled) 1f else 0.38f),
        )
        if (summary != null) {
            Spacer(Modifier.height(dimens.spacerTiny))
            Text(
                text = summary,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.38f),
            )
        }
    }
    HorizontalDivider(
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.padding(horizontal = dimens.paddingXLarge),
    )
}

@Composable
private fun ThemePickerDialog(
    currentTheme: ThemeMode,
    onThemeSelected: (ThemeMode) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.theme)) },
        text = {
            Column {
                ThemeMode.entries.forEach { mode ->
                    val label = when (mode) {
                        ThemeMode.SYSTEM -> stringResource(Res.string.theme_system)
                        ThemeMode.LIGHT -> stringResource(Res.string.theme_light)
                        ThemeMode.DARK -> stringResource(Res.string.theme_dark)
                    }
                    RadioOptionRow(
                        label = label,
                        isSelected = mode == currentTheme,
                        onClick = { onThemeSelected(mode) },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(Res.string.cancel))
            }
        },
    )
}

@Composable
private fun TextSizePickerDialog(
    currentTextSize: TextSizePreference,
    onTextSizeSelected: (TextSizePreference) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.text_size)) },
        text = {
            Column {
                TextSizePreference.entries.forEach { preference ->
                    RadioOptionRow(
                        label = preference.label(),
                        isSelected = preference == currentTextSize,
                        onClick = { onTextSizeSelected(preference) },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(Res.string.cancel))
            }
        },
    )
}

@Composable
private fun TextSizePreference.label(): String =
    when (this) {
        TextSizePreference.SMALL -> stringResource(Res.string.text_size_small)
        TextSizePreference.MEDIUM -> stringResource(Res.string.text_size_medium)
        TextSizePreference.LARGE -> stringResource(Res.string.text_size_large)
    }
