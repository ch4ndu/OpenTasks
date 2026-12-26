package com.udnahc.opentasks.domain.usecase.account

import com.udnahc.opentasks.data.model.AppConstants
import com.udnahc.opentasks.data.model.SyncOwner
import com.udnahc.opentasks.data.model.TaskReview
import com.udnahc.opentasks.data.repository.ConflictRepository
import com.udnahc.opentasks.domain.action.task.ConflictDisplay
import com.udnahc.opentasks.domain.action.task.ConflictField
import com.udnahc.opentasks.domain.action.task.TaskConflict
import com.udnahc.opentasks.domain.usecase.category.ObserveAllCategoriesUseCase
import com.udnahc.opentasks.domain.usecase.note.ObserveNoteByIdUseCase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

internal data class ReviewNames(
    val categories: Map<String, String> = emptyMap(),
    val notes: Map<String, String?> = emptyMap(),
)

internal class ObserveSyncConflictsUseCase(
    private val repository: ConflictRepository,
    private val observeCategories: ObserveAllCategoriesUseCase,
    private val observeNote: ObserveNoteByIdUseCase,
) {
    operator fun invoke(owner: SyncOwner): Flow<List<TaskReview>> =
        repository.observe()
            .map { rows -> rows.filter { it.owner == owner } }
            .distinctUntilChanged()

    suspend fun displayConflict(review: TaskReview): TaskConflict =
        repository.displayConflict(review)

    suspend fun displayReview(review: TaskReview): ConflictDisplay =
        repository.displayReview(review)

    fun names(conflict: TaskConflict): Flow<ReviewNames> {
        val tasks = if (conflict.deleted) listOf(conflict.mine)
            else listOf(conflict.original, conflict.synced, conflict.mine)
        val ids = tasks.map { it.categoryId }.toSet() - AppConstants.DEFAULT_INBOX_ID
        val showCategory = conflict.deleted || ConflictField.CATEGORY in conflict.fields
        val categories: Flow<Map<String, String>> = if (ids.isEmpty() || !showCategory) {
            flowOf(emptyMap())
        } else observeCategories().map { rows ->
            rows.filter { !it.isDeleted && it.id in ids }.associate { it.id to it.name }
        }
        val noteIds = tasks.mapNotNull { it.sourceNoteId }.distinct()
        val showSource = conflict.deleted || ConflictField.SOURCE in conflict.fields
        val notes: Flow<Map<String, String?>> = if (noteIds.isEmpty() || !showSource) {
            flowOf(emptyMap())
        } else combine(noteIds.map { id -> observeNote(id).map { id to it?.title } }) { it.toMap() }
        return combine(categories, notes, ::ReviewNames)
            .distinctUntilChanged()
    }
}
