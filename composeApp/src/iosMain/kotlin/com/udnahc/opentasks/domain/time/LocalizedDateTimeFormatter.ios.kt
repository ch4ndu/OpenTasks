package com.udnahc.opentasks.domain.time

import com.udnahc.opentasks.data.extensions.MILLIS_PER_HOUR
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSDate
import platform.Foundation.NSDateFormatter
import platform.Foundation.NSCalendar
import platform.Foundation.NSLocale
import platform.Foundation.NSLock
import platform.Foundation.NSTimeZone
import platform.Foundation.currentLocale
import platform.Foundation.dateWithTimeIntervalSince1970
import platform.Foundation.localeIdentifier
import platform.Foundation.timeZoneForSecondsFromGMT

@OptIn(ExperimentalForeignApi::class)
actual class LocalizedDateTimeFormatter actual constructor() : DateTimeTextFormatter {
    private val lock = NSLock()
    private var cachedContext: String? = null
    private val formatters = mutableMapOf<String, NSDateFormatter>()

    override val formattingContextKey: String
        get() = contextKey(NSLocale.currentLocale, NSCalendar.currentCalendar)

    private fun contextKey(locale: NSLocale, calendar: NSCalendar): String {
        // The system hour preference can change without changing the locale identifier.
        val hourCycle = NSDateFormatter.dateFormatFromTemplate("j", 0uL, locale).orEmpty()
        return "${locale.localeIdentifier}|${calendar.calendarIdentifier}|$hourCycle"
    }

    override fun formatShortDate(localMillis: Long): String =
        format(localMillis, "MMMd")

    override fun formatDateWithYear(localMillis: Long): String =
        format(localMillis, "yMMMd")

    override fun formatDateLabel(localMillis: Long): String =
        format(localMillis, "EEEMMMd")

    override fun formatTime(localMillis: Long): String =
        format(localMillis, "jm")

    override fun formatHour(hour: Int): String =
        format((((hour % 24) + 24) % 24) * MILLIS_PER_HOUR, "j")

    override fun formatMonthYear(localMillis: Long): String =
        format(localMillis, "MMMMy")

    override fun formatShortWeekday(localMillis: Long): String =
        format(localMillis, "EEE")

    override fun formatWeekRange(startLocalMillis: Long, endLocalMillis: Long): String =
        "${formatShortDate(startLocalMillis)} – ${formatShortDate(endLocalMillis)}"

    private fun format(localMillis: Long, template: String): String {
        val locale = NSLocale.currentLocale
        val calendar = NSCalendar.currentCalendar
        val key = contextKey(locale, calendar)
        lock.lock()
        try {
            if (cachedContext != key) {
                formatters.clear()
                cachedContext = key
            }
            val formatter = formatters.getOrPut(template) {
                NSDateFormatter().apply {
                    this.locale = locale
                    this.calendar = calendar
                    timeZone = NSTimeZone.timeZoneForSecondsFromGMT(0)
                    setLocalizedDateFormatFromTemplate(template)
                }
            }
            return formatter.stringFromDate(NSDate.dateWithTimeIntervalSince1970(localMillis / 1000.0))
        } finally {
            lock.unlock()
        }
    }
}
