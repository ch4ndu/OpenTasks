package com.udnahc.opentasks.domain.action.account

import com.udnahc.opentasks.data.model.TaskReview
import com.udnahc.opentasks.data.repository.ConflictRepository
import com.udnahc.opentasks.domain.action.task.ConflictDecision

internal class ResolveSyncConflictAction(private val repository: ConflictRepository) {
    suspend operator fun invoke(expected: TaskReview, decision: ConflictDecision): Boolean {
        if (expected.conflict != decision.conflict || decision.field in expected.choices) return false
        return repository.decide(expected, decision)
    }

    suspend fun discard(expected: TaskReview): Boolean =
        expected.conflict.deleted && repository.discard(expected)
}
