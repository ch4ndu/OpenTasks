package com.udnahc.opentasks.ui.screens.habit

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import com.udnahc.opentasks.data.model.HabitTimeOfDay
import com.udnahc.opentasks.domain.usecase.habit.HabitWeekRow
import com.udnahc.opentasks.ui.theme.OpenTasksTheme
import com.udnahc.opentasks.ui.theme.PriorityLow
import com.udnahc.opentasks.ui.theme.PriorityMedium
import com.udnahc.opentasks.ui.theme.PriorityNone
import opentasks.composeapp.generated.resources.*
import org.jetbrains.compose.resources.stringResource

private const val TAG_BACKGROUND_ALPHA = 0.25f

@Composable
internal fun habitTimeOfDayLabel(timeOfDay: HabitTimeOfDay): String = stringResource(when (timeOfDay) {
    HabitTimeOfDay.NONE -> Res.string.habit_when_none
    HabitTimeOfDay.MORNING -> Res.string.habit_when_morning
    HabitTimeOfDay.DAYTIME -> Res.string.habit_when_daytime
    HabitTimeOfDay.EVENING -> Res.string.habit_when_evening
})

@Composable
internal fun HabitTimeOfDayTag(timeOfDay: HabitTimeOfDay, modifier: Modifier = Modifier) {
    val color = when (timeOfDay) {
        HabitTimeOfDay.NONE -> return
        HabitTimeOfDay.MORNING -> PriorityMedium
        HabitTimeOfDay.DAYTIME -> PriorityNone
        HabitTimeOfDay.EVENING -> PriorityLow
    }
    val dimens = OpenTasksTheme.dimens
    Surface(
        modifier,
        shape = RoundedCornerShape(dimens.cornerLarge),
        color = color.copy(alpha = TAG_BACKGROUND_ALPHA),
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Text(
            habitTimeOfDayLabel(timeOfDay),
            modifier = Modifier.padding(horizontal = dimens.paddingMedium, vertical = dimens.paddingTiny),
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
        )
    }
}

@Composable
internal fun HabitProgressDots(row: HabitWeekRow, modifier: Modifier = Modifier) {
    val dimens = OpenTasksTheme.dimens
    val summary = stringResource(Res.string.habit_days_met, row.daysMet)
    Row(
        modifier.clearAndSetSemantics { contentDescription = summary },
        horizontalArrangement = Arrangement.spacedBy(dimens.spacerSmall),
    ) {
        row.days.forEach { day ->
            val dot = Modifier.size(dimens.habitProgressDotSize)
            Box(
                if (day.isMet) dot.background(MaterialTheme.colorScheme.primary, CircleShape)
                else dot.border(dimens.dividerMedium, MaterialTheme.colorScheme.outline, CircleShape)
            )
        }
    }
}
