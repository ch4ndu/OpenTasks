package com.udnahc.opentasks.data.auth

import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.udnahc.opentasks.data.database.AppDatabase
import com.udnahc.opentasks.data.database.MIGRATION_17_18
import com.udnahc.opentasks.data.database.MIGRATION_18_19
import com.udnahc.opentasks.data.model.RecordSyncState
import com.udnahc.opentasks.data.model.SyncCheckpoint
import com.udnahc.opentasks.data.model.SyncOwner
import com.udnahc.opentasks.data.settings.RoomAccountStateStore
import com.udnahc.opentasks.data.sync.ServerSeedExecutor
import com.udnahc.opentasks.data.sync.SyncService
import com.udnahc.opentasks.data.sync.testAdapters
import com.udnahc.opentasks.testutil.FakeAttachmentFileStorage
import java.io.File
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AccountUpgradeTest {
    @Test
    fun version17LocalOnlySurvivesAndUnprovenCachesRequireExplicitReset() = runTest {
        for (variant in listOf("local", "omitted-mode", "unbound")) {
            val file = File.createTempFile("opentasks-upgrade", ".db")
            try {
                createVersion17(file, variant)
                val storage = FakeAttachmentFileStorage().apply { addFile("pending.jpg") }
                val tokens = TestFirebaseTokenStore()
                if (variant == "omitted-mode") tokens.active = "previous-provider"
                val owner = SyncOwner("test-project", "owner", 8)
                val upgraded = open(file)
                try {
                    assertEquals("existing", upgraded.noteDao().getNoteById("note")?.title)
                    if (variant == "omitted-mode") {
                        upgraded.syncStateDao().putCheckpoint(SyncCheckpoint(owner, "tasks", "stamp"))
                        assertTrue(upgraded.syncStateDao().replaceRecord(null, RecordSyncState(owner, "notes", "note")))
                    }
                } finally {
                    upgraded.close()
                }
                val database = open(file)
                try {
                    val state = RoomAccountStateStore(database)
                    val gate = MutexAccountMutationGate()
                    val adapters = testAdapters()
                    val inspector = AccountCacheInspector(database)
                    val service = SyncService(adapters, gate, { null }, inspector::isPristineInboxOnly, { false })
                    val repository = AccountRepositoryImpl(
                        tokens, state, inspector, AccountCacheResetter(database, storage, service, state), gate,
                        service, ServerSeedExecutor(adapters), {},
                        BackendSessionFactory { _, _, _, _, _, _ -> error("Unexpected client") },
                        BackendSetup { error("Unexpected setup") },
                    )
                    val restored = repository.restoreSession()
                    assertFalse(storage.clearAllCalled)
                    assertTrue(storage.exists("pending.jpg"))
                    assertEquals("existing", database.noteDao().getNoteById("note")?.title)
                    if (variant == "local") {
                        assertEquals(7L, assertIs<AccountSessionState.LocalOnly>(restored).binding.boundaryEpoch)
                        continue
                    }
                    assertEquals(AccountSessionState.LegacyBlocked(1, 1), restored)
                    assertNull(AccountBoundaryGuard(state).activeBoundary())
                    assertEquals(AccountSessionState.SignedOut, repository.resetLegacyCache())
                    assertTrue(storage.clearAllCalled)
                    assertNull(tokens.active)
                    assertNull(database.syncStateDao().checkpoint(owner, "tasks"))
                    assertNull(database.syncStateDao().record(owner, "notes", "note"))
                    assertTrue(inspector.isPristineInboxOnly())
                    assertEquals("kept", database.appSettingsDao().getValue("preference"))
                    assertFalse(state.readLegacyCacheIdentity().present)
                } finally {
                    database.close()
                }
            } finally {
                file.delete()
            }
        }
    }

    private fun open(file: File) = Room.databaseBuilder<AppDatabase>(name = file.absolutePath)
        .setDriver(BundledSQLiteDriver()).setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
        .addMigrations(MIGRATION_17_18, MIGRATION_18_19).build()

    private fun createVersion17(file: File, variant: String) {
        val path = "schemas/com.udnahc.opentasks.data.database.AppDatabase/17.json"
        val schema = listOf(File(path), File("composeApp", path)).first { it.isFile }
        val database = Json.parseToJsonElement(schema.readText()).jsonObject.getValue("database").jsonObject
        val connection = BundledSQLiteDriver().open(file.absolutePath)
        try {
            for (entry in database.getValue("entities").jsonArray) {
                val entity = entry.jsonObject
                val name = entity.getValue("tableName").jsonPrimitive.content
                for (part in listOf(entry) + entity["indices"]?.jsonArray.orEmpty()) {
                    val sql = part.jsonObject.getValue("createSql").jsonPrimitive.content
                    connection.execSQL(sql.replace("\${TABLE_NAME}", name))
                }
            }
            connection.execSQL("PRAGMA user_version = 17")
            connection.execSQL("INSERT INTO app_settings VALUES ('preference','kept'), ('account_boundary_epoch_v1','7')")
            connection.execSQL("INSERT INTO notes (id,title,content,isSynced,isDeleted,createdAt,updatedAt) VALUES ('note','existing','',0,0,1,1)")
            connection.execSQL("INSERT INTO attachment_file_cleanup VALUES ('pending.jpg')")
            if (variant == "omitted-mode") {
                val marker = """{"sourceAccountId":"prior","destinationAccountId":"other","canonicalEndpoint":"https://legacy.example","serverInstanceId":"old","capabilityVersion":2,"boundaryEpoch":7,"phase":"PREPARED"}"""
                connection.execSQL("INSERT INTO app_settings VALUES ('account_transition_v1','$marker')")
            }
            if (variant != "unbound") {
                val raw = if (variant == "local") {
                    """{"mode":"LOCAL_ONLY","canonicalEndpoint":"","serverInstanceId":"","accountId":"$LOCAL_CACHE_OWNER_ID","capabilityVersion":0,"boundaryEpoch":7}"""
                } else {
                    """{"canonicalEndpoint":"https://legacy.example","serverInstanceId":"old","accountId":"prior","capabilityVersion":2,"boundaryEpoch":7}"""
                }
                connection.execSQL("INSERT INTO app_settings VALUES ('account_cache_binding_v1','$raw')")
            }
        } finally {
            connection.close()
        }
    }
}
