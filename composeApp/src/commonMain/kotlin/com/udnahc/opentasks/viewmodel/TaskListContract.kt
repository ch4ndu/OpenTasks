package com.udnahc.opentasks.viewmodel

import com.udnahc.opentasks.data.model.AttachmentSummary
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.TaskListViewMode
import com.udnahc.opentasks.data.model.TaskSortOption
import com.udnahc.opentasks.data.model.TaskStatus
import com.udnahc.opentasks.domain.action.task.TaskCompletionChoice
import com.udnahc.opentasks.domain.action.task.TaskCompletionHandler
import com.udnahc.opentasks.domain.usecase.attachment.ObserveTaskImageSummariesUseCase
import com.udnahc.opentasks.domain.usecase.task.sortedFor
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

sealed interface TaskListIntent {
    data object Retry : TaskListIntent
    data class SetSortOption(val option: TaskSortOption) : TaskListIntent
    data class SetViewMode(val mode: TaskListViewMode) : TaskListIntent
    data class ToggleComplete(val task: Task) : TaskListIntent
    data class ToggleStar(val task: Task) : TaskListIntent
    data class MoveToStatus(val task: Task, val status: TaskStatus) : TaskListIntent
    data class ResolveSeries(val response: TaskSeriesResponse) : TaskListIntent
    data class ConsumeFailure(val event: TaskMutationFailureEvent) : TaskListIntent
}

enum class TaskListLoadState { LOADING, READY, ERROR }

data class TaskListState(
    val loadState: TaskListLoadState = TaskListLoadState.LOADING,
    val viewMode: TaskListViewMode = TaskListViewMode.LIST,
    val sortOption: TaskSortOption = TaskSortOption.RECENTLY_UPDATED,
    val categoryName: String = "",
    val listProjection: TaskListViewModel.ListProjection = TaskListViewModel.ListProjection(),
    val tasksByStatus: Map<TaskStatus, List<Task>> = emptyMap(),
    val dueText: Map<String, String> = emptyMap(),
    val previews: Map<String, String> = emptyMap(),
    val images: Map<String, AttachmentSummary> = emptyMap(),
)

data class TaskSeriesResponse(val choice: TaskCompletionChoice, val decision: Decision) {
    enum class Decision { OCCURRENCE, SERIES, DISMISS }
}

internal fun TaskCompletionHandler.resolve(response: TaskSeriesResponse) {
    if (taskPendingSeriesChoice.value !== response.choice) return
    when (response.decision) {
        TaskSeriesResponse.Decision.OCCURRENCE -> completeOccurrence()
        TaskSeriesResponse.Decision.SERIES -> completeSeries()
        TaskSeriesResponse.Decision.DISMISS -> dismissSeriesChoice()
    }
}

internal fun boardColumns(tasks: List<Task>, sort: TaskSortOption? = null): Map<TaskStatus, List<Task>> {
    val groups = tasks.groupBy { it.status }
    return TaskStatus.entries.associateWith { status ->
        val column = groups[status].orEmpty()
        if (sort == null) column else column.sortedFor(sort)
    }
}

// Membership changes must retire old rows even when the image source stays silent.
internal fun <T : Any> Flow<T>.withTaskImages(
    observe: ObserveTaskImageSummariesUseCase,
    ownerIds: (T) -> Set<String>,
    attach: (T, Map<String, AttachmentSummary>) -> T,
): Flow<T> = combine(observe()) { rows, summaries ->
    val images = buildMap {
        for (id in ownerIds(rows)) {
            summaries[id]?.let { put(id, it) }
        }
    }
    attach(rows, images)
}.distinctUntilChanged()
