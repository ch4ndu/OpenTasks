package com.udnahc.opentasks.viewmodel

import com.udnahc.opentasks.data.model.AttachmentSummary
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.TaskListViewMode
import com.udnahc.opentasks.data.model.TaskPriority
import com.udnahc.opentasks.data.model.TaskStatus

enum class MatrixSurface {
    CLASSIC_OVERVIEW,
    REIMAGINED_OVERVIEW,
    CLASSIC_DETAIL,
    REIMAGINED_DETAIL,
}

sealed interface MatrixIntent {
    data object Retry : MatrixIntent
    data class SetActiveSurface(val surface: MatrixSurface?) : MatrixIntent
    data class SelectPriority(val priority: TaskPriority) : MatrixIntent
    data class SetViewMode(val mode: TaskListViewMode) : MatrixIntent
    data class ToggleComplete(
        val task: Task,
        val surface: MatrixSurface? = null,
        val priority: TaskPriority? = null,
    ) : MatrixIntent
    data class ToggleStar(
        val task: Task,
        val surface: MatrixSurface? = null,
        val priority: TaskPriority? = null,
    ) : MatrixIntent
    data class MoveToStatus(
        val task: Task,
        val status: TaskStatus,
        val surface: MatrixSurface? = null,
        val priority: TaskPriority? = null,
    ) : MatrixIntent
    data class ResolveSeries(
        val response: TaskSeriesResponse,
        val surface: MatrixSurface? = null,
        val priority: TaskPriority? = null,
    ) : MatrixIntent
    data class ConsumeFailure(val event: TaskMutationFailureEvent) : MatrixIntent
}

enum class MatrixLoadState { LOADING, READY, ERROR }

data class MatrixState(
    val loadState: MatrixLoadState = MatrixLoadState.LOADING,
    val projections: Map<TaskPriority, MatrixViewModel.PriorityProjection> = emptyMap(),
    val dueText: Map<String, String> = emptyMap(),
    val images: Map<String, AttachmentSummary> = emptyMap(),
    val totalCount: Int = 0,
)

data class QuadrantState(
    val priority: TaskPriority = TaskPriority.HIGH,
    val viewMode: TaskListViewMode = TaskListViewMode.LIST,
    val loadState: MatrixLoadState = MatrixLoadState.LOADING,
    val tasks: List<Task> = emptyList(),
    val categorizedTasks: List<MatrixViewModel.TaskCategoryGroup> = emptyList(),
    val tasksByStatus: Map<TaskStatus, List<Task>> = emptyMap(),
    val categoryNames: Map<String, String> = emptyMap(),
    val dueText: Map<String, String> = emptyMap(),
    val previews: Map<String, String> = emptyMap(),
    val images: Map<String, AttachmentSummary> = emptyMap(),
) {
    internal fun retainDuringRetry(next: QuadrantState): QuadrantState =
        if (priority == next.priority && viewMode == next.viewMode && next.loadState != MatrixLoadState.READY) {
            copy(loadState = next.loadState)
        } else next
}
