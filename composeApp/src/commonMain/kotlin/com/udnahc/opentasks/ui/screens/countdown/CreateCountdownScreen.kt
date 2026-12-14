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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import com.udnahc.opentasks.data.extensions.computeLocalMillis
import com.udnahc.opentasks.data.extensions.dayKey
import com.udnahc.opentasks.data.extensions.localMillisToLocalDate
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

private enum class CountdownPicker { DATE, REMINDER, REPEAT, TYPE, COUNTING_MODE, SMART_LIST }

private sealed interface DraftIntent {
    data class Name(val value: String) : DraftIntent
    data class Date(val value: LocalDate) : DraftIntent
    data class Type(val value: CountdownType) : DraftIntent
    data class Reminders(val value: Set<CountdownReminderOption>) : DraftIntent
    data class Repeat(val value: RecurrenceType) : DraftIntent
    data class Mode(val value: CountingMode) : DraftIntent
    data class Visibility(val value: SmartListVisibility) : DraftIntent
    data object Validate : DraftIntent
}

private data class CountdownDraft(
    val name: String,
    val date: LocalDate,
    val type: CountdownType,
    val reminders: Set<CountdownReminderOption>,
    val recurrence: RecurrenceType,
    val mode: CountingMode,
    val visibility: SmartListVisibility,
    val nameError: Boolean = false,
) {
    fun reduce(intent: DraftIntent): CountdownDraft = when (intent) {
        is DraftIntent.Name -> copy(name = intent.value, nameError = false)
        is DraftIntent.Date -> copy(date = intent.value)
        is DraftIntent.Type -> {
            val annual = intent.value == CountdownType.BIRTHDAY || intent.value == CountdownType.ANNIVERSARY
            copy(
                type = intent.value,
                recurrence = if (annual && recurrence == RecurrenceType.NONE) RecurrenceType.YEARLY else recurrence,
            )
        }
        is DraftIntent.Reminders -> copy(reminders = intent.value)
        is DraftIntent.Repeat -> copy(recurrence = intent.value)
        is DraftIntent.Mode -> copy(mode = intent.value)
        is DraftIntent.Visibility -> copy(visibility = intent.value)
        DraftIntent.Validate -> copy(nameError = name.isBlank())
    }

    fun toCountdown(existing: Countdown?): Countdown {
        val target = computeLocalMillis(date.year, date.monthNumber, date.dayOfMonth, 0, 0)
        return (existing ?: Countdown(title = name, targetDate = target)).copy(
            title = name,
            targetDate = target,
            countdownType = type,
            countingMode = mode,
            reminders = reminders.toRemindersString(),
            recurrenceType = recurrence,
            smartListVisibility = visibility,
        )
    }
}

