package com.udnahc.opentasks.ui.screens.habit

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import com.udnahc.opentasks.data.model.Habit
import com.udnahc.opentasks.domain.usecase.habit.DAYS_PER_WEEK
import com.udnahc.opentasks.domain.usecase.habit.HabitWeekRow
import com.udnahc.opentasks.ui.screens.ReimaginedReadStatus
import com.udnahc.opentasks.ui.screens.TaskMutationFailureEffect
import com.udnahc.opentasks.ui.screens.WorkflowMessage
import com.udnahc.opentasks.ui.screens.trackListBottomPadding
import com.udnahc.opentasks.ui.screens.calendar.calendarWeekdayNarrow
import com.udnahc.opentasks.ui.screens.calendar.calendarWeekdayShort
import com.udnahc.opentasks.ui.theme.LocalWindowSizeCategory
import com.udnahc.opentasks.ui.theme.OpenTasksTheme
import com.udnahc.opentasks.ui.theme.WindowSizeCategory
import com.udnahc.opentasks.viewmodel.HabitDayHeader
import com.udnahc.opentasks.viewmodel.HabitsIntent
import com.udnahc.opentasks.viewmodel.HabitsState
import com.udnahc.opentasks.viewmodel.HabitsViewModel
import opentasks.composeapp.generated.resources.*
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

@Composable
fun HabitsScreen(
    viewModel: HabitsViewModel,
    createRequested: Boolean,
    onCreateRequestConsumed: () -> Unit,
    onFailure: () -> Unit,
    onModalBusyChanged: (Boolean) -> Unit,
) {
    val state by viewModel.state.collectAsState()
    LaunchedEffect(createRequested) {
        if (createRequested) {
            viewModel.onIntent(HabitsIntent.Create)
            onCreateRequestConsumed()
        }
    }
    val callbacks = remember(viewModel) {
        HabitDayCallbacks(
            onSetChecked = { id, day, checked -> viewModel.onIntent(HabitsIntent.SetChecked(id, day, checked)) },
            onAddOne = { id, day -> viewModel.onIntent(HabitsIntent.AddOne(id, day)) },
            onRemoveOne = { id, day -> viewModel.onIntent(HabitsIntent.RemoveOne(id, day)) },
        )
    }
    HabitsContent(
        state = state,
        dayCallbacks = callbacks,
        onRetry = { viewModel.onIntent(HabitsIntent.Retry) },
        onPreviousWeek = { viewModel.onIntent(HabitsIntent.PreviousWeek) },
        onNextWeek = { viewModel.onIntent(HabitsIntent.NextWeek) },
        onEdit = { viewModel.onIntent(HabitsIntent.Edit(it)) },
    )
    HabitEditorHost(viewModel, onModalBusyChanged)
    TaskMutationFailureEffect(viewModel.failure, { viewModel.onIntent(HabitsIntent.ConsumeFailure(it)) }, onFailure)
}

@Composable
private fun HabitEditorHost(viewModel: HabitsViewModel, onModalBusyChanged: (Boolean) -> Unit) {
    val editor by viewModel.editor.collectAsState()
    val currentOnModalBusyChanged by rememberUpdatedState(onModalBusyChanged)
    val isOpen = editor != null
    DisposableEffect(isOpen) {
        currentOnModalBusyChanged(isOpen)
        onDispose { currentOnModalBusyChanged(false) }
    }
    editor?.let {
        HabitEditorSheet(
            editor = it,
            onSave = { habit -> viewModel.onIntent(HabitsIntent.Save(habit)) },
            onDelete = { viewModel.onIntent(HabitsIntent.Delete) },
            onDismiss = { viewModel.onIntent(HabitsIntent.DismissEditor) },
        )
    }
}

@Composable
internal fun HabitsContent(
    state: HabitsState,
    dayCallbacks: HabitDayCallbacks,
    onRetry: () -> Unit,
    onPreviousWeek: () -> Unit,
    onNextWeek: () -> Unit,
    onEdit: (Habit) -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        if (state.loading || state.error) {
            ReimaginedReadStatus(state.loading, onRetry, Modifier.weight(1f))
            return@Column
        }
        HabitWeekSwitcher(state.weekLabel, !state.isCurrentWeek, onPreviousWeek, onNextWeek)
        if (state.rows.isEmpty()) {
            WorkflowMessage(stringResource(Res.string.habits_empty))
        } else if (LocalWindowSizeCategory.current == WindowSizeCategory.EXPANDED) {
            HabitTable(state, dayCallbacks, onEdit)
        } else {
            HabitCardList(state, dayCallbacks, onEdit)
        }
    }
}

@Composable
private fun HabitWeekSwitcher(label: String, canGoNext: Boolean, onPrevious: () -> Unit, onNext: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = OpenTasksTheme.dimens.paddingMedium),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onPrevious) {
            Icon(painterResource(Res.drawable.ic_chevron_left), stringResource(Res.string.previous_week))
        }
        Text(
            label,
            modifier = Modifier.padding(horizontal = OpenTasksTheme.dimens.paddingLarge),
            style = MaterialTheme.typography.titleMedium,
        )
        IconButton(onClick = onNext, enabled = canGoNext) {
            Icon(painterResource(Res.drawable.ic_chevron_right), stringResource(Res.string.next_week))
        }
    }
}

