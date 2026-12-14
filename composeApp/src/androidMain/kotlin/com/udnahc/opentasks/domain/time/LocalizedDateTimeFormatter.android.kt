package com.udnahc.opentasks.domain.time

import com.udnahc.opentasks.data.extensions.MILLIS_PER_HOUR
import android.content.Context
import android.text.format.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

actual class LocalizedDateTimeFormatter actual constructor() : DateTimeTextFormatter {
    private var context: Context? = null
    private var cachedLocale: Locale? = null
    private val formatters = mutableMapOf<String, SimpleDateFormat>()

    constructor(context: Context) : this() {
        this.context = context.applicationContext
    }

    private val locale: Locale
        get() = Locale.getDefault()

    private val uses24HourTime: Boolean
        get() = context?.let(DateFormat::is24HourFormat)
            ?: !DateFormat.getBestDateTimePattern(locale, "j").contains('a')

    override val formattingContextKey: String
        get() = "${locale.toLanguageTag()}|24-hour=$uses24HourTime"

    override fun formatShortDate(localMillis: Long): String =
        format(localMillis, "MMMd")

    override fun formatDateWithYear(localMillis: Long): String =
        format(localMillis, "yMMMd")

    override fun formatDateLabel(localMillis: Long): String =
        format(localMillis, "EEEMMMd")

    override fun formatTime(localMillis: Long): String =
        format(localMillis, if (uses24HourTime) "Hm" else "hma")

    override fun formatHour(hour: Int): String =
        format(
            localMillis = (((hour % 24) + 24) % 24) * MILLIS_PER_HOUR,
            skeleton = if (uses24HourTime) "H" else "ha",
        )

    override fun formatMonthYear(localMillis: Long): String =
        format(localMillis, "MMMMy")

    override fun formatShortWeekday(localMillis: Long): String =
        format(localMillis, "EEE")

    override fun formatWeekRange(startLocalMillis: Long, endLocalMillis: Long): String =
        "${formatShortDate(startLocalMillis)} – ${formatShortDate(endLocalMillis)}"

    // Hour-cycle changes select a different skeleton. SimpleDateFormat also mutates during format().
    private fun format(localMillis: Long, skeleton: String): String = synchronized(formatters) {
        val current = locale
        if (cachedLocale != current) {
            formatters.clear()
            cachedLocale = current
        }
        val formatter = formatters.getOrPut(skeleton) {
            val pattern = DateFormat.getBestDateTimePattern(current, skeleton)
            SimpleDateFormat(pattern, current).apply { timeZone = UTC }
        }
        formatter.format(Date(localMillis))
    }

    private companion object {
        val UTC: TimeZone = TimeZone.getTimeZone("UTC")
    }
}
