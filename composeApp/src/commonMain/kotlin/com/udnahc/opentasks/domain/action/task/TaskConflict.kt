package com.udnahc.opentasks.domain.action.task

import com.udnahc.opentasks.data.extensions.uuid4
import com.udnahc.opentasks.data.model.AppConstants
import com.udnahc.opentasks.data.model.Attachment
import com.udnahc.opentasks.data.model.AttachmentSyncState
import com.udnahc.opentasks.data.model.SubtaskItem
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.TaskStatus
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal class TaskReviewRequiredException(val taskId: String) : IllegalStateException()

internal enum class ConflictField {
    TITLE, CONTENT, SUBTASKS, PRIORITY, SCHEDULE, STARRED, SHORTLISTED, CATEGORY,
    URGENT, IMPORTANT, SOURCE, LOCATION, URL, ORGANIZER, EVENT_STATUS, ATTENDEES,
}

@Serializable
internal data class TaskConflict(
    val ownerId: String,
    val generation: Long,
    val revision: Long,
    val original: Task,
    val mine: Task,
    val synced: Task,
    val fields: Set<ConflictField>,
    val deleted: Boolean,
    val tagIds: Set<String> = emptySet(),
    val attachments: List<Attachment> = emptyList(),
    val deadlineUtc: Long? = null,
    val endDeadlineUtc: Long? = null,
    // Civil time of the linked credit. Keep existing snapshots byte-identical when absent.
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val pendingOccurrence: Long? = null,
) {
    init {
        require(original.id == mine.id && original.id == synced.id)
    }
}

internal enum class ConflictChoice { MINE, SYNCED }

@Serializable
internal data class ConflictDecision(
    val conflict: TaskConflict,
    val field: ConflictField,
    val choice: ConflictChoice,
)

internal data class RecoveredTask(
    val draft: TaskConflict,
    val task: Task,
    val tagIds: Set<String>,
    val attachments: List<Attachment>,
)

private val recoveryJson = Json { encodeDefaults = true }

/** Paths are protected copy sources. Transfer ownership only in the eventual save transaction. */
internal fun TaskConflict.prepareCopy(
    activeOwnerId: String,
    categoryIds: Set<String>,
    activeTagIds: Set<String>,
    noteIds: Set<String>,
    newId: () -> String = ::uuid4,
): RecoveredTask {
    require(ownerId == activeOwnerId && deleted && !mine.isDeleted)
    require(attachments.all { it.isTaskImage(mine.id) })
    val used = mutableSetOf(mine.id)
    attachments.mapTo(used) { it.id }
    val items = if (mine.subtasks.isBlank()) emptyList() else recoveryJson.decodeFromString<List<SubtaskItem>>(mine.subtasks)
    items.mapTo(used) { it.id }
    fun freshId() = newId().also { require(it.isNotBlank() && used.add(it)) }

    val keepCategory = mine.categoryId in categoryIds
    val task = mine.copy(
        id = freshId(),
        categoryId = if (keepCategory) mine.categoryId else AppConstants.DEFAULT_INBOX_ID,
        section = mine.section.takeIf { keepCategory },
        sourceNoteId = mine.sourceNoteId?.takeIf { it in noteIds },
        sourceExternalId = null,
        subtasks = if (items.isEmpty()) "" else recoveryJson.encodeToString(items.map { it.copy(id = freshId()) }),
        status = if (mine.status == TaskStatus.DONE) TaskStatus.TODO else mine.status,
        completedAt = null,
        pbId = null,
        isSynced = false,
        isDeleted = false,
        createdAt = 0L,
        updatedAt = 0L,
    )
    val images = attachments.map {
        it.copy(
            id = freshId(), ownerId = task.id, pbId = null, remoteFileName = null,
            syncState = AttachmentSyncState.LOCAL_ONLY, lastSyncError = null,
            isSynced = false, createdAt = 0L, updatedAt = 0L,
        )
    }
    return RecoveredTask(this, task, tagIds.intersect(activeTagIds), images)
}

/** Check against the still-pending row in the transaction recording the copy and all children. */
internal fun TaskConflict?.canConsume(
    copy: RecoveredTask,
    savedTaskId: String?,
    childrenRecorded: Boolean,
): Boolean = this == copy.draft && copy.draft.deleted && childrenRecorded &&
    savedTaskId == copy.task.id && savedTaskId != copy.draft.mine.id
