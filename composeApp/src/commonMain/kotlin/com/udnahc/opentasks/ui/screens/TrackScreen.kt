package com.udnahc.opentasks.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import com.udnahc.opentasks.ui.theme.OpenTasksTheme
import com.udnahc.opentasks.ui.theme.isReimagined
import opentasks.composeapp.generated.resources.Res
import opentasks.composeapp.generated.resources.countdown_new
import opentasks.composeapp.generated.resources.countdowns
import opentasks.composeapp.generated.resources.habit_add
import opentasks.composeapp.generated.resources.habits
import opentasks.composeapp.generated.resources.track
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

internal enum class TrackSection(val title: StringResource, val addLabel: StringResource) {
    HABITS(Res.string.habits, Res.string.habit_add),
    COUNTDOWNS(Res.string.countdowns, Res.string.countdown_new),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TrackScreen(
    section: TrackSection,
    onSectionSelected: (TrackSection) -> Unit,
    onAdd: () -> Unit,
    onSettingsClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        OpenTasksTopBar(
            title = if (isReimagined) "" else stringResource(Res.string.track),
            actions = {
                if (isReimagined) ReimaginedAddButton(onAdd, section.addLabel)
                OpenTasksSettingsButton(onClick = onSettingsClick)
            },
        )
        PrimaryTabRow(
            selectedTabIndex = section.ordinal,
            containerColor = MaterialTheme.colorScheme.background,
        ) {
            TrackSection.entries.forEach { candidate ->
                Tab(
                    selected = candidate == section,
                    onClick = { onSectionSelected(candidate) },
                    text = { Text(stringResource(candidate.title)) },
                    unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Box(Modifier.weight(1f)) { content() }
    }
}

/** Clears the overlaid bottom bar, plus the Classic add button. */
@Composable
internal fun trackListBottomPadding(): Dp {
    val dimens = OpenTasksTheme.dimens
    val navigationBar = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    return navigationBar + dimens.fabAreaBottom + if (isReimagined) dimens.paddingXLarge else dimens.fabBottomPadding
}
