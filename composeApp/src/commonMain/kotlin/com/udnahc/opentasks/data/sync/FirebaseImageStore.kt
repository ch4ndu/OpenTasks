package com.udnahc.opentasks.data.sync

import com.udnahc.opentasks.data.attachment.AttachmentFilePolicy
import com.udnahc.opentasks.data.auth.FirebaseException
import com.udnahc.opentasks.data.auth.FirebaseFailure
import com.udnahc.opentasks.data.auth.FirebaseReply
import com.udnahc.opentasks.data.auth.FirebaseService
import com.udnahc.opentasks.data.auth.FirebaseSession
import com.udnahc.opentasks.data.auth.firebaseSegment
import com.udnahc.opentasks.data.auth.malformed
import com.udnahc.opentasks.data.auth.requiredString
import com.udnahc.opentasks.data.extensions.uuid4
import com.udnahc.opentasks.data.sync.records.AttachmentRecord
import com.udnahc.opentasks.data.sync.records.attachment
import com.udnahc.opentasks.data.sync.records.imageMimeTypes
import io.ktor.http.ContentType
import io.ktor.http.encodeURLParameter
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

internal data class FirebaseImageVersion(
    val bucket: String,
    val name: String,
    val generation: Long,
    val size: Long,
    val type: String,
    val taskId: String?,
    val importId: String?,
)

internal fun matchesImageType(type: String, bytes: ByteArray): Boolean = when (type) {
    "image/jpeg" -> bytes.size >= 3 && bytes[0] == 0xff.toByte() &&
        bytes[1] == 0xd8.toByte() && bytes[2] == 0xff.toByte()
    "image/png" -> bytes.size >= 8 && bytes.copyOfRange(0, 8)
        .contentEquals(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10))
    "image/webp" -> bytes.size >= 12 && bytes.decodeToString(0, 4) == "RIFF" &&
        bytes.decodeToString(8, 12) == "WEBP"
    else -> false
}

internal class FirebaseImageStore(private val session: FirebaseSession) : SyncImageStore {
    private val objects = "v0/b/${session.options.bucket}/o"

    private fun key(id: String, version: String) =
        "users/${session.uid}/attachments/${firebaseSegment(id)}/${firebaseSegment(version)}"

    override suspend fun metadata(id: String, version: String): FirebaseImageVersion? {
        val name = key(id, version)
        val reply = session.request(FirebaseService.STORAGE, "$objects/${name.encodeURLParameter()}", retryRead = true)
        if (reply.absent()) return null
        return reply.metadata(name)
    }

    private fun FirebaseReply.absent(): Boolean =
        status == 404 && (json()["error"] as? JsonObject)?.get("code") == JsonPrimitive(404)

    private fun FirebaseReply.metadata(name: String): FirebaseImageVersion {
        requireSuccess()
        if (status != 200) malformed()
        val result = json()
        val bucket = result.requiredString("bucket")
        val size = result.requiredString("size").toLongOrNull() ?: malformed()
        val type = result.requiredString("contentType")
        val generation = result.requiredString("generation").toLongOrNull() ?: malformed()
        if (result.requiredString("name") != name || bucket != session.options.bucket ||
            type !in imageMimeTypes || size !in 1L..AttachmentFilePolicy.MAX_UPLOAD_BYTES || generation <= 0
        ) malformed()
        val custom = result["metadata"]?.let { it as? JsonObject ?: malformed() }
        fun value(key: String) = if (custom != null && key in custom) custom.requiredString(key) else null
        return FirebaseImageVersion(bucket, name, generation, size, type, value("taskId"), value("importId"))
    }

    override suspend fun upload(
        id: String, version: String, type: String, bytes: ByteArray, taskId: String, importId: String?,
    ): FirebaseImageVersion = uploadVersion(id, version, type, bytes, taskId, importId)

    // The task-only checkpoint predates attachment parent metadata.
    suspend fun upload(id: String, version: String, type: String, bytes: ByteArray): FirebaseImageVersion =
        uploadVersion(id, version, type, bytes, null, null)

