package com.udnahc.opentasks.domain.usecase.attachment

import com.udnahc.opentasks.data.model.AttachmentSummary
import com.udnahc.opentasks.data.repository.AttachmentRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

class ObserveTaskImageSummariesUseCase(
    private val repository: AttachmentRepository,
) {
    operator fun invoke(): Flow<Map<String, AttachmentSummary>> =
        repository.observeTaskImageSummaries()
            .map { summaries -> summaries.associateBy { it.ownerId } }
            .flowOn(Dispatchers.Default)

    operator fun invoke(ownerIds: Set<String>): Flow<Map<String, AttachmentSummary>> =
        repository.observeTaskImageSummaries()
            .map { summaries -> summaries.asSequence().filter { it.ownerId in ownerIds }.associateBy { it.ownerId } }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)
}