@Composable
private fun ColumnScope.HabitTable(state: HabitsState, dayCallbacks: HabitDayCallbacks, onEdit: (Habit) -> Unit) {
    val dimens = OpenTasksTheme.dimens
    LazyColumn(
        Modifier.weight(1f).widthIn(max = dimens.habitTableMaxWidth).fillMaxWidth().align(Alignment.CenterHorizontally),
        contentPadding = PaddingValues(
            start = dimens.paddingXLarge,
            top = dimens.paddingXLarge,
            end = dimens.paddingXLarge,
            bottom = trackListBottomPadding(),
        ),
    ) {
        stickyHeader(key = "header") { HabitTableHeader(state.headers) }
        items(state.rows, key = { it.habit.id }) { row ->
            HabitTableRow(row, state.headers, dayCallbacks) { onEdit(row.habit) }
            HorizontalDivider()
        }
    }
}

@Composable
private fun HabitTableHeader(headers: List<HabitDayHeader>) {
    val dimens = OpenTasksTheme.dimens
    Surface(color = MaterialTheme.colorScheme.background) {
        Column {
            Row(Modifier.padding(vertical = dimens.paddingMedium), verticalAlignment = Alignment.CenterVertically) {
                HabitColumnTitle(stringResource(Res.string.habit_column), Modifier.weight(1f))
                HabitColumnTitle(stringResource(Res.string.habit_when), Modifier.width(dimens.habitWhenColumnWidth))
                headers.forEachIndexed { index, header ->
                    HabitDayTitle(
                        calendarWeekdayShort(index), header.isToday, Modifier.width(dimens.minimumInteractiveTargetSize),
                    )
                }
                HabitColumnTitle(
                    stringResource(Res.string.habit_progress),
                    Modifier.width(dimens.habitProgressColumnWidth).padding(start = dimens.paddingXLarge),
                )
            }
            HorizontalDivider()
        }
    }
}

@Composable
private fun HabitColumnTitle(text: String, modifier: Modifier) {
    Text(
        text,
        modifier,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun HabitTableRow(
    row: HabitWeekRow,
    headers: List<HabitDayHeader>,
    dayCallbacks: HabitDayCallbacks,
    onEdit: () -> Unit,
) {
    val dimens = OpenTasksTheme.dimens
    Row(Modifier.padding(vertical = dimens.paddingSmall), verticalAlignment = Alignment.CenterVertically) {
        HabitTitle(row.habit, onEdit, Modifier.weight(1f))
        Box(Modifier.width(dimens.habitWhenColumnWidth)) { HabitTimeOfDayTag(row.habit.timeOfDay) }
        row.days.forEachIndexed { index, day ->
            HabitDayButton(row.habit.id, day, habitDayLabel(row.habit, headers[index]), dayCallbacks)
        }
        HabitProgressDots(row, Modifier.width(dimens.habitProgressColumnWidth).padding(start = dimens.paddingXLarge))
    }
}

@Composable
private fun ColumnScope.HabitCardList(state: HabitsState, dayCallbacks: HabitDayCallbacks, onEdit: (Habit) -> Unit) {
    val dimens = OpenTasksTheme.dimens
    BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().padding(horizontal = dimens.paddingMedium)) {
        val stripWidth = maxWidth - dimens.paddingSmall * 2
        val daysFit = stripWidth >= dimens.minimumInteractiveTargetSize * DAYS_PER_WEEK
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = dimens.paddingMedium, bottom = trackListBottomPadding()),
            verticalArrangement = Arrangement.spacedBy(dimens.spacerXLarge),
        ) {
            items(state.rows, key = { it.habit.id }) { row ->
                HabitCard(row, state.headers, daysFit, dayCallbacks) { onEdit(row.habit) }
            }
        }
    }
}

@Composable
private fun HabitCard(
    row: HabitWeekRow,
    headers: List<HabitDayHeader>,
    daysFit: Boolean,
    dayCallbacks: HabitDayCallbacks,
    onEdit: () -> Unit,
) {
    val dimens = OpenTasksTheme.dimens
    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(dimens.cornerXLarge),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(Modifier.padding(horizontal = dimens.paddingSmall, vertical = dimens.paddingMedium)) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = dimens.paddingMedium),
                horizontalArrangement = Arrangement.spacedBy(dimens.spacerLarge),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                HabitTitle(row.habit, onEdit, Modifier.weight(1f))
                HabitTimeOfDayTag(row.habit.timeOfDay)
                HabitProgressDots(row)
            }
            Row(if (daysFit) Modifier.fillMaxWidth() else Modifier.horizontalScroll(rememberScrollState())) {
                row.days.forEachIndexed { index, day ->
                    Column(
                        if (daysFit) Modifier.weight(1f) else Modifier,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        HabitDayTitle(calendarWeekdayNarrow(index), day.isToday)
                        HabitDayButton(row.habit.id, day, habitDayLabel(row.habit, headers[index]), dayCallbacks)
                    }
                }
            }
        }
    }
}

@Composable
private fun HabitTitle(habit: Habit, onEdit: () -> Unit, modifier: Modifier) {
    val dimens = OpenTasksTheme.dimens
    Row(
        modifier
            .clickable(onClickLabel = stringResource(Res.string.habit_edit), onClick = onEdit)
            .heightIn(min = dimens.minimumInteractiveTargetSize),
        horizontalArrangement = Arrangement.spacedBy(dimens.spacerLarge),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (habit.icon.isNotEmpty()) Text(habit.icon, style = MaterialTheme.typography.titleMedium, maxLines = 1)
        Text(habit.title, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun HabitDayTitle(text: String, isToday: Boolean, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier,
        style = MaterialTheme.typography.labelMedium,
        color = if (isToday) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        fontWeight = if (isToday) FontWeight.Bold else FontWeight.Normal,
        textAlign = TextAlign.Center,
        maxLines = 1,
    )
}

@Composable
private fun habitDayLabel(habit: Habit, header: HabitDayHeader): String =
    stringResource(Res.string.habit_day_label, habit.title, header.dateLabel)
