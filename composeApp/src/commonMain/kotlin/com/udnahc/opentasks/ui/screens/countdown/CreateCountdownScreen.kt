package com.udnahc.opentasks.ui.screens.countdown

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.TextButton
import com.udnahc.opentasks.ui.screens.ReimaginedScreenHeader
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.fillMaxHeight
import com.udnahc.opentasks.ui.theme.isReimagined
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import com.udnahc.opentasks.data.extensions.computeLocalMillis
import com.udnahc.opentasks.data.extensions.dayKey
import com.udnahc.opentasks.data.extensions.extractDay
import com.udnahc.opentasks.data.extensions.extractMonth
import com.udnahc.opentasks.data.extensions.extractYear
import com.udnahc.opentasks.data.model.Countdown
import com.udnahc.opentasks.data.model.CountdownType
import com.udnahc.opentasks.data.model.CountingMode
import com.udnahc.opentasks.data.model.RecurrenceType
import com.udnahc.opentasks.data.model.SmartListVisibility
import com.udnahc.opentasks.ui.screens.DialogCancelTextButton
import com.udnahc.opentasks.ui.screens.DialogOkTextButton
import com.udnahc.opentasks.ui.screens.CalendarDatePickerDialog
import com.udnahc.opentasks.ui.screens.MultiSelectReminderDialog
import com.udnahc.opentasks.ui.screens.NoIconLabelValueNavigationRow
import com.udnahc.opentasks.viewmodel.CountdownLoadState
import com.udnahc.opentasks.ui.screens.ReimaginedReadStatus
import com.udnahc.opentasks.ui.screens.OpenTasksCloseButton
import com.udnahc.opentasks.ui.screens.OpenTasksTopBar
import com.udnahc.opentasks.ui.screens.OpenTasksTopBarContainerStyle
import com.udnahc.opentasks.ui.screens.SelectedOptionRow
import com.udnahc.opentasks.ui.screens.monthNameShort
import com.udnahc.opentasks.ui.theme.OpenTasksTheme
import com.udnahc.opentasks.ui.theme.PrimaryBlue
import opentasks.composeapp.generated.resources.Res
import opentasks.composeapp.generated.resources.countdown_name_required
import opentasks.composeapp.generated.resources.countdown_new
import opentasks.composeapp.generated.resources.add
import opentasks.composeapp.generated.resources.countdown_counting_count_up
import opentasks.composeapp.generated.resources.countdown_counting_countdown
import opentasks.composeapp.generated.resources.countdown_counting_mode
import opentasks.composeapp.generated.resources.countdown_every_weekday
import opentasks.composeapp.generated.resources.countdown_reminder_1_day_early
import opentasks.composeapp.generated.resources.countdown_reminder_1_week_early
import opentasks.composeapp.generated.resources.countdown_reminder_2_days_early
import opentasks.composeapp.generated.resources.countdown_reminder_3_days_early
import opentasks.composeapp.generated.resources.countdown_reminder_on_the_day
import opentasks.composeapp.generated.resources.countdown_smart_list
import opentasks.composeapp.generated.resources.countdown_smart_list_3_days_early
import opentasks.composeapp.generated.resources.countdown_smart_list_7_days_early
import opentasks.composeapp.generated.resources.countdown_smart_list_always
import opentasks.composeapp.generated.resources.countdown_smart_list_do_not_show
import opentasks.composeapp.generated.resources.countdown_smart_list_on_the_day
import opentasks.composeapp.generated.resources.countdown_type
import opentasks.composeapp.generated.resources.daily
import opentasks.composeapp.generated.resources.date
import opentasks.composeapp.generated.resources.edit
import opentasks.composeapp.generated.resources.monthly
import opentasks.composeapp.generated.resources.name_label
import opentasks.composeapp.generated.resources.none
import opentasks.composeapp.generated.resources.reminder
import opentasks.composeapp.generated.resources.repeat
import opentasks.composeapp.generated.resources.save
import opentasks.composeapp.generated.resources.weekly
import opentasks.composeapp.generated.resources.yearly
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import kotlinx.datetime.LocalDate

