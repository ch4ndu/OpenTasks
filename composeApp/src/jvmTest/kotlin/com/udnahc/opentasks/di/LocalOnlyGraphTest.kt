package com.udnahc.opentasks.di

import androidx.room.Room
import androidx.room.RoomDatabase
import com.udnahc.opentasks.data.attachment.AttachmentFileStorage
import com.udnahc.opentasks.data.auth.AccountRepository
import com.udnahc.opentasks.data.auth.AccountSessionState
import com.udnahc.opentasks.data.auth.AuthTokenStore
import com.udnahc.opentasks.data.database.AppDatabase
import com.udnahc.opentasks.data.repository.ConflictRepository
import com.udnahc.opentasks.data.repository.TaskRepository
import com.udnahc.opentasks.domain.action.settings.TriggerSyncAction
import com.udnahc.opentasks.testutil.FakeAttachmentFileStorage
import kotlinx.coroutines.test.runTest
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class LocalOnlyGraphTest {
    @Test
    fun freshCacheCanStartAndRestoreWithNoCredentials() = runTest {
        val app = koinApplication {
            modules(platformModule, sharedModule, module {
                single<RoomDatabase.Builder<AppDatabase>> { Room.inMemoryDatabaseBuilder<AppDatabase>() }
                single<AttachmentFileStorage> { FakeAttachmentFileStorage() }
                single<AuthTokenStore> { NoCredentials }
            })
        }
        val database = app.koin.get<AppDatabase>()
        try {
            val accounts = app.koin.get<AccountRepository>()
            assertIs<AccountSessionState.SignedOut>(accounts.restoreSession())
            val local = assertIs<AccountSessionState.LocalOnly>(accounts.startLocalOnly())
            app.koin.get<TaskRepository>()
            app.koin.get<ConflictRepository>()
            app.koin.get<TriggerSyncAction>().triggerSync()
            assertEquals(local, accounts.restoreSession())
        } finally {
            app.close()
            database.close()
        }
    }

    private object NoCredentials : AuthTokenStore {
        override suspend fun readActiveToken(): String? = null
        override suspend fun readPendingToken(): String? = null
        override suspend fun clearActiveToken() = Unit
        override suspend fun clearPendingToken() = Unit
        override suspend fun clearAllTokens() = Unit
        override suspend fun writeActiveToken(token: String) = error("Unexpected sign-in")
        override suspend fun writePendingToken(token: String) = error("Unexpected sign-in")
        override suspend fun promotePendingToken() = error("Unexpected sign-in")
    }
}
