package com.udnahc.opentasks.data.sync

import com.udnahc.opentasks.data.attachment.AttachmentFilePolicy
import com.udnahc.opentasks.data.auth.FirebaseException
import com.udnahc.opentasks.data.auth.FirebaseFailure
import com.udnahc.opentasks.data.auth.firebaseTestClient
import com.udnahc.opentasks.data.auth.firebaseTestIdToken
import com.udnahc.opentasks.data.auth.testSession
import com.udnahc.opentasks.data.sync.records.toAttachmentRecord
import com.udnahc.opentasks.testutil.testAttachment
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class FirebaseImageStoreTest {
    private val bucket = "test-project.firebasestorage.app"
    private val imageHeaders = headersOf(HttpHeaders.ContentType, "image/jpeg")
    private val missing = """{"error":{"code":404}}"""
    private val stored = """{"bucket":"$bucket","name":"users/owner/attachments/image/v1","contentType":"image/jpeg","size":"3","generation":"123"}"""

    @Test
    fun transientReadStopsAfterOneRetry() = runTest {
        var attempts = 0
        firebaseTestClient {
            attempts++
            respond("", HttpStatusCode.ServiceUnavailable)
        }.use { client ->
            val failure = assertFailsWith<FirebaseException> {
                FirebaseImageStore(client.testSession()).download("image", "v1")
            }
            assertEquals(FirebaseFailure.TEMPORARY, failure.failure)
            assertEquals(2, attempts)
        }
    }

    @Test
    fun expiredTokenRenewsBeforeOneReadRetryAndSwitchDiscardsLateBytes() = runTest {
        var owner = "owner"
        var calls = 0
        val renewed = firebaseTestIdToken()
        firebaseTestClient { request ->
            when (++calls) {
                1 -> respond("", HttpStatusCode.Unauthorized)
                2 -> {
                    assertEquals("securetoken.googleapis.com", request.url.host)
                    respond("""{"user_id":"owner","id_token":"$renewed","refresh_token":"next","expires_in":"3600"}""")
                }
                3 -> {
                    assertEquals("/v1/accounts:lookup", request.url.encodedPath)
                    respond("""{"users":[{"localId":"owner"}]}""")
                }
                else -> {
                    assertEquals("Firebase $renewed", request.headers[HttpHeaders.Authorization])
                    owner = "other"
                    respond(byteArrayOf(1), headers = imageHeaders)
                }
            }
        }.use { client ->
            val store = FirebaseImageStore(client.testSession { it.uid == owner })
            val error = assertFailsWith<FirebaseException> { store.download("image", "v1") }
            assertEquals(FirebaseFailure.STALE, error.failure)
            assertEquals(4, calls)
        }
    }

    @Test
    fun privateUploadAndDownloadUseOneEncodedVersionedKey() = runTest {
        val bytes = byteArrayOf(-1, -40, -1)
        val name = "users/owner/attachments/image/version:1"
        val encoded = "users%2Fowner%2Fattachments%2Fimage%2Fversion%3A1"
        firebaseTestClient { request ->
            assertEquals("firebasestorage.googleapis.com", request.url.host)
            assertEquals("Firebase test-id-token", request.headers[HttpHeaders.Authorization])
            if (request.method == HttpMethod.Post) {
                assertEquals("/v0/b/$bucket/o", request.url.encodedPath)
                assertEquals(name, request.url.parameters["name"])
                assertEquals("multipart", request.headers["X-Goog-Upload-Protocol"])
                val body = request.body.toByteArray()
                val prefix = body.decodeToString().substringBefore("Content-Type: image/jpeg")
                assertTrue(prefix.contains(""""name":"$name""""))
                val start = (prefix + "Content-Type: image/jpeg\r\n\r\n").encodeToByteArray().size
                assertContentEquals(bytes, body.copyOfRange(start, start + bytes.size))
                assertEquals("0", request.url.parameters["ifGenerationMatch"])
                respond("""{"bucket":"$bucket","name":"$name","contentType":"image/jpeg","size":"3","generation":"123"}""")
            } else if (request.url.parameters["alt"] == null) {
                respond(missing, HttpStatusCode.NotFound)
            } else {
                assertEquals("/v0/b/$bucket/o/$encoded", request.url.encodedPath)
                assertEquals("media", request.url.parameters["alt"])
                respond(bytes, headers = imageHeaders)
            }
        }.use { client ->
            val store = FirebaseImageStore(client.testSession())
            store.upload("image", "version:1", "image/jpeg", bytes)
            assertContentEquals(bytes, store.download("image", "version:1"))
        }
    }

    @Test
    fun lostUploadAndInterruptedRetryReconcileExactBytesWithoutOverwrite() = runTest {
        for (cancel in listOf(false, true)) {
            var uploads = 0
            val bytes = byteArrayOf(1, 2, 3)
            firebaseTestClient { request ->
                when {
                    request.method == HttpMethod.Post -> {
                        uploads++
                        if (cancel) throw CancellationException("interrupted")
                        throw IOException("lost")
                    }
                    uploads == 0 -> respond(missing, HttpStatusCode.NotFound)
                    request.url.parameters["alt"] == "media" -> respond(bytes, headers = imageHeaders)
                    else -> respond(stored)
                }
            }.use { client ->
                val store = FirebaseImageStore(client.testSession())
                if (cancel) assertFailsWith<CancellationException> { store.upload("image", "v1", "image/jpeg", bytes) }
                assertEquals(123L, store.upload("image", "v1", "image/jpeg", bytes).generation)
                val error = assertFailsWith<FirebaseException> {
                    store.upload("image", "v1", "image/jpeg", byteArrayOf(1, 2, 4))
                }
                assertEquals(FirebaseFailure.CONTENTION, error.failure)
                assertEquals(1, uploads)
            }
        }
    }

    @Test
    fun cleanupRequiresMatchingTombstoneAndRechecksBeforeReconcilingLostDelete() = runTest {
        var deleted = false
        var deletes = 0
        var reads = 0
        val time = "2026-12-12T16:01:02Z"
        firebaseTestClient { request ->
            when {
                request.url.host == "firestore.googleapis.com" -> {
                    reads++
                    respond("""{"name":"projects/test-project/databases/(default)/documents/users/owner/tasks/image",
                        "updateTime":"$time","fields":{"id":{"stringValue":"image"},"isDeleted":{"booleanValue":$deleted},
                        "imageVersion":{"stringValue":"v1"},"revision":{"integerValue":"2"},
                        "operationId":{"stringValue":"op"},"changedAt":{"timestampValue":"$time"}}}""")
                }
                request.method == HttpMethod.Delete -> {
                    assertEquals("123", request.url.parameters["ifGenerationMatch"])
                    assertEquals("Firebase test-id-token", request.headers[HttpHeaders.Authorization])
                    assertEquals("/v0/b/$bucket/o/users%2Fowner%2Fattachments%2Fimage%2Fv1", request.url.encodedPath)
                    if (++deletes == 1) throw IOException("lost")
                    respond(missing, HttpStatusCode.NotFound)
                }
                else -> respond(stored)
            }
        }.use { client ->
            val store = FirebaseImageStore(client.testSession())
            val image = requireNotNull(store.metadata("image", "v1"))
            assertFailsWith<FirebaseException> { store.delete("image", "v1", image, 2) }
            deleted = true
            assertFailsWith<FirebaseException> { store.delete("image", "v1", image, 1) }
            assertEquals(0, deletes)
            store.delete("image", "v1", image, 2)
            assertEquals(2, deletes)
            assertEquals(4, reads)
        }
    }

    @Test
    fun rejectsDeniedReadsUnsafePathsAndUnboundedBytesWithoutRetry() = runTest {
        val limit = AttachmentFilePolicy.MAX_UPLOAD_BYTES.toInt()
        var calls = 0
        firebaseTestClient {
            when (++calls) {
                1 -> respond("private", HttpStatusCode.Forbidden)
                2 -> respond(ByteArray(limit + 1), headers = imageHeaders)
                else -> respond(ByteArray(limit), headers = imageHeaders)
            }
        }.use { client ->
            val store = FirebaseImageStore(client.testSession())
            assertFailsWith<IllegalArgumentException> { store.download("a/b", "version") }
            val upload = assertFailsWith<FirebaseException> {
                store.upload("image", "version", "image/jpeg", ByteArray(limit + 1))
            }
            assertEquals(FirebaseFailure.TOO_LARGE, upload.failure)
            assertEquals(0, calls)
            for (failure in listOf(FirebaseFailure.DENIED, FirebaseFailure.TOO_LARGE)) {
                assertEquals(failure, assertFailsWith<FirebaseException> { store.download("image", "version") }.failure)
            }
            assertEquals(limit, store.download("image", "version").size)
            assertEquals(3, calls)
        }
    }

    @Test
    fun productionDownloadsRequireCorrectParentImportGenerationSizeTypeAndBytes() = runTest {
        val source = testAttachment(id = "image", ownerId = "task", fileSizeBytes = 3)
        val pointer = source.toAttachmentRecord("v1", "123")
        val valid = stored.dropLast(1) + ""","metadata":{"taskId":"task","importId":"reservation"}}"""
        val badResponses = listOf(
            valid.replace(bucket, "other-project.appspot.com"), valid.replace("/owner/", "/another/"),
            stored, valid.replace(""""task"""", """"other""""), valid.replace("reservation", "other"),
            valid.replace("123", "124"), valid.replace(""""3"""", """"4""""), valid.replace("image/jpeg", "image/png"),
        )
        var reads = 0
        var downloads = 0
        firebaseTestClient { request ->
            if (request.url.parameters["alt"] == "media") {
                assertEquals("123", request.url.parameters["generation"])
                downloads++
                respond(byteArrayOf(1, 2, 3), headers = imageHeaders)
            } else {
                respond(badResponses.getOrNull(reads++) ?: valid)
            }
        }.use { client ->
            val store = SyncPassContext(client.testSession(), importId = "reservation").images
            repeat(badResponses.size + 1) {
                assertEquals(FirebaseFailure.MALFORMED, assertFailsWith<FirebaseException> {
                    store.download(pointer, "reservation")
                }.failure)
            }
            assertEquals(1, downloads)
        }
    }

    @Test
    fun versionCollisionWithDifferentReservationNeverOverwritesOrReadsMedia() = runTest {
        val other = stored.dropLast(1) + ""","metadata":{"taskId":"task","importId":"other"}}"""
        firebaseTestClient { request ->
            assertEquals(HttpMethod.Get, request.method)
            assertTrue(request.url.parameters["alt"] == null)
            respond(other)
        }.use { client ->
            val store = FirebaseImageStore(client.testSession())
            val failure = assertFailsWith<FirebaseException> {
                store.upload("image", "v1", "image/jpeg", byteArrayOf(-1, -40, -1), "task", "reservation")
            }
            assertEquals(FirebaseFailure.CONTENTION, failure.failure)
        }
    }
}
