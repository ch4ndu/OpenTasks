package com.udnahc.opentasks.domain.usecase.task

import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.TaskListRow
import com.udnahc.opentasks.data.model.TaskPriority
import com.udnahc.opentasks.data.repository.TaskRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

class ObserveTasksByPriorityUseCase(private val repository: TaskRepository) {
    operator fun invoke(): Flow<Map<TaskPriority, List<Task>>> =
        grouped(repository.getAllTasks())

    /** Only quadrant list previews require HTML. */
    fun displayRows(includeContent: Boolean): Flow<Map<TaskPriority, List<Task>>> =
        grouped(repository.displayRows(includeContent, includeSyncState = true))

    fun quadrantRows(priority: TaskPriority, includeContent: Boolean): Flow<List<Task>> =
        repository.observeQuadrantRows(priority, includeContent)
            .map { rows -> rows.map(TaskListRow::toDisplayTask).sortedByStatusAndDeadline() }
            .flowOn(Dispatchers.Default)

    private fun grouped(source: Flow<List<Task>>): Flow<Map<TaskPriority, List<Task>>> = flow {
        var previousInputs = emptyMap<TaskPriority, List<Task>>()
        var previousResults = emptyMap<TaskPriority, List<Task>>()
        source.collect { tasks ->
            val inputs = tasks.groupBy { it.priority }
            val results = inputs.mapValues { (priority, items) ->
                // Stable ties depend on input order, and callbacks need the current sync metadata.
                if (items == previousInputs[priority]) previousResults.getValue(priority)
                else items.sortedByStatusAndDeadline()
            }
            previousInputs = inputs
            previousResults = results
            emit(results)
        }
    }.flowOn(Dispatchers.Default)
}
