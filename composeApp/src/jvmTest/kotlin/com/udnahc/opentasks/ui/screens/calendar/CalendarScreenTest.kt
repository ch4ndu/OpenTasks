package com.udnahc.opentasks.ui.screens.calendar

import com.udnahc.opentasks.viewmodel.CalendarNavigationDate
import com.udnahc.opentasks.viewmodel.CalendarPagerAnchor
import com.udnahc.opentasks.viewmodel.DAY_PAGER_CENTRE
import com.udnahc.opentasks.viewmodel.WEEK_PAGER_CENTRE
import com.udnahc.opentasks.viewmodel.MONTH_PAGER_CENTRE
import com.udnahc.opentasks.viewmodel.YEAR_PAGER_CENTRE
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.unit.dp
import androidx.compose.ui.use
import com.udnahc.opentasks.data.model.UiExperience
import com.udnahc.opentasks.domain.usecase.task.CalendarDayProjection
import com.udnahc.opentasks.domain.usecase.task.CalendarTaskRowProjection
import com.udnahc.opentasks.testutil.testTask
import com.udnahc.opentasks.ui.theme.OpenTasksTheme
import kotlin.test.assertTrue
import com.udnahc.opentasks.WidgetCalendarDate
import com.udnahc.opentasks.WidgetNavigationAction
import com.udnahc.opentasks.WidgetNavigationEvent
import com.udnahc.opentasks.data.extensions.MILLIS_PER_DAY
import com.udnahc.opentasks.data.extensions.dayKey
import com.udnahc.opentasks.data.extensions.extractDay
import com.udnahc.opentasks.data.extensions.extractMonth
import com.udnahc.opentasks.data.extensions.extractYear
import com.udnahc.opentasks.data.extensions.startOfDayLocalMillis
import com.udnahc.opentasks.data.extensions.startOfWeekLocalMillis
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class CalendarScreenTest {
    @Test
    fun classicMonthMeasuresBothGridAndEventsAtIntermediateCollapse() {
        val selected = CalendarDay(year = 2026, month = 5, day = 4, isCurrentMonth = true)
        val row = CalendarTaskRowProjection(
            task = testTask(deadline = selected.localMillis), isAllDay = true, startMinutes = 0,
            timelineTimeText = null, cardDateText = "", cardTimeText = "",
        )
        val projection = CalendarDayProjection(rows = listOf(row), allDayRows = listOf(row))
        val progress = Animatable(0.5f)
        ImageComposeScene(width = 360, height = 580) {
            OpenTasksTheme(uiExperience = UiExperience.CLASSIC) {
                MonthViewContent(
                    selectedDayProjection = projection, todayYear = 2026, todayMonth = 5, todayDay = 4,
                    selectedDay = selected, collapseProgress = progress,
                    pagerState = rememberPagerState(initialPage = 1) { 3 }, centreIndex = 1,
                    calendarDaysByDay = mapOf(selected.dayKey to projection), categoryNames = emptyMap(),
                    topBarHeight = 40.dp, navBarHeight = 40.dp, onDayClick = {}, onTaskClick = {}, onToggleComplete = {},
                )
            }
        }.use { scene ->
            scene.render().close()
            assertTrue(scene.semanticsOwners.flatMap { it.rootSemanticsNode.descendants() }.any {
                it.config.contains(SemanticsProperties.VerticalScrollAxisRange) && it.boundsInRoot.height > 0f
            })
        }
    }

    @Test
    fun constrainedYearGridScrollsAndRemeasuresAfterPagingInBothExperiences() {
        for (experience in UiExperience.entries) {
            lateinit var pager: PagerState
            ImageComposeScene(width = 360, height = 260) {
                OpenTasksTheme(uiExperience = experience) {
                    pager = rememberPagerState(initialPage = 1) { 3 }
                    YearViewContent(
                        pagerState = pager, centreIndex = 1, todayYear = 2026, todayMonth = 5, todayDay = 4,
                        taskDayKeys = setOf(dayKey(startOfDayLocalMillis(2026, 5, 4))),
                        topBarHeight = 32.dp, navBarHeight = 32.dp, onMonthClick = { _, _ -> },
                    )
                }
            }.use { scene ->
                scene.render(0L).close()
                assertTrue(scene.semanticsOwners.flatMap { it.rootSemanticsNode.descendants() }.any {
                    it.config.contains(SemanticsProperties.VerticalScrollAxisRange) &&
                        it.config[SemanticsProperties.VerticalScrollAxisRange].maxValue() > 0f
                })
                pager.requestScrollToPage(2)
                scene.render(16_000_000L).close()
                assertEquals(2, pager.currentPage)
            }
        }
    }

    @Test
    fun dayTimelineAndHourLabelsRetainScrollAcrossAnEmptyPage() {
        val today = startOfDayLocalMillis(2026, 3, 16)
        val row = CalendarTaskRowProjection(
            task = testTask(deadline = today), isAllDay = false, startMinutes = 0,
            timelineTimeText = null, cardDateText = "", cardTimeText = "",
        )
        val days = mapOf(dayKey(today) to CalendarDayProjection(rows = listOf(row), timedRows = listOf(row)))
        val centre = 4
        for (experience in listOf(UiExperience.CLASSIC, UiExperience.REIMAGINED)) {
            lateinit var pager: PagerState
            ImageComposeScene(width = 400, height = 600) {
                OpenTasksTheme(uiExperience = experience) {
                    pager = rememberPagerState(initialPage = centre) { 9 }
                    DayViewContent(
                        todayMillis = today, todayYear = 2026, todayMonth = 3, todayDay = 16,
                        pagerState = pager, pagerCentre = centre, calendarDaysByDay = days,
                        topBarHeight = 0.dp, navBarHeight = 0.dp, onTaskClick = {}, onToggleComplete = {},
                        timelineHourLabels = List(24) { it.toString() },
                    )
                }
            }.use { scene ->
                var frameTime = 0L
                fun frame() {
                    frameTime += 16_000_000L
                    scene.render(frameTime).close()
                }
                fun scrollerAt(x: Float) = scene.semanticsOwners.flatMap { it.rootSemanticsNode.descendants() }.single {
                    it.config.contains(SemanticsProperties.VerticalScrollAxisRange) &&
                        it.boundsInRoot.contains(Offset(x, 300f))
                }
                fun positionAt(x: Float) = scrollerAt(x).config[SemanticsProperties.VerticalScrollAxisRange].value()
                frame()
                val timelineX = 250f
                val labelsX = 10f
                val scrollBy = scrollerAt(timelineX).config[SemanticsActions.ScrollBy].action
                assertTrue(scrollBy?.invoke(0f, 180f) == true)
                repeat(60) { frame() }
                val expected = positionAt(timelineX)
                assertTrue(expected > 0f)
                assertEquals(expected, positionAt(labelsX))

                pager.requestScrollToPage(centre + 1)
                frame()
                assertEquals(centre + 1, pager.currentPage)
                assertEquals(expected, positionAt(labelsX))
                if (experience == UiExperience.CLASSIC) assertEquals(expected, positionAt(timelineX))

                pager.requestScrollToPage(centre)
                frame()
                assertEquals(centre, pager.currentPage)
                assertEquals(expected, positionAt(timelineX))
                assertEquals(expected, positionAt(labelsX))
            }
        }
    }

    private fun SemanticsNode.descendants(): List<SemanticsNode> = listOf(this) + children.flatMap { it.descendants() }

    @Test
    fun navigationParserRejectsMalformedAndImpossibleDatesWithoutClampingRange() {
        val min = LocalDate(2028, 2, 1)
        val max = LocalDate(2028, 3, 31)
        listOf("2028-2-01", "2028-02-1", " 2028-02-01", "2028-02-01 ", "2028/02/01",
            "2027-02-29", "2028-02-30", "2028-13-01", "2028-00-01", "2028-03-00").forEach { text ->
            assertEquals(CalendarNavigationDateResult.Invalid, parseCalendarNavigationDate(text, min, max), text)
        }
        listOf("2028-01-31", "2028-04-01").forEach { text ->
            assertEquals(CalendarNavigationDateResult.OutOfRange, parseCalendarNavigationDate(text, min, max), text)
        }
        listOf(min, LocalDate(2028, 2, 29), max).forEach { date ->
            assertEquals(CalendarNavigationDateResult.Valid(date), parseCalendarNavigationDate(date.toString(), min, max))
        }
    }

    @Test
    fun pagerAnchorTracksOrdinaryMonthAndYearRollover() {
        val beforeOrdinaryMidnight = CalendarPagerAnchor(2026, 9, 4)
        val ordinaryDay = CalendarPagerAnchor(2026, 9, 5)
        val beforeMonthRollover = CalendarPagerAnchor(2026, 9, 30)
        val monthRollover = CalendarPagerAnchor(2026, 10, 1)
        val beforeYearRollover = CalendarPagerAnchor(2026, 12, 31)
        val yearRollover = CalendarPagerAnchor(2027, 1, 1)

        assertEquals(
            beforeOrdinaryMidnight.dayAt(DAY_PAGER_CENTRE) + MILLIS_PER_DAY,
            ordinaryDay.dayAt(DAY_PAGER_CENTRE),
        )
        assertEquals(startOfDayLocalMillis(2026, 9, 5), ordinaryDay.dayAt(DAY_PAGER_CENTRE))
        assertEquals(CalendarNavigationDate(2026, 9), beforeMonthRollover.monthAt(MONTH_PAGER_CENTRE))
        assertEquals(CalendarNavigationDate(2026, 10), monthRollover.monthAt(MONTH_PAGER_CENTRE))
        assertEquals(2026, beforeYearRollover.yearAt(YEAR_PAGER_CENTRE))
        assertEquals(2027, yearRollover.yearAt(YEAR_PAGER_CENTRE))
        assertEquals(startOfDayLocalMillis(2027, 1, 1), yearRollover.dayAt(DAY_PAGER_CENTRE))
    }

    @Test
    fun nonCenterWeekAndDayPagesRebaseFromTheCurrentAnchor() {
        val beforeSundayRollover = CalendarPagerAnchor(2026, 9, 5)
        val afterSundayRollover = CalendarPagerAnchor(2026, 9, 6)
        val nonCenterWeekPage = WEEK_PAGER_CENTRE + 2
        val nonCenterDayPage = DAY_PAGER_CENTRE - 3

        assertEquals(
            beforeSundayRollover.dayAt(nonCenterDayPage) + MILLIS_PER_DAY,
            afterSundayRollover.dayAt(nonCenterDayPage),
        )
        assertEquals(
            beforeSundayRollover.weekStartAt(nonCenterWeekPage) + 7 * MILLIS_PER_DAY,
            afterSundayRollover.weekStartAt(nonCenterWeekPage),
        )
        assertEquals(
            afterSundayRollover.weekStartAt(nonCenterWeekPage),
            afterSundayRollover.weekSelectionAt(nonCenterWeekPage),
        )
        assertEquals(afterSundayRollover.todayMillis, afterSundayRollover.weekSelectionAt(WEEK_PAGER_CENTRE))
    }

    @Test
    fun yearReturnAndWidgetMonthPagesUseTheSameCurrentAnchor() {
        val anchor = CalendarPagerAnchor(2026, 12, 31)
        val activeViewDate = CalendarNavigationDate(2029, 4)
        val yearPage = anchor.yearPageFor(activeViewDate.year)
        val monthPage = assertNotNull(anchor.monthPageFor(activeViewDate.year, activeViewDate.month))

        assertEquals(activeViewDate.year, anchor.yearAt(yearPage))
        assertEquals(activeViewDate, anchor.monthAt(monthPage))

        val widgetDate = WidgetCalendarDate(year = 2028, month = 2, day = 29)
        val widgetPage = assertNotNull(anchor.monthPageFor(widgetDate.year, widgetDate.month))
        assertEquals(
            CalendarNavigationDate(widgetDate.year, widgetDate.month),
            anchor.monthAt(widgetPage),
        )
        val selectedWidgetDay = widgetCalendarDay(widgetDate)
        assertEquals(widgetDate.year, extractYear(selectedWidgetDay.localMillis))
        assertEquals(widgetDate.month, extractMonth(selectedWidgetDay.localMillis))
        assertEquals(widgetDate.day, extractDay(selectedWidgetDay.localMillis))
    }

    @Test
    fun monthPagerIncludesTheOldestJanuaryAndNewestDecemberFromYearView() {
        val oldestJanuary = monthPagerPageFor(
            todayYear = 2026,
            todayMonth = 5,
            targetYear = 2016,
            targetMonth = 1,
        )
        val newestDecember = monthPagerPageFor(
            todayYear = 2026,
            todayMonth = 5,
            targetYear = 2035,
            targetMonth = 12,
        )

        assertNotNull(oldestJanuary)
        assertNotNull(newestDecember)
        assertEquals(MONTH_PAGER_CENTRE - 124, oldestJanuary)
        assertEquals(MONTH_PAGER_CENTRE + 115, newestDecember)
    }

    @Test
    fun yearEntryUsesTheDateOfTheActiveView() {
        val dates = mapOf(
            CalendarViewType.LIST to CalendarNavigationDate(2021, 1),
            CalendarViewType.YEAR to CalendarNavigationDate(2022, 2),
            CalendarViewType.MONTH to CalendarNavigationDate(2023, 3),
            CalendarViewType.WEEK to CalendarNavigationDate(2024, 4),
            CalendarViewType.THREE_DAY to CalendarNavigationDate(2025, 5),
            CalendarViewType.DAY to CalendarNavigationDate(2026, 6),
        )

        CalendarViewType.entries.forEach { view ->
            assertEquals(
                dates.getValue(view),
                calendarYearEntryDate(
                    currentView = view,
                    listDate = dates.getValue(CalendarViewType.LIST),
                    yearDate = dates.getValue(CalendarViewType.YEAR),
                    monthDate = dates.getValue(CalendarViewType.MONTH),
                    weekDate = dates.getValue(CalendarViewType.WEEK),
                    threeDayDate = dates.getValue(CalendarViewType.THREE_DAY),
                    dayDate = dates.getValue(CalendarViewType.DAY),
                ),
            )
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun widgetRetryWaitsForSuccessfulSaveAndConfirmedMonthPageAndDate() = runTest {
        val event = WidgetNavigationEvent(
            1L, WidgetNavigationAction.VIEW_CALENDAR, calendarDate = WidgetCalendarDate(2028, 2, 29),
        )
        val date = LocalDate(2028, 2, 29)
        val page = MONTH_PAGER_CENTRE + 1
        val status = MutableStateFlow(CalendarWidgetStatus(event.id, false, null, null))
        val shown = mutableListOf<Pair<Int, LocalDate>>()
        val consumed = mutableListOf<Long>()
        var failures = 0
        fun deliver(save: CompletableDeferred<Boolean>) = launch {
            deliverCalendarWidget(
                event, CalendarPagerAnchor(2028, 1, 1), status,
                saveMonth = { save },
                showDate = { target, day -> shown.add(target to day) },
                onSaveFailure = { failures++ },
                consume = { id ->
                    consumed.add(id)
                    status.value = status.value.copy(eventId = null)
                },
            )
        }

        val save = CompletableDeferred<Boolean>()
        val first = deliver(save)
        runCurrent()
        assertTrue(consumed.isEmpty())
        assertTrue(shown.isEmpty())
        save.complete(false)
        runCurrent()
        assertTrue(first.isCompleted)
        assertEquals(1, failures)
        assertEquals(event.id, status.value.eventId)
        assertTrue(shown.isEmpty())

        val retry = deliver(CompletableDeferred(true))
        runCurrent()
        assertTrue(shown.isEmpty())
        status.value = status.value.copy(monthReady = true)
        runCurrent()
        assertEquals(listOf(page to date), shown)
        status.value = status.value.copy(settledPage = page - 1, selectedDate = date)
        runCurrent()
        assertTrue(consumed.isEmpty())
        status.value = status.value.copy(settledPage = page, selectedDate = LocalDate(2028, 2, 28))
        runCurrent()
        assertTrue(consumed.isEmpty())
        status.value = status.value.copy(monthReady = false, selectedDate = date)
        runCurrent()
        assertTrue(consumed.isEmpty())
        status.value = status.value.copy(monthReady = true)
        runCurrent()
        assertTrue(retry.isCompleted)
        assertEquals(listOf(event.id), consumed)
        assertEquals(1, failures)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun cancellingWidgetDeliveryPreservesTheWriteAndSupersessionPreventsAcknowledgement() = runTest {
        val event = WidgetNavigationEvent(
            1L, WidgetNavigationAction.VIEW_CALENDAR, calendarDate = WidgetCalendarDate(2028, 2, 29),
        )
        val status = MutableStateFlow(CalendarWidgetStatus(event.id, true, null, null))
        val save = CompletableDeferred<Boolean>()
        var writes = 0
        fun deliver() = launch {
            deliverCalendarWidget(
                event, CalendarPagerAnchor(2028, 1, 1), status,
                saveMonth = {
                    writes++
                    save
                },
                showDate = { _, _ -> error("Stale navigation") },
                onSaveFailure = { error("Stale failure") },
                consume = { error("Stale acknowledgement") },
            )
        }

        val cancelled = deliver()
        runCurrent()
        cancelled.cancelAndJoin()
        assertTrue(save.isActive)
        val superseded = deliver()
        runCurrent()
        assertEquals(2, writes)
        status.value = status.value.copy(eventId = 2L)
        save.complete(true)
        runCurrent()
        assertTrue(superseded.isCompleted)
    }

    @Test
    fun invalidAndOutOfRangeWidgetDatesConsumeOnlyTheCurrentEventWithoutSaving() = runTest {
        for (date in listOf(WidgetCalendarDate(2027, 2, 29), WidgetCalendarDate(2100, 1, 1))) {
            val event = WidgetNavigationEvent(1L, WidgetNavigationAction.VIEW_CALENDAR, calendarDate = date)
            val consumed = mutableListOf<Long>()
            for (currentId in listOf(2L, event.id)) {
                deliverCalendarWidget(
                    event, CalendarPagerAnchor(2028, 1, 1),
                    MutableStateFlow(CalendarWidgetStatus(currentId, false, null, null)),
                    saveMonth = { error("Invalid date must not change the preference") },
                    showDate = { _, _ -> error("Invalid date must not be shown") },
                    onSaveFailure = { error("Unexpected save failure") },
                    consume = { consumed.add(it) },
                )
                assertEquals(if (currentId == event.id) listOf(event.id) else emptyList(), consumed)
            }
        }
    }

    @Test
    fun widgetNavigationMapsTheExactDateToTheSelectedMonthDay() {
        assertEquals(
            CalendarDay(year = 2028, month = 2, day = 29, isCurrentMonth = true),
            widgetCalendarDay(WidgetCalendarDate(year = 2028, month = 2, day = 29)),
        )
    }

    @Test
    fun monthCellsCacheLeapDayMillisAndDayKeyWithoutChangingDataClassEquality() {
        val monthCells = buildMonthWeeks(2028, 2).flatten()
        val januaryBoundary = monthCells
            .single { !it.isCurrentMonth && it.year == 2028 && it.month == 1 && it.day == 31 }
        val leapDay = monthCells
            .single { it.year == 2028 && it.month == 2 && it.day == 29 }
        val copy = leapDay.copy()

        assertEquals(startOfDayLocalMillis(2028, 1, 31), januaryBoundary.localMillis)
        assertEquals(dayKey(januaryBoundary.localMillis), januaryBoundary.dayKey)
        assertEquals(startOfDayLocalMillis(2028, 2, 29), leapDay.localMillis)
        assertEquals(dayKey(leapDay.localMillis), leapDay.dayKey)
        assertEquals(leapDay, copy)
        assertEquals(leapDay.localMillis, copy.localMillis)
        assertEquals(leapDay.dayKey, copy.dayKey)
    }

    @Test
    fun weekStripProjectionCachesDaysAcrossYearBoundary() {
        val sunday = startOfWeekLocalMillis(startOfDayLocalMillis(2026, 12, 31))
        val days = buildWeekStripDays(sunday)

        assertEquals(listOf(27, 28, 29, 30, 31, 1, 2), days.map { it.dayNumber })
        assertEquals(startOfDayLocalMillis(2027, 1, 1), days[5].millis)
        assertEquals(days.map { dayKey(it.millis) }, days.map { it.dayKey })
        assertEquals(sunday + 6 * com.udnahc.opentasks.data.extensions.MILLIS_PER_DAY, days.last().millis)
    }
}
