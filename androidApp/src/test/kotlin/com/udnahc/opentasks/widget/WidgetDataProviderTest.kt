package com.udnahc.opentasks.widget

import com.udnahc.opentasks.data.extensions.MILLIS_PER_HOUR
import com.udnahc.opentasks.data.extensions.MILLIS_PER_DAY
import com.udnahc.opentasks.data.extensions.localMillisToUtcMillis
import com.udnahc.opentasks.data.extensions.startOfDayLocalMillis
import com.udnahc.opentasks.data.model.Countdown
import com.udnahc.opentasks.data.model.RecurrenceType
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

class WidgetDataProviderTest {

    @Test
    fun saturdayNoonBeforeWeekIsExcludedFromSunday() {
        val sunday = startOfDayLocalMillis(2026, 2, 1)
        val saturdayCountdown = Countdown(
            id = "saturday",
            title = "Saturday",
            targetDate = localMillisToUtcMillis(sunday - 12 * MILLIS_PER_HOUR),
        )
        val sundayCountdown = saturdayCountdown.copy(
            id = "sunday",
            title = "Sunday",
            targetDate = localMillisToUtcMillis(sunday),
        )

        val buckets = WidgetDataProvider().bucketWeekItems(
            tasks = emptyList(),
            countdowns = listOf(saturdayCountdown, sundayCountdown),
            weekStartLocalMillis = sunday,
            endLocalMillis = sunday + 7 * MILLIS_PER_DAY,
            today = LocalDate(2026, 2, 1),
            maxPerDay = WidgetDataProvider.MAX_TASKS_PER_WEEK_DAY,
        )

        assertEquals(listOf("Sunday"), buckets[0].orEmpty().map { it.title })
    }

    @Test
    fun recurringCountdownUsesEffectiveOccurrenceBeforeWidgetBucketing() {
        val storedUtcTarget = localMillisToUtcMillis(startOfDayLocalMillis(2025, 1, 15))
        val countdown = Countdown(
            id = "annual",
            title = "Annual",
            targetDate = storedUtcTarget,
            recurrenceType = RecurrenceType.YEARLY,
        )

        val effective = effectiveCountdownTargetLocalMillis(countdown, LocalDate(2026, 2, 1))

        assertEquals(startOfDayLocalMillis(2027, 1, 15), effective)
    }
}
