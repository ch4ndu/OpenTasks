package com.udnahc.opentasks.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.udnahc.opentasks.data.model.LinkedTaskRow
import com.udnahc.opentasks.data.model.Note
import com.udnahc.opentasks.domain.time.LocalDaySignal
import com.udnahc.opentasks.domain.usecase.category.ObserveAllCategoriesUseCase
import com.udnahc.opentasks.domain.usecase.note.ObserveNoteByIdUseCase
import com.udnahc.opentasks.domain.usecase.task.ObserveLinkedTasksUseCase
import com.udnahc.opentasks.domain.usecase.task.TaskDueTextProvider
import com.udnahc.opentasks.domain.usecase.task.TaskRowProjector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.*

sealed interface NoteTasksIntent {
    data object Retry : NoteTasksIntent
}

data class NoteTasksState(
    val loading: Boolean = true,
    val note: Note? = null,
    val rows: List<WorkflowTaskRow> = emptyList(),
    val error: Boolean = false,
)

@OptIn(ExperimentalCoroutinesApi::class)
class NoteTasksViewModel(
    noteId: String,
    note: ObserveNoteByIdUseCase,
    tasks: ObserveLinkedTasksUseCase,
    categories: ObserveAllCategoriesUseCase,
    due: TaskDueTextProvider,
    day: LocalDaySignal,
) : ViewModel() {
    private val readGeneration = MutableStateFlow(0L)

    val state = readGeneration.flatMapLatest {
        flow {
            emit(NoteTasksState())
            val projector = TaskRowProjector(due)
            val linked = tasks(noteId).map { linkedTasks ->
                // Local update order can differ from UTC order during a repeated hour.
                linkedTasks.sortedByDescending { it.updatedAt }.map(LinkedTaskRow::toDisplayTask)
            }
            val rows = combine(linked, categories(), day.formattingContexts { due.formattingContextKey }) { items, lists, context ->
                projector.workflowRows(items, lists, context)
            }
            emitAll(combine(note(noteId), rows) { source, projected ->
                NoteTasksState(loading = false, note = source, rows = projected)
            })
        }.catch { error ->
            if (error is CancellationException) throw error
            emit(NoteTasksState(loading = false, error = true))
        }
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000, 0), NoteTasksState())

    fun onIntent(intent: NoteTasksIntent) {
        when (intent) {
            NoteTasksIntent.Retry -> readGeneration.update { it + 1 }
        }
    }
}
