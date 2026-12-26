package com.udnahc.opentasks.domain.action.task

import com.udnahc.opentasks.data.extensions.uuid4
import com.udnahc.opentasks.data.model.AppConstants
import com.udnahc.opentasks.data.model.Attachment
import com.udnahc.opentasks.data.model.AttachmentSyncState
import com.udnahc.opentasks.data.model.SubtaskItem
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.TaskStatus
import com.udnahc.opentasks.data.sync.hasDuplicateJsonObjectKeys
import com.udnahc.opentasks.data.sync.isSyncBlank
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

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
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val completedAtUtc: Long? = null,
) {
    init {
        require(original.id == mine.id && original.id == synced.id)
    }
}

internal data class ConflictDisplay(
    val conflict: TaskConflict,
    val originalUtc: Task? = null,
    val syncedUtc: Task? = null,
    val mineUtc: Task? = null,
    val pendingOccurrenceUtc: Long? = null,
)

internal fun TaskConflict.projectedDeletedMine(utcToLocal: (Long) -> Long): Task = mine.copy(
    deadline = deadlineUtc?.let(utcToLocal) ?: mine.deadline,
    endDeadline = endDeadlineUtc?.let(utcToLocal) ?: mine.endDeadline,
    completedAt = completedAtUtc?.let(utcToLocal) ?: mine.completedAt,
)

private const val MAX_IANA_TIMEZONE_SHIFT_MILLIS = 27L * 3_600_000L

private fun sameCivilTimestampAcrossZones(first: Long?, second: Long?): Boolean = when {
    first == null && second == null -> true
    first != null && second != null -> kotlin.math.abs(first - second) <= MAX_IANA_TIMEZONE_SHIFT_MILLIS
    else -> false
}

private fun Task.withoutCivilTimestamps(): Task = copy(
    deadline = deadline?.let { 1L },
    endDeadline = endDeadline?.let { 1L },
    completedAt = completedAt?.let { 1L },
    createdAt = 0L,
    updatedAt = 0L,
)

private fun Task.sameTaskAcrossTimeZones(other: Task): Boolean =
    withoutCivilTimestamps() == other.withoutCivilTimestamps() &&
        sameCivilTimestampAcrossZones(deadline, other.deadline) &&
        sameCivilTimestampAcrossZones(endDeadline, other.endDeadline) &&
        sameCivilTimestampAcrossZones(completedAt, other.completedAt) &&
        sameCivilTimestampAcrossZones(createdAt, other.createdAt) &&
        sameCivilTimestampAcrossZones(updatedAt, other.updatedAt)

/**
 * Compares two conflict snapshots across device time-zone changes while keeping owner,
 * generation, revision, disputed fields, deletion flag, tags, attachments, UTC drafts,
 * non-timestamp task values, and civil timestamp presence/bounds strict.
 */
internal fun TaskConflict.sameReviewIgnoringCivilTimeZone(other: TaskConflict): Boolean =
    this == other || (
        ownerId == other.ownerId &&
            generation == other.generation &&
            revision == other.revision &&
            fields == other.fields &&
            deleted == other.deleted &&
            tagIds == other.tagIds &&
            attachments == other.attachments &&
            deadlineUtc == other.deadlineUtc &&
            endDeadlineUtc == other.endDeadlineUtc &&
            completedAtUtc == other.completedAtUtc &&
            sameCivilTimestampAcrossZones(pendingOccurrence, other.pendingOccurrence) &&
            original.sameTaskAcrossTimeZones(other.original) &&
            mine.sameTaskAcrossTimeZones(other.mine) &&
            synced.sameTaskAcrossTimeZones(other.synced)
        )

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
    val projectedTimeZoneId: String? = null,
)

private val recoveryJson = Json {
    encodeDefaults = true
    ignoreUnknownKeys = false
}

private val exactRecoverableSubtaskKeys = setOf("id", "text", "isChecked")

/**
 * Strictly decodes recoverable subtasks for deleted-task copy creation.
 * Blank rows are omitted consistently across preparation and save validation.
 * Unknown properties, missing required keys, wrong scalar types, and duplicate JSON keys
 * are rejected so unsupported checklist payloads are never silently stripped and the
 * original recovery draft remains protected.
 */
internal fun decodeRecoverableSubtasks(raw: String): List<SubtaskItem> {
    if (raw.isBlank()) return emptyList()
    require(!hasDuplicateJsonObjectKeys(raw)) { "Duplicate JSON keys in subtask draft" }
    val items = Json.parseToJsonElement(raw).jsonArray
    return items.mapNotNull { element ->
        val obj = element.jsonObject
        require(obj.keys == exactRecoverableSubtaskKeys) { "Unsupported subtask keys in recovery draft" }
        val idPrimitive = obj.getValue("id").jsonPrimitive
        val textPrimitive = obj.getValue("text").jsonPrimitive
        val checkedPrimitive = obj.getValue("isChecked").jsonPrimitive
        require(idPrimitive.isString && textPrimitive.isString && !checkedPrimitive.isString) {
            "Invalid subtask scalar types in recovery draft"
        }
        val checked = requireNotNull(checkedPrimitive.booleanOrNull) { "Invalid subtask boolean in recovery draft" }
        val text = textPrimitive.content
        if (text.isSyncBlank()) null else SubtaskItem(id = idPrimitive.content, text = text, isChecked = checked)
    }
}

/** Paths are protected copy sources. Transfer ownership only in the eventual save transaction. */
internal fun TaskConflict.prepareCopy(
    activeOwnerId: String,
    categoryIds: Set<String>,
    activeTagIds: Set<String>,
    noteIds: Set<String>,
    newId: () -> String = ::uuid4,
    projectedMine: Task = mine,
    projectedTimeZoneId: String? = null,
): RecoveredTask {
    require(ownerId == activeOwnerId && deleted && !mine.isDeleted && projectedMine.id == mine.id)
    require(attachments.all { it.isTaskImage(mine.id) })
    val used = mutableSetOf(mine.id)
    attachments.mapTo(used) { it.id }
    val items = decodeRecoverableSubtasks(mine.subtasks)
    items.mapTo(used) { it.id }
    fun freshId() = newId().also { require(it.isNotBlank() && used.add(it)) }

    val keepCategory = projectedMine.categoryId in categoryIds
    val task = projectedMine.copy(
        id = freshId(),
        categoryId = if (keepCategory) projectedMine.categoryId else AppConstants.DEFAULT_INBOX_ID,
        section = projectedMine.section.takeIf { keepCategory },
        sourceNoteId = projectedMine.sourceNoteId?.takeIf { it in noteIds },
        sourceExternalId = null,
        subtasks = if (items.isEmpty()) "" else recoveryJson.encodeToString(items.map { it.copy(id = freshId()) }),
        status = if (projectedMine.status == TaskStatus.DONE) TaskStatus.TODO else projectedMine.status,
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
    return RecoveredTask(this, task, tagIds.intersect(activeTagIds), images, projectedTimeZoneId)
}

/** Check against the still-pending row in the transaction recording the copy and all children. */
internal fun TaskConflict?.canConsume(
    copy: RecoveredTask,
    savedTaskId: String?,
    childrenRecorded: Boolean,
): Boolean = this == copy.draft && copy.draft.deleted && childrenRecorded &&
    savedTaskId == copy.task.id && savedTaskId != copy.draft.mine.id
