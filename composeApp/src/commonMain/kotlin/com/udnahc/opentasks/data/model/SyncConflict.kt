package com.udnahc.opentasks.data.model

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import com.udnahc.opentasks.domain.action.task.ConflictChoice
import com.udnahc.opentasks.domain.action.task.ConflictDecision
import com.udnahc.opentasks.domain.action.task.ConflictField
import com.udnahc.opentasks.domain.action.task.TaskConflict
import com.udnahc.opentasks.domain.action.task.isTaskImage
import kotlinx.serialization.Serializable

@Serializable
internal data class TaskReview(
    val owner: SyncOwner,
    val conflict: TaskConflict,
    val choices: Map<ConflictField, ConflictChoice> = emptyMap(),
) {
    init {
        require(owner.ownerId == conflict.ownerId && conflict.generation >= 0)
        require(!conflict.mine.isDeleted && conflict.deleted == conflict.synced.isDeleted)
        require(conflict.attachments.all { it.isTaskImage(conflict.mine.id) })
        require(choices.keys.all { !conflict.deleted && it in conflict.fields })
    }

    fun decisions(): List<ConflictDecision> = choices.map { (field, choice) ->
        ConflictDecision(conflict, field, choice)
    }

    fun row() = SyncConflict(owner, conflict.mine.id, conflict.generation, syncStateJson.encodeToString(this))
}

@Entity(tableName = "sync_conflicts", primaryKeys = ["owner", "taskId", "generation"])
data class SyncConflict(val owner: SyncOwner, val taskId: String, val generation: Long, val snapshot: String) {
    internal fun review(): TaskReview = syncStateJson.decodeFromString<TaskReview>(snapshot).also {
        require(it.owner == owner && it.conflict.mine.id == taskId && it.conflict.generation == generation)
    }
}

// Exact path lookup stays independent of JSON escaping and survives deletion of the original task.
@Entity(
    tableName = "sync_conflict_files",
    primaryKeys = ["owner", "taskId", "generation", "path"],
    indices = [Index("path")],
    foreignKeys = [
        ForeignKey(
            entity = SyncConflict::class,
            parentColumns = ["owner", "taskId", "generation"],
            childColumns = ["owner", "taskId", "generation"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class SyncConflictFile(val owner: SyncOwner, val taskId: String, val generation: Long, val path: String)
