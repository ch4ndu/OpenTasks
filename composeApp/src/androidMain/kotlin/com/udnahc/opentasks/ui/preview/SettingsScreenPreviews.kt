package com.udnahc.opentasks.ui.preview

import androidx.compose.runtime.Composable
import com.udnahc.opentasks.data.auth.AuthenticatedAccount
import com.udnahc.opentasks.data.auth.BackendConfig
import com.udnahc.opentasks.ui.screens.SettingsCategoryHeader
import com.udnahc.opentasks.ui.screens.SettingsContent
import com.udnahc.opentasks.ui.screens.SettingsRow
import com.udnahc.opentasks.ui.theme.OpenTasksTheme
import com.udnahc.opentasks.viewmodel.SyncStatus

@Composable
@LightDarkPreview
private fun SettingsContentPreview() {
    OpenTasksTheme {
        SettingsContent(
            currentEndpoint = null,
            isLocalOnly = true,
            syncStatus = SyncStatus.IDLE,
            onBack = {},
        )
    }
}

@Composable
@LightDarkPreview
private fun SettingsContentConnectedPreview() {
    OpenTasksTheme {
        SettingsContent(
            currentEndpoint = BackendConfig.PocketBase("https://sync.example.com", "instance").binding("user", 1),
            currentAccount = AuthenticatedAccount("user", "user@example.com"),
            syncStatus = SyncStatus.SUCCESS,
            onBack = {},
        )
    }
}

@Composable
@LightDarkPreview
private fun SettingsRowPreview() {
    OpenTasksTheme {
        SettingsRow(
            title = "Firebase project",
            summary = "open-tasks",
            onClick = {},
        )
    }
}

@Composable
@LightDarkPreview
private fun SettingsCategoryHeaderPreview() {
    OpenTasksTheme {
        SettingsCategoryHeader(title = "Appearance")
    }
}
