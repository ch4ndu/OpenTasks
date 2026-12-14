package com.udnahc.opentasks.domain.usecase.task

import com.udnahc.opentasks.data.model.LinkedTaskRow
import com.udnahc.opentasks.data.model.NoteTaskLink
import com.udnahc.opentasks.data.repository.TaskRepository
import kotlinx.coroutines.flow.Flow

class ObserveActiveTaskIdsUseCase(private val repository: TaskRepository) {
    operator fun invoke(): Flow<Set<String>> = repository.observeActiveTaskIds()
}

class ObserveNoteTaskLinksUseCase(private val repository: TaskRepository) {
    operator fun invoke(): Flow<List<NoteTaskLink>> = repository.observeNoteTaskLinks()
}

class ObserveLinkedTasksUseCase(private val repository: TaskRepository) {
    operator fun invoke(noteId: String): Flow<List<LinkedTaskRow>> = repository.observeLinkedTasks(noteId)
}
