package com.udnahc.opentasks.domain.usecase.task

import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.TaskListRow
import com.udnahc.opentasks.data.repository.TaskRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

class ObserveAllTasksUseCase(private val repository: TaskRepository) {
    operator fun invoke() = repository.getAllTasks()

    /** Weekly review and bulk rows only. Task actions reread persisted truth by ID. */
    fun displayRows(): Flow<List<Task>> = repository.displayRows(includeContent = false)
}

internal fun TaskRepository.displayRows(includeContent: Boolean, includeSyncState: Boolean = false): Flow<List<Task>> =
    observeTaskListRows(includeContent, includeSyncState)
        .map { rows -> rows.map(TaskListRow::toDisplayTask) }
        .flowOn(Dispatchers.Default)