    private suspend fun uploadVersion(
        id: String, version: String, type: String, bytes: ByteArray,
        taskId: String?, importId: String?,
    ): FirebaseImageVersion {
        require(bytes.isNotEmpty() && type in imageMimeTypes)
        if (bytes.size > AttachmentFilePolicy.MAX_UPLOAD_BYTES) throw FirebaseException(FirebaseFailure.TOO_LARGE)
        require(importId == null || taskId != null && importId.isNotBlank())
        if (taskId != null) require(matchesImageType(type, bytes))
        val name = key(id, version)
        suspend fun verify(existing: FirebaseImageVersion): FirebaseImageVersion {
            if (existing.type != type || existing.size != bytes.size.toLong() || existing.taskId != taskId ||
                existing.importId != importId || !media(id, version, existing).contentEquals(bytes)
            ) throw FirebaseException(FirebaseFailure.CONTENTION)
            return existing
        }
        // Never overwrite a version whose first response may have been lost.
        metadata(id, version)?.let { return verify(it) }
        val description = buildJsonObject {
            put("name", name)
            put("contentType", type)
            if (taskId != null) putJsonObject("metadata") {
                put("taskId", firebaseSegment(taskId))
                if (importId != null) put("importId", importId)
            }
        }
        val boundary = uuid4()
        val prefix = "--$boundary\r\nContent-Type: application/json; charset=utf-8\r\n\r\n$description\r\n" +
            "--$boundary\r\nContent-Type: $type\r\n\r\n"
        val body = prefix.encodeToByteArray() + bytes + "\r\n--$boundary--\r\n".encodeToByteArray()
        try {
            val reply = session.request(
                FirebaseService.STORAGE,
                "$objects?name=${name.encodeURLParameter()}&ifGenerationMatch=0",
                body,
                ContentType("multipart", "related").withParameter("boundary", boundary),
            )
            if (reply.status == 409 || reply.status == 412) throw FirebaseException(FirebaseFailure.CONTENTION)
            val result = reply.metadata(name)
            if (result.size != bytes.size.toLong() || result.type != type ||
                result.taskId != taskId || result.importId != importId) malformed()
            if (taskId != null && metadata(id, version) != result) {
                throw FirebaseException(FirebaseFailure.UNCERTAIN)
            }
            return result
        } catch (error: FirebaseException) {
            when (error.failure) {
                FirebaseFailure.CONNECTIVITY, FirebaseFailure.TEMPORARY, FirebaseFailure.CONTENTION,
                FirebaseFailure.MALFORMED, FirebaseFailure.TOO_LARGE ->
                    return verify(metadata(id, version) ?: throw FirebaseException(FirebaseFailure.UNCERTAIN))
                else -> throw error
            }
        }
    }

    override suspend fun download(record: AttachmentRecord, importId: String?): ByteArray {
        require(!record.isDeleted)
        val image = metadata(record.id, record.version) ?: throw FirebaseException(FirebaseFailure.TEMPORARY)
        if (image.generation.toString() != record.generation || image.taskId != record.ownerId ||
            image.importId != importId || image.type != record.mimeType || image.size != record.fileSizeBytes
        ) malformed()
        return media(record.id, record.version, image).also { if (!matchesImageType(image.type, it)) malformed() }
    }

    suspend fun download(id: String, version: String): ByteArray = media(id, version, null)

    private suspend fun media(id: String, version: String, expected: FirebaseImageVersion?): ByteArray {
        val encoded = key(id, version).encodeURLParameter()
        val generation = expected?.let { "&generation=${it.generation}" }.orEmpty()
        val reply = session.request(
            FirebaseService.STORAGE,
            "$objects/$encoded?alt=media$generation",
            limit = AttachmentFilePolicy.MAX_UPLOAD_BYTES.toInt(),
            retryRead = true,
        )
        reply.requireSuccess()
        if (reply.status != 200 || reply.mediaType !in imageMimeTypes || reply.bytes.isEmpty() ||
            expected != null && (reply.mediaType != expected.type || reply.bytes.size.toLong() != expected.size)
        ) malformed()
        return reply.bytes
    }

    override suspend fun delete(tombstone: AttachmentRecord, revision: Long, version: String, generation: Long?) {
        require(tombstone.isDeleted)
        val image = metadata(tombstone.id, version)
        if (image == null) {
            checkDeleted(tombstone, revision)
            return
        }
        if (image.taskId != tombstone.ownerId || generation != image.generation ||
            tombstone.version == version && tombstone.generation != image.generation.toString()
        ) throw FirebaseException(FirebaseFailure.STALE)
        deleteVersion(image) { checkDeleted(tombstone, revision) }
        if (metadata(tombstone.id, version) != null) throw FirebaseException(FirebaseFailure.UNCERTAIN)
    }

    private suspend fun checkDeleted(tombstone: AttachmentRecord, revision: Long) {
        val remote = FirebaseRecordGateway(session).read("attachments", tombstone.id)
        if (remote == null || remote.revision != revision || remote.attachment() != tombstone) {
            throw FirebaseException(FirebaseFailure.STALE)
        }
    }

    // The opt-in checkpoint uses a task pointer instead of an attachment document.
    suspend fun delete(id: String, version: String, image: FirebaseImageVersion, tombstoneRevision: Long) {
        require(image.name == key(id, version) && image.bucket == session.options.bucket && image.generation > 0)
        deleteVersion(image) {
            val task = FirebaseRecordGateway(session).task(id)
            if (task == null || task.revision != tombstoneRevision || task.fields["id"] != JsonPrimitive(id) ||
                task.fields["isDeleted"] != JsonPrimitive(true) || task.fields["imageVersion"] != JsonPrimitive(version)
            ) throw FirebaseException(FirebaseFailure.STALE)
        }
    }

    private suspend fun deleteVersion(image: FirebaseImageVersion, checkCurrent: suspend () -> Unit) {
        val path = "$objects/${image.name.encodeURLParameter()}?ifGenerationMatch=${image.generation}"
        repeat(2) { attempt ->
            checkCurrent()
            try {
                val reply = session.request(FirebaseService.STORAGE, path, delete = true)
                if (reply.absent() || reply.status == 204 || reply.status == 200) return
                if (reply.status == 412) throw FirebaseException(FirebaseFailure.CONTENTION)
                throw FirebaseException(FirebaseFailure.DENIED)
            } catch (error: FirebaseException) {
                if (error.failure != FirebaseFailure.CONNECTIVITY && error.failure != FirebaseFailure.TEMPORARY) throw error
                if (attempt == 1) throw FirebaseException(FirebaseFailure.UNCERTAIN)
            }
        }
    }
}
