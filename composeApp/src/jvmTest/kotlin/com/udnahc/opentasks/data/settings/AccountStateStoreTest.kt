package com.udnahc.opentasks.data.settings

import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.udnahc.opentasks.data.auth.AccountTransition
import com.udnahc.opentasks.data.auth.AccountTransitionPhase
import com.udnahc.opentasks.data.auth.AccountTransitionPurpose
import com.udnahc.opentasks.data.auth.BackendConfig
import com.udnahc.opentasks.data.auth.BackendSettings
import com.udnahc.opentasks.data.auth.CacheMode
import com.udnahc.opentasks.data.auth.LOCAL_CACHE_OWNER_ID
import com.udnahc.opentasks.data.auth.CacheBinding
import com.udnahc.opentasks.data.auth.SecureTokenStoreException
import com.udnahc.opentasks.data.database.AppDatabase
import com.udnahc.opentasks.data.model.AppSettings
import java.io.File
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.assertNull

class AccountStateStoreTest {
    private val legacyUrl = "pocketbase_url"
    private lateinit var databaseFile: File
    private lateinit var database: AppDatabase

    @BeforeTest
    fun createDatabase() {
        databaseFile = File.createTempFile("opentasks-account-state", ".db")
        database = Room.databaseBuilder<AppDatabase>(name = databaseFile.absolutePath)
            .setDriver(BundledSQLiteDriver())
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .build()
    }

    @AfterTest
    fun closeDatabase() {
        database.close()
        databaseFile.delete()
    }

    @Test
    fun firebaseBindingDoesNotPublishAnEditableEndpoint() = runTest {
        val store = RoomAccountStateStore(database)
        val binding = binding()

        store.writeCacheBinding(binding)

        assertEquals(binding, store.readCacheBinding())
        assertNull(database.appSettingsDao().getValue(legacyUrl))

        store.clearCacheBinding()

        assertNull(store.readCacheBinding())
        assertNull(database.appSettingsDao().getValue(legacyUrl))
    }

    @Test
    fun atomicBoundaryWritesRoundTripAndLogoutPreservesEpoch() = runTest {
        val store = RoomAccountStateStore(database)
        val binding = binding()
        val transition = transition(AccountTransitionPhase.NEEDS_ACTIVATION)

        store.persistBindingAndTransition(binding, transition)

        assertEquals(binding, store.readCacheBinding())
        assertEquals(transition, store.readTransition())
        assertNull(database.appSettingsDao().getValue(legacyUrl))

        val logoutTransition = transition(AccountTransitionPhase.FILES_PENDING).copy(
            destinationAccountId = "", boundaryEpoch = 6, sourceEpoch = 5, sourceAccountId = binding.accountId,
        )
        store.replaceCacheAndPersist(binding = null, transition = logoutTransition) { Unit }

        assertNull(store.readCacheBinding())
        assertEquals(logoutTransition, store.readTransition())
        assertEquals(6L, store.readLastBoundaryEpoch())
        assertNull(database.appSettingsDao().getValue(legacyUrl))
    }

    @Test
    fun pocketBaseSwitchPreservesSourceSettingsUntilPromotionAndRejectsUnknownMode() = runTest {
        val store = RoomAccountStateStore(database)
        val server = BackendConfig.PocketBase("https://tasks.example:8090", "installation")
        val source = server.binding("account-a", 4)
        val destination = server.binding("account-b", 5)
        val marker = transition(AccountTransitionPhase.PRE_RESET).copy(
            canonicalEndpoint = server.origin, serverInstanceId = server.instanceId, mode = server.mode,
        )
        val staged = BackendSettings(active = server, pending = server, rejectedBinding = destination, rejectedSequence = 42L)
        store.persistBindingAndTransition(source, marker, staged)
        assertEquals(marker, store.readTransition())
        assertEquals(staged, store.readBackendSettings())
        val files = marker.copy(phase = AccountTransitionPhase.FILES_PENDING)
        store.replaceCacheAndPersist(destination, files) { Unit }
        assertEquals(files, store.readTransition())
        assertEquals(staged, store.readBackendSettings())
        store.persistBindingAndTransition(destination, null, BackendSettings(active = server))
        assertEquals(destination, store.readCacheBinding())
        assertEquals(BackendSettings(active = server), store.readBackendSettings())
        assertNull(store.readTransition())
        store.writeTransition(marker.copy(mode = CacheMode.POCKETBASE))
        assertFailsWith<SecureTokenStoreException> { store.readTransition() }
    }

    @Test
    fun legacySerializedBindingAndTransitionDefaultToPocketBaseAccountChange() = runTest {
        database.appSettingsDao().setValue(
            AppSettings(
                RoomAccountStateStore.CACHE_BINDING_KEY,
                """{"canonicalEndpoint":"https://tasks.example.com:443","serverInstanceId":"server","accountId":"account-a","capabilityVersion":2,"boundaryEpoch":4}""",
            )
        )
        database.appSettingsDao().setValue(
            AppSettings(
                RoomAccountStateStore.ACCOUNT_TRANSITION_KEY,
                """{"sourceAccountId":"account-a","destinationAccountId":"account-b","canonicalEndpoint":"https://tasks.example.com:443","serverInstanceId":"server","capabilityVersion":2,"boundaryEpoch":5,"phase":"PREPARED"}""",
            )
        )

        val store = RoomAccountStateStore(database)

        assertEquals(CacheMode.POCKETBASE, store.readCacheBinding()?.mode)
        assertEquals(AccountTransitionPurpose.ACCOUNT_CHANGE, store.readTransition()?.purpose)
    }

