package com.udnahc.opentasks.ui.theme

import androidx.compose.ui.graphics.Color
import com.udnahc.opentasks.data.model.TaskPriority

// Primary
val PrimaryBlue = Color(0xFF4772FA)

// Priority colors (shared across themes)
val PriorityHigh = Color(0xFFFF5F68)       // Red — Urgent & Important
val PriorityMedium = Color(0xFFFFB000)     // Amber — Not Urgent & Important
val PriorityLow = Color(0xFF4772FA)        // Blue — Urgent & Unimportant
val PriorityNone = Color(0xFF0CCE9C)       // Green — Not Urgent & Unimportant

// Star
val StarGold = Color(0xFFFFB000)

// Accent
val AccentOrange = Color(0xFFFF5F68)

// Date text color
val DateOrange = Color(0xFFE13E39)

// Completed task text
val CompletedTextColor = Color(0xFF808080)

// Dark theme
val DarkBackground = Color(0xFF010101)
val DarkSurface = Color(0xFF1C1C1C)
val DarkSurfaceVariant = Color(0xFF2C2C2C)
val OnDarkBackground = Color(0xFFE0E0E0)
val OnDarkSurfaceVariant = Color(0xFF9E9E9E)

// Light theme
val LightBackground = Color(0xFFF5F5F5)
val LightSurface = Color(0xFFFFFFFF)
val LightSurfaceVariant = Color(0xFFEEEEEE)
val OnLightBackground = Color(0xFF1A1A1A)
val OnLightSurfaceVariant = Color(0xFF757575)

// Reimagined Dark theme
val ReimaginedDarkPrimary = Color(0xFFB6C7FF)
val ReimaginedDarkOnPrimary = Color(0xFF122858)
val ReimaginedDarkPrimaryContainer = Color(0xFF27365C)
val ReimaginedDarkOnPrimaryContainer = Color(0xFFDDE5FF)
val ReimaginedDarkBackground = Color(0xFF111318)
val ReimaginedDarkSurface = Color(0xFF191C23)
val ReimaginedDarkSurfaceVariant = Color(0xFF222734)
val ReimaginedDarkOnSurface = Color(0xFFE5E8F2)
val ReimaginedDarkOnSurfaceVariant = Color(0xFFAEB7CA)

// Reimagined Light theme
val ReimaginedLightPrimary = Color(0xFF3555AB)
val ReimaginedLightPrimaryContainer = Color(0xFFE5EBFF)
val ReimaginedLightOnPrimaryContainer = Color(0xFF2D4685)
val ReimaginedLightBackground = Color(0xFFF6F7FB)
val ReimaginedLightSurfaceVariant = Color(0xFFEDF0F8)
val ReimaginedLightOnSurface = Color(0xFF202534)
val ReimaginedLightOnSurfaceVariant = Color(0xFF596174)

// Kanban status colors
val KanbanInProgressOrange = Color(0xFFFF9800)
val KanbanDoneGreen = Color(0xFF4CAF50)

// ── Shared priority color mapping ──────────────────────────────────────────

fun priorityColor(priority: TaskPriority): Color = when (priority) {
    TaskPriority.HIGH -> PriorityHigh
    TaskPriority.MEDIUM -> PriorityMedium
    TaskPriority.LOW -> PriorityLow
    TaskPriority.NONE -> PriorityNone
}

fun kanbanStatusColor(status: com.udnahc.opentasks.data.model.TaskStatus): Color = when (status) {
    com.udnahc.opentasks.data.model.TaskStatus.TODO -> PrimaryBlue
    com.udnahc.opentasks.data.model.TaskStatus.IN_PROGRESS -> KanbanInProgressOrange
    com.udnahc.opentasks.data.model.TaskStatus.DONE -> KanbanDoneGreen
}
