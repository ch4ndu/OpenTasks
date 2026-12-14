package com.udnahc.opentasks.data.sync

import com.udnahc.opentasks.data.attachment.AttachmentFilePolicy
import com.udnahc.opentasks.data.auth.BackendException
import com.udnahc.opentasks.data.auth.BackendFailure
import com.udnahc.opentasks.data.auth.PocketBaseSession
import com.udnahc.opentasks.data.auth.firebaseSegment
import com.udnahc.opentasks.data.auth.malformed
import com.udnahc.opentasks.data.auth.positive
import com.udnahc.opentasks.data.auth.requiredString
import com.udnahc.opentasks.data.auth.stalePocketBase
import com.udnahc.opentasks.data.auth.syncOwner
import com.udnahc.opentasks.data.sync.records.AttachmentRecord
import com.udnahc.opentasks.data.sync.records.attachment
import com.udnahc.opentasks.data.sync.records.imageMimeTypes
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class PocketBaseImageStore(
    private val session: PocketBaseSession,
    private val gateway: SyncRecordGateway,
    private val reservation: String?,
) : SyncImageStore {
    private class ImageKey(val taskId: String, val id: String, val version: String) {
        fun fields(extra: JsonObjectBuilder.() -> Unit = {}) = buildJsonObject {
            put("taskId", firebaseSegment(taskId))
            put("attachmentId", firebaseSegment(id))
            put("version", firebaseSegment(version))
            extra()
        }
    }

    override suspend fun metadata(id: String, version: String): FirebaseImageVersion? {
        val remote = gateway.read("attachments", id) ?: stalePocketBase()
        return lookup(ImageKey(remote.attachment().ownerId, id, version), remote.importId)
    }

    private suspend fun lookup(key: ImageKey, importId: String?): FirebaseImageVersion? {
        val response = session.sync("image", reservation, key.fields())
        if (response["image"] == JsonNull) return null
        return decode(response, key, importId)
    }

    private fun decode(response: JsonObject, key: ImageKey, importId: String?): FirebaseImageVersion {
        val image = response["image"] as? JsonObject ?: malformed()
        val type = image.requiredString("mimeType")
        val size = image.positive("sizeBytes")
        if (image.requiredString("taskId") != key.taskId || image.requiredString("attachmentId") != key.id ||
            image.requiredString("version") != key.version || type !in imageMimeTypes ||
            size > AttachmentFilePolicy.MAX_UPLOAD_BYTES
        ) malformed()
        return FirebaseImageVersion(
            session.binding.syncOwner().projectId, "users/${session.uid}/attachments/${key.id}/${key.version}",
            image.positive("generation"), size, type, key.taskId, importId,
        )
    }

    private suspend fun liveTask(id: String): FirebaseRecord {
        val task = gateway.task(id) ?: stalePocketBase()
        if (task.fields["isDeleted"] != JsonPrimitive(false)) stalePocketBase()
        return task
    }

    override suspend fun upload(
        id: String, version: String, type: String, bytes: ByteArray, taskId: String, importId: String?,
    ): FirebaseImageVersion {
        if (reservation != importId) stalePocketBase()
        if (bytes.size > AttachmentFilePolicy.MAX_UPLOAD_BYTES) throw BackendException(BackendFailure.TOO_LARGE)
        require(type in imageMimeTypes && matchesImageType(type, bytes))
        val key = ImageKey(taskId, id, version)
        val task = liveTask(taskId)
        val attachment = gateway.read("attachments", id)
        if (attachment != null) {
            val record = attachment.attachment()
            if (record.isDeleted || record.ownerId != taskId) stalePocketBase()
        }
        val request = key.fields {
            put("taskRevision", task.revision.toString())
            put("attachmentRevision", (attachment?.revision ?: 0L).toString())
            put("mimeType", type)
            put("sizeBytes", bytes.size.toString())
        }
        try {
            val uploaded = decode(session.sync("upload", reservation, request, bytes), key, importId)
            if (uploaded.type != type || uploaded.size != bytes.size.toLong()) malformed()
            return uploaded
        } catch (error: BackendException) {
            when (error.failure) {
                BackendFailure.CONNECTIVITY, BackendFailure.TEMPORARY, BackendFailure.CONTENTION,
                BackendFailure.MALFORMED, BackendFailure.TOO_LARGE -> {
                    // The pointer may not exist yet. Recover only this immutable generation and exact content.
                    val existing = lookup(key, importId) ?: throw BackendException(BackendFailure.UNCERTAIN)
                    if (existing.type != type || existing.size != bytes.size.toLong() ||
                        !media(key, existing).contentEquals(bytes)
                    ) throw BackendException(BackendFailure.CONTENTION)
                    return existing
                }
                else -> throw error
            }
        }
    }

    override suspend fun download(record: AttachmentRecord, importId: String?): ByteArray {
        require(!record.isDeleted)
        val remote = gateway.read("attachments", record.id) ?: stalePocketBase()
        if (remote.attachment() != record || remote.importId != importId) stalePocketBase()
        liveTask(record.ownerId)
        val key = ImageKey(record.ownerId, record.id, record.version)
        val image = lookup(key, importId) ?: throw BackendException(BackendFailure.TEMPORARY)
        if (image.generation.toString() != record.generation || image.size != record.fileSizeBytes ||
            image.type != record.mimeType
        ) malformed()
        return media(key, image)
    }

    private suspend fun media(key: ImageKey, image: FirebaseImageVersion): ByteArray {
        val reply = session.download(reservation, key.fields { put("generation", image.generation.toString()) })
        if (reply.mediaType != image.type || reply.bytes.size.toLong() != image.size ||
            !matchesImageType(image.type, reply.bytes)
        ) malformed()
        return reply.bytes
    }

    override suspend fun delete(tombstone: AttachmentRecord, revision: Long, version: String, generation: Long?) {
        require(tombstone.isDeleted && revision > 0 && reservation == null)
        val remote = gateway.read("attachments", tombstone.id) ?: stalePocketBase()
        if (remote.revision != revision || remote.attachment() != tombstone) stalePocketBase()
        val key = ImageKey(tombstone.ownerId, tombstone.id, version)
        val image = lookup(key, remote.importId) ?: return
        if (generation != image.generation ||
            version == tombstone.version && tombstone.generation != image.generation.toString()
        ) stalePocketBase()
        val response = session.sync("deleteImage", null, key.fields {
            put("generation", image.generation.toString())
            put("attachmentRevision", revision.toString())
        })
        if (response["deleted"] != JsonPrimitive(true) || lookup(key, remote.importId) != null) {
            throw BackendException(BackendFailure.UNCERTAIN)
        }
    }
}