    @Test
    fun localBindingAndLocalClearPhasesRoundTripWithoutWritingAFakeEndpoint() = runTest {
        val store = RoomAccountStateStore(database)
        database.appSettingsDao().setValue(AppSettings(legacyUrl, "https://stale.example.com"))
        val localBinding = CacheBinding(
            canonicalEndpoint = "",
            serverInstanceId = "",
            accountId = LOCAL_CACHE_OWNER_ID,
            capabilityVersion = 0,
            boundaryEpoch = 7L,
            mode = CacheMode.LOCAL_ONLY,
        )
        val filesPending = AccountTransition(
            sourceAccountId = LOCAL_CACHE_OWNER_ID,
            destinationAccountId = "",
            canonicalEndpoint = "",
            serverInstanceId = "",
            capabilityVersion = 0,
            boundaryEpoch = 8L,
            phase = AccountTransitionPhase.FILES_PENDING,
            purpose = AccountTransitionPurpose.LOCAL_CLEAR,
        )

        store.writeCacheBinding(localBinding)
        assertEquals(localBinding, store.readCacheBinding())
        store.persistBindingAndTransition(null, filesPending)

        assertNull(store.readCacheBinding())
        assertEquals(filesPending, store.readTransition())
        assertNull(database.appSettingsDao().getValue(legacyUrl))
    }

    @Test
    fun previousReplacementMarkersRemainRecognizableButInvalidPhasesFailClosed() = runTest {
        val store = RoomAccountStateStore(database)
        val replacement = AccountTransition(
            sourceAccountId = LOCAL_CACHE_OWNER_ID,
            destinationAccountId = "account-a",
            canonicalEndpoint = "https://tasks.example.com:443",
            serverInstanceId = "server",
            capabilityVersion = 2,
            boundaryEpoch = 8L,
            phase = AccountTransitionPhase.REMOTE_DELETE_PENDING,
            purpose = AccountTransitionPurpose.LOCAL_AUTHORITATIVE_REPLACEMENT,
        )

        listOf(
            AccountTransitionPhase.REMOTE_DELETE_PENDING,
            AccountTransitionPhase.EXACT_SEED_PENDING,
            AccountTransitionPhase.NEEDS_ACTIVATION,
        ).forEach { phase ->
            store.writeTransition(replacement.copy(phase = phase))
            assertEquals(phase, store.readTransition()?.phase)
        }

        store.writeTransition(replacement.copy(phase = AccountTransitionPhase.PREPARED))
        assertFailsWith<SecureTokenStoreException> { store.readTransition() }
    }

    @Test
    fun malformedBoundaryDoesNotExposeDecoderCause() = runTest {
        database.appSettingsDao().setValue(AppSettings(RoomAccountStateStore.CACHE_BINDING_KEY, "{invalid"))
        val error = assertFailsWith<SecureTokenStoreException> { RoomAccountStateStore(database).readCacheBinding() }
        assertEquals("Stored account boundary state is invalid", error.message)
        assertTrue(generateSequence(error.cause) { it.cause }.all {
            it is SecureTokenStoreException && it.message == "Stored account boundary state is invalid"
        })
    }

    @Test
    fun pendingImportPreservesTheLocalBindingAndExactDigestThroughReopen() = runTest {
        val source = CacheBinding("", "", LOCAL_CACHE_OWNER_ID, 0, 4L, CacheMode.LOCAL_ONLY)
        val marker = transition(AccountTransitionPhase.CLAIM_PENDING).copy(
            sourceAccountId = LOCAL_CACHE_OWNER_ID, purpose = AccountTransitionPurpose.LOCAL_UPLOAD,
            importId = "import-one", sourceDigest = "a".repeat(64),
        )
        val settings = BackendSettings(
            pending = BackendConfig.Firebase("test-project", "key", "test-project.appspot.com"),
            remembered = BackendConfig.PocketBase("https://tasks.example", "one"),
        )
        RoomAccountStateStore(database).persistBindingAndTransition(source, marker, settings)
        database.close()
        database = Room.databaseBuilder<AppDatabase>(name = databaseFile.absolutePath)
            .setDriver(BundledSQLiteDriver()).setJournalMode(RoomDatabase.JournalMode.TRUNCATE).build()
        val reopened = RoomAccountStateStore(database)
        assertEquals(source, reopened.readCacheBinding())
        assertEquals(marker, reopened.readTransition())
        assertEquals(settings, reopened.readBackendSettings())
        assertEquals(5L, reopened.readLastBoundaryEpoch())
        val seeding = marker.copy(phase = AccountTransitionPhase.EXACT_SEED_PENDING)
        val verified = settings.copy(verifiedImportId = seeding.importId)
        reopened.persistBindingAndTransition(source, seeding, verified)
        assertEquals(source, reopened.readCacheBinding())
        assertEquals(seeding, reopened.readTransition())
        assertEquals(verified, reopened.readBackendSettings())
        reopened.persistBindingAndTransition(binding(), null, BackendSettings(active = settings.pending))
        assertNull(reopened.readBackendSettings().verifiedImportId)
        reopened.writeTransition(marker.copy(sourceDigest = null))
        assertFailsWith<SecureTokenStoreException> { reopened.readTransition() }
    }

    private fun binding() = CacheBinding("test-project", "test-project", "account-b", 1, 5L, CacheMode.FIREBASE)

    private fun transition(phase: AccountTransitionPhase) = AccountTransition(
        sourceAccountId = "account-a",
        destinationAccountId = "account-b",
        canonicalEndpoint = "test-project",
        serverInstanceId = "test-project",
        capabilityVersion = 1,
        boundaryEpoch = 5L,
        phase = phase,
        purpose = AccountTransitionPurpose.FIREBASE_CHANGE,
        sourceEpoch = 4L,
    )
}
