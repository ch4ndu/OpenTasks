package com.udnahc.opentasks.ui.screens.habit

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import com.udnahc.opentasks.domain.usecase.habit.HabitDay
import com.udnahc.opentasks.ui.theme.OpenTasksTheme
import opentasks.composeapp.generated.resources.*
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

private const val FUTURE_DAY_ALPHA = 0.4f

internal class HabitDayCallbacks(
    val onSetChecked: (habitId: String, day: Long, checked: Boolean) -> Unit,
    val onAddOne: (habitId: String, day: Long) -> Unit,
    val onRemoveOne: (habitId: String, day: Long) -> Unit,
)

@Composable
internal fun HabitDayButton(
    habitId: String,
    day: HabitDay,
    label: String,
    callbacks: HabitDayCallbacks,
    modifier: Modifier = Modifier,
) {
    val cell = modifier
        .size(OpenTasksTheme.dimens.minimumInteractiveTargetSize)
        .alpha(if (day.isFuture) FUTURE_DAY_ALPHA else 1f)
        .clip(CircleShape)
    if (day.target == 1) {
        HabitCheckbox(day, label, cell) { callbacks.onSetChecked(habitId, day.day, it) }
    } else {
        HabitCounter(
            day = day,
            label = label,
            onAddOne = { callbacks.onAddOne(habitId, day.day) },
            onRemoveOne = { callbacks.onRemoveOne(habitId, day.day) },
            modifier = cell,
        )
    }
}

@Composable
private fun HabitCheckbox(day: HabitDay, label: String, modifier: Modifier, onCheckedChange: (Boolean) -> Unit) {
    Box(
        modifier
            .toggleable(day.isMet, enabled = !day.isFuture, role = Role.Checkbox, onValueChange = onCheckedChange)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Checkbox(checked = day.isMet, onCheckedChange = null)
    }
}

@Composable
private fun HabitCounter(
    day: HabitDay,
    label: String,
    onAddOne: () -> Unit,
    onRemoveOne: () -> Unit,
    modifier: Modifier,
) {
    val countLabel = stringResource(Res.string.habit_day_count, day.count, day.target)
    Box(
        modifier
            .onSecondaryClick(enabled = !day.isFuture, onClick = onRemoveOne)
            .combinedClickable(
                enabled = !day.isFuture,
                role = Role.Button,
                onClickLabel = stringResource(Res.string.habit_add_one),
                onLongClickLabel = stringResource(Res.string.habit_remove_one),
                onLongClick = onRemoveOne,
                onClick = onAddOne,
            )
            .semantics {
                contentDescription = label
                stateDescription = countLabel
            },
        contentAlignment = Alignment.Center,
    ) {
        CircularProgressIndicator(
            progress = { (day.count.toFloat() / day.target).coerceAtMost(1f) },
            modifier = Modifier.size(OpenTasksTheme.dimens.touchTargetLarge),
            strokeWidth = OpenTasksTheme.dimens.dividerThick,
            trackColor = MaterialTheme.colorScheme.outline,
        )
        when {
            day.count == day.target -> Icon(
                painterResource(Res.drawable.ic_check),
                contentDescription = null,
                modifier = Modifier.size(OpenTasksTheme.dimens.iconDefault),
                tint = MaterialTheme.colorScheme.primary,
            )
            day.count > 0 -> Text(
                "${day.count}/${day.target}",
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun Modifier.onSecondaryClick(enabled: Boolean, onClick: () -> Unit): Modifier {
    val currentOnClick by rememberUpdatedState(onClick)
    return pointerInput(enabled) {
        if (!enabled) return@pointerInput
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) {
                    event.changes.forEach { it.consume() }
                    currentOnClick()
                }
            }
        }
    }
}
