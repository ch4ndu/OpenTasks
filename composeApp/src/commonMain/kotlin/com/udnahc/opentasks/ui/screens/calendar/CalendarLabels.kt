package com.udnahc.opentasks.ui.screens.calendar

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.udnahc.opentasks.data.extensions.extractDay
import com.udnahc.opentasks.data.extensions.extractMonth
import com.udnahc.opentasks.data.extensions.extractYear
import com.udnahc.opentasks.ui.screens.monthName
import com.udnahc.opentasks.ui.screens.monthNameShort
import com.udnahc.opentasks.ui.screens.weekdayNameShort
import opentasks.composeapp.generated.resources.Res
import opentasks.composeapp.generated.resources.calendar_period_day
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun calendarMonthName(month: Int): String = monthName(month)

@Composable
internal fun calendarMonthNameShort(month: Int): String = monthNameShort(month)

@Composable
internal fun calendarWeekdayShort(dayIndex: Int): String = weekdayNameShort(dayIndex)

@Composable
internal fun calendarWeekdayNarrow(dayIndex: Int): String =
    calendarWeekdayShort(dayIndex).take(1)

@Composable
internal fun calendarPeriodDay(millis: Long): String {
    val (year, month, day) = remember(millis) {
        Triple(extractYear(millis), extractMonth(millis), extractDay(millis))
    }
    return stringResource(
        Res.string.calendar_period_day,
        calendarMonthNameShort(month),
        day,
        year,
    )
}