// ---- Reminder options for countdowns ----

internal enum class CountdownReminderOption(
    val labelRes: StringResource,
    val minutesValue: Int
) {
    NONE(Res.string.none, Int.MIN_VALUE),
    ON_THE_DAY(Res.string.countdown_reminder_on_the_day, 0),
    ONE_DAY_EARLY(Res.string.countdown_reminder_1_day_early, 1440),
    TWO_DAYS_EARLY(Res.string.countdown_reminder_2_days_early, 2880),
    THREE_DAYS_EARLY(Res.string.countdown_reminder_3_days_early, 4320),
    ONE_WEEK_EARLY(Res.string.countdown_reminder_1_week_early, 10080),
}

private fun Set<CountdownReminderOption>.toRemindersString(): String =
    filter { it != CountdownReminderOption.NONE }
        .joinToString(",") { it.minutesValue.toString() }

internal fun String.toCountdownReminderSet(): Set<CountdownReminderOption> {
    if (isBlank()) return emptySet()
    val values = split(",").mapNotNull { it.trim().toIntOrNull() }
    return CountdownReminderOption.entries
        .filter { it != CountdownReminderOption.NONE && it.minutesValue in values }
        .toSet()
}

private fun <T : Enum<T>> enumStateSaver(
    entries: List<T>,
    fallback: T,
): Saver<MutableState<T>, String> = Saver(
    save = { state -> state.value.name },
    restore = { name ->
        mutableStateOf(entries.firstOrNull { it.name == name } ?: fallback)
    },
)

private val reminderStateSaver: Saver<MutableState<Set<CountdownReminderOption>>, String> = Saver(
    save = { state -> state.value.toRemindersString() },
    restore = { serialized -> mutableStateOf(serialized.toCountdownReminderSet()) },
)

@Composable
private fun Set<CountdownReminderOption>.displayText(): String {
    if (isEmpty()) return stringResource(Res.string.none)
    val labels = map { stringResource(it.labelRes) }
    return labels.joinToString(", ")
}

// ---- Repeat display ----

internal fun recurrenceLabelRes(type: RecurrenceType): StringResource = when (type) {
    RecurrenceType.NONE -> Res.string.none
    RecurrenceType.DAILY -> Res.string.daily
    RecurrenceType.WEEKLY -> Res.string.weekly
    RecurrenceType.MONTHLY -> Res.string.monthly
    RecurrenceType.YEARLY -> Res.string.yearly
    RecurrenceType.EVERY_WEEKDAY -> Res.string.countdown_every_weekday
}

internal fun smartListLabelRes(visibility: SmartListVisibility): StringResource = when (visibility) {
    SmartListVisibility.ON_THE_DAY -> Res.string.countdown_smart_list_on_the_day
    SmartListVisibility.THREE_DAYS_EARLY -> Res.string.countdown_smart_list_3_days_early
    SmartListVisibility.SEVEN_DAYS_EARLY -> Res.string.countdown_smart_list_7_days_early
    SmartListVisibility.ALWAYS -> Res.string.countdown_smart_list_always
    SmartListVisibility.DO_NOT_SHOW -> Res.string.countdown_smart_list_do_not_show
}

internal fun countingModeLabelRes(mode: CountingMode): StringResource = when (mode) {
    CountingMode.COUNTDOWN -> Res.string.countdown_counting_countdown
    CountingMode.COUNT_UP -> Res.string.countdown_counting_count_up
}

internal fun countdownPreviewDate(localMillis: Long): LocalDate = LocalDate.fromEpochDays(dayKey(localMillis))

private const val PAGER_INITIAL_PAGE = 600
private const val PAGER_MONTH_RANGE = 600

private fun countdownPageToMonthYear(page: Int, currentDate: LocalDate): Pair<Int, Int> {
    val delta = page - PAGER_INITIAL_PAGE
    val totalMonths = (currentDate.year * 12 + currentDate.monthNumber - 1) + delta
    return totalMonths % 12 + 1 to totalMonths / 12
}

