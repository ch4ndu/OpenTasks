package com.udnahc.opentasks.ui.util

import com.udnahc.opentasks.data.extensions.computeLocalMillis
import com.udnahc.opentasks.domain.time.LocalizedDateTimeFormatter
import java.util.Locale
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class LocalizedDateFormatterTest {
    @Test
    fun cachedDateAndTimeTemplatesFollowLocaleChangesOnTheSameInstance() {
        val original = Locale.getDefault()
        val display = Locale.getDefault(Locale.Category.DISPLAY)
        val format = Locale.getDefault(Locale.Category.FORMAT)
        val instant = computeLocalMillis(2026, 5, 4, 15, 30)
        fun LocalizedDateTimeFormatter.labels() = listOf(
            formatShortDate(instant), formatDateWithYear(instant), formatDateLabel(instant),
            formatTime(instant), formatMonthYear(instant), formatShortWeekday(instant),
        )
        try {
            Locale.setDefault(Locale.US)
            val formatter = LocalizedDateTimeFormatter()
            val english = formatter.labels()
            assertEquals(english, formatter.labels())
            Locale.setDefault(Locale.GERMANY)
            assertEquals(Locale.GERMANY.toLanguageTag(), formatter.formattingContextKey)
            val german = formatter.labels()
            assertNotEquals(english, german)
            assertEquals(LocalizedDateTimeFormatter().labels(), german)
            Locale.setDefault(Locale.US)
            assertEquals(english, formatter.labels())
        } finally {
            Locale.setDefault(original)
            Locale.setDefault(Locale.Category.DISPLAY, display)
            Locale.setDefault(Locale.Category.FORMAT, format)
        }
    }

    @Test
    fun formatsDateAndWeekdayForExplicitLocales() {
        val date = LocalDate(2026, 5, 4)

        assertEquals("Monday, May 4, 2026", formatLocalizedDateWithWeekday(date, "en-US"))
        assertEquals("Montag, 4. Mai 2026", formatLocalizedDateWithWeekday(date, "de-DE"))
    }
}
