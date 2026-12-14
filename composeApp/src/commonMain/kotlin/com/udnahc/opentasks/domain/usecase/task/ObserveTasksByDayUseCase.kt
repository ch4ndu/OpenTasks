package com.udnahc.opentasks.domain.usecase.task

import com.udnahc.opentasks.data.extensions.dayKey
import com.udnahc.opentasks.data.model.CalendarTaskSpan
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.repository.TaskRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

class ObserveTasksByDayUseCase(private val repository: TaskRepository) {
    /** Group only by original start. Windowing and continuation clipping belong to the calendar. */
    fun displayRows(): Flow<Map<Long, List<Task>>> =
        repository.observeCalendarTasks().map { rows ->
            rows.groupBy({ dayKey(it.deadline) }, { it.toDisplayTask() })
        }.flowOn(Dispatchers.Default)

    fun occupancy(): Flow<List<CalendarTaskSpan>> = repository.observeCalendarSpans()

    operator fun invoke(): Flow<Map<Long, List<Task>>> =
        repository.getAllTasks().map { list ->
            list.mapNotNull { task -> task.deadline?.let { dl -> dayKey(dl) to task } }
                .groupBy({ it.first }, { it.second })
        }.flowOn(Dispatchers.Default)
}
