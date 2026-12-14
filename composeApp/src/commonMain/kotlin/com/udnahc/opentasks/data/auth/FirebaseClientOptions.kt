package com.udnahc.opentasks.data.auth

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal class FirebaseClientOptions(
    val projectId: String,
    val apiKey: String,
    val bucket: String,
) {
    constructor(config: BackendConfig.Firebase) : this(config.projectId, config.apiKey, config.storageBucket)

    val config = BackendConfig.Firebase(projectId, apiKey, bucket)
}

// Includes compound relation IDs. Reject encoded separators and reserved Firestore names.
internal fun firebaseSegment(value: String): String {
    require(value.matches(Regex("[a-zA-Z0-9_:-][a-zA-Z0-9_.:-]{0,1499}")))
    require(!value.startsWith("__") || !value.endsWith("__"))
    return value
}

internal fun JsonObject.requiredString(key: String): String =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content ?: malformed()

internal enum class FirebaseService(val host: String) {
    IDENTITY("identitytoolkit.googleapis.com"),
    TOKEN("securetoken.googleapis.com"),
    FIRESTORE("firestore.googleapis.com"),
    STORAGE("firebasestorage.googleapis.com"),
}

internal class FirebaseReply(val status: Int, val bytes: ByteArray, val mediaType: String?) {
    fun json(): JsonObject = parse() as? JsonObject ?: malformed()
    fun array(): JsonArray = parse() as? JsonArray ?: malformed()

    private fun parse(): JsonElement = try {
        Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true))
    } catch (_: Exception) {
        malformed()
    }

    fun requireSuccess() {
        if (status !in 200..299) throw FirebaseException(FirebaseFailure.DENIED)
    }
}

// One explicitly owned client. No cookies, logging, redirect following or automatic request retries.
internal class FirebaseClient(
    val options: FirebaseClientOptions,
    engine: HttpClientEngineFactory<*>,
) : AutoCloseable {
    private val http = HttpClient(engine) {
        followRedirects = false
        expectSuccess = false
        install(HttpTimeout) { requestTimeoutMillis = 30_000 }
    }

    suspend fun request(
        service: FirebaseService,
        path: String,
        token: String? = null,
        payload: ByteArray? = null,
        type: ContentType = ContentType.Application.Json,
        limit: Int = 64 * 1024,
        delete: Boolean = false,
    ): FirebaseReply {
        require(!delete || (service == FirebaseService.STORAGE && payload == null))
        try {
            return http.prepareRequest("https://${service.host}/$path") {
                method = when {
                    delete -> HttpMethod.Delete
                    payload != null -> HttpMethod.Post
                    else -> HttpMethod.Get
                }
                header(HttpHeaders.CacheControl, "no-store")
                when (service) {
                    FirebaseService.IDENTITY, FirebaseService.TOKEN -> header("X-Goog-Api-Key", options.apiKey)
                    FirebaseService.FIRESTORE -> header(HttpHeaders.Authorization, "Bearer ${requireNotNull(token)}")
                    FirebaseService.STORAGE -> {
                        header(HttpHeaders.Authorization, "Firebase ${requireNotNull(token)}")
                        if (payload != null) header("X-Goog-Upload-Protocol", "multipart")
                    }
                }
                if (payload != null) {
                    contentType(type)
                    setBody(payload)
                }
            }.execute { response ->
                val status = response.status.value
                when (status) {
                    206 -> malformed()
                    in 300..399 -> throw FirebaseException(FirebaseFailure.DENIED)
                    408, 429, in 500..599 -> throw FirebaseException(FirebaseFailure.TEMPORARY)
                }
                val maxBytes = if (status in 200..299) limit else 64 * 1024
                val length = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
                if (length != null && length > maxBytes) throw FirebaseException(FirebaseFailure.TOO_LARGE)
                val channel = response.bodyAsChannel()
                val chunk = ByteArray(8192)
                val output = Buffer()
                while (true) {
                    val remaining = maxBytes - output.size.toInt()
                    val count = channel.readAvailable(chunk, 0, minOf(chunk.size, remaining + 1))
                    if (count < 0) break
                    if (count > remaining) throw FirebaseException(FirebaseFailure.TOO_LARGE)
                    output.write(chunk, 0, count)
                }
                if (length != null && length != output.size) malformed()
                FirebaseReply(status, output.readByteArray(), response.headers[HttpHeaders.ContentType]?.substringBefore(';'))
            }
        } catch (error: FirebaseException) {
            throw error
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            throw CancellationException("Firebase request cancelled")
        } catch (error: Exception) {
            // Engine exceptions may include request URLs or headers.
            currentCoroutineContext().ensureActive()
            if (error !is IOException) malformed()
            throw FirebaseException(FirebaseFailure.CONNECTIVITY)
        }
    }

    override fun close() = http.close()
}
