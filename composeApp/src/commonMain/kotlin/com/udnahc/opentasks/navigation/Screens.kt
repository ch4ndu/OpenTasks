package com.udnahc.opentasks.navigation

import com.udnahc.opentasks.data.model.AppConstants
import com.udnahc.opentasks.data.model.CountdownType
import com.udnahc.opentasks.data.model.TaskListFilter
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
sealed class Screen : NavClass() {
    @Serializable
    data object Matrix : Screen()
    @Serializable
    data object TaskList : Screen()
    @Serializable
    data class TaskListDestination(val filter: TaskListFilter) : Screen()
    @Serializable
    data object Calendar : Screen()
    @Serializable
    data object WeeklyReview : Screen()
    @Serializable
    data object Logbook : Screen()
    @Serializable
    data class BulkTasks(val filter: TaskListFilter? = null) : Screen()
    @Serializable
    data class NoteTasks(val noteId: String) : Screen()
    @Serializable
    data object Notes : Screen()
    @Serializable
    data class QuadrantDetail(val priorityOrdinal: Int) : Screen()
    @Serializable
    data class CreateTask(
        val priorityOrdinal: Int = 0,
        val categoryId: String = AppConstants.DEFAULT_INBOX_ID,
        val day: Int = 0,
        val month: Int = 0,
        val year: Int = 0,
        val title: String = "",
        val description: String = "",
        val url: String = "",
        val sourceNoteId: String? = null,
    ) : Screen()

    @Serializable
    data class QuickAddTask(
        val priorityOrdinal: Int = 0,
        val categoryId: String = AppConstants.DEFAULT_INBOX_ID,
        val day: Int = 0,
        val month: Int = 0,
        val year: Int = 0,
    ) : Screen()

    @Serializable
    data class EditTask(val taskId: String) : Screen()
    @Serializable
    data object Settings : Screen()
    // Back stacks saved before Habits joined this tab still use the old name.
    @SerialName("com.udnahc.opentasks.navigation.Screen.Countdown")
    @Serializable
    data object Track : Screen()
    @Serializable
    data class CreateCountdown(val typeOrdinal: Int = CountdownType.COUNTDOWN.ordinal) : Screen()
    @Serializable
    data class CountdownDetail(val countdownId: String) : Screen()
    @Serializable
    data class EditCountdown(val countdownId: String) : Screen()
}

fun Screen.CreateTask.asQuickAddTask(): Screen.QuickAddTask = Screen.QuickAddTask(
    priorityOrdinal = priorityOrdinal,
    categoryId = categoryId,
    day = day,
    month = month,
    year = year,
)
