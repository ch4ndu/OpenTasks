package com.udnahc.opentasks.data.sync.records

import com.udnahc.opentasks.data.attachment.AttachmentFilePolicy
import com.udnahc.opentasks.data.auth.firebaseSegment
import com.udnahc.opentasks.data.auth.malformed
import com.udnahc.opentasks.data.model.ATTACHMENT_KIND_IMAGE
import com.udnahc.opentasks.data.model.ATTACHMENT_OWNER_TASK
import com.udnahc.opentasks.data.model.Attachment
import com.udnahc.opentasks.data.model.AttachmentSyncState
import com.udnahc.opentasks.data.sync.FirebaseRecord
import com.udnahc.opentasks.data.sync.isSyncBlank
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal val imageMimeTypes = setOf("image/jpeg", "image/png", "image/webp")

internal fun isSafeAttachmentFileNameChars(fileName: String): Boolean =
    fileName != "." && fileName != ".." &&
        fileName.none { ch ->
            ch == '/' || ch == '\\' || ch.code in 0x00..0x1F || ch.code in 0x7F..0x9F
        }

private fun validateImageMetadata(
    id: String, ownerType: String, ownerId: String, kind: String, fileName: String, mimeType: String,
    size: Long, width: Int, height: Int, sortOrder: Int, fileless: Boolean,
) {
    firebaseSegment(id)
    firebaseSegment(ownerId)
    require(ownerType == ATTACHMENT_OWNER_TASK && kind == ATTACHMENT_KIND_IMAGE && sortOrder >= 0)
    require(isSafeAttachmentFileNameChars(fileName))
    if (!fileless || mimeType.isNotEmpty() || fileName.isNotEmpty() || size != 0L || width != 0 || height != 0) {
        require(!fileName.isSyncBlank() && mimeType in imageMimeTypes)
        require(size in 1L..AttachmentFilePolicy.MAX_UPLOAD_BYTES)
        require(AttachmentFilePolicy.acceptsSourceDimensions(width, height))
    }
}

internal fun Attachment.validateImageMetadata() = validateImageMetadata(
    id, ownerType, ownerId, kind, fileName, mimeType, fileSizeBytes, width, height, sortOrder, isDeleted,
)

@Serializable
internal data class AttachmentRecord(
    val id: String,
    val ownerType: String,
    val ownerId: String,
    val kind: String,
    val version: String,
    val generation: String?,
    val mimeType: String,
    val fileName: String,
    val fileSizeBytes: Long,
    val width: Int,
    val height: Int,
    val sortOrder: Int,
    val isDeleted: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
) {
    init {
        validateImageMetadata(
            id, ownerType, ownerId, kind, fileName, mimeType, fileSizeBytes, width, height, sortOrder, version.isEmpty(),
        )
        if (version.isEmpty()) {
            require(isDeleted && generation == null)
        } else {
            firebaseSegment(version)
            val number = requireNotNull(generation?.toLongOrNull())
            require(number > 0 && number.toString() == generation)
        }
    }

    fun fields(): Map<String, JsonPrimitive> =
        Json.encodeToJsonElement(this).jsonObject.mapValues { it.value.jsonPrimitive }

    // The device may re-encode downloaded media. Its paths and media attributes move together.
    fun toAttachment(retain: Attachment? = null) = Attachment(
        id = id, ownerType = ownerType, ownerId = ownerId, kind = kind,
        localPath = retain?.localPath.orEmpty(), thumbnailPath = retain?.thumbnailPath.orEmpty(),
        remoteFileName = version.takeUnless { isDeleted },
        mimeType = retain?.mimeType ?: mimeType, fileName = retain?.fileName ?: fileName,
        fileSizeBytes = retain?.fileSizeBytes ?: fileSizeBytes,
        width = retain?.width ?: width, height = retain?.height ?: height,
        sortOrder = sortOrder, isDeleted = isDeleted, createdAt = createdAt, updatedAt = updatedAt,
        isSynced = isDeleted,
        syncState = if (isDeleted) AttachmentSyncState.SYNCED else AttachmentSyncState.NEEDS_DOWNLOAD,
    )
}

internal fun Attachment.toAttachmentRecord(version: String, generation: String?) = AttachmentRecord(
    id, ownerType, ownerId, kind, version, generation, mimeType, fileName, fileSizeBytes,
    width, height, sortOrder, isDeleted, createdAt, updatedAt,
)

internal fun FirebaseRecord.attachment(): AttachmentRecord {
    val record = try {
        Json.decodeFromJsonElement<AttachmentRecord>(JsonObject(fields))
    } catch (_: IllegalArgumentException) {
        malformed()
    }
    if (record.id != id || record.fields() != fields) malformed()
    return record
}
