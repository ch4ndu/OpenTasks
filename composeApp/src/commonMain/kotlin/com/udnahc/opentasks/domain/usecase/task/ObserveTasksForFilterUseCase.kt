package com.udnahc.opentasks.domain.usecase.task

import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.TaskListFilter
import com.udnahc.opentasks.data.repository.TaskRepository
import com.udnahc.opentasks.domain.time.LocalDaySignal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

class ObserveTasksForFilterUseCase(
    private val repository: TaskRepository,
    private val localDaySignal: LocalDaySignal,
) {
    operator fun invoke(filter: TaskListFilter): Flow<List<Task>> =
        filtered(repository.getAllTasks(), filter)

    /** Request HTML only for list previews. Board actions use IDs and the displayed occurrence. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun displayRows(filter: TaskListFilter, includeContent: Boolean): Flow<List<Task>> =
        localDaySignal.dates.flatMapLatest { today ->
            val day = TaskFilterDay(today)
            repository.observeFilterCandidates(filter, today, includeContent).map { rows ->
                rows.mapNotNull { row -> row.toDisplayTask().takeIf { filter.includes(it, day) } }
            }
        }.buffer(0).distinctUntilChanged().flowOn(Dispatchers.Default)

    private fun filtered(source: Flow<List<Task>>, filter: TaskListFilter): Flow<List<Task>> =
        combine(source, localDaySignal.dates) { tasks, today ->
            val day = TaskFilterDay(today)
            tasks.filter { filter.includes(it, day) }
        }
            .flowOn(Dispatchers.Default)
}