private val countdownDraftSaver = listSaver<CountdownDraft, Any>(
    save = {
        listOf(
            it.name, it.date.toString(), it.type.name, it.reminders.toRemindersString(),
            it.recurrence.name, it.mode.name, it.visibility.name, it.nameError,
        )
    },
    restore = {
        CountdownDraft(
            name = it[0] as String,
            date = LocalDate.parse(it[1] as String),
            type = CountdownType.valueOf(it[2] as String),
            reminders = (it[3] as String).toCountdownReminderSet(),
            recurrence = RecurrenceType.valueOf(it[4] as String),
            mode = CountingMode.valueOf(it[5] as String),
            visibility = SmartListVisibility.valueOf(it[6] as String),
            nameError = it[7] as Boolean,
        )
    },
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
    val stateKey = editCountdown?.id ?: ""
    var draft by rememberSaveable(stateKey, stateSaver = countdownDraftSaver) {
        mutableStateOf(
            CountdownDraft(
                name = editCountdown?.title.orEmpty(),
                date = editCountdown?.targetDate?.let(::localMillisToLocalDate) ?: currentDate,
                type = editCountdown?.countdownType ?: initialType,
                reminders = editCountdown?.reminders?.toCountdownReminderSet().orEmpty(),
                recurrence = editCountdown?.recurrenceType ?: RecurrenceType.NONE,
                mode = editCountdown?.countingMode ?: CountingMode.COUNTDOWN,
                visibility = editCountdown?.smartListVisibility ?: SmartListVisibility.ON_THE_DAY,
            ),
        )
    }
    var picker by remember(stateKey) { mutableStateOf<CountdownPicker?>(null) }
    val selectedDay = draft.date.dayOfMonth
    val selectedMonth = draft.date.monthNumber
    val selectedYear = draft.date.year
    val typeColor = countdownTypeColor(draft.type)
    val saveEnabled = !isSaving && canMutate && readStatus == CountdownLoadState.READY

    fun onIntent(intent: DraftIntent) {
        if (!isSaving) draft = draft.reduce(intent)
    }

    fun saveCountdown() {
        if (!saveEnabled) return
        onIntent(DraftIntent.Validate)
        if (!draft.nameError) onSave(draft.toCountdown(editCountdown))
    }

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).then(if (reimagined) Modifier.navigationBarsPadding().imePadding() else Modifier)) {
        if (reimagined) ReimaginedScreenHeader(stringResource(if (editCountdown != null) Res.string.edit else Res.string.countdown_new), { if (!isSaving) onBack() }) {
            TextButton(onClick = ::saveCountdown, enabled = saveEnabled) { Text(stringResource(Res.string.save)) }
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
                    FilterChip(selected = draft.type == type, onClick = { onIntent(DraftIntent.Type(type)) }, enabled = !isSaving, modifier = Modifier.heightIn(min = dimens.minimumInteractiveTargetSize), label = { Text(stringResource(countdownTypeLabelRes(type))) })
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
                        text = countdownTypeInitial(draft.type),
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
                    value = draft.name,
                    onValueChange = { onIntent(DraftIntent.Name(it)) },
                    enabled = !isSaving,
                    isError = draft.nameError,
                    supportingText = if (draft.nameError) ({ Text(stringResource(Res.string.countdown_name_required)) }) else null,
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
                        onClick = { if (!isSaving) picker = CountdownPicker.DATE },
                        enabled = !isSaving,
                    )

                    // Reminder row
                    NoIconLabelValueNavigationRow(
                        label = stringResource(Res.string.reminder),
                        value = draft.reminders.displayText(),
                        onClick = { if (!isSaving) picker = CountdownPicker.REMINDER },
                        enabled = !isSaving,
                    )

                    // Repeat row
                    NoIconLabelValueNavigationRow(
                        label = stringResource(Res.string.repeat),
                        value = stringResource(recurrenceLabelRes(draft.recurrence)),
                        onClick = { if (!isSaving) picker = CountdownPicker.REPEAT },
                        enabled = !isSaving,
                    )

                    // Type row (modern type chips use the same draft.type state).
                    if (!reimagined) NoIconLabelValueNavigationRow(
                        label = stringResource(Res.string.countdown_type),
                        value = stringResource(countdownTypeLabelRes(draft.type)),
                        onClick = { if (!isSaving) picker = CountdownPicker.TYPE },
                        enabled = !isSaving,
                    )

                    // Counting Mode row
                    NoIconLabelValueNavigationRow(
                        label = stringResource(Res.string.countdown_counting_mode),
                        value = stringResource(countingModeLabelRes(draft.mode)),
                        onClick = { if (!isSaving) picker = CountdownPicker.COUNTING_MODE },
                        enabled = !isSaving,
                    )

                    // Smart List row
                    NoIconLabelValueNavigationRow(
                        label = stringResource(Res.string.countdown_smart_list),
                        value = stringResource(smartListLabelRes(draft.visibility)),
                        onClick = { if (!isSaving) picker = CountdownPicker.SMART_LIST },
                        enabled = !isSaving,
                    )
                }
            }

            Spacer(Modifier.height(dimens.paddingXXLarge))

            // Classic save position is retained; modern Save stays above the scrolling form.
            if (!reimagined) Button(
                enabled = saveEnabled,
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

    if (picker == CountdownPicker.DATE && !isSaving) {
        CalendarDatePickerDialog(
            currentDate = currentDate,
            selectedDay = selectedDay,
            selectedMonth = selectedMonth,
            selectedYear = selectedYear,
            onDaySelected = { day, month, year ->
                onIntent(DraftIntent.Date(LocalDate(year, month, day)))
            },
            onDismiss = { picker = null },
            initialPage = monthYearToPage(selectedMonth, selectedYear, currentDate),
            pageCount = PAGER_MONTH_RANGE * 2,
            useLargeCells = true,
            pageToMonthYear = { page -> countdownPageToMonthYear(page, currentDate) },
        )
    }

    if (picker == CountdownPicker.REMINDER && !isSaving) {
        MultiSelectReminderDialog(
            selected = draft.reminders,
            options = CountdownReminderOption.entries,
            noneOption = CountdownReminderOption.NONE,
            optionLabel = { option -> stringResource(option.labelRes) },
            onConfirm = {
                onIntent(DraftIntent.Reminders(it))
                picker = null
            },
            onDismiss = { picker = null },
        )
    }

    if (picker == CountdownPicker.REPEAT && !isSaving) {
        CountdownRepeatPickerDialog(
            selected = draft.recurrence,
            onSelected = { onIntent(DraftIntent.Repeat(it)) },
            onDismiss = { picker = null },
        )
    }

    if (picker == CountdownPicker.TYPE && !isSaving) {
        CountdownTypePickerDialog(
            selected = draft.type,
            onSelected = { onIntent(DraftIntent.Type(it)) },
            onDismiss = { picker = null },
        )
    }

    if (picker == CountdownPicker.COUNTING_MODE && !isSaving) {
        CountingModePickerDialog(
            selected = draft.mode,
            onSelected = { onIntent(DraftIntent.Mode(it)) },
            onDismiss = { picker = null },
        )
    }

    if (picker == CountdownPicker.SMART_LIST && !isSaving) {
        SmartListPickerDialog(
            selected = draft.visibility,
            onSelected = { onIntent(DraftIntent.Visibility(it)) },
            onDismiss = { picker = null },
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
