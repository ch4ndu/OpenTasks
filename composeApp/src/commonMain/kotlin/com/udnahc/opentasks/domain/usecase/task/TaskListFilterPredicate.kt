package com.udnahc.opentasks.domain.usecase.task

import com.udnahc.opentasks.data.extensions.startOfDayLocalMillis
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.TaskListFilter
import com.udnahc.opentasks.data.model.TaskOverviewRow
import com.udnahc.opentasks.data.model.TaskPriority
import com.udnahc.opentasks.data.model.TaskStatus
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus

internal class TaskFilterDay(today: LocalDate) {
    val startOfToday: Long = today.startOfDayMillis()
    val startOfTomorrow: Long = today.plus(1, DateTimeUnit.DAY).startOfDayMillis()

    fun isDueToday(deadline: Long?): Boolean =
        deadline != null && deadline >= startOfToday && deadline < startOfTomorrow
    val endOfWeek: Long = today.plus(7, DateTimeUnit.DAY).startOfDayMillis()
}

private fun LocalDate.startOfDayMillis(): Long =
    startOfDayLocalMillis(year, monthNumber, dayOfMonth)

internal fun TaskListFilter.includes(task: Task, day: TaskFilterDay): Boolean =
    includes(day, task.categoryId, task.status, task.deadline, task.completedAt, task.priority, task.isStarred, task.isShortlisted)

/** Overview counts exclude completed tasks, so the completion timestamp is never needed. */
internal fun TaskListFilter.includesUnfinished(task: TaskOverviewRow, day: TaskFilterDay): Boolean =
    task.status != TaskStatus.DONE &&
        includes(day, task.categoryId, task.status, task.deadline, null, task.priority, task.isStarred, task.isShortlisted)

private fun TaskListFilter.includes(
    day: TaskFilterDay,
    categoryId: String,
    status: TaskStatus,
    deadline: Long?,
    completedAt: Long?,
    priority: TaskPriority,
    isStarred: Boolean,
    isShortlisted: Boolean,
): Boolean {
    val isDone = status == TaskStatus.DONE
    return when (this) {
        is TaskListFilter.Category -> categoryId == id
        TaskListFilter.Shortlist -> !isDone && isShortlisted
        TaskListFilter.Starred -> isStarred
        TaskListFilter.Today -> if (isDone) {
            day.isDueToday(completedAt)
        } else {
            deadline != null && deadline < day.startOfTomorrow
        }
        TaskListFilter.Overdue -> !isDone && deadline != null && deadline < day.startOfToday
        TaskListFilter.NoDate -> !isDone && deadline == null
        TaskListFilter.HighPriority -> !isDone && priority == TaskPriority.HIGH
        TaskListFilter.DueThisWeek -> !isDone && deadline != null &&
            deadline >= day.startOfToday && deadline < day.endOfWeek
    }
}
