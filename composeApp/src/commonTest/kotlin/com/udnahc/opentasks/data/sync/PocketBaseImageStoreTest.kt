package com.udnahc.opentasks.data.sync

import com.udnahc.opentasks.data.attachment.AttachmentFilePolicy
import com.udnahc.opentasks.data.auth.BackendException
import com.udnahc.opentasks.data.auth.BackendFailure
import com.udnahc.opentasks.data.auth.pocketBaseResponse
import com.udnahc.opentasks.data.auth.requiredString
import com.udnahc.opentasks.data.sync.records.AttachmentRecord
import com.udnahc.opentasks.data.sync.records.TaskRecord
import com.udnahc.opentasks.data.sync.records.toTaskRecord
import com.udnahc.opentasks.testutil.testTask
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.*

class PocketBaseImageStoreTest {
    private val bytes = byteArrayOf(-1, -40, -1, 1)
    private val attachment = AttachmentRecord(
        "a", "task", "t", "image", "v", "7", "image/jpeg", "photo.jpg", 4, 1, 1, 0, false, 1, 2,
    )
    private val task = pocketBaseRow("tasks", testTask("t").toTaskRecord().fields(TaskRecord.serializer()), 3)
    private fun image(version: String = "v", taskId: String = "t", generation: Long = 7) =
        pocketBaseResponse(""""image":{"taskId":"$taskId","attachmentId":"a","version":"$version",
            "generation":"$generation","mimeType":"image/jpeg","sizeBytes":"4"}""")

    @Test
    fun multipartCreationAndLostOrConflictingUploadVerifyExactBytes() = runTest {
        var attempt = 0
        var downloads = 0
        withPocketBase({ request ->
            if (request.body is MultiPartFormDataContent) {
                assertEquals("test-token", request.headers[HttpHeaders.Authorization])
                assertEquals("/api/opentasks/v1/sync", request.url.encodedPath)
                val multipart = request.body.toByteArray().decodeToString()
                assertEquals(1, multipart.split("name=file", "name=\"file\"").size - 1)
                assertTrue("name=request" in multipart || "name=\"request\"" in multipart)
                assertTrue("image/jpeg" in multipart)
                val body = Json.parseToJsonElement(multipart.substringAfter('{').substringBefore('}').let { "{$it}" }).jsonObject
                assertEquals("upload", body.requiredString("action"))
                assertEquals("3", body.requiredString("taskRevision"))
                assertEquals("0", body.requiredString("attachmentRevision"))
                assertEquals("4", body.requiredString("sizeBytes"))
                when (++attempt) {
                    1 -> respond(image())
                    2 -> throw IOException("lost")
                    else -> respond("""{"error":"versionExists"}""", HttpStatusCode.Conflict)
                }
            } else {
                val body = request.pocketBaseBody()
                when (body.requiredString("action")) {
                    "get" -> if (body.requiredString("collection") == "tasks") {
                        respond(pocketBaseResponse(""""record":$task"""))
                    } else respond(pocketBaseResponse(""""record":null"""))
                    "image" -> respond(image())
                    "download" -> {
                        downloads++
                        assertEquals("7", body.requiredString("generation"))
                        respond(bytes, headers = headersOf(HttpHeaders.ContentType, "image/jpeg"))
                    }
                    else -> error("Unexpected action")
                }
            }
        }) { session ->
            val store = SyncPassContext(session).images
            repeat(2) {
                assertEquals(7L, store.upload("a", "v", "image/jpeg", bytes, "t").generation)
            }
            assertEquals(BackendFailure.CONTENTION, assertFailsWith<BackendException> {
                store.upload("a", "v", "image/jpeg", byteArrayOf(-1, -40, -1, 2), "t")
            }.failure)
            assertEquals(2, downloads)
            assertEquals(BackendFailure.TOO_LARGE, assertFailsWith<BackendException> {
                store.upload("a", "v", "image/jpeg", ByteArray(AttachmentFilePolicy.MAX_UPLOAD_BYTES.toInt() + 1), "t")
            }.failure)
            assertFailsWith<IllegalArgumentException> { store.upload("a", "v", "image/png", bytes, "t") }
            assertEquals(3, attempt)
        }
    }

    @Test
    fun downloadRequiresLiveParentMatchingPointerAndBoundedTypedBytes() = runTest {
        val row = pocketBaseRow("attachments", attachment.fields())
        var metadata = image()
        var media = bytes
        var parent = task
        var downloads = 0
        withPocketBase({ request ->
            val body = request.pocketBaseBody()
            when (body.requiredString("action")) {
                "get" -> {
                    val record = if (body.requiredString("collection") == "tasks") parent else row
                    respond(pocketBaseResponse(""""record":$record"""))
                }
                "image" -> respond(metadata)
                "download" -> {
                    downloads++
                    respond(media, headers = headersOf(HttpHeaders.ContentType, "image/jpeg"))
                }
                else -> error("Unexpected action")
            }
        }) { session ->
            val store = SyncPassContext(session).images
            assertContentEquals(bytes, store.download(attachment, null))
            media = byteArrayOf(0, 0, 0, 0)
            assertFailsWith<BackendException> { store.download(attachment, null) }
            for (bad in listOf(image(taskId = "other"), image(generation = 8), image(version = "other"))) {
                metadata = bad
                assertFailsWith<BackendException> { store.download(attachment, null) }
            }
            metadata = image()
            parent = pocketBaseRow("tasks", testTask("t", isDeleted = true).toTaskRecord().fields(TaskRecord.serializer()))
            assertEquals(BackendFailure.STALE, assertFailsWith<BackendException> { store.download(attachment, null) }.failure)
            assertEquals(2, downloads)
        }
    }

    @Test
    fun cleanupUsesConfirmedTombstoneAndExactGenerationIncludingUnreferencedVersions() = runTest {
        val deleted = attachment.copy(isDeleted = true)
        var row = pocketBaseRow("attachments", attachment.fields(), 4)
        var absent = false
        var deletes = 0
        withPocketBase({ request ->
            val body = request.pocketBaseBody()
            when (body.requiredString("action")) {
                "get" -> {
                    assertEquals("attachments", body.requiredString("collection"))
                    respond(pocketBaseResponse(""""record":$row"""))
                }
                "image" -> {
                    assertEquals("t", body.requiredString("taskId"))
                    assertEquals("unused", body.requiredString("version"))
                    respond(if (absent) pocketBaseResponse(""""image":null""") else image("unused", generation = 8))
                }
                "deleteImage" -> {
                    deletes++
                    assertEquals("4", body.requiredString("attachmentRevision"))
                    assertEquals("8", body.requiredString("generation"))
                    assertEquals("unused", body.requiredString("version"))
                    absent = true
                    respond(pocketBaseResponse(""""deleted":true"""))
                }
                else -> error("Unexpected action")
            }
        }) { session ->
            val store = SyncPassContext(session).images
            assertFailsWith<BackendException> { store.delete(deleted, 4, "unused", 8) }
            row = pocketBaseRow("attachments", deleted.fields(), 4)
            assertEquals(8L, store.metadata("a", "unused")?.generation)
            assertFailsWith<BackendException> { store.delete(deleted, 3, "unused", 8) }
            assertFailsWith<BackendException> { store.delete(deleted, 4, "unused", null) }
            assertFailsWith<BackendException> { store.delete(deleted, 4, "unused", 7) }
            assertEquals(0, deletes)
            store.delete(deleted, 4, "unused", 8)
            store.delete(deleted, 4, "unused", null)
            assertEquals(1, deletes)
        }
    }
}
