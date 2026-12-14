package com.udnahc.opentasks.data.repository

import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.TaskFormData
import com.udnahc.opentasks.data.model.TaskReview
import com.udnahc.opentasks.domain.action.task.ConflictDecision
import com.udnahc.opentasks.domain.action.task.RecoveredTask
import kotlinx.coroutines.flow.Flow

internal interface ConflictRepository {
    fun observe(): Flow<List<TaskReview>>

    // A true result includes a durable offline choice awaiting server confirmation.
    suspend fun decide(expected: TaskReview, decision: ConflictDecision): Boolean
    suspend fun discard(expected: TaskReview): Boolean
    suspend fun prepareCopy(expected: TaskReview): RecoveredTask?

    // Return the fresh task only after its children and draft consumption commit together.
    suspend fun saveCopy(expected: TaskReview, copy: RecoveredTask, form: TaskFormData): Task?
}
