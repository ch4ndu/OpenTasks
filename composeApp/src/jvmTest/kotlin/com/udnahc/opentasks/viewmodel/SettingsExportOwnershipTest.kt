package com.udnahc.opentasks.viewmodel

import androidx.compose.runtime.collectAsState
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.use
import com.udnahc.opentasks.data.notification.NotificationCapability
import com.udnahc.opentasks.ExternalLaunchResult
import com.udnahc.opentasks.data.auth.MutexAccountMutationGate
import com.udnahc.opentasks.data.calendar.CalendarPermissionStatus
import com.udnahc.opentasks.data.calendar.CsvParser
import com.udnahc.opentasks.data.calendar.CsvReminderOmission
import com.udnahc.opentasks.data.model.NotifyBeforeUnit
import com.udnahc.opentasks.data.model.RecurrenceType
import com.udnahc.opentasks.data.calendar.CalendarProvider
import com.udnahc.opentasks.data.model.CalendarEvent
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.notification.NotificationPermissionChecker
import com.udnahc.opentasks.data.repository.TaskRepository
import com.udnahc.opentasks.data.sync.testSyncService
import com.udnahc.opentasks.domain.action.settings.SaveTextSizePreferenceAction
import com.udnahc.opentasks.domain.action.settings.SaveThemePreferenceAction
import com.udnahc.opentasks.domain.action.settings.SaveUiExperienceAction
import com.udnahc.opentasks.domain.action.settings.TriggerSyncAction
import com.udnahc.opentasks.domain.usecase.settings.CheckCalendarPermissionUseCase
import com.udnahc.opentasks.domain.usecase.settings.CheckNotificationPermissionUseCase
import com.udnahc.opentasks.domain.usecase.settings.ObserveTextSizePreferenceUseCase
import com.udnahc.opentasks.domain.usecase.settings.ObserveThemePreferenceUseCase
import com.udnahc.opentasks.domain.usecase.settings.ObserveUiExperienceUseCase
import com.udnahc.opentasks.domain.usecase.task.GenerateCsvExportUseCase
import com.udnahc.opentasks.domain.usecase.task.GenerateIcsExportUseCase
import com.udnahc.opentasks.testutil.FakeAppSettingsRepository
import com.udnahc.opentasks.testutil.FakeCategoryRepository
import com.udnahc.opentasks.testutil.FakeTaskRepository
import com.udnahc.opentasks.testutil.testTask
import com.udnahc.opentasks.ui.screens.SettingsContent
import com.udnahc.opentasks.ui.theme.OpenTasksTheme
import com.udnahc.opentasks.ui.util.FileExportLauncher
import com.udnahc.opentasks.ui.util.FileExportRequest
import com.udnahc.opentasks.ui.util.FileExportResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import opentasks.composeapp.generated.resources.Res
import opentasks.composeapp.generated.resources.export_omitted_end_reminders
import opentasks.composeapp.generated.resources.export_success
import opentasks.composeapp.generated.resources.external_launch_failed
import opentasks.composeapp.generated.resources.retry
import org.jetbrains.compose.resources.getString
import java.util.TimeZone
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsExportOwnershipTest : MainDispatcherRule() {
    @Test
    fun recreatedCallerCannotPrepareWhileOriginalNativeExportOrResultIsPending() = runTest(dispatcher) {
        val backingTasks = FakeTaskRepository(listOf(
            testTask(id = "one", deadline = 60000L, endDeadline = 120000L, durationReminders = "0,-1"),
            testTask(id = "two"),
        ))
        var reads = 0
        val tasks = object : TaskRepository by backingTasks {
            override suspend fun getAllTasksOnceUtc(): List<Task> {
                reads++
                return backingTasks.getAllTasksOnceUtc()
            }
        }
        val original = viewModel(tasks)
        val native = RetainedExportLauncher({ original.onIntent(SettingsIntent.ExportFinished(it)) })
        original.onIntent(SettingsIntent.PrepareCsvExport(native))
        runCurrent()
        assertTrue(original.exportState.value.inProgress)
        assertTrue(native.isBusy)
        assertEquals(1, reads)

        // A new Settings ViewModel replaces the caller; the pending picker/write owner survives.
        val recreated = viewModel(tasks)
        native.onResult = { recreated.onIntent(SettingsIntent.ExportFinished(it)) }
        assertFalse(recreated.exportState.value.inProgress)
        recreated.onIntent(SettingsIntent.PrepareIcsExport(native))
        recreated.onIntent(SettingsIntent.PrepareCsvExport(native))
        runCurrent()
        assertEquals(1, reads)
        assertEquals(listOf("text/csv"), native.accepted.map { it.mimeType })
        assertTrue(native.isBusy || recreated.exportState.value.inProgress)

        // A completed write remains busy until the started caller consumes its terminal result.
        native.complete(native.accepted.single().completed())
        recreated.onIntent(SettingsIntent.PrepareIcsExport(native))
        runCurrent()
        assertEquals(1, reads)
        assertTrue(native.deliver())
        assertEquals(ExportResult.Success(2, setOf(CsvReminderOmission.END_RELATIVE)), recreated.exportState.value.result)
        assertFalse(native.isBusy || recreated.exportState.value.inProgress)

        recreated.onIntent(SettingsIntent.PrepareIcsExport(native))
        runCurrent()
        assertEquals(2, reads)
        assertEquals(listOf("text/csv", "text/calendar"), native.accepted.map { it.mimeType })
        assertTrue(recreated.exportState.value.inProgress)
        assertFalse(native.deliver()) // The prior completion cannot clear this new preparation.
        assertTrue(recreated.exportState.value.inProgress)
        native.complete(native.accepted.last().completed())
        assertTrue(native.deliver())
        assertFalse(recreated.exportState.value.inProgress)
        assertEquals(ExportResult.Success(2), recreated.exportState.value.result)
    }

    @Test
    fun visibleExportWarningSurvivesConsumptionAndDoesNotReplayOnRemount() = runTest(dispatcher) {
        val vm = viewModel(FakeTaskRepository())
        val clean = FileExportResult.Completed(itemCount = 1)
        val lossy = clean.copy(omissions = setOf(CsvReminderOmission.END_RELATIVE))
        val success = getString(Res.string.export_success, 1)
        val warning = getString(Res.string.export_omitted_end_reminders)
        vm.onIntent(SettingsIntent.ExportFinished(lossy))
        mountSettings(vm).use { scene ->
            val messages = scene.visibleTextsAfterRecomposition()
            assertTrue(vm.exportState.value.pendingNotifications.isEmpty())
            assertTrue("$success\n$warning" in messages)
        }

        mountSettings(vm).use { scene ->
            assertTrue(scene.visibleTextsAfterRecomposition().none { warning in it || success in it })
            vm.onIntent(SettingsIntent.ExportFinished(clean))
            val messages = scene.visibleTextsAfterRecomposition(startMillis = 500)
            assertTrue(success in messages)
            assertTrue(messages.none { warning in it })
        }
    }

    @Test
    fun warningQueuedBehindRetryAppearsOnReplacementBeforeTheFollowingCleanSave() = runTest(dispatcher) {
        val task = testTask(id = "one", deadline = 60_000L, endDeadline = 120_000L, durationReminders = "-1")
        val tasks = FakeTaskRepository(listOf(task))
        val checker = CheckNotificationPermissionUseCase(
            NotificationPermissionChecker(),
            capability = NotificationCapability.SUPPORTED,
            isGranted = { false },
            openSettings = { ExternalLaunchResult.FAILURE },
        )
        val vm = viewModel(tasks, checker)
        val native = RetainedExportLauncher({ vm.onIntent(SettingsIntent.ExportFinished(it)) })
        val success = getString(Res.string.export_success, 1)
        val warning = getString(Res.string.export_omitted_end_reminders)
        val retry = getString(Res.string.retry)
        val failed = getString(Res.string.external_launch_failed)
        vm.onIntent(SettingsIntent.RecheckPermissions)
        runCurrent()
        vm.onIntent(SettingsIntent.OpenSettings(SettingsLaunchTarget.NOTIFICATION_SETTINGS))
        runCurrent()

        mountSettings(vm).use { scene ->
            assertTrue(retry in scene.visibleTextsAfterRecomposition())
            vm.onIntent(SettingsIntent.PrepareCsvExport(native))
            runCurrent()
            native.complete(native.accepted.last().completed())
            assertTrue(native.deliver())
            val waiting = scene.visibleTextsAfterRecomposition(startMillis = 500)
            assertTrue(retry in waiting && failed in waiting)
            assertTrue(waiting.none { warning in it || success in it })

            vm.onIntent(SettingsIntent.PrepareIcsExport(native))
            runCurrent()
            native.complete(native.accepted.last().completed())
            assertTrue(native.deliver())
            assertTrue(retry in scene.visibleTextsAfterRecomposition(startMillis = 1000))
        }
        assertEquals(2, vm.exportState.value.pendingNotifications.size)

        mountSettings(vm).use { scene ->
            val messages = scene.visibleTextsAfterRecomposition()
            assertTrue("$success\n$warning" in messages)
            assertTrue(retry !in messages)
            assertEquals(1, vm.exportState.value.pendingNotifications.size)
        }
        mountSettings(vm).use { scene ->
            val messages = scene.visibleTextsAfterRecomposition()
            assertTrue(success in messages)
            assertTrue(messages.none { warning in it })
            assertTrue(vm.exportState.value.pendingNotifications.isEmpty())
        }
        mountSettings(vm).use { scene ->
            assertTrue(scene.visibleTextsAfterRecomposition().none { success in it || warning in it })
        }
    }

    @Test
    fun staleConsumptionCannotClaimANewerIdenticalExport() {
        val vm = viewModel(FakeTaskRepository())
        val result = FileExportResult.Completed(itemCount = 1)
        vm.onIntent(SettingsIntent.ExportFinished(result))
        val first = vm.exportState.value.pendingNotifications.single()
        vm.onIntent(SettingsIntent.ExportFinished(result))
        val second = vm.exportState.value.pendingNotifications.last()

        assertFalse(vm.onIntent(SettingsIntent.ConsumeExportNotification(second)))
        assertTrue(vm.onIntent(SettingsIntent.ConsumeExportNotification(first)))

        assertFalse(vm.onIntent(SettingsIntent.ConsumeExportNotification(first)))
        assertTrue(vm.onIntent(SettingsIntent.ConsumeExportNotification(second)))
        assertFalse(vm.onIntent(SettingsIntent.ConsumeExportNotification(second)))
    }

    private fun mountSettings(vm: SettingsViewModel) = ImageComposeScene(width = 480, height = 850) {
        OpenTasksTheme {
            SettingsContent(
                currentEndpoint = null,
                syncStatus = SyncStatus.IDLE,
                settingsLaunchFailure = vm.settingsLaunchFailure.collectAsState().value,
                onSettingsLaunchFailureConsumed = { vm.onIntent(SettingsIntent.ConsumeSettingsLaunchFailure(it)) },
                exportNotification = vm.exportState.collectAsState().value.pendingNotifications.firstOrNull(),
                onExportNotificationConsumed = { vm.onIntent(SettingsIntent.ConsumeExportNotification(it)) },
                onBack = {},
            )
        }
    }

    private fun ImageComposeScene.visibleTextsAfterRecomposition(startMillis: Long = 0): List<String> {
        // Render the notification effect, its consumption, and the snackbar entering the layout.
        for (offset in listOf(0, 16, 32, 400)) {
            render((startMillis + offset).milliseconds.inWholeNanoseconds).close()
        }
        fun texts(node: SemanticsNode): List<String> = buildList {
            if (node.boundsInRoot.width > 0 && node.boundsInRoot.height > 0) {
                addAll(node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text })
            }
            node.children.forEach { addAll(texts(it)) }
        }
        return semanticsOwners.flatMap { texts(it.rootSemanticsNode) }
    }

    @Test
    fun legacyExportUsesTheActualCivilTriggerAcrossClockAndMonthBoundaries() = runTest(dispatcher) {
        val previous = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("America/Chicago"))
        try {
            val deadline = Instant.parse("2026-11-01T18:00:00Z").toEpochMilliseconds()
            fun legacy(unit: NotifyBeforeUnit) = testTask(id = unit.name, deadline = deadline).copy(
                notifyBeforeValue = 1,
                notifyBeforeUnit = unit,
            )
            val tasks = listOf(
                legacy(NotifyBeforeUnit.DAYS), legacy(NotifyBeforeUnit.WEEKS), legacy(NotifyBeforeUnit.MONTHS),
                legacy(NotifyBeforeUnit.DAYS).copy(id = "recurring", recurrenceType = RecurrenceType.DAILY),
                legacy(NotifyBeforeUnit.DAYS).copy(id = "missing-start", deadline = null),
            )
            val export = GenerateCsvExportUseCase(FakeTaskRepository(tasks), FakeCategoryRepository())
            val csv = export.generateWithDetails()
            val reminders = CsvParser.parse(csv.content).map { it.durationReminders }
            assertEquals(listOf("1500", "10140", "44700", "", ""), reminders)
            assertEquals(
                setOf(CsvReminderOmission.RECURRING_CIVIL, CsvReminderOmission.UNREPRESENTABLE_OFFSET),
                csv.omissions,
            )
        } finally {
            TimeZone.setDefault(previous)
        }
    }

    @Test
    fun cancelledAndFailedLossySavesLeaveFollowingCleanCsvWithoutWarnings() = runTest(dispatcher) {
        var lossy = true
        val tasks = object : TaskRepository by FakeTaskRepository() {
            override suspend fun getAllTasksOnceUtc() = listOf(testTask(durationReminders = if (lossy) "-1" else "0"))
        }
        val vm = viewModel(tasks)
        val native = RetainedExportLauncher({ vm.onIntent(SettingsIntent.ExportFinished(it)) })
        for (terminal in listOf(FileExportResult.Cancelled, FileExportResult.Error())) {
            vm.onIntent(SettingsIntent.PrepareCsvExport(native))
            runCurrent()
            assertEquals(setOf(CsvReminderOmission.END_RELATIVE), native.accepted.last().omissions)
            native.complete(terminal)
            assertTrue(native.deliver())
            val expected = if (terminal == FileExportResult.Cancelled) ExportResult.Idle else ExportResult.Error
            assertEquals(expected, vm.exportState.value.result)
        }
        lossy = false
        vm.onIntent(SettingsIntent.PrepareCsvExport(native))
        runCurrent()
        native.complete(native.accepted.last().completed())
        assertTrue(native.deliver())
        assertEquals(ExportResult.Success(1), vm.exportState.value.result)
    }

    @Test
    fun rejectedNativeAdmissionReportsFailureAndDoesNotLeavePreparationHandedOff() = runTest(dispatcher) {
        val viewModel = viewModel(FakeTaskRepository(listOf(testTask(id = "one"))))
        val rejected = object : FileExportLauncher {
            override val isBusy = false
            override fun launch(request: FileExportRequest): Boolean = false
        }
        viewModel.onIntent(SettingsIntent.PrepareCsvExport(rejected))
        runCurrent()
        assertFalse(viewModel.exportState.value.inProgress)
        assertEquals(ExportResult.Error, viewModel.exportState.value.result)

        viewModel.onIntent(SettingsIntent.ClearExportResult)
        viewModel.onIntent(SettingsIntent.PrepareIcsExport(rejected))
        runCurrent()
        assertFalse(viewModel.exportState.value.inProgress)
        assertEquals(ExportResult.Error, viewModel.exportState.value.result)

        val accepted = RetainedExportLauncher({ viewModel.onIntent(SettingsIntent.ExportFinished(it)) })
        viewModel.onIntent(SettingsIntent.PrepareCsvExport(accepted))
        runCurrent()
        assertEquals(1, accepted.accepted.size)
        assertTrue(viewModel.exportState.value.inProgress)
        accepted.complete(FileExportResult.Error())
        accepted.deliver()
        assertFalse(viewModel.exportState.value.inProgress)
    }

    @Test
    fun abandonmentDuringPreparationCannotLaunchOrClearTheReplacementExport() = runTest(dispatcher) {
        val releaseOldRead = CompletableDeferred<Unit>()
        val oldReadStarted = CompletableDeferred<Unit>()
        val backingTasks = FakeTaskRepository(listOf(testTask(id = "one"), testTask(id = "two")))
        var reads = 0
        val tasks = object : TaskRepository by backingTasks {
            override suspend fun getAllTasksOnceUtc(): List<Task> {
                reads++
                if (reads == 1) {
                    oldReadStarted.complete(Unit)
                    // A blocking/native read may finish after cancellation and a new preparation.
                    withContext(NonCancellable) { releaseOldRead.await() }
                }
                return backingTasks.getAllTasksOnceUtc()
            }
        }
        val viewModel = viewModel(tasks)
        val oldNative = RetainedExportLauncher({ viewModel.onIntent(SettingsIntent.ExportFinished(it)) }, { viewModel.onIntent(SettingsIntent.AbandonExport) })
        viewModel.onIntent(SettingsIntent.PrepareCsvExport(oldNative))
        runCurrent()
        assertTrue(oldReadStarted.isCompleted)
        assertTrue(viewModel.exportState.value.inProgress)
        assertFalse(oldNative.isBusy)

        oldNative.abandon()
        assertFalse(viewModel.exportState.value.inProgress)
        assertEquals(ExportResult.Idle, viewModel.exportState.value.result)
        val replacement = RetainedExportLauncher({ viewModel.onIntent(SettingsIntent.ExportFinished(it)) }, { viewModel.onIntent(SettingsIntent.AbandonExport) })
        viewModel.onIntent(SettingsIntent.PrepareIcsExport(replacement))
        runCurrent()
        assertEquals(listOf("text/calendar"), replacement.accepted.map { it.mimeType })
        assertTrue(viewModel.exportState.value.inProgress)

        releaseOldRead.complete(Unit)
        runCurrent()
        assertTrue(oldNative.accepted.isEmpty())
        assertTrue(viewModel.exportState.value.inProgress)
        assertTrue(replacement.isBusy)
        assertEquals(ExportResult.Idle, viewModel.exportState.value.result)
        replacement.complete(FileExportResult.Completed(replacement.accepted.single().itemCount))
        assertTrue(replacement.deliver())
        assertEquals(ExportResult.Success(2), viewModel.exportState.value.result)
        assertFalse(viewModel.exportState.value.inProgress)
    }

    @Test
    fun acceptedNativeAbandonmentReleasesCallerAndRetiredResultsCannotFinishItsNextExport() = runTest(dispatcher) {
        val viewModel = viewModel(FakeTaskRepository(listOf(testTask(id = "one", durationReminders = "-1"))))
        val oldNative = RetainedExportLauncher({ viewModel.onIntent(SettingsIntent.ExportFinished(it)) }, { viewModel.onIntent(SettingsIntent.AbandonExport) })
        viewModel.onIntent(SettingsIntent.PrepareCsvExport(oldNative))
        runCurrent()
        assertTrue(oldNative.isBusy)
        assertTrue(viewModel.exportState.value.inProgress)

        // The native owner is retired before its abandonment callback resets the same retained VM.
        oldNative.abandon()
        assertFalse(viewModel.exportState.value.inProgress)
        assertEquals(ExportResult.Idle, viewModel.exportState.value.result)
        val replacement = RetainedExportLauncher({ viewModel.onIntent(SettingsIntent.ExportFinished(it)) }, { viewModel.onIntent(SettingsIntent.AbandonExport) })
        viewModel.onIntent(SettingsIntent.PrepareIcsExport(replacement))
        runCurrent()
        oldNative.complete(oldNative.accepted.single().completed())
        assertFalse(oldNative.deliver())
        assertTrue(viewModel.exportState.value.inProgress)
        assertTrue(replacement.isBusy)
        assertEquals(ExportResult.Idle, viewModel.exportState.value.result)

        replacement.complete(replacement.accepted.single().completed())
        assertTrue(replacement.deliver())
        assertFalse(viewModel.exportState.value.inProgress)
        assertEquals(ExportResult.Success(1), viewModel.exportState.value.result)
    }

    @Test
    fun deniedNotificationPermissionPublishesFailureWhenSettingsLauncherReturnsFailure() = runTest(dispatcher) {
        val entered = CompletableDeferred<Unit>()
        val result = CompletableDeferred<ExternalLaunchResult>()
        val checker = CheckNotificationPermissionUseCase(
            NotificationPermissionChecker(),
            capability = NotificationCapability.SUPPORTED,
            isGranted = { false },
            openSettings = {
                entered.complete(Unit)
                result.await()
            },
        )
        val viewModel = viewModel(FakeTaskRepository(), checker)
        viewModel.onIntent(SettingsIntent.RecheckPermissions)
        runCurrent()
        assertFalse(viewModel.permissions.value.notificationGranted)
        viewModel.onIntent(SettingsIntent.OpenSettings(SettingsLaunchTarget.NOTIFICATION_SETTINGS))
        runCurrent()
        assertTrue(entered.isCompleted)
        assertEquals(null, viewModel.settingsLaunchFailure.value)
        result.complete(ExternalLaunchResult.FAILURE)
        runCurrent()
        assertEquals(SettingsLaunchTarget.NOTIFICATION_SETTINGS, viewModel.settingsLaunchFailure.value?.target)
    }

    private fun viewModel(
        tasks: TaskRepository,
        checker: CheckNotificationPermissionUseCase = CheckNotificationPermissionUseCase(NotificationPermissionChecker()),
    ): SettingsViewModel {
        val settings = FakeAppSettingsRepository()
        val mutationGate = MutexAccountMutationGate()
        return SettingsViewModel(
            observeUiExperience = ObserveUiExperienceUseCase(settings),
            observeThemePreference = ObserveThemePreferenceUseCase(settings),
            observeTextSizePreference = ObserveTextSizePreferenceUseCase(settings),
            triggerSyncAction = TriggerSyncAction(
                testSyncService({ null }),
                coroutineDispatcher = dispatcher,
            ),
            saveUiExperienceAction = SaveUiExperienceAction(settings),
            saveThemePreferenceAction = SaveThemePreferenceAction(settings),
            saveTextSizePreferenceAction = SaveTextSizePreferenceAction(settings),
            checkNotificationPermission = checker,
            checkCalendarPermission = CheckCalendarPermissionUseCase(object : CalendarProvider {
                override fun isAvailable() = false
                override suspend fun checkPermission() = CalendarPermissionStatus.NOT_AVAILABLE
                override suspend fun requestPermission() = CalendarPermissionStatus.NOT_AVAILABLE
                override suspend fun fetchEvents(startUtcMillis: Long, endUtcMillis: Long): List<CalendarEvent> = emptyList()
            }),
            generateCsvExport = GenerateCsvExportUseCase(tasks, FakeCategoryRepository()),
            generateIcsExport = GenerateIcsExportUseCase(tasks),
            ioDispatcher = dispatcher,
        )
    }

    /** Exercises the caller against the native retained-owner contract without an OS picker fixture. */
    private class RetainedExportLauncher(
        var onResult: (FileExportResult) -> Unit,
        private val onAbandoned: () -> Unit = {},
    ) : FileExportLauncher {
        override var isBusy = false
            private set
        val accepted = mutableListOf<FileExportRequest>()
        private var terminal: FileExportResult? = null
        private var abandoned = false

        override fun launch(request: FileExportRequest): Boolean {
            if (abandoned || isBusy) return false
            isBusy = true
            accepted += request
            return true
        }

        fun complete(result: FileExportResult) {
            if (abandoned) return
            terminal = result
        }

        fun abandon() {
            abandoned = true
            terminal = null
            isBusy = false
            onAbandoned()
        }

        fun deliver(): Boolean {
            val result = terminal ?: return false
            terminal = null
            isBusy = false
            onResult(result)
            return true
        }
    }
}
