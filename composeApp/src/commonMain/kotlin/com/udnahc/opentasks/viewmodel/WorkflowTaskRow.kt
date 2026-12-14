package com.udnahc.opentasks.viewmodel

import com.udnahc.opentasks.data.model.Category
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.domain.usecase.task.TaskDueStyle
import com.udnahc.opentasks.domain.usecase.task.TaskRowProjector

data class WorkflowTaskRow(val task: Task, val detail: String)

internal suspend fun TaskRowProjector.workflowRows(
    tasks: List<Task>,
    categories: List<Category>,
    context: String,
): List<WorkflowTaskRow> {
    val names = categories.associate { it.id to it.name }
    val labels = project(tasks, TaskDueStyle.LIST, context, includePreviews = false).dueTexts
    return tasks.map { task ->
        val due = labels[task.id]?.takeIf { it.isNotBlank() }
        WorkflowTaskRow(task, listOfNotNull(names[task.categoryId], due).joinToString(" · "))
    }
}
