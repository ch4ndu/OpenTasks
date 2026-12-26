package com.udnahc.opentasks

import androidx.lifecycle.SavedStateHandle
import com.udnahc.opentasks.data.auth.AccountBoundary
import com.udnahc.opentasks.data.auth.AccountSessionFreshness
import com.udnahc.opentasks.data.auth.AccountSessionState
import com.udnahc.opentasks.data.auth.AuthenticatedAccount
import com.udnahc.opentasks.data.auth.CacheBinding
import com.udnahc.opentasks.data.auth.CacheMode
import com.udnahc.opentasks.data.auth.asAccountBoundary
import com.udnahc.opentasks.data.model.COUNTDOWN_ID_PREFIX
import com.udnahc.opentasks.data.model.Category
import com.udnahc.opentasks.data.notification.NotificationScheduler
import com.udnahc.opentasks.data.notification.ReminderIdentity
import com.udnahc.opentasks.data.notification.ReminderKind
import com.udnahc.opentasks.widget.CalendarWidgetDraftViewModel
import com.udnahc.opentasks.widget.TaskWidgetDraft
import com.udnahc.opentasks.widget.TaskWidgetDraftViewModel
import com.udnahc.opentasks.widget.WidgetFilterPickerViewModel
import com.udnahc.opentasks.widget.WidgetFilterType
import com.udnahc.opentasks.widget.WidgetLaunchOrigin
import com.udnahc.opentasks.widget.WidgetPreferences
import com.udnahc.opentasks.widget.WidgetSettingsSaveOutcome
import com.udnahc.opentasks.widget.WidgetTheme
import com.udnahc.opentasks.widget.resolveWidgetSettingsLaunchOrigin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MainActivityTest {

    @Test
    fun canonicalTaskCountdownAndOngoingTapsPublishCompleteBoundaryEvents() {
        val task = ReminderIdentity("task-a", 100L, ReminderKind.DATE, 0)
        val countdown = ReminderIdentity(
            "${COUNTDOWN_ID_PREFIX}countdown-a",
            200L,
            ReminderKind.COUNTDOWN,
            1,
        )
        val ongoing = ReminderIdentity("task-b", 300L, ReminderKind.ONGOING, 0)

        listOf(
            task to NotificationScheduler.ROLE_TAP,
            countdown to NotificationScheduler.ROLE_TAP,
            ongoing to NotificationScheduler.ROLE_ONGOING_TAP,
        ).forEach { (identity, role) ->
            val event = assertNotNull(createEvent(identity = identity, role = role))

            assertEquals(identity.eventId, event.eventId)
            assertEquals(identity.occurrenceUtcMillis, event.occurrenceDeadlineUtcMillis)
            assertEquals(identity.semanticKey, event.semanticKey)
            assertEquals("account-a", event.accountId)
            assertEquals(7L, event.boundaryEpoch)
        }
    }

    @Test
    fun tapUriRejectsWrongSchemeAuthorityRolePathAndKeyStructure() {
        val identity = ReminderIdentity("task-a", 100L, ReminderKind.DATE, 0)
        val valid = tapUri(identity, NotificationScheduler.ROLE_TAP)
        val invalidUris = listOf(
            valid.copy(scheme = "other"),
            valid.copy(authority = "other"),
            valid.copy(encodedPath = "/other"),
            valid.copy(encodedPath = "/${NotificationScheduler.ROLE_TAP}/extra"),
            valid.copy(encodedFragment = "extra"),
            valid.copy(queryParameterNames = emptySet(), keyValues = emptyList()),
            valid.copy(queryParameterNames = setOf("key", "extra")),
            valid.copy(keyValues = listOf("other-key")),
            valid.copy(keyValues = listOf(identity.semanticKey, identity.semanticKey)),
        )

        invalidUris.forEach { uri ->
            assertNull(createEvent(identity = identity, uri = uri))
        }
    }

    @Test
    fun tapPayloadRejectsWrongKindEventOccurrenceAccountAndEpoch() {
        val task = ReminderIdentity("task-a", 100L, ReminderKind.DATE, 0)
        val ongoing = ReminderIdentity("task-a", 100L, ReminderKind.ONGOING, 0)

        assertNull(
            createEvent(
                identity = task,
                eventId = "${COUNTDOWN_ID_PREFIX}countdown-a",
            )
        )
        assertNull(createEvent(identity = ongoing, role = NotificationScheduler.ROLE_TAP))
        assertNull(createEvent(identity = task, eventId = "other-task"))
        assertNull(createEvent(identity = task, occurrenceUtcMillis = 101L))
        assertNull(createEvent(identity = task, accountId = ""))
        assertNull(createEvent(identity = task, boundaryEpoch = 0L))
    }

    @Test
    fun opaqueUriParserResultCannotPublishATapEvent() {
        val identity = ReminderIdentity("task-a", 100L, ReminderKind.DATE, 0)

        assertNull(createEvent(identity = identity, uri = null))
    }

    @Test
    fun coldStartShareCapturesRestorationCompletingBeforeParserStartsAndRejectsAccountSwitch() = runTest {
        val bindingA = CacheBinding(
            canonicalEndpoint = "project-a",
            serverInstanceId = "project-a",
            accountId = "account-a",
            capabilityVersion = 1,
            boundaryEpoch = 1L,
            mode = CacheMode.FIREBASE,
        )
        val bindingB = CacheBinding(
            canonicalEndpoint = "project-b",
            serverInstanceId = "project-b",
            accountId = "account-b",
            capabilityVersion = 1,
            boundaryEpoch = 2L,
            mode = CacheMode.FIREBASE,
        )
        val boundaryA = bindingA.asAccountBoundary()
        val boundaryB = bindingB.asAccountBoundary()
        val initialRestoreAttempt = CompletableDeferred<AccountBoundary?>()
        var currentBoundary: AccountBoundary? = null

        // Share arrives while restoring; synchronous capture grabs the attempt deferred immediately.
        val capturedDeferred = captureAndroidShareOriginatingBoundary(
            foregroundBoundary = currentBoundary,
            captureOrAwaitInitialRestore = { initialRestoreAttempt },
        )

        // Restoration completes to Account A BEFORE the IO parse coroutine even starts.
        currentBoundary = boundaryA
        initialRestoreAttempt.complete(boundaryA)

        // Parser runs later and still gets Account A (not silently dropped).
        val boundBoundary = capturedDeferred.await()
        assertEquals(boundaryA, boundBoundary)
        assertEquals(
            boundaryA,
            resolvePublishableAndroidShareBoundary(boundBoundary) { currentBoundary },
        )

        // If Account switches to B before publication, publication is strictly rejected.
        currentBoundary = boundaryB
        assertNull(resolvePublishableAndroidShareBoundary(boundBoundary) { currentBoundary })
    }

    @Test
    fun coldStartShareRejectsFailedRestorationAndDoesNotBindToLaterRetry() = runTest {
        val bindingA = CacheBinding(
            canonicalEndpoint = "project-a",
            serverInstanceId = "project-a",
            accountId = "account-a",
            capabilityVersion = 1,
            boundaryEpoch = 1L,
            mode = CacheMode.FIREBASE,
        )
        val boundaryA = bindingA.asAccountBoundary()
        val firstAttempt = CompletableDeferred<AccountBoundary?>()
        var currentBoundary: AccountBoundary? = null

        val capturedDeferred = captureAndroidShareOriginatingBoundary(
            foregroundBoundary = currentBoundary,
            captureOrAwaitInitialRestore = { firstAttempt },
        )

        // First restoration attempt fails -> completes attempt with null.
        firstAttempt.complete(null)

        // User retries restoration later and succeeds into Account A.
        currentBoundary = boundaryA

        // Original share must NOT bind to the later retry.
        assertNull(capturedDeferred.await())
        assertNull(resolvePublishableAndroidShareBoundary(capturedDeferred.await()) { currentBoundary })
    }

    @Test
    fun widgetDraftPreservesEditedFieldsWithoutOverwritingExternallyChangedFilter() {
        val boundary = CacheBinding(
            canonicalEndpoint = "project-a",
            serverInstanceId = "project-a",
            accountId = "account-a",
            capabilityVersion = 1,
            boundaryEpoch = 1L,
            mode = CacheMode.FIREBASE,
        ).asAccountBoundary()
        val categories = listOf(Category(id = "cat-work", name = "Work"))
        val initialStored = WidgetPreferences(
            widgetId = 42,
            theme = WidgetTheme.DARK,
            filterType = WidgetFilterType.ALL,
        )

        // User edits only theme and pauses immediately.
        val draft = TaskWidgetDraft(widgetId = 42, boundary = boundary).copy(theme = WidgetTheme.LIGHT)

        // While paused, WidgetFilterPickerActivity saves a new filter to storage.
        val externallyUpdatedStorage = initialStored.copy(
            filterType = WidgetFilterType.CATEGORY,
            filterCategoryId = "cat-work",
        )

        val mergedOnResume = draft.applyTo(externallyUpdatedStorage, categories)
        assertEquals(WidgetTheme.LIGHT, mergedOnResume.theme)
        assertEquals(WidgetFilterType.CATEGORY, mergedOnResume.filterType)
        assertEquals("cat-work", mergedOnResume.filterCategoryId)

        // ViewModel-backed draft survives recreation, supports synchronous Save capture, and clears on boundary change.
        val draftVm = TaskWidgetDraftViewModel()
        draftVm.update(42, boundary) { copy(theme = WidgetTheme.LIGHT) }
        val capturedAtSave = assertNotNull(draftVm.currentFor(42, boundary))
        val mergedAtSave = capturedAtSave.applyTo(externallyUpdatedStorage, categories)
        assertEquals(WidgetTheme.LIGHT, mergedAtSave.theme)
        assertEquals(WidgetFilterType.CATEGORY, mergedAtSave.filterType)
        assertEquals("cat-work", mergedAtSave.filterCategoryId)

        val otherBoundary = boundary.copy(accountId = "account-b", boundaryEpoch = 2L)
        draftVm.clearUnlessMatches(42, otherBoundary)
        assertNull(draftVm.currentFor(42, boundary))
        assertNull(draftVm.currentFor(42, otherBoundary))

        // Theme-only Save preserves an unedited missing-category filter in storage while display falls back to ALL.
        val storedWithMissingCategory = initialStored.copy(
            filterType = WidgetFilterType.CATEGORY,
            filterCategoryId = "deleted-or-unloaded-cat",
        )
        val themeOnlyDraft = TaskWidgetDraft(widgetId = 42, boundary = boundary).copy(theme = WidgetTheme.LIGHT)
        val persistedPrefs = themeOnlyDraft.applyTo(storedWithMissingCategory, categories)
        assertEquals(WidgetTheme.LIGHT, persistedPrefs.theme)
        assertEquals(WidgetFilterType.CATEGORY, persistedPrefs.filterType)
        assertEquals("deleted-or-unloaded-cat", persistedPrefs.filterCategoryId)
        val displayedPrefs = themeOnlyDraft.displayPreferences(storedWithMissingCategory, categories)
        assertEquals(WidgetFilterType.ALL, displayedPrefs.filterType)
        assertNull(displayedPrefs.filterCategoryId)
    }

    @Test
    fun widgetLaunchOriginDistinguishesSystemConfigureFromBoundGearIntent() {
        assertEquals(
            WidgetLaunchOrigin.SystemConfigure,
            resolveWidgetSettingsLaunchOrigin(
                action = android.appwidget.AppWidgetManager.ACTION_APPWIDGET_CONFIGURE,
                accountId = null,
                boundaryEpoch = 0L,
            ),
        )

        val boundOrigin = resolveWidgetSettingsLaunchOrigin(
            action = null,
            accountId = "account-a",
            boundaryEpoch = 3L,
        )
        assertTrue(boundOrigin is WidgetLaunchOrigin.Bound)
        assertEquals("account-a", boundOrigin.origin.accountId)
        assertEquals(3L, boundOrigin.origin.boundaryEpoch)

        assertEquals(
            WidgetLaunchOrigin.Invalid,
            resolveWidgetSettingsLaunchOrigin(action = null, accountId = null, boundaryEpoch = 0L),
        )
    }

    @Test
    fun failedWidgetPreferenceCommitRollsBackInMemoryCache() {
        val backing = mutableMapOf<String, Any?>(
            "filterType" to WidgetFilterType.ALL.name,
            "theme" to WidgetTheme.DARK.name,
        )
        val fakePrefs = object : android.content.SharedPreferences {
            override fun getAll(): MutableMap<String, *> = backing.toMutableMap()
            override fun getString(key: String?, defValue: String?): String? = backing[key] as? String ?: defValue
            override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
            override fun getInt(key: String?, defValue: Int): Int = backing[key] as? Int ?: defValue
            override fun getLong(key: String?, defValue: Long): Long = backing[key] as? Long ?: defValue
            override fun getFloat(key: String?, defValue: Float): Float = backing[key] as? Float ?: defValue
            override fun getBoolean(key: String?, defValue: Boolean): Boolean = backing[key] as? Boolean ?: defValue
            override fun contains(key: String?): Boolean = key in backing
            override fun registerOnSharedPreferenceChangeListener(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
            override fun unregisterOnSharedPreferenceChangeListener(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
            override fun edit(): android.content.SharedPreferences.Editor {
                var clear = false
                val pending = mutableMapOf<String, Any?>()
                return object : android.content.SharedPreferences.Editor {
                    override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
                    override fun putStringSet(key: String?, values: MutableSet<String>?) = this
                    override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
                    override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
                    override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
                    override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
                    override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
                    override fun clear() = apply { clear = true }
                    override fun commit(): Boolean {
                        apply()
                        return false
                    }
                    override fun apply() {
                        if (clear) backing.clear()
                        for ((k, v) in pending) {
                            if (v == null) backing.remove(k) else backing[k] = v
                        }
                    }
                }
            }
        }
        // Exercise the production WidgetPreferences.save() path with a failing commit().
        val fakeContext = object : android.content.ContextWrapper(null) {
            override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences = fakePrefs
        }
        val saved = WidgetPreferences.save(
            fakeContext,
            WidgetPreferences(
                widgetId = 42,
                theme = WidgetTheme.LIGHT,
                filterType = WidgetFilterType.TODAY,
            ),
        )
        assertEquals(false, saved)
        // Production save() rolled back the dirty in-memory cache immediately.
        assertEquals(WidgetFilterType.ALL.name, fakePrefs.getString("filterType", null))
        assertEquals(WidgetTheme.DARK.name, fakePrefs.getString("theme", null))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun widgetDraftViewModelConvertsPersistFailedToRejectedAfterBoundaryRetirementWhilePreservingSaved() = runTest {
        val mainDispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(mainDispatcher)
        try {
            val boundary = AccountBoundary(
                accountId = "account-a",
                boundaryEpoch = 1L,
                mode = CacheMode.FIREBASE,
                canonicalEndpoint = "https://firestore.googleapis.com",
                serverInstanceId = "project-a",
                capabilityVersion = 1,
            )

            // 1) PERSIST_FAILED after boundary retirement must clear draft and emit REJECTED.
            val taskVm = TaskWidgetDraftViewModel()
            taskVm.update(42, boundary) { copy(theme = WidgetTheme.LIGHT) }
            val failGate = CompletableDeferred<WidgetSettingsSaveOutcome>()
            taskVm.startSave { failGate.await() }
            assertTrue(taskVm.isSaving)
            taskVm.markBoundaryRetired()
            failGate.complete(WidgetSettingsSaveOutcome.PERSIST_FAILED)
            val deadlineFail = System.nanoTime() + 2_000_000_000L
            while (taskVm.saveOutcome == null && System.nanoTime() < deadlineFail) {
                Thread.sleep(5)
            }
            assertNull(taskVm.draft)
            assertEquals(WidgetSettingsSaveOutcome.REJECTED, taskVm.consumeOutcome())
            assertEquals(false, taskVm.isSaving)

            // 2) SAVED after boundary retirement must preserve durable SAVED delivery.
            val calendarVm = CalendarWidgetDraftViewModel()
            calendarVm.update(43, boundary) { copy(theme = WidgetTheme.LIGHT) }
            val saveGate = CompletableDeferred<WidgetSettingsSaveOutcome>()
            calendarVm.startSave { saveGate.await() }
            calendarVm.markBoundaryRetired()
            saveGate.complete(WidgetSettingsSaveOutcome.SAVED)
            val deadlineSave = System.nanoTime() + 2_000_000_000L
            while (calendarVm.saveOutcome == null && System.nanoTime() < deadlineSave) {
                Thread.sleep(5)
            }
            assertNull(calendarVm.draft)
            assertEquals(WidgetSettingsSaveOutcome.SAVED, calendarVm.consumeOutcome())
            assertEquals(false, calendarVm.isSaving)

            // 3) WidgetFilterPickerViewModel also converts PERSIST_FAILED -> REJECTED after retirement.
            val pickerVm = WidgetFilterPickerViewModel()
            val pickerGate = CompletableDeferred<WidgetSettingsSaveOutcome>()
            pickerVm.startSave { pickerGate.await() }
            pickerVm.markBoundaryRetired()
            pickerGate.complete(WidgetSettingsSaveOutcome.PERSIST_FAILED)
            val deadlinePicker = System.nanoTime() + 2_000_000_000L
            while (pickerVm.saveOutcome == null && System.nanoTime() < deadlinePicker) {
                Thread.sleep(5)
            }
            assertEquals(WidgetSettingsSaveOutcome.REJECTED, pickerVm.consumeOutcome())
            assertEquals(false, pickerVm.isSaving)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun pendingNotificationEventSurvivesSavedStateHandleRecreationAndClearsOnlyMatchingDelivery() {
        val handle = SavedStateHandle()
        val firstModel = AndroidShareIntakeViewModel(handle)
        val identity = ReminderIdentity("task-rotate", 500L, ReminderKind.DATE, 0)
        val firstEvent = assertNotNull(createEvent(identity = identity, role = NotificationScheduler.ROLE_TAP))
        firstModel.updatePendingNotificationEvent(firstEvent)

        // Simulate Activity recreation restoring from the same SavedStateHandle.
        val recreatedModel = AndroidShareIntakeViewModel(handle)
        assertEquals(firstEvent, recreatedModel.pendingNotificationEvent)

        // A stale delivery sequence cannot clear the pending event.
        recreatedModel.consumePendingNotificationEvent(firstEvent.copy(deliverySequence = firstEvent.deliverySequence + 99L))
        assertEquals(firstEvent, recreatedModel.pendingNotificationEvent)

        // Exact matching delivery clears it from both memory and SavedStateHandle.
        recreatedModel.consumePendingNotificationEvent(firstEvent)
        assertNull(recreatedModel.pendingNotificationEvent)
        assertNull(AndroidShareIntakeViewModel(handle).pendingNotificationEvent)
    }

    private fun createEvent(
        identity: ReminderIdentity,
        role: String = NotificationScheduler.ROLE_TAP,
        uri: AndroidReminderTapUri? = tapUri(identity, role),
        eventId: String = identity.eventId,
        occurrenceUtcMillis: Long = identity.occurrenceUtcMillis,
        accountId: String = "account-a",
        boundaryEpoch: Long = 7L,
    ) = createAndroidNotificationDeepLinkEvent(
        uri = uri,
        eventId = eventId,
        occurrenceDeadlineUtcMillis = occurrenceUtcMillis,
        notificationAtUtcMillis = occurrenceUtcMillis + 1L,
        semanticKey = identity.semanticKey,
        accountId = accountId,
        boundaryEpoch = boundaryEpoch,
    )

    private fun tapUri(identity: ReminderIdentity, role: String) = AndroidReminderTapUri(
        scheme = "opentasks",
        authority = "reminder",
        encodedPath = "/$role",
        encodedFragment = null,
        queryParameterNames = setOf("key"),
        keyValues = listOf(identity.semanticKey),
    )
}
