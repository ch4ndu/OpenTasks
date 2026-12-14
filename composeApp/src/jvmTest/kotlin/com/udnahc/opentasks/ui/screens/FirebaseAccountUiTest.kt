package com.udnahc.opentasks.ui.screens

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.use
import com.udnahc.opentasks.data.auth.AccountFailure
import com.udnahc.opentasks.data.auth.AccountProblem
import com.udnahc.opentasks.data.auth.AccountReauthenticationReason
import com.udnahc.opentasks.data.auth.AccountSessionState
import com.udnahc.opentasks.data.auth.AuthenticatedAccount
import com.udnahc.opentasks.data.auth.BackendConfig
import com.udnahc.opentasks.data.auth.LocalUploadPreview
import com.udnahc.opentasks.data.model.UiExperience
import com.udnahc.opentasks.ui.theme.OpenTasksTheme
import com.udnahc.opentasks.viewmodel.AccountUiError
import com.udnahc.opentasks.viewmodel.SyncStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FirebaseAccountUiTest {
    private val firebase = BackendConfig.Firebase("project", "client", "project.appspot.com")
    private val server = BackendConfig.PocketBase("https://tasks.example.com", "original")
    private val changedDestination = "The destination has changed. Check the original project and bucket or restore the original server."

    @Test
    fun welcomeStartsLocallyOrReviewsFirebaseSettingsBeforeCredentials() {
        for (experience in UiExperience.entries) {
            var local = 0
            var loads = 0
            var submissions = 0
            ImageComposeScene(width = 410, height = 910) {
                OpenTasksTheme(uiExperience = experience) {
                    AccountSessionScreen(
                        reauthentication = null, operation = null, error = null, storageWarning = null,
                        loadConfig = {
                            loads++
                            null
                        },
                        testBackend = { error("Unexpected server test") },
                        onSubmit = { config, email, password ->
                            assertEquals(firebase, config)
                            assertEquals("user@example.com", email)
                            assertEquals("password", password)
                            submissions++
                        },
                        onUseWithoutSync = { local++ }, onRetry = {}, onClearError = {},
                    )
                }
            }.use { scene ->
                scene.render().close()
                assertFalse(scene.showsLabel("Sign in"))
                assertFalse(scene.showsLabel("Password"))
                scene.clickLabel("Get started")
                assertEquals(1, local)
                assertEquals(0, loads)
                scene.clickLabel("Connect a backend")
                assertTrue(scene.showsLabel("PocketBase"))
                scene.clickLabel("Firebase")
                assertTrue(scene.showsLabel("Import Firebase JSON"))
                scene.clickLabel("Continue")
                assertTrue(scene.showsLabel("Dismiss"))
                assertFalse(scene.showsLabel("Sign in"))
                scene.enter(0, firebase.projectId)
                scene.enter(1, firebase.apiKey)
                scene.enter(2, firebase.storageBucket)
                scene.clickLabel("Continue")
                assertTrue(scene.showsLabel("Firebase project · project"))
                assertTrue(scene.showsLabel("Sign in"))
                assertFalse(scene.showsLabel("Server address"))
                scene.enter(0, "user@example.com")
                scene.enter(1, "password")
                scene.clickLabel("Sign in")
                assertEquals(1, submissions)
                assertEquals("", scene.fields().last().config[SemanticsProperties.EditableText].text)
                scene.clickLabel("Back")
                scene.clickLabel("Cancel")
                assertTrue(scene.showsLabel("Get started"))
                assertEquals(1, submissions)
            }
        }
    }

    @Test
    fun failedConfigLoadHidesProvidersUntilRetrySucceeds() {
        var loads = 0
        ImageComposeScene(width = 410, height = 910) {
            OpenTasksTheme {
                BackendSetup(
                    isBusy = false, error = null, storageWarning = null,
                    loadConfig = {
                        if (++loads == 1) throw AccountProblem(AccountFailure.UNAVAILABLE)
                        null
                    },
                    testBackend = { error("Unexpected server test") },
                    onSubmit = { _, _, _ -> error("Unexpected login") }, onClearError = {}, onCancel = {},
                )
            }
        }.use { scene ->
            scene.render().close()
            scene.render().close()
            assertEquals(1, loads)
            assertFalse(scene.showsLabel("Firebase"))
            assertFalse(scene.showsLabel("PocketBase"))
            scene.clickLabel("Retry")
            assertEquals(2, loads)
            assertFalse(scene.showsLabel("Retry"))
            assertTrue(scene.showsLabel("Firebase"))
            assertTrue(scene.showsLabel("PocketBase"))
        }
    }

    @Test
    fun localHttpRequiresConsentForTheTestedServerAndWarnsBeforeSignIn() {
        val allow = "Allow HTTP for this server"
        val warning = "HTTP leaves sign-in and sync unencrypted. Others on the network could read or change " +
            "your credentials, tasks and images. Use HTTP only on a trusted private network."
        val local = BackendConfig.PocketBase("http://192.168.1.20:8090", "original")
        val tested = mutableListOf<String>()
        ImageComposeScene(width = 410, height = 910) {
            OpenTasksTheme {
                BackendSetup(
                    isBusy = false, error = null, storageWarning = null, loadConfig = { null },
                    testBackend = {
                        tested += it
                        if (tested.size == 1) local.copy(origin = "http://192.168.1.21:8090") else local
                    },
                    onSubmit = { _, _, _ -> error("Unexpected login") }, onClearError = {}, onCancel = {},
                )
            }
        }.use { scene ->
            scene.render().close()
            scene.render().close()
            scene.clickLabel("PocketBase")
            scene.enter(0, "http://tasks.example.com")
            assertFalse(scene.showsLabel(allow))
            assertFalse(scene.canTestConnection())
            assertTrue(scene.showsLabel("Use https:// for public addresses and hostnames. For http://, enter a " +
                "private or loopback IP address or localhost. Include only the host and optional port."))
            scene.enter(0, local.origin)
            assertTrue(scene.showsLabel(warning))
            assertFalse(scene.canTestConnection())
            scene.clickLabel(allow)
            assertTrue(scene.canTestConnection())
            scene.enter(0, "http://192.168.1.21:8090")
            assertFalse(scene.canTestConnection())
            scene.enter(0, "${local.origin}/")
            assertFalse(scene.canTestConnection())
            assertTrue(tested.isEmpty())
            scene.clickLabel(allow)
            scene.clickLabel("Test connection")
            assertTrue(scene.showsLabel(changedDestination))
            assertFalse(scene.showsLabel("Password"))
            scene.clickLabel("Test connection")
            assertEquals(listOf(local.origin, local.origin), tested)
            assertTrue(scene.showsLabel("PocketBase server · ${local.origin}"))
            assertTrue(scene.showsLabel(warning))
            assertTrue(scene.showsLabel("Password"))
            scene.clickLabel("Back")
            assertFalse(scene.canTestConnection())
            scene.enter(0, server.origin)
            assertTrue(scene.canTestConnection())
            assertFalse(scene.showsLabel(warning))
            assertFalse(scene.showsLabel(allow))
        }
    }

    @Test
    fun repairKeepsTheProjectAndStoredBucketAndAllowsANewKey() {
        val account = AuthenticatedAccount("user", "user@example.com")
        val repair = AccountSessionState.ReauthenticationRequired(
            account, AccountReauthenticationReason.AUTHENTICATION_REJECTED, binding = firebase.binding("user", 4),
        )
        var submitted: BackendConfig? = null
        ImageComposeScene(width = 1100, height = 800) {
            OpenTasksTheme {
                AccountSessionScreen(
                    reauthentication = repair, operation = null, error = null, storageWarning = null,
                    loadConfig = { firebase }, testBackend = { error("Unexpected server test") },
                    onSubmit = { config, _, _ -> submitted = config },
                    onUseWithoutSync = { error("Cannot leave this library") }, onRetry = {}, onClearError = {},
                )
            }
        }.use { scene ->
            scene.render().close()
            assertFalse(scene.showsLabel("Get started"))
            scene.clickLabel("Review settings")
            assertFalse(scene.showsLabel("PocketBase"))
            assertEquals(1, scene.fields().size)
            scene.enter(0, "rotated")
            scene.clickLabel("Continue")
            scene.enter(1, "password")
            scene.clickLabel("Sign in again")
            assertEquals(firebase.copy(apiKey = "rotated"), submitted)
        }
    }

    @Test
    fun blockedUpgradeRequiresExplicitDeviceOnlyConfirmation() {
        var resets = 0
        ImageComposeScene(width = 480, height = 850) {
            OpenTasksTheme {
                LegacyBlockedScreen(
                    AccountSessionState.LegacyBlocked(6, null), null, null,
                    onReset = { resets++ }, onClearError = {},
                )
            }
        }.use { scene ->
            scene.render().close()
            assertTrue(scene.showsLabel("Unsynced records · 6\nPending files · Unknown"))
            scene.clickLabel("Start fresh on this device")
            scene.clickLabel("Cancel")
            assertEquals(0, resets)
            scene.clickLabel("Start fresh on this device")
            scene.clickLabel("Erase device data")
            assertEquals(1, resets)
        }
    }

    @Test
    fun manualSyncShowsConfirmedReplacementUntilTheOriginalServerRecovers() {
        for (experience in UiExperience.entries) {
            val account = mutableStateOf(AuthenticatedAccount("user", "user@example.com"))
            val status = mutableStateOf(SyncStatus.SYNC_ERROR)
            val width = if (experience == UiExperience.CLASSIC) 410 else 1100
            ImageComposeScene(width = width, height = 1800) {
                OpenTasksTheme(uiExperience = experience) {
                    SettingsContent(
                        currentEndpoint = server.binding("user", 4),
                        currentAccount = account.value,
                        syncStatus = status.value,
                        uiExperience = experience,
                        onBack = {},
                        onSyncNow = { account.value = account.value.copy(destinationChanged = true) },
                    )
                }
            }.use { scene ->
                scene.render().close()
                assertTrue(scene.showsLabel("Sync failed"))
                assertFalse(scene.showsLabel(changedDestination))
                scene.clickLabel("Sync")
                assertTrue(scene.showsLabel(changedDestination))
                assertFalse(scene.showsLabel("Sync failed"))
                account.value = account.value.copy(destinationChanged = false)
                status.value = SyncStatus.SUCCESS
                scene.render().close()
                assertTrue(scene.showsLabel("Connected"))
                assertFalse(scene.showsLabel(changedDestination))
            }
        }
    }

    @Test
    fun restoreDistinguishesServerReplacementFromAnIncompatibleFormat() {
        val reason = mutableStateOf(AccountReauthenticationReason.CAPABILITY_MISMATCH)
        val updateAdvice = "The cloud data format changed. Check for an OpenTasks update."
        ImageComposeScene(width = 410, height = 910) {
            OpenTasksTheme {
                AccountSessionScreen(
                    reauthentication = AccountSessionState.ReauthenticationRequired(
                        AuthenticatedAccount("user"), reason.value, binding = server.binding("user", 4),
                    ),
                    operation = null, error = null, storageWarning = null,
                    loadConfig = { server }, testBackend = { error("Unexpected server test") },
                    onSubmit = { _, _, _ -> error("Unexpected login") },
                    onUseWithoutSync = {}, onRetry = {}, onClearError = {},
                )
            }
        }.use { scene ->
            scene.render().close()
            assertTrue(scene.showsLabel(updateAdvice))
            assertFalse(scene.showsLabel(changedDestination))
            reason.value = AccountReauthenticationReason.DESTINATION_CHANGED
            scene.render().close()
            assertTrue(scene.showsLabel(changedDestination))
            assertFalse(scene.showsLabel(updateAdvice))
            assertTrue(scene.showsLabel("PocketBase server · https://tasks.example.com"))
            assertTrue(scene.showsLabel("Retry"))
        }
    }

    @Test
    fun oversizedItemGuidanceIsAvailableDuringLocalSetupAndManualSync() {
        val local = mutableStateOf(true)
        val advice = "An item is too large to sync. Your data is still on this device. " +
            "Split long notes or shorten large descriptions, then try again."
        var retries = 0
        ImageComposeScene(width = 900, height = 1800) {
            OpenTasksTheme {
                SettingsContent(
                    currentEndpoint = if (local.value) null else server.binding("user", 4), isLocalOnly = local.value,
                    currentAccount = if (local.value) null else AuthenticatedAccount("user", "user@example.com"),
                    accountError = if (local.value) AccountUiError.TOO_LARGE else null,
                    syncStatus = if (local.value) SyncStatus.IDLE else SyncStatus.TOO_LARGE,
                    onBack = {}, onSyncNow = { retries++ },
                )
            }
        }.use { scene ->
            scene.render().close()
            assertTrue(scene.showsLabel(advice))
            assertFalse(scene.showsLabel("Upload and connect"))
            local.value = false
            scene.render().close()
            assertTrue(scene.showsLabel(advice))
            scene.clickLabel("Sync")
            assertEquals(1, retries)
        }
    }

    @Test
    fun populatedAccountHasOnlySafeExitsAndEmptyAccountRequiresConfirmation() {
        val account = AuthenticatedAccount("user", "user@example.com")
        val populated = LocalUploadPreview(
            account, mapOf("tasks" to 3), populated = true, destination = server.binding("user", 8),
        )
        val preview = mutableStateOf<LocalUploadPreview?>(populated)
        var tests = 0
        var uploads = 0
        var cancellations = 0
        ImageComposeScene(width = 900, height = 1800) {
            OpenTasksTheme(uiExperience = UiExperience.REIMAGINED) {
                SettingsContent(
                    currentEndpoint = null, isLocalOnly = true,
                    syncStatus = SyncStatus.IDLE, onBack = {}, uploadPreview = preview.value,
                    loadConfig = { server },
                    testBackend = { origin ->
                        assertEquals(server.origin, origin)
                        when (++tests) {
                            1 -> throw AccountProblem(AccountFailure.UNAVAILABLE)
                            2 -> server.copy(instanceId = "replacement")
                            else -> server
                        }
                    },
                    onPrepareLocalUpload = { config, email, password ->
                        assertEquals(server, config)
                        assertEquals(account.email, email)
                        assertEquals("password", password)
                        preview.value = populated
                    },
                    onCancelLocalUpload = {
                        cancellations++
                        preview.value = null
                    },
                    onConfirmLocalUpload = { uploads++ },
                )
            }
        }.use { scene ->
            scene.render().close()
            scene.render().close()
            assertTrue(scene.showsLabel("user@example.com"))
            assertTrue(scene.showsLabel("Tasks · 3"))
            assertFalse(scene.showsLabel("Upload and connect"))
            scene.clickLabel("Keep using locally")
            assertEquals(1, cancellations)
            scene.clickLabel("Connect a backend")
            assertTrue(scene.showsLabel("Firebase"))
            scene.clickLabel("PocketBase")
            assertFalse(scene.showsLabel("Sign in"))
            scene.clickLabel("Test connection")
            assertTrue(scene.showsLabel("Dismiss"))
            assertFalse(scene.showsLabel("Sign in"))
            scene.clickLabel("Test connection")
            assertFalse(scene.showsLabel("Sign in"))
            assertTrue(scene.showsLabel(changedDestination))
            scene.clickLabel("Test connection")
            assertTrue(scene.showsLabel("PocketBase server · https://tasks.example.com"))
            scene.enter(0, "user@example.com")
            scene.enter(1, "password")
            scene.clickLabel("Sign in")
            assertTrue(scene.showsLabel("PocketBase server · https://tasks.example.com"))
            assertFalse(scene.showsLabel("Upload and connect"))
            scene.clickLabel("Try another account")
            assertTrue(scene.showsLabel("Sign in"))
            assertEquals(2, cancellations)
            assertEquals(0, uploads)
            preview.value = populated.copy(populated = false)
            scene.render().close()
            scene.render().close()
            scene.clickLabel("Upload and connect")
            assertEquals(1, uploads)
        }
    }

    private fun ImageComposeScene.enter(index: Int, value: String) {
        val setText = fields()[index].config[SemanticsActions.SetText].action
        assertEquals(true, setText?.invoke(AnnotatedString(value)))
        render().close()
    }

    private fun ImageComposeScene.canTestConnection(): Boolean {
        val button = matchingNodes { node ->
            node.config.contains(SemanticsActions.OnClick) &&
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "Test connection" }
        }.single()
        return !button.config.contains(SemanticsProperties.Disabled)
    }

    private fun ImageComposeScene.fields() = matchingNodes { it.config.contains(SemanticsActions.SetText) }

    private fun ImageComposeScene.matchingNodes(matches: (SemanticsNode) -> Boolean): List<SemanticsNode> {
        fun SemanticsNode.collect(): List<SemanticsNode> =
            if (matches(this)) listOf(this) else children.flatMap { it.collect() }
        return semanticsOwners.flatMap { it.rootSemanticsNode.collect() }
    }
}
