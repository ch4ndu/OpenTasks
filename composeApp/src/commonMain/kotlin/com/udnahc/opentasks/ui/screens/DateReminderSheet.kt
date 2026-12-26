package com.udnahc.opentasks.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Tab
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import com.udnahc.opentasks.data.extensions.dayOfWeekIndex
import com.udnahc.opentasks.data.model.StoredTaskRange
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.RecurrenceType
import com.udnahc.opentasks.ui.theme.OpenTasksTheme
import com.udnahc.opentasks.ui.theme.PrimaryBlue
import com.udnahc.opentasks.ui.theme.minimumInteractiveTargetSize
import kotlinx.coroutines.launch
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plus
import opentasks.composeapp.generated.resources.Res
import opentasks.composeapp.generated.resources.all_day
import opentasks.composeapp.generated.resources.clear_reminder
import opentasks.composeapp.generated.resources.close
import opentasks.composeapp.generated.resources.confirm
import opentasks.composeapp.generated.resources.date
import opentasks.composeapp.generated.resources.duration
import opentasks.composeapp.generated.resources.duration_hours
import opentasks.composeapp.generated.resources.duration_hours_minutes
import opentasks.composeapp.generated.resources.duration_hours_plural
import opentasks.composeapp.generated.resources.duration_minutes
import opentasks.composeapp.generated.resources.ic_alarm
import opentasks.composeapp.generated.resources.ic_check
import opentasks.composeapp.generated.resources.ic_chevron_right
import opentasks.composeapp.generated.resources.ic_close
import opentasks.composeapp.generated.resources.ic_repeat
import opentasks.composeapp.generated.resources.ic_schedule
import opentasks.composeapp.generated.resources.none
import opentasks.composeapp.generated.resources.reminder
import opentasks.composeapp.generated.resources.repeat
import opentasks.composeapp.generated.resources.time
import opentasks.composeapp.generated.resources.task_date_range_invalid
import opentasks.composeapp.generated.resources.today
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DateReminderSheetShell(
    sheetState: androidx.compose.material3.SheetState,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        dragHandle = null,
        content = content,
    )
}