private fun monthYearToPage(
    month: Int,
    year: Int,
    currentDate: LocalDate,
): Int {
    val currentTotal = currentDate.year * 12 + currentDate.monthNumber - 1
    val targetTotal = year * 12 + month - 1
    return PAGER_INITIAL_PAGE + (targetTotal - currentTotal)
}

@Composable
fun CreateCountdownScreen(
    editCountdown: Countdown?,
    initialType: CountdownType,
    currentDate: LocalDate,
    onSave: (Countdown) -> Unit,
    onBack: () -> Unit,
    isSaving: Boolean = false,
    readStatus: CountdownLoadState = CountdownLoadState.READY,
    onRetryRead: () -> Unit = {},
    canMutate: Boolean = true,
) {
    CreateCountdownContent(
        editCountdown = editCountdown,
        initialType = initialType,
        currentDate = currentDate,
        onSave = onSave,
        onBack = onBack,
        isSaving = isSaving,
        readStatus = readStatus,
        onRetryRead = onRetryRead,
        canMutate = canMutate,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CreateCountdownContent(
    editCountdown: Countdown?,
    initialType: CountdownType,
    currentDate: LocalDate,
    onSave: (Countdown) -> Unit,
    onBack: () -> Unit,
    isSaving: Boolean,
    readStatus: CountdownLoadState = CountdownLoadState.READY,
    onRetryRead: () -> Unit = {},
    canMutate: Boolean = true,
) {
    val dimens = OpenTasksTheme.dimens
    val reimagined = isReimagined
    val accent = if (reimagined) MaterialTheme.colorScheme.primary else PrimaryBlue
    var showNameError by rememberSaveable { mutableStateOf(false) }
    val stateKey = editCountdown?.id ?: ""
    val initialRecurrenceValue = editCountdown?.recurrenceType ?: RecurrenceType.NONE
    val initialTypeValue = editCountdown?.countdownType ?: initialType
    val initialCountingModeValue = editCountdown?.countingMode ?: CountingMode.COUNTDOWN
    val initialSmartListValue =
        editCountdown?.smartListVisibility ?: SmartListVisibility.ON_THE_DAY

    var name by rememberSaveable(stateKey) { mutableStateOf(editCountdown?.title ?: "") }
    var selectedDay by rememberSaveable(stateKey) {
        mutableIntStateOf(editCountdown?.targetDate?.let { extractDay(it) } ?: currentDate.dayOfMonth)
    }
    var selectedMonth by rememberSaveable(stateKey) {
        mutableIntStateOf(editCountdown?.targetDate?.let { extractMonth(it) } ?: currentDate.monthNumber)
    }
    var selectedYear by rememberSaveable(stateKey) {
        mutableIntStateOf(editCountdown?.targetDate?.let { extractYear(it) } ?: currentDate.year)
    }
    var selectedReminders by rememberSaveable(stateKey, saver = reminderStateSaver) {
        mutableStateOf(editCountdown?.reminders?.toCountdownReminderSet() ?: emptySet())
    }
    var selectedRecurrence by rememberSaveable(
        stateKey,
        saver = enumStateSaver(RecurrenceType.entries, initialRecurrenceValue),
    ) {
        mutableStateOf(initialRecurrenceValue)
    }
    var selectedType by rememberSaveable(
        stateKey,
        saver = enumStateSaver(CountdownType.entries, initialTypeValue),
    ) {
        mutableStateOf(initialTypeValue)
    }
    var selectedCountingMode by rememberSaveable(
        stateKey,
        saver = enumStateSaver(CountingMode.entries, initialCountingModeValue),
    ) {
        mutableStateOf(initialCountingModeValue)
    }
    var selectedSmartList by rememberSaveable(
        stateKey,
        saver = enumStateSaver(SmartListVisibility.entries, initialSmartListValue),
    ) {
        mutableStateOf(initialSmartListValue)
    }

    // Dialog visibility
    var showDatePicker by remember { mutableStateOf(false) }
    var showReminderPicker by remember { mutableStateOf(false) }
    var showRepeatPicker by remember { mutableStateOf(false) }
    var showTypePicker by remember { mutableStateOf(false) }
    var showCountingModePicker by remember { mutableStateOf(false) }
    var showSmartListPicker by remember { mutableStateOf(false) }

    val onTypeSelected: (CountdownType) -> Unit = { type ->
        selectedType = type
        if ((type == CountdownType.BIRTHDAY || type == CountdownType.ANNIVERSARY) &&
            selectedRecurrence == RecurrenceType.NONE
        ) {
            selectedRecurrence = RecurrenceType.YEARLY
        }
    }
    val typeColor = countdownTypeColor(selectedType)

    fun saveCountdown() {
        if (isSaving || !canMutate || readStatus != CountdownLoadState.READY) return
        if (name.isBlank()) { showNameError = true; return }
        val targetDateMillis =
            computeLocalMillis(selectedYear, selectedMonth, selectedDay, 0, 0)
        val countdown = if (editCountdown != null) {
            editCountdown.copy(
                title = name,
                targetDate = targetDateMillis,
                countdownType = selectedType,
                countingMode = selectedCountingMode,
                reminders = selectedReminders.toRemindersString(),
                recurrenceType = selectedRecurrence,
                smartListVisibility = selectedSmartList,
            )
        } else {
            Countdown(
                title = name,
                targetDate = targetDateMillis,
                countdownType = selectedType,
                countingMode = selectedCountingMode,
                reminders = selectedReminders.toRemindersString(),
                recurrenceType = selectedRecurrence,
                smartListVisibility = selectedSmartList,
            )
        }
        onSave(countdown)
    }

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).then(if (reimagined) Modifier.navigationBarsPadding().imePadding() else Modifier)) {
        if (reimagined) ReimaginedScreenHeader(stringResource(if (editCountdown != null) Res.string.edit else Res.string.countdown_new), { if (!isSaving) onBack() }) {
            TextButton(onClick = ::saveCountdown, enabled = !isSaving && canMutate && readStatus == CountdownLoadState.READY) { Text(stringResource(Res.string.save)) }
        }
    Box(
        modifier = Modifier
            .fillMaxWidth().weight(1f)
            .background(MaterialTheme.colorScheme.background),
    ) {
        Column(
            modifier = (if (isReimagined) Modifier.align(Alignment.TopCenter).widthIn(max = dimens.writingMaxWidth).fillMaxHeight().fillMaxWidth() else Modifier.fillMaxSize())
                .verticalScroll(rememberScrollState())
                .padding(bottom = if (reimagined) dimens.paddingXLarge else dimens.fabAreaBottom),
        ) {
            // Top bar
            if (!reimagined) OpenTasksTopBar(
                title = stringResource(if (editCountdown != null) Res.string.edit else if (reimagined) Res.string.countdown_new else Res.string.add),
                containerStyle = OpenTasksTopBarContainerStyle.Transparent,
                navigationIcon = {
                    OpenTasksCloseButton(onClick = { if (!isSaving) onBack() })
                },
            )

            if (readStatus != CountdownLoadState.READY) {
                ReimaginedReadStatus(
                    loading = readStatus == CountdownLoadState.LOADING,
                    onRetry = onRetryRead,
                )
            }

            if (reimagined) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = dimens.paddingXLarge), horizontalArrangement = Arrangement.spacedBy(dimens.paddingSmall)) {
                CountdownType.entries.forEach { type ->
                    FilterChip(selected = selectedType == type, onClick = { onTypeSelected(type) }, enabled = !isSaving, modifier = Modifier.heightIn(min = dimens.minimumInteractiveTargetSize), label = { Text(stringResource(countdownTypeLabelRes(type))) })
                }
            }

            // Icon placeholder
            if (!reimagined) Box(
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .padding(vertical = dimens.paddingXLarge),
            ) {
                Box(
                    modifier = Modifier
                        .size(dimens.calendarEmptyPadding)
                        .clip(CircleShape)
                        .background(typeColor.copy(alpha = 0.2f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = countdownTypeInitial(selectedType),
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold,
                        color = typeColor,
                    )
                }
            }

            // Name field
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = dimens.paddingXLarge, vertical = dimens.paddingSmall),
                shape = RoundedCornerShape(dimens.cornerXLarge),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it; showNameError = false },
                    enabled = !isSaving,
                    isError = showNameError,
                    supportingText = if (showNameError) ({ Text(stringResource(Res.string.countdown_name_required)) }) else null,
                    label = { Text(stringResource(Res.string.name_label)) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = dimens.paddingMedium, vertical = dimens.paddingSmall),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = accent,
                        cursorColor = accent,
                        focusedLabelColor = accent,
                    ),
                )
            }

            Spacer(Modifier.height(dimens.spacerLarge))

            // Form rows card
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = dimens.paddingXLarge),
                shape = RoundedCornerShape(dimens.cornerXLarge),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            ) {
                Column {
                    // Date row
                    NoIconLabelValueNavigationRow(
                        label = stringResource(Res.string.date),
                        value = "${monthNameShort(selectedMonth)} $selectedDay, $selectedYear",
                        onClick = { if (!isSaving) showDatePicker = true },
                        enabled = !isSaving,
                    )

                    // Reminder row
                    NoIconLabelValueNavigationRow(
                        label = stringResource(Res.string.reminder),
                        value = selectedReminders.displayText(),
                        onClick = { if (!isSaving) showReminderPicker = true },
                        enabled = !isSaving,
                    )

                    // Repeat row
                    NoIconLabelValueNavigationRow(
                        label = stringResource(Res.string.repeat),
                        value = stringResource(recurrenceLabelRes(selectedRecurrence)),
                        onClick = { if (!isSaving) showRepeatPicker = true },
                        enabled = !isSaving,
                    )

                    // Type row (modern type chips use the same selectedType state).
                    if (!reimagined) NoIconLabelValueNavigationRow(
                        label = stringResource(Res.string.countdown_type),
                        value = stringResource(countdownTypeLabelRes(selectedType)),
                        onClick = { if (!isSaving) showTypePicker = true },
                        enabled = !isSaving,
                    )

                    // Counting Mode row
                    NoIconLabelValueNavigationRow(
                        label = stringResource(Res.string.countdown_counting_mode),
                        value = stringResource(countingModeLabelRes(selectedCountingMode)),
                        onClick = { if (!isSaving) showCountingModePicker = true },
                        enabled = !isSaving,
                    )

                    // Smart List row
                    NoIconLabelValueNavigationRow(
                        label = stringResource(Res.string.countdown_smart_list),
                        value = stringResource(smartListLabelRes(selectedSmartList)),
                        onClick = { if (!isSaving) showSmartListPicker = true },
                        enabled = !isSaving,
                    )
                }
            }

            Spacer(Modifier.height(dimens.paddingXXLarge))

            // Classic save position is retained; modern Save stays above the scrolling form.
            if (!reimagined) Button(
                enabled = !isSaving && canMutate && readStatus == CountdownLoadState.READY,
                onClick = ::saveCountdown,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = dimens.paddingXLarge),
                colors = ButtonDefaults.buttonColors(containerColor = accent),
                shape = RoundedCornerShape(dimens.cornerXLarge),
            ) {
                Text(
                    text = stringResource(Res.string.save),
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(vertical = dimens.paddingSmall),
                )
            }
        }
    }

    }

    // ---- Dialogs ----

    if (showDatePicker && !isSaving) {
        CalendarDatePickerDialog(
            currentDate = currentDate,
            selectedDay = selectedDay,
            selectedMonth = selectedMonth,
            selectedYear = selectedYear,
            onDaySelected = { day, month, year ->
                selectedDay = day
                selectedMonth = month
                selectedYear = year
            },
            onDismiss = { showDatePicker = false },
            initialPage = monthYearToPage(selectedMonth, selectedYear, currentDate),
            pageCount = PAGER_MONTH_RANGE * 2,
            useLargeCells = true,
            pageToMonthYear = { page -> countdownPageToMonthYear(page, currentDate) },
        )
    }

    if (showReminderPicker && !isSaving) {
        MultiSelectReminderDialog(
            selected = selectedReminders,
            options = CountdownReminderOption.entries,
            noneOption = CountdownReminderOption.NONE,
            optionLabel = { option -> stringResource(option.labelRes) },
            onConfirm = {
                selectedReminders = it
                showReminderPicker = false
            },
            onDismiss = { showReminderPicker = false },
        )
    }

    if (showRepeatPicker && !isSaving) {
        CountdownRepeatPickerDialog(
            selected = selectedRecurrence,
            onSelected = { selectedRecurrence = it },
            onDismiss = { showRepeatPicker = false },
        )
    }

    if (showTypePicker && !isSaving) {
        CountdownTypePickerDialog(
            selected = selectedType,
            onSelected = onTypeSelected,
            onDismiss = { showTypePicker = false },
        )
    }

    if (showCountingModePicker && !isSaving) {
        CountingModePickerDialog(
            selected = selectedCountingMode,
            onSelected = { selectedCountingMode = it },
            onDismiss = { showCountingModePicker = false },
        )
    }

    if (showSmartListPicker && !isSaving) {
        SmartListPickerDialog(
            selected = selectedSmartList,
            onSelected = { selectedSmartList = it },
            onDismiss = { showSmartListPicker = false },
        )
    }
}

