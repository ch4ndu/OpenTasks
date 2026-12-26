package com.udnahc.opentasks.data.model

import androidx.room.Entity
import androidx.room.TypeConverter
import com.udnahc.opentasks.domain.action.task.TaskEdit
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class SyncOwner(val projectId: String, val uid: String, val epoch: Long) {
    init {
        require(projectId.isNotBlank() && uid.isNotBlank() && '/' !in projectId && '/' !in uid && epoch > 0)
    }

    val ownerId: String get() = "$projectId/$uid"
}

class SyncOwnerConverter {
    @TypeConverter
    fun encode(owner: SyncOwner): String = Json.encodeToString(owner)

    @TypeConverter
    fun decode(value: String): SyncOwner = Json.decodeFromString(value)
}

internal val syncStateJson = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
}

// An uncertain attempt can outlive the local edit that started it.
@Entity(tableName = "record_sync_state", primaryKeys = ["owner", "collection", "id"])
data class RecordSyncState(
    val owner: SyncOwner,
    val collection: String,
    val id: String,
    val acknowledgedRevision: Long = 0,
    val acknowledgedSnapshot: String? = null,
    val generation: Long = 0,
    val original: String? = null,
    val pendingOperationId: String? = null,
    val pendingRevision: Long? = null,
    val uncertainOperationId: String? = null,
    val uncertainRevision: Long? = null,
    val uncertainGeneration: Long? = null,
    val uploadVersion: String? = null,
    val downloadVersion: String? = null,
    val cleanupVersions: List<String> = emptyList(),
) {
    init {
        require(collection.isNotBlank() && id.isNotBlank() && generation >= 0 && acknowledgedRevision >= 0)
        require(pendingOperationId == null || pendingOperationId.isNotBlank())
        require(uncertainOperationId == null || uncertainOperationId.isNotBlank())
        require(pendingRevision == null || pendingRevision > 0 && pendingOperationId != null)
        require((uncertainOperationId == null) == (uncertainRevision == null))
        require((uncertainOperationId == null) == (uncertainGeneration == null))
        require(uncertainRevision == null || uncertainRevision > 0)
        require(uncertainGeneration == null || uncertainGeneration in 0..generation)
    }

    // TaskEdit retains the civil baseline, proposal, links and provisional completion together.
    internal fun withEdit(edit: TaskEdit): RecordSyncState {
        require(collection == "tasks" && edit.base.ownerId == owner.ownerId && edit.mine.id == id)
        return copy(generation = edit.generation, original = syncStateJson.encodeToString(edit))
    }

    internal fun taskEdit(): TaskEdit? {
        require(collection == "tasks")
        return original?.let { syncStateJson.decodeFromString<TaskEdit>(it) }?.also {
            require(it.base.ownerId == owner.ownerId && it.mine.id == id && it.generation == generation)
        }
    }
}
