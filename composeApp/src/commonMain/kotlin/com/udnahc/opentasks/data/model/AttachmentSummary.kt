package com.udnahc.opentasks.data.model

data class AttachmentSummary(
    val ownerType: String,
    val ownerId: String,
    val imageCount: Int,
    val firstThumbnailPath: String?,
    val worstSyncState: AttachmentSyncState?,
)

fun AttachmentSummary.ownerKey(): String = "$ownerType:$ownerId"

data class TaskImageSummaryRow(
    val ownerId: String,
    val thumbnailPath: String,
    val syncState: AttachmentSyncState,
)