// ---- Repeat picker dialog ----

@Composable
private fun CountdownRepeatPickerDialog(
    selected: RecurrenceType,
    onSelected: (RecurrenceType) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.repeat), fontWeight = FontWeight.Bold) },
        text = {
            Column {
                RecurrenceType.entries.forEach { option ->
                    SelectedOptionRow(
                        label = stringResource(recurrenceLabelRes(option)),
                        isSelected = option == selected,
                        onClick = {
                            onSelected(option)
                            onDismiss()
                        }
                    )
                }
            }
        },
        dismissButton = {
            DialogCancelTextButton(onClick = onDismiss)
        },
        confirmButton = {},
    )
}

// ---- Type picker dialog ----

@Composable
private fun CountdownTypePickerDialog(
    selected: CountdownType,
    onSelected: (CountdownType) -> Unit,
    onDismiss: () -> Unit,
) {
    val dimens = OpenTasksTheme.dimens
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.countdown_type), fontWeight = FontWeight.Bold) },
        text = {
            Column {
                CountdownType.entries.forEach { option ->
                    SelectedOptionRow(
                        label = stringResource(countdownTypeLabelRes(option)),
                        isSelected = option == selected,
                        onClick = {
                            onSelected(option)
                            onDismiss()
                        },
                        leadingContent = {
                            Box(
                                modifier = Modifier
                                    .size(dimens.touchTargetSmall)
                                    .clip(CircleShape)
                                    .background(countdownTypeColor(option).copy(alpha = 0.2f)),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = countdownTypeInitial(option),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = countdownTypeColor(option),
                                )
                            }
                        }
                    )
                }
            }
        },
        dismissButton = {
            DialogCancelTextButton(onClick = onDismiss)
        },
        confirmButton = {},
    )
}

// ---- Counting mode picker dialog ----

@Composable
private fun CountingModePickerDialog(
    selected: CountingMode,
    onSelected: (CountingMode) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(Res.string.countdown_counting_mode),
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column {
                CountingMode.entries.forEach { option ->
                    SelectedOptionRow(
                        label = stringResource(countingModeLabelRes(option)),
                        isSelected = option == selected,
                        onClick = {
                            onSelected(option)
                            onDismiss()
                        }
                    )
                }
            }
        },
        dismissButton = {
            DialogCancelTextButton(onClick = onDismiss)
        },
        confirmButton = {},
    )
}

// ---- Smart list picker dialog ----

@Composable
private fun SmartListPickerDialog(
    selected: SmartListVisibility,
    onSelected: (SmartListVisibility) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(Res.string.countdown_smart_list),
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column {
                SmartListVisibility.entries.forEach { option ->
                    SelectedOptionRow(
                        label = stringResource(smartListLabelRes(option)),
                        isSelected = option == selected,
                        onClick = {
                            onSelected(option)
                            onDismiss()
                        }
                    )
                }
            }
        },
        dismissButton = {
            DialogCancelTextButton(onClick = onDismiss)
        },
        confirmButton = {},
    )
}
