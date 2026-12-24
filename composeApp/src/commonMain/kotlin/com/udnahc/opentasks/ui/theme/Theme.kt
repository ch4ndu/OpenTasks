package com.udnahc.opentasks.ui.theme

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.Color
import com.udnahc.opentasks.data.model.UiExperience
import com.udnahc.opentasks.data.model.TextSizePreference
import com.udnahc.opentasks.data.model.ThemeMode

private val DarkColorScheme = darkColorScheme(
    primary = PrimaryBlue,
    onPrimary = OnDarkBackground,
    secondary = AccentOrange,
    onSecondary = OnDarkBackground,
    background = DarkBackground,
    onBackground = OnDarkBackground,
    surface = DarkSurface,
    onSurface = OnDarkBackground,
    surfaceVariant = DarkSurfaceVariant,
    onSurfaceVariant = OnDarkSurfaceVariant,
    error = PriorityHigh,
    onError = OnDarkBackground,
)

private val LightColorScheme = lightColorScheme(
    primary = PrimaryBlue,
    onPrimary = LightBackground,
    secondary = AccentOrange,
    onSecondary = LightBackground,
    background = LightBackground,
    onBackground = OnLightBackground,
    surface = LightSurface,
    onSurface = OnLightBackground,
    surfaceVariant = LightSurfaceVariant,
    onSurfaceVariant = OnLightSurfaceVariant,
    error = PriorityHigh,
    onError = LightBackground,
)

private val ReimaginedDarkColorScheme = DarkColorScheme.copy(
    primary = ReimaginedDarkPrimary,
    onPrimary = ReimaginedDarkOnPrimary,
    primaryContainer = ReimaginedDarkPrimaryContainer,
    onPrimaryContainer = ReimaginedDarkOnPrimaryContainer,
    secondaryContainer = ReimaginedDarkPrimaryContainer,
    onSecondaryContainer = ReimaginedDarkOnPrimaryContainer,
    background = ReimaginedDarkBackground,
    surface = ReimaginedDarkSurface,
    surfaceVariant = ReimaginedDarkSurfaceVariant,
    onSurface = ReimaginedDarkOnSurface,
    onBackground = ReimaginedDarkOnSurface,
    onSurfaceVariant = ReimaginedDarkOnSurfaceVariant,
)

private val ReimaginedLightColorScheme = LightColorScheme.copy(
    primary = ReimaginedLightPrimary,
    primaryContainer = ReimaginedLightPrimaryContainer,
    onPrimaryContainer = ReimaginedLightOnPrimaryContainer,
    secondaryContainer = ReimaginedLightPrimaryContainer,
    onSecondaryContainer = ReimaginedLightOnPrimaryContainer,
    background = ReimaginedLightBackground,
    surface = Color.White,
    surfaceVariant = ReimaginedLightSurfaceVariant,
    onSurface = ReimaginedLightOnSurface,
    onBackground = ReimaginedLightOnSurface,
    onSurfaceVariant = ReimaginedLightOnSurfaceVariant,
)

@Composable
fun OpenTasksTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    uiExperience: UiExperience = UiExperience.CLASSIC,
    textSizePreference: TextSizePreference = TextSizePreference.SMALL,
    content: @Composable () -> Unit,
) {
    val inheritedContentColor = LocalContentColor.current
    val darkTheme = when (themeMode) {
        ThemeMode.SYSTEM -> isInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    BoxWithConstraints {
        val sizeCategory = when {
            maxWidth < 600.dp -> WindowSizeCategory.COMPACT
            maxWidth < 840.dp -> WindowSizeCategory.MEDIUM
            else -> WindowSizeCategory.EXPANDED
        }
        val textSizePreset = when (sizeCategory) {
            WindowSizeCategory.COMPACT -> ResponsiveTextSizePreset.COMPACT
            WindowSizeCategory.MEDIUM -> ResponsiveTextSizePreset.MEDIUM
            WindowSizeCategory.EXPANDED -> ResponsiveTextSizePreset.EXPANDED
        }
        val typography = remember(textSizePreset, textSizePreference, uiExperience) {
            openTasksTypography(textSizePreset, textSizePreference.scale).let { if (uiExperience == UiExperience.REIMAGINED) it.withSansSerif() else it }
        }
        val extendedTypography = remember(textSizePreset, textSizePreference, uiExperience) {
            openTasksExtendedTypography(textSizePreset, textSizePreference.scale).let { if (uiExperience == UiExperience.REIMAGINED) it.withSansSerif() else it }
        }
        val dimensions = remember(sizeCategory) {
            when (sizeCategory) {
                WindowSizeCategory.COMPACT -> compactDimensions()
                WindowSizeCategory.MEDIUM -> mediumDimensions()
                WindowSizeCategory.EXPANDED -> expandedDimensions()
            }
        }

        CompositionLocalProvider(
            LocalUiExperience provides uiExperience,
            LocalOpenTasksTypography provides extendedTypography,
            LocalOpenTasksDimensions provides dimensions,
            LocalWindowSizeCategory provides sizeCategory,
        ) {
            MaterialTheme(
                colorScheme = when {
                    uiExperience == UiExperience.CLASSIC -> if (darkTheme) DarkColorScheme else LightColorScheme
                    darkTheme -> ReimaginedDarkColorScheme
                    else -> ReimaginedLightColorScheme
                },
                typography = typography,
                content = {
                    CompositionLocalProvider(
                        LocalContentColor provides if (uiExperience == UiExperience.REIMAGINED) MaterialTheme.colorScheme.onBackground else inheritedContentColor,
                        content = content,
                    )
                },
            )
        }
    }
}

object OpenTasksTheme {
    val typography: OpenTasksExtendedTypography
        @Composable
        get() = LocalOpenTasksTypography.current

    val dimens: OpenTasksDimensions
        @Composable
        get() = LocalOpenTasksDimensions.current

    val windowSizeCategory: WindowSizeCategory
        @Composable
        get() = LocalWindowSizeCategory.current
}
