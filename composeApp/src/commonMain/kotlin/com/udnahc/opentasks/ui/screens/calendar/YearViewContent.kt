package com.udnahc.opentasks.ui.screens.calendar

import com.udnahc.opentasks.ui.theme.isReimagined
import com.udnahc.opentasks.ui.theme.WindowSizeCategory
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import com.udnahc.opentasks.ui.theme.OpenTasksTheme

// ═══════════════════════════════════════════════════════════════════════════
//  YEAR VIEW
// ═══════════════════════════════════════════════════════════════════════════

@Composable
internal fun YearViewContent(
    pagerState: PagerState,
    centreIndex: Int,
    todayYear: Int,
    todayMonth: Int,
    todayDay: Int,
    taskDayKeys: Set<Long>,
    topBarHeight: Dp,
    navBarHeight: Dp,
    onMonthClick: (Int, Int) -> Unit,
) {
    val dimens = OpenTasksTheme.dimens
    HorizontalPager(
        state = pagerState,
        modifier = Modifier
            .fillMaxSize()
            .padding(top = topBarHeight),
    ) { page ->
        val year = todayYear + (page - centreIndex)
        val columns = if (!isReimagined) 3 else when (OpenTasksTheme.windowSizeCategory) {
            WindowSizeCategory.COMPACT -> 2
            WindowSizeCategory.MEDIUM -> 3
            WindowSizeCategory.EXPANDED -> 4
        }
        LazyVerticalGrid(
            columns = GridCells.Fixed(columns),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = dimens.paddingMedium,
                end = dimens.paddingMedium,
                bottom = navBarHeight + dimens.fabAreaBottom + dimens.paddingXLarge + dimens.spacerLarge,
            ),
            horizontalArrangement = Arrangement.spacedBy(dimens.spacerLarge),
            verticalArrangement = Arrangement.spacedBy(dimens.spacerLarge),
        ) {
            items(count = 12, key = { index -> year * 12 + index }) { index ->
                val month = index + 1
                MiniMonthCard(
                    year = year,
                    month = month,
                    todayYear = todayYear,
                    todayMonth = todayMonth,
                    todayDay = todayDay,
                    taskDayKeys = taskDayKeys,
                    onClick = { onMonthClick(year, month) },
                )
            }
        }
    }
}

@Composable
internal fun MiniMonthCard(
    year: Int,
    month: Int,
    todayYear: Int,
    todayMonth: Int,
    todayDay: Int,
    taskDayKeys: Set<Long>,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val dimens = OpenTasksTheme.dimens

    Card(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(dimens.cornerXLarge),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
    ) {
        Column(
            modifier = Modifier.padding(dimens.paddingMedium),
        ) {
            MiniCalendarGrid(
                year = year,
                month = month,
                todayYear = todayYear,
                todayMonth = todayMonth,
                todayDay = todayDay,
                taskDayKeys = taskDayKeys,
                onDayClick = null,
                showMonthHeader = true,
                useAspectRatioCells = true,
            )
        }
    }
}
