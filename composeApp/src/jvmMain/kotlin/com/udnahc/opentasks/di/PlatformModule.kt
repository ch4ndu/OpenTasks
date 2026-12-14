package com.udnahc.opentasks.di

import androidx.room.RoomDatabase
import io.ktor.client.engine.HttpClientEngineFactory
import com.udnahc.opentasks.data.database.AppDatabase
import com.udnahc.opentasks.data.database.getDatabaseBuilder
import com.udnahc.opentasks.data.auth.AuthTokenStore
import com.udnahc.opentasks.data.auth.JvmAuthTokenStore
import com.udnahc.opentasks.data.attachment.AttachmentFileStorage
import com.udnahc.opentasks.data.attachment.AttachmentFileLeaseRecorder
import com.udnahc.opentasks.data.attachment.PlatformAttachmentFileStorage
import com.udnahc.opentasks.data.calendar.CalendarProvider
import com.udnahc.opentasks.data.calendar.JvmCalendarProvider
import com.udnahc.opentasks.data.notification.NotificationPermissionChecker
import com.udnahc.opentasks.data.notification.NotificationScheduler
import com.udnahc.opentasks.domain.time.DateTimeTextFormatter
import com.udnahc.opentasks.domain.time.LocalizedDateTimeFormatter
import io.ktor.client.engine.config
import io.ktor.client.engine.okhttp.OkHttp
import org.koin.dsl.module

actual val platformModule = module {
    single<RoomDatabase.Builder<AppDatabase>> {
        getDatabaseBuilder()
    }
    single<CalendarProvider> { JvmCalendarProvider() }
    single<DateTimeTextFormatter> { LocalizedDateTimeFormatter() }
    single { NotificationScheduler() }
    single { NotificationPermissionChecker() }
    single<AttachmentFileStorage> {
        PlatformAttachmentFileStorage(leaseRecorder = get<AttachmentFileLeaseRecorder>())
    }
    single<AuthTokenStore> { JvmAuthTokenStore() }
}

internal actual fun syncEngine(): HttpClientEngineFactory<*> = OkHttp.config {
    config {
        followRedirects(false)
        followSslRedirects(false)
        retryOnConnectionFailure(false)
    }
}
