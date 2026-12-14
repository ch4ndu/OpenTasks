package com.udnahc.opentasks.ui.screens.calendar

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.domain.usecase.task.CalendarDayProjection
import com.udnahc.opentasks.domain.usecase.task.EMPTY_CALENDAR_DAY_PROJECTION
import com.udnahc.opentasks.domain.usecase.task.calendarTaskPrefix
import com.udnahc.opentasks.ui.theme.isReimagined
import androidx.compose.material3.CircularProgressIndicator
import com.udnahc.opentasks.ui.theme.OpenTasksTheme
import com.udnahc.opentasks.ui.theme.PrimaryBlue
import com.udnahc.opentasks.viewmodel.CalendarPagerAnchor
import com.udnahc.opentasks.ui.theme.priorityColor
import opentasks.composeapp.generated.resources.Res
import opentasks.composeapp.generated.resources.calendar_overflow
import opentasks.composeapp.generated.resources.inbox
import opentasks.composeapp.generated.resources.today
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

// ═══════════════════════════════════════════════════════════════════════════
//  MONTH VIEW
// ═══════════════════════════════════════════════════════════════════════════

@Composable
internal fun MonthViewContent(
    selectedDayProjection: CalendarDayProjection,
    todayYear: Int,
    todayMonth: Int,
    todayDay: Int,
    selectedDay: CalendarDay?,
    collapseProgress: Animatable<Float, *>,
    pagerState: PagerState,
    centreIndex: Int,
    calendarDaysByDay: Map<Long, CalendarDayProjection>,
    categoryNames: Map<String, String>,
    topBarHeight: Dp,
    navBarHeight: Dp,
    onDayClick: (CalendarDay) -> Unit,
    onTaskClick: (Task) -> Unit,
    onToggleComplete: (Task) -> Unit,
) {
    if (isReimagined) {
        ReimaginedMonthContent(selectedDayProjection, todayYear, todayMonth, todayDay, selectedDay, pagerState, centreIndex,
            calendarDaysByDay, categoryNames, topBarHeight, navBarHeight, onDayClick, onTaskClick, onToggleComplete)
        return
    }
    // We need to know available height so we can interpolate grid height
    // from "fill all space" → "single collapsed week row"
    BoxWithConstraints(
        modifier = Modifier.fillMaxSize(),
    ) {
        val dimens = OpenTasksTheme.dimens
        val totalHeight = maxHeight
        val dayHeadersHeight = dimens.calendarDayHeaderHeight
        val collapsedWeekHeight = dimens.calendarCollapsedWeekHeight
        val stackedEventsHeight = dimens.calendarStackedEventsHeight
        val gridAvailable =
            totalHeight - topBarHeight - dayHeadersHeight - navBarHeight - dimens.fabAreaBottom

        Column(modifier = Modifier.fillMaxSize()) {
            Spacer(Modifier.height(topBarHeight))
            DayNameHeaders()

            CollapsibleMonthPager(
                collapseProgress = collapseProgress,
                pagerState = pagerState,
                centreIndex = centreIndex,
                todayYear = todayYear,
                todayMonth = todayMonth,
                todayDay = todayDay,
                selectedDay = selectedDay,
                gridAvailable = gridAvailable,
                collapsedWeekHeight = collapsedWeekHeight,
                calendarDaysByDay = calendarDaysByDay,
                onDayClick = onDayClick,
            )

            StackedMonthEvents(
                collapseProgress = collapseProgress,
                pagerState = pagerState,
                centreIndex = centreIndex,
                todayYear = todayYear,
                todayMonth = todayMonth,
                selectedDay = selectedDay,
                stackedEventsHeight = stackedEventsHeight,
                calendarDaysByDay = calendarDaysByDay,
                onDayClick = onDayClick,
            )

            MonthSelectedTaskList(
                collapseProgress = collapseProgress,
                selectedDayProjection = selectedDayProjection,
                selectedDay = selectedDay,
                todayYear = todayYear,
                todayMonth = todayMonth,
                todayDay = todayDay,
                categoryNames = categoryNames,
                navBarHeight = navBarHeight,
                onTaskClick = onTaskClick,
                onToggleComplete = onToggleComplete,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

private fun Modifier.collapseHeight(
    from: Dp,
    to: Dp,
    progress: Animatable<Float, *>,
) = layout { measurable, constraints ->
    val height = constraints.constrainHeight((from + (to - from) * progress.value).roundToPx())
    val child = measurable.measure(constraints.copy(minHeight = height, maxHeight = height))
    layout(child.width, child.height) { child.placeRelative(0, 0) }
}

@Composable
private fun CollapsibleMonthPager(
    collapseProgress: Animatable<Float, *>,
    pagerState: PagerState,
    centreIndex: Int,
    todayYear: Int,
    todayMonth: Int,
    todayDay: Int,
    selectedDay: CalendarDay?,
    gridAvailable: Dp,
    collapsedWeekHeight: Dp,
    calendarDaysByDay: Map<Long, CalendarDayProjection>,
    onDayClick: (CalendarDay) -> Unit,
) {
    val expanded by remember(collapseProgress) { derivedStateOf { collapseProgress.value == 0f } }

    HorizontalPager(
        state = pagerState,
        modifier = Modifier
            .fillMaxWidth()
            .collapseHeight(gridAvailable, collapsedWeekHeight, collapseProgress),
        userScrollEnabled = expanded,
    ) { page ->
        val offset = page - centreIndex
        var y = todayYear
        var m = todayMonth + offset
        while (m > 12) {
            m -= 12; y++
        }
        while (m < 1) {
            m += 12; y--
        }

        val weeks = remember(y, m) { buildMonthWeeks(y, m) }
        val isCurrentPage = page == pagerState.currentPage
        val pageSelectedDay = if (isCurrentPage) selectedDay else null

        AnimatedMonthGrid(
            weeks = weeks,
            todayYear = todayYear,
            todayMonth = todayMonth,
            todayDay = todayDay,
            selectedDay = pageSelectedDay,
            collapseProgress = collapseProgress,
            calendarDaysByDay = calendarDaysByDay,
            onDayClick = onDayClick,
        )
    }
}

@Composable
private fun StackedMonthEvents(
    collapseProgress: Animatable<Float, *>,
    pagerState: PagerState,
    centreIndex: Int,
    todayYear: Int,
    todayMonth: Int,
    selectedDay: CalendarDay?,
    stackedEventsHeight: Dp,
    calendarDaysByDay: Map<Long, CalendarDayProjection>,
    onDayClick: (CalendarDay) -> Unit,
) {
    val visible by remember(collapseProgress) { derivedStateOf { collapseProgress.value > 0f } }
    if (!visible || selectedDay == null) return

    val dimens = OpenTasksTheme.dimens
    val currentPageOffset = pagerState.currentPage - centreIndex
    var pageYear = todayYear
    var pageMonth = todayMonth + currentPageOffset
    while (pageMonth > 12) {
        pageMonth -= 12; pageYear++
    }
    while (pageMonth < 1) {
        pageMonth += 12; pageYear--
    }
    val currentWeeks = remember(pageYear, pageMonth) { buildMonthWeeks(pageYear, pageMonth) }
    val selectedWeek = currentWeeks.firstOrNull { week -> week.any { it == selectedDay } }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .collapseHeight(0.dp, stackedEventsHeight, collapseProgress)
            .graphicsLayer {
                alpha = collapseProgress.value
                clip = true
            },
    ) {
        if (selectedWeek != null) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = dimens.paddingSmall),
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                selectedWeek.forEach { day ->
                    val dayProjection = calendarDaysByDay[day.dayKey]
                    val isSelected = day == selectedDay

                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .then(
                                if (isSelected) {
                                    Modifier.background(
                                        (if (isReimagined) MaterialTheme.colorScheme.primary else PrimaryBlue).copy(alpha = 0.25f),
                                        RoundedCornerShape(
                                            topStart = 0.dp,
                                            topEnd = 0.dp,
                                            bottomStart = dimens.cornerLarge,
                                            bottomEnd = dimens.cornerLarge,
                                        ),
                                    )
                                } else Modifier
                            )
                            .clickable(enabled = day.isCurrentMonth) { onDayClick(day) }
                            .padding(horizontal = 1.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        val monthPreview = dayProjection?.monthPreview
                            ?: EMPTY_CALENDAR_DAY_PROJECTION.monthPreview
                        monthPreview.rows.forEach { row ->
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(dimens.calendarMonthGridEventHeight)
                                    .padding(vertical = 1.dp)
                                    .clip(RoundedCornerShape(dimens.cornerTiny))
                                    .background(priorityColor(row.task.priority).copy(alpha = 0.2f))
                                    .padding(horizontal = 2.dp),
                                contentAlignment = Alignment.CenterStart,
                            ) {
                                Text(
                                    text = row.task.title,
                                    style = OpenTasksTheme.typography.calendarEventTitle,
                                    color = priorityColor(row.task.priority),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        if (monthPreview.overflowCount > 0) {
                            Text(
                                text = stringResource(Res.string.calendar_overflow, monthPreview.overflowCount),
                                style = OpenTasksTheme.typography.calendarEventOverflow,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }

    HorizontalDivider(
        color = MaterialTheme.colorScheme.surfaceVariant,
        thickness = dimens.dividerThin,
        modifier = Modifier.graphicsLayer { alpha = collapseProgress.value },
    )
}

@Composable
private fun MonthSelectedTaskList(
    collapseProgress: Animatable<Float, *>,
    selectedDayProjection: CalendarDayProjection,
    selectedDay: CalendarDay?,
    todayYear: Int,
    todayMonth: Int,
    todayDay: Int,
    categoryNames: Map<String, String>,
    navBarHeight: Dp,
    onTaskClick: (Task) -> Unit,
    onToggleComplete: (Task) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isVisible by remember(collapseProgress) { derivedStateOf { collapseProgress.value > 0f } }
    if (isVisible && selectedDay != null) {
        val dimens = OpenTasksTheme.dimens
        val defaultCategoryName = stringResource(Res.string.inbox)

        LazyColumn(
            modifier = modifier
                .fillMaxSize()
                .graphicsLayer { alpha = collapseProgress.value },
            contentPadding = PaddingValues(
                bottom = navBarHeight + dimens.fabAreaBottom + dimens.paddingXLarge
            ),
        ) {
            item(key = "date_header") {
                Text(
                    text = if (selectedDayProjection.isToday) stringResource(Res.string.today).uppercase()
                    else selectedDayProjection.monthDateText,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(
                        horizontal = dimens.paddingXLarge,
                        vertical = dimens.paddingLarge
                    ),
                )
            }

            items(selectedDayProjection.rows, key = { it.task.id }) { row ->
                CalendarTaskRow(
                    row = row,
                    categoryName = categoryNames[row.task.categoryId] ?: defaultCategoryName,
                    onToggleComplete = { onToggleComplete(row.task) },
                    onClick = { onTaskClick(row.task) },
                )
                HorizontalDivider(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    thickness = dimens.dividerThin,
                )
            }

            if (selectedDayProjection.rows.isEmpty()) {
                item(key = "empty") {
                    EmptyDayPlaceholder()
                }
            }
        }
    } else {
        Spacer(modifier)
    }
}

// DayHeaders extracted to CalendarComposables.kt as DayNameHeaders()

// ── Animated month grid ─────────────────────────────────────────────────────

@Composable
private fun AnimatedMonthGrid(
    weeks: List<List<CalendarDay>>,
    todayYear: Int,
    todayMonth: Int,
    todayDay: Int,
    selectedDay: CalendarDay?,
    collapseProgress: Animatable<Float, *>,
    calendarDaysByDay: Map<Long, CalendarDayProjection>,
    onDayClick: (CalendarDay) -> Unit,
) {
    val selectedWeekIndex = if (selectedDay != null) {
        weeks.indexOfFirst { week -> week.any { it == selectedDay } }
    } else -1

    val collapsedHeight = OpenTasksTheme.dimens.calendarCollapsedWeekHeight
    Layout(
        modifier = Modifier.fillMaxSize(),
        content = {
            weeks.forEachIndexed { index, week ->
                val selectedWeek = index == selectedWeekIndex
                Box(Modifier.graphicsLayer {
                    alpha = if (selectedWeekIndex < 0 || selectedWeek) 1f else 1f - collapseProgress.value
                }) {
                    WeekRowContent(
                        week = week,
                        calendarDaysByDay = calendarDaysByDay,
                        todayYear = todayYear,
                        todayMonth = todayMonth,
                        todayDay = todayDay,
                        selectedDay = selectedDay,
                        collapseProgress = collapseProgress,
                        isSelectedWeek = selectedWeek,
                        onDayClick = onDayClick,
                    )
                }
            }
        },
    ) { rows, constraints ->
        val progress = if (selectedWeekIndex < 0) 0f else collapseProgress.value
        val rowHeight = constraints.maxHeight.toFloat() / rows.size
        val otherHeight = rowHeight * (1f - progress)
        val selectedHeight = otherHeight + collapsedHeight.toPx() * progress
        val placeables = rows.mapIndexed { index, row ->
            val height = if (index == selectedWeekIndex) selectedHeight else otherHeight
            if (height <= 0.5f) null else {
                val pixels = height.roundToInt().coerceAtMost(constraints.maxHeight)
                row.measure(constraints.copy(minHeight = pixels, maxHeight = pixels))
            }
        }
        layout(constraints.maxWidth, constraints.maxHeight) {
            var y = 0f
            placeables.forEachIndexed { index, row ->
                row?.placeRelative(0, y.roundToInt())
                y += if (index == selectedWeekIndex) selectedHeight else otherHeight
            }
        }
    }
}

@Composable
private fun WeekRowContent(
    week: List<CalendarDay>,
    calendarDaysByDay: Map<Long, CalendarDayProjection>,
    todayYear: Int,
    todayMonth: Int,
    todayDay: Int,
    selectedDay: CalendarDay?,
    collapseProgress: Animatable<Float, *>,
    isSelectedWeek: Boolean,
    onDayClick: (CalendarDay) -> Unit,
) {
    val hasSelection by remember(collapseProgress) { derivedStateOf { collapseProgress.value > 0f } }
    val showEvents by remember(collapseProgress, isSelectedWeek) {
        derivedStateOf { !isSelectedWeek || 1f - collapseProgress.value > 0.01f }
    }
    val dimens = OpenTasksTheme.dimens
    Row(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = dimens.paddingSmall),
        horizontalArrangement = Arrangement.SpaceEvenly,
    ) {
        week.forEach { day ->
            val dayProjection = calendarDaysByDay[day.dayKey]
            val isToday = day.year == todayYear && day.month == todayMonth && day.day == todayDay
            val isSelected = day == selectedDay

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .then(
                        if (isSelected) {
                            val color = if (isReimagined) MaterialTheme.colorScheme.primary else PrimaryBlue
                            Modifier.drawWithCache {
                                val shape = RoundedCornerShape(
                                    topStart = dimens.cornerLarge,
                                    topEnd = dimens.cornerLarge,
                                ).createOutline(size, layoutDirection, this)
                                onDrawBehind {
                                    drawOutline(shape, color, alpha = 0.25f * collapseProgress.value)
                                }
                            }
                        } else Modifier
                    )
                    .clickable(enabled = day.isCurrentMonth) { onDayClick(day) }
                    .padding(horizontal = 1.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Spacer(Modifier.height(dimens.spacerTiny))

                // Day number
                val textColor = when {
                    isSelected -> if (isReimagined) MaterialTheme.colorScheme.onPrimary else Color.White
                    isToday -> (if (isReimagined) MaterialTheme.colorScheme.primary else PrimaryBlue)
                    day.isCurrentMonth -> MaterialTheme.colorScheme.onBackground
                    else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                }

                Box(
                    modifier = Modifier
                        .size(dimens.calendarWeekDayCircle)
                        .then(
                            when {
                                isSelected && hasSelection -> Modifier.background(
                                    (if (isReimagined) MaterialTheme.colorScheme.primary else PrimaryBlue), CircleShape
                                )

                                isToday -> Modifier.background(
                                    MaterialTheme.colorScheme.surfaceVariant,
                                    CircleShape
                                )

                                else -> Modifier
                            }
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = day.day.toString(),
                        style = OpenTasksTheme.typography.calendarDayNumber,
                        fontWeight = if (isToday || isSelected) FontWeight.Bold else FontWeight.Normal,
                        color = textColor,
                    )
                }

                Spacer(Modifier.height(dimens.spacerTiny))

                // Event bars — shown in expanded state, fade out when collapsing
                if (showEvents && dayProjection?.rows?.isNotEmpty() == true) {
                    BoxWithConstraints(
                        modifier = Modifier.fillMaxWidth().weight(1f).graphicsLayer {
                            alpha = if (isSelectedWeek) 1f - collapseProgress.value else 1f
                        },
                    ) {
                        val eventBarHeight = dimens.calendarEventBarHeight
                        val overflowHeight = dimens.calendarEventOverflowHeight
                        val availableHeight = maxHeight
                        val maxVisible =
                            ((availableHeight - overflowHeight) / eventBarHeight).toInt()
                                .coerceAtLeast(1)
                        val prefix = remember(dayProjection.rows, maxVisible) {
                            calendarTaskPrefix(dayProjection.rows, maxVisible)
                        }

                        Column {
                            prefix.rows.forEach { row ->
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(eventBarHeight)
                                        .padding(vertical = 1.dp)
                                        .clip(RoundedCornerShape(dimens.cornerTiny))
                                        .background(priorityColor(row.task.priority).copy(alpha = 0.2f))
                                        .padding(horizontal = 2.dp),
                                    contentAlignment = Alignment.CenterStart,
                                ) {
                                    Text(
                                        text = row.task.title,
                                        style = OpenTasksTheme.typography.calendarEventTitle,
                                        color = priorityColor(row.task.priority),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            if (prefix.overflowCount > 0) {
                                Text(
                                    text = stringResource(Res.string.calendar_overflow, prefix.overflowCount),
                                    style = OpenTasksTheme.typography.calendarEventOverflow,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier
                                        .padding(start = dimens.paddingTiny),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}


@Composable
private fun ReimaginedMonthContent(
    selectedProjection: CalendarDayProjection, todayYear: Int, todayMonth: Int, todayDay: Int,
    selectedDay: CalendarDay?, pager: PagerState, centre: Int, byDay: Map<Long, CalendarDayProjection>,
    categoryNames: Map<String, String>, topBarHeight: Dp, navBarHeight: Dp,
    onDayClick: (CalendarDay) -> Unit, onTaskClick: (Task) -> Unit, onComplete: (Task) -> Unit,
) {
    val d = OpenTasksTheme.dimens
    BoxWithConstraints(Modifier.fillMaxSize().padding(top = topBarHeight, bottom = navBarHeight + d.fabAreaBottom)) {
        val wide = maxWidth >= d.taskOverviewMaxWidth
        val availableHeight = maxHeight
        val grid: @Composable (Modifier) -> Unit = { modifier ->
            Column(modifier) {
                DayNameHeaders()
                HorizontalPager(pager, modifier = Modifier.fillMaxWidth().weight(1f)) { page ->
                    val date = remember(todayYear, todayMonth, page, centre) {
                        CalendarPagerAnchor(todayYear, todayMonth, todayDay).monthAt(page)
                    }
                    val weeks = remember(date) { buildMonthWeeks(date.year, date.month) }
                    BoxWithConstraints(Modifier.fillMaxSize()) {
                        val cellHeight = maxHeight / weeks.size
                        val contentHeight = (cellHeight - 2.dp - d.paddingTiny * 2).coerceAtLeast(0.dp)
                        val eventLimit = ((contentHeight - d.calendarDaySize - d.calendarEventOverflowHeight) / d.calendarMonthGridEventHeight).toInt().coerceAtLeast(0)
                        Column(Modifier.fillMaxSize()) {
                            weeks.forEach { week ->
                                Row(Modifier.fillMaxWidth().height(cellHeight)) {
                                    week.forEach { day ->
                                        ReimaginedMonthCell(day, byDay[day.dayKey], selectedDay == day,
                                            day.year == todayYear && day.month == todayMonth && day.day == todayDay,
                                            wide, eventLimit, onDayClick, onTaskClick, Modifier.weight(1f).fillMaxHeight())
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        val agenda: @Composable (Modifier) -> Unit = { modifier ->
            if (selectedDay != null && selectedProjection.dayKey == selectedDay.dayKey) {
                val defaultList = stringResource(Res.string.inbox)
                LazyColumn(modifier, contentPadding = PaddingValues(d.paddingMedium)) {
                    item(key = "date") { Text(selectedProjection.formattedDate, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(d.paddingLarge)) }
                    items(selectedProjection.rows, key = { it.task.id }) { row ->
                        CalendarTaskRow(row, categoryNames[row.task.categoryId] ?: defaultList, { onComplete(row.task) }, { onTaskClick(row.task) })
                        HorizontalDivider()
                    }
                    if (selectedProjection.rows.isEmpty()) item(key = "empty") { EmptyDayPlaceholder() }
                }
            } else {
                Box(modifier, contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            }
        }
        if (wide) {
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(d.spacerXLarge)) {
                grid(Modifier.weight(1.5f).fillMaxHeight())
                agenda(Modifier.weight(1f).fillMaxHeight())
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                grid(Modifier.fillMaxWidth().height(minOf(availableHeight * 0.65f, d.minimumInteractiveTargetSize * 6 + d.calendarDayHeaderHeight)))
                HorizontalDivider()
                agenda(Modifier.fillMaxWidth().weight(1f))
            }
        }
    }
}

@Composable
private fun ReimaginedMonthCell(
    day: CalendarDay, projection: CalendarDayProjection?, selected: Boolean, today: Boolean,
    wide: Boolean, eventLimit: Int, onDayClick: (CalendarDay) -> Unit, onTaskClick: (Task) -> Unit, modifier: Modifier,
) {
    val d = OpenTasksTheme.dimens
    Box(modifier.padding(1.dp).clip(RoundedCornerShape(d.cornerLarge))
        .background(if (selected) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.surface)
        .clickable(enabled = day.isCurrentMonth) { onDayClick(day) }) {
        Column(Modifier.fillMaxSize().padding(d.paddingTiny), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(d.calendarDaySize).background(if (today) MaterialTheme.colorScheme.primary else Color.Transparent, CircleShape), contentAlignment = Alignment.Center) {
                Text(day.day.toString(), style = MaterialTheme.typography.labelLarge,
                    color = when { today -> MaterialTheme.colorScheme.onPrimary; !day.isCurrentMonth -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f); else -> MaterialTheme.colorScheme.onSurface })
            }
            if (day.isCurrentMonth && projection != null) {
                if (wide) {
                    val prefix = remember(projection.rows, eventLimit) { calendarTaskPrefix(projection.rows, eventLimit) }
                    prefix.rows.forEach { row ->
                        Text(row.task.title, modifier = Modifier.fillMaxWidth().height(d.calendarMonthGridEventHeight)
                            .background(priorityColor(row.task.priority).copy(alpha = 0.15f), RoundedCornerShape(d.cornerTiny))
                            .clickable { onTaskClick(row.task) }.padding(horizontal = d.paddingTiny),
                            style = OpenTasksTheme.typography.calendarEventTitle, color = priorityColor(row.task.priority), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (prefix.overflowCount > 0) Text(stringResource(Res.string.calendar_overflow, prefix.overflowCount), style = OpenTasksTheme.typography.calendarEventOverflow)
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(d.spacerTiny)) {
                        projection.monthPreview.rows.forEach { row -> Box(Modifier.size(d.calendarDotSize).background(priorityColor(row.task.priority), CircleShape)) }
                    }
                }
            }
        }
    }
}