@Composable
private fun DateReminderSheetContent(
    selectedTab: Int,
    onSelectedTabChange: (Int) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    canConfirm: Boolean,
    dateContent: @Composable () -> Unit,
    durationContent: @Composable () -> Unit,
) {
    val dimens = OpenTasksTheme.dimens
    Column(modifier = Modifier.fillMaxWidth()) {
        // Header: X, Date/Duration tabs, checkmark
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = dimens.paddingMedium, vertical = dimens.paddingSmall),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onDismiss) {
                Icon(
                    painter = painterResource(Res.drawable.ic_close),
                    contentDescription = stringResource(Res.string.close),
                    tint = MaterialTheme.colorScheme.onBackground,
                )
            }

            val accent = MaterialTheme.colorScheme.primary
            SecondaryTabRow(
                selectedTabIndex = selectedTab,
                modifier = Modifier.weight(1f),
                containerColor = Color.Transparent,
                contentColor = accent,
                indicator = {
                    if (selectedTab in 0..1) {
                        TabRowDefaults.SecondaryIndicator(
                            modifier = Modifier.tabIndicatorOffset(selectedTab),
                            color = accent,
                        )
                    }
                },
                divider = {},
            ) {
                Tab(
                    selected = selectedTab == 0,
                    onClick = { onSelectedTabChange(0) },
                    text = {
                        Text(
                            stringResource(Res.string.date),
                            color = if (selectedTab == 0) accent else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                )
                Tab(
                    selected = selectedTab == 1,
                    onClick = { onSelectedTabChange(1) },
                    text = {
                        Text(
                            stringResource(Res.string.duration),
                            color = if (selectedTab == 1) accent else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                )
            }

            IconButton(onClick = onConfirm, enabled = canConfirm) {
                Icon(
                    painter = painterResource(Res.drawable.ic_check),
                    contentDescription = stringResource(Res.string.confirm),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        if (selectedTab == 0) dateContent() else durationContent()
        Spacer(Modifier.height(dimens.spacerXXLarge))
    }
}

internal data class DateReminderSelection(
    val date: TaskEditorDateState,
    val isAllDay: Boolean,
    val recurrence: RecurrenceType,
    val reminders: Set<ReminderOption>,
    val remindersEdited: Boolean = false,
)

@Composable
internal fun DateReminderEditor(
    currentDate: LocalDate,
    initialDate: TaskEditorDateState,
    storedRange: StoredTaskRange? = null,
    opening: Task? = null,
    zone: TimeZone = TimeZone.currentSystemDefault(),
    initialIsAllDay: Boolean,
    initialRecurrence: RecurrenceType,
    dateReminders: String,
    durationReminders: String,
    initialDuration: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (selection: DateReminderSelection, isDuration: Boolean) -> Unit,
) {
    var duration by remember { mutableStateOf(initialDuration) }
    var dateDraft by remember {
        mutableStateOf(DateReminderSelection(
            date = initialDate.copy(endDeadline = null, pendingEndHour = -1, pendingEndMinute = 0),
            isAllDay = !initialDuration && initialIsAllDay,
            recurrence = initialRecurrence,
            reminders = dateReminders.toReminderSet(),
        ))
    }
    var durationDraft by remember {
        val start = if (initialDuration && initialDate.deadline != null) initialDate else {
            initialDate.selectDate(currentDate.dayOfMonth, currentDate.monthNumber, currentDate.year)
                .selectStartTime(16, 0)
        }
        mutableStateOf(DateReminderSelection(
            date = if (start.endDeadline == null) start.selectEndTime(17, 0) else start,
            isAllDay = initialDuration && initialIsAllDay,
            recurrence = initialRecurrence,
            reminders = durationReminders.toReminderSet(),
        ))
    }
    val active = if (duration) durationDraft else dateDraft
    var showTimePicker by remember { mutableStateOf(false) }
    var showReminderDialog by remember { mutableStateOf(false) }
    var showRepeatDialog by remember { mutableStateOf(false) }
    var showDurationDate by remember { mutableStateOf(false) }

    val durationDate = durationDraft.date
    val confirmedDate = if (duration && active.isAllDay) active.date.selectStartTime(0, 0) else active.date
    val validRange = confirmedDate.isValidRange(storedRange, opening, zone)
    DateReminderSheetContent(
        selectedTab = if (duration) 1 else 0,
        onSelectedTabChange = { duration = it == 1 },
        onDismiss = onDismiss,
        canConfirm = confirmedDate.deadline != null && validRange,
        onConfirm = { onConfirm(active.copy(date = confirmedDate), duration) },
        dateContent = {
            DateTabContent(
                currentDate = currentDate,
                selectedDay = dateDraft.date.selectedDay,
                selectedMonth = dateDraft.date.selectedMonth,
                selectedYear = dateDraft.date.selectedYear,
                selectedHour = dateDraft.date.selectedHour,
                selectedMinute = dateDraft.date.selectedMinute,
                selectedReminders = dateDraft.reminders,
                selectedRecurrence = dateDraft.recurrence,
                onDaySelected = { day, month, year ->
                    dateDraft = dateDraft.copy(date = dateDraft.date.selectDate(day, month, year))
                },
                onShowTimePicker = { showTimePicker = true },
                onShowReminderDialog = { showReminderDialog = true },
                onShowRepeatDialog = { showRepeatDialog = true },
            )
        },
        durationContent = {
            DurationTabContent(
                currentDate = currentDate,
                selectedDay = durationDate.selectedDay,
                selectedMonth = durationDate.selectedMonth,
                selectedYear = durationDate.selectedYear,
                startHour = durationDate.selectedHour,
                startMinute = durationDate.selectedMinute,
                endHour = durationDate.endHour,
                endMinute = durationDate.endMinute,
                daySpan = durationDate.civilDaySpan,
                isAllDay = durationDraft.isAllDay,
                selectedReminders = durationDraft.reminders,
                selectedRecurrence = durationDraft.recurrence,
                onAllDayChanged = { durationDraft = durationDraft.copy(isAllDay = it) },
                onShowDateDialog = { showDurationDate = true },
                onShowTimeDialog = { showTimePicker = true },
                onShowReminderDialog = { showReminderDialog = true },
                onShowRepeatDialog = { showRepeatDialog = true },
                onClearReminders = {
                    durationDraft = durationDraft.copy(reminders = emptySet(), remindersEdited = true)
                },
            )
            if (!validRange) {
                Text(
                    text = stringResource(Res.string.task_date_range_invalid),
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = OpenTasksTheme.dimens.paddingXLarge),
                )
            }
        },
    )
    if (showDurationDate) {
        DurationDateDialog(
            currentDate = currentDate,
            selectedDay = durationDate.selectedDay,
            selectedMonth = durationDate.selectedMonth,
            selectedYear = durationDate.selectedYear,
            onDaySelected = { day, month, year ->
                durationDraft = durationDraft.copy(date = durationDate.selectDate(day, month, year))
            },
            onDismiss = { showDurationDate = false },
        )
    }
    if (showTimePicker && duration) {
        DurationTimeRangeDialog(
            startHour = durationDate.selectedHour,
            startMinute = durationDate.selectedMinute,
            endHour = durationDate.endHour,
            endMinute = durationDate.endMinute,
            onConfirm = { sh, sm, eh, em ->
                durationDraft = durationDraft.copy(date = durationDate.selectStartTime(sh, sm).selectEndTime(eh, em))
                showTimePicker = false
            },
            onDismiss = { showTimePicker = false },
        )
    } else if (showTimePicker) {
        TimePickerDialog(
            initialHour = dateDraft.date.selectedHour,
            initialMinute = dateDraft.date.selectedMinute,
            onConfirm = { hour, minute ->
                dateDraft = dateDraft.copy(date = dateDraft.date.selectStartTime(hour, minute))
                showTimePicker = false
            },
            onDismiss = { showTimePicker = false },
        )
    }
    if (showReminderDialog) {
        ReminderDialog(
            selected = active.reminders,
            onConfirm = { reminders ->
                val updated = active.copy(reminders = reminders, remindersEdited = true)
                if (duration) durationDraft = updated else dateDraft = updated
                showReminderDialog = false
            },
            onDismiss = { showReminderDialog = false },
        )
    }
    if (showRepeatDialog && duration) {
        DurationRepeatDialog(
            selected = durationDraft.recurrence,
            selectedDay = durationDate.selectedDay,
            selectedMonth = durationDate.selectedMonth,
            selectedYear = durationDate.selectedYear,
            onSelected = {
                durationDraft = durationDraft.copy(recurrence = it)
                showRepeatDialog = false
            },
            onDismiss = { showRepeatDialog = false },
        )
    } else if (showRepeatDialog) {
        RepeatDialog(
            selected = dateDraft.recurrence,
            onSelected = {
                dateDraft = dateDraft.copy(recurrence = it)
                showRepeatDialog = false
            },
            onDismiss = { showRepeatDialog = false },
        )
    }
}

@Composable
private fun DateTabContent(
    currentDate: LocalDate,
    selectedDay: Int,
    selectedMonth: Int,
    selectedYear: Int,
    selectedHour: Int,
    selectedMinute: Int,
    selectedReminders: Set<ReminderOption>,
    selectedRecurrence: RecurrenceType,
    onDaySelected: (day: Int, month: Int, year: Int) -> Unit,
    onShowTimePicker: () -> Unit,
    onShowReminderDialog: () -> Unit,
    onShowRepeatDialog: () -> Unit,
) {
    val pagerState = rememberPagerState(
        initialPage = PAGER_INITIAL_PAGE,
        pageCount = { PAGER_MONTH_RANGE * 2 },
    )
    val coroutineScope = rememberCoroutineScope()

    val (displayMonth, displayYear) = pageToMonthYear(pagerState.currentPage, currentDate)

    val dimens = OpenTasksTheme.dimens
    Column(modifier = Modifier.padding(horizontal = dimens.paddingXLarge)) {
        MonthPagerHeader(
            title = "${monthName(displayMonth)} $displayYear",
            onPreviousMonth = {
                coroutineScope.launch {
                    pagerState.animateScrollToPage(pagerState.currentPage - 1)
                }
            },
            onNextMonth = {
                coroutineScope.launch {
                    pagerState.animateScrollToPage(pagerState.currentPage + 1)
                }
            },
        )

        WeekdayHeader()

        Spacer(Modifier.height(dimens.spacerLarge))

        // Calendar pager
        HorizontalPager(
            state = pagerState,
        ) { page ->
            val (month, year) = pageToMonthYear(page, currentDate)
            SelectableDayGrid(
                month = month,
                year = year,
                selectedDay = if (month == selectedMonth && year == selectedYear) selectedDay else 0,
                todayDay = if (month == currentDate.monthNumber && year == currentDate.year) currentDate.dayOfMonth else 0,
                onDayClick = { day -> onDaySelected(day, month, year) },
            )
        }

        Spacer(Modifier.height(dimens.spacerXXLarge))

        SettingRow(
            icon = Res.drawable.ic_schedule,
            label = stringResource(Res.string.time),
            value = if (selectedHour >= 0) formatTime(
                selectedHour,
                selectedMinute
            ) else stringResource(Res.string.none),
            onClick = onShowTimePicker,
        )

        SettingRow(
            icon = Res.drawable.ic_alarm,
            label = stringResource(Res.string.reminder),
            value = if (selectedReminders.isNotEmpty()) {
                selectedReminders.map { stringResource(it.labelRes) }.joinToString(", ")
            } else {
                stringResource(Res.string.none)
            },
            onClick = onShowReminderDialog,
        )

        SettingRow(
            icon = Res.drawable.ic_repeat,
            label = stringResource(Res.string.repeat),
            value = recurrenceLabel(selectedRecurrence),
            onClick = onShowRepeatDialog,
        )
    }
}

@Composable
private fun DurationTabContent(
    currentDate: LocalDate,
    selectedDay: Int,
    selectedMonth: Int,
    selectedYear: Int,
    startHour: Int,
    startMinute: Int,
    endHour: Int,
    endMinute: Int,
    daySpan: Int,
    isAllDay: Boolean,
    selectedReminders: Set<ReminderOption>,
    selectedRecurrence: RecurrenceType,
    onAllDayChanged: (Boolean) -> Unit,
    onShowDateDialog: () -> Unit,
    onShowTimeDialog: () -> Unit,
    onShowReminderDialog: () -> Unit,
    onShowRepeatDialog: () -> Unit,
    onClearReminders: () -> Unit,
) {
    val isToday = selectedDay == currentDate.dayOfMonth &&
            selectedMonth == currentDate.monthNumber && selectedYear == currentDate.year
    val selectedDate = remember(selectedYear, selectedMonth, selectedDay, currentDate) {
        if (selectedYear > 0 && selectedMonth in 1..12 && selectedDay in 1..31) {
            runCatching { LocalDate(selectedYear, selectedMonth, selectedDay) }.getOrDefault(currentDate)
        } else {
            currentDate
        }
    }
    val endDate = remember(selectedDate, daySpan) { selectedDate.plus(daySpan, DateTimeUnit.DAY) }
    val dateLabel = if (daySpan == 0) {
        durationDateLabel(selectedDate)
    } else {
        "${durationDateLabel(selectedDate)} – ${durationDateLabel(endDate)}"
    }
    val timeLabel = "${formatTime(startHour, startMinute)} - ${formatTime(endHour, endMinute)}"
    val durationMinutes = remember(daySpan, startHour, startMinute, endHour, endMinute) {
        durationMinutesForCivilSpan(
            daySpan = daySpan,
            startHour = startHour,
            startMinute = startMinute,
            endHour = endHour,
            endMinute = endMinute,
        )
    }
    val accent = MaterialTheme.colorScheme.primary
    val durationLabel = if (durationMinutes >= 60) {
        val h = durationMinutes / 60
        val m = durationMinutes % 60
        if (m > 0) stringResource(Res.string.duration_hours_minutes, h, m)
        else if (h > 1) stringResource(Res.string.duration_hours_plural, h)
        else stringResource(Res.string.duration_hours, h)
    } else {
        stringResource(Res.string.duration_minutes, durationMinutes)
    }

    val dimens = OpenTasksTheme.dimens
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(dimens.paddingXLarge),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(dimens.spacerXLarge),
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .background(
                        MaterialTheme.colorScheme.surfaceVariant,
                        RoundedCornerShape(dimens.cornerXLarge),
                    )
                    .clickable(onClick = onShowDateDialog)
                    .padding(dimens.paddingXLarge),
            ) {
                Text(
                    stringResource(Res.string.date),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelMedium
                )
                Spacer(Modifier.height(dimens.spacerSmall))
                Text(
                    dateLabel,
                    color = accent,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                )
                if (isToday) {
                    Text(
                        stringResource(Res.string.today),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelMedium
                    )
                }
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .background(
                        MaterialTheme.colorScheme.surfaceVariant,
                        RoundedCornerShape(dimens.cornerXLarge),
                    )
                    .clickable(onClick = onShowTimeDialog)
                    .padding(dimens.paddingXLarge),
            ) {
                Text(
                    stringResource(Res.string.time),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelMedium
                )
                Spacer(Modifier.height(dimens.spacerSmall))
                if (isAllDay) {
                    Text(
                        stringResource(Res.string.all_day),
                        color = accent,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                } else {
                    Text(
                        timeLabel,
                        color = accent,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        durationLabel,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelMedium
                    )
                }
            }
        }

        Spacer(Modifier.height(dimens.spacerXXLarge))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(Res.string.all_day),
                color = MaterialTheme.colorScheme.onBackground,
                style = MaterialTheme.typography.bodyMedium
            )
            Switch(
                checked = isAllDay,
                onCheckedChange = onAllDayChanged,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                    checkedTrackColor = accent,
                    uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    uncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant,
                ),
            )
        }

        Spacer(Modifier.height(dimens.spacerLarge))

        // Reminder row with clear button
        val hasReminders = selectedReminders.isNotEmpty()
        val reminderLabels = selectedReminders.map { stringResource(it.labelRes) }
        val reminderLabel = if (hasReminders) {
            reminderLabels.joinToString(", ")
        } else {
            stringResource(Res.string.none)
        }
        LabelValueNavigationRow(
            icon = Res.drawable.ic_alarm,
            label = stringResource(Res.string.reminder),
            value = reminderLabel,
            valueColor = if (hasReminders) accent else MaterialTheme.colorScheme.onSurfaceVariant,
            onClick = onShowReminderDialog,
            trailingContent = {
                if (hasReminders) {
                    IconButton(
                        onClick = onClearReminders,
                        modifier = Modifier.minimumInteractiveTargetSize(),
                    ) {
                        Icon(
                            painter = painterResource(Res.drawable.ic_close),
                            contentDescription = stringResource(Res.string.clear_reminder),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(dimens.iconSmall),
                        )
                    }
                } else {
                    Icon(
                        painter = painterResource(Res.drawable.ic_chevron_right),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(dimens.iconSmall),
                    )
                }
            },
        )

        SettingRow(
            icon = Res.drawable.ic_repeat,
            label = stringResource(Res.string.repeat),
            value = recurrenceLabel(selectedRecurrence),
            onClick = onShowRepeatDialog,
        )
    }
}

@Composable
private fun durationDateLabel(date: LocalDate): String {
    val dayOfWeek = dayOfWeekName(dayOfWeekIndex(date.year, date.monthNumber, 1), date.dayOfMonth)
    return "$dayOfWeek, ${monthNameShort(date.monthNumber)} ${date.dayOfMonth}"
}

@Composable
private fun SettingRow(
    icon: DrawableResource,
    label: String,
    value: String,
    onClick: () -> Unit,
) {
    LabelValueNavigationRow(
        icon = icon,
        label = label,
        value = value,
        onClick = onClick,
    )
}
