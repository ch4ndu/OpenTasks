package com.udnahc.opentasks.data.auth

import com.udnahc.opentasks.data.attachment.AttachmentFilePolicy
import io.ktor.client.HttpClient
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.TextContent
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.readByteArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun JsonObject.wireString(key: String): String =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content ?: malformed()

internal fun decimal(value: String): Long =
    value.toLongOrNull()?.takeIf { it >= 0 && it.toString() == value } ?: malformed()

internal fun JsonObject.positive(key: String): Long = decimal(requiredString(key)).takeIf { it > 0 } ?: malformed()

internal fun stalePocketBase(): Nothing = throw BackendException(BackendFailure.STALE)

internal class PocketBaseClient(private val origin: String, private val http: HttpClient) : AutoCloseable {
    init {
        require(origin == canonicalPocketBaseOrigin(origin))
    }

    suspend fun capabilities(): BackendConfig.PocketBase {
        val result = request("/api/opentasks/v1/capabilities").json()
        val instance = result.requiredString("instance")
        if ("error" in result || result["target"] != JsonPrimitive("0.40.6") || result["protocol"] != JsonPrimitive(1) ||
            instance.length != 32 || !instance.matches(pocketBaseIdPattern)
        ) malformed()
        return BackendConfig.PocketBase(origin, instance)
    }

    suspend fun password(email: String, password: String): JsonObject =
        request("/api/collections/users/auth-with-password", payload = buildJsonObject {
            put("identity", email)
            put("password", password)
        }.body(), auth = true).json()

    suspend fun refresh(token: String): JsonObject =
        request("/api/collections/users/auth-refresh", token, auth = true).json()

    suspend fun sync(
        binding: CacheBinding,
        credential: PocketBaseToken,
        action: String,
        importId: String?,
        fields: JsonObject = JsonObject(emptyMap()),
        file: ByteArray? = null,
    ): JsonObject {
        val envelope = envelope(binding, credential, action, importId, fields)
        val body = if (file == null) envelope.body() else MultiPartFormDataContent(formData {
            append("request", envelope.toString())
            append("file", file, Headers.build {
                append(HttpHeaders.ContentType, fields.requiredString("mimeType"))
                append(HttpHeaders.ContentDisposition, "filename=\"image\"")
            })
        })
        val limit = when (action) {
            "get" -> 4 * 1024 * 1024
            "page" -> 16 * 1024 * 1024
            else -> DEFAULT_LIMIT
        }
        val result = request(SYNC, credential.token, body, limit, action = action).json()
        if ("error" in result) malformed()
        if (result.requiredString("instance") != binding.serverInstanceId) {
            throw BackendException(BackendFailure.DENIED, destinationChanged = true)
        }
        if (result.requiredString("userId") != binding.accountId ||
            decimal(result.requiredString("sequence")) < credential.sequence
        ) stalePocketBase()
        return result
    }

    suspend fun download(
        binding: CacheBinding, credential: PocketBaseToken, importId: String?, fields: JsonObject,
    ): FirebaseReply = request(
        SYNC, credential.token, envelope(binding, credential, "download", importId, fields).body(),
        AttachmentFilePolicy.MAX_UPLOAD_BYTES.toInt(),
    )

    private fun JsonObject.body() = TextContent(toString(), ContentType.Application.Json)

    private fun envelope(
        binding: CacheBinding, credential: PocketBaseToken, action: String, importId: String?, fields: JsonObject,
    ) = buildJsonObject {
        require(binding.isValidPocketBaseBinding() && binding.canonicalEndpoint == origin)
        put("action", action)
        put("instance", binding.serverInstanceId)
        put("userId", binding.accountId)
        put("importId", importId.orEmpty())
        put("minSequence", credential.sequence.toString())
        for ((key, value) in fields) require(put(key, value) == null)
    }

    private suspend fun request(
        path: String,
        token: String? = null,
        payload: OutgoingContent? = null,
        limit: Int = DEFAULT_LIMIT,
        auth: Boolean = false,
        action: String? = null,
    ): FirebaseReply {
        try {
            return http.prepareRequest(origin + path) {
                method = if (payload == null && token == null) HttpMethod.Get else HttpMethod.Post
                header(HttpHeaders.CacheControl, "no-store")
                if (token != null) header(HttpHeaders.Authorization, token)
                if (payload != null) setBody(payload)
            }.execute { response ->
                val status = response.status.value
                when {
                    status == 401 && token != null || auth && status in setOf(400, 401, 403) ->
                        throw BackendException(BackendFailure.REJECTED)
                    status == 408 || status == 429 || status >= 500 -> throw BackendException(BackendFailure.TEMPORARY)
                    status == 413 -> throw BackendException(BackendFailure.TOO_LARGE)
                    status in 200..299 && status != 200 -> malformed()
                    status != 200 && status != 409 -> throw BackendException(BackendFailure.DENIED)
                }
                val maxBytes = if (status == 200) limit else DEFAULT_LIMIT
                val length = response.headers[HttpHeaders.ContentLength]?.let(::decimal)
                if (length != null && length > maxBytes) throw BackendException(BackendFailure.TOO_LARGE)
                val channel = response.bodyAsChannel()
                val buffer = Buffer()
                val chunk = ByteArray(8192)
                while (true) {
                    val remaining = maxBytes - buffer.size.toInt()
                    val count = channel.readAvailable(chunk, 0, minOf(chunk.size, remaining + 1))
                    if (count < 0) break
                    if (count > remaining) throw BackendException(BackendFailure.TOO_LARGE)
                    buffer.write(chunk, 0, count)
                }
                if (length != null && length != buffer.size) malformed()
                val reply = FirebaseReply(
                    status, buffer.readByteArray(), response.headers[HttpHeaders.ContentType]?.substringBefore(';'),
                )
                if (status == 409) {
                    val code = reply.json().requiredString("error")
                    when {
                        action == "write" && code == "stale" ||
                            action == "upload" && code == "versionExists" ||
                            action == "reserve" && (code == "occupied" || code == "reserved") ->
                            throw BackendException(BackendFailure.CONTENTION)
                        code == "instance" -> throw BackendException(BackendFailure.DENIED, destinationChanged = true)
                        code == "operationMismatch" -> throw BackendException(BackendFailure.DENIED)
                        else -> stalePocketBase()
                    }
                }
                reply
            }
        } catch (error: BackendException) {
            throw error
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            throw CancellationException("PocketBase request cancelled")
        } catch (error: Exception) {
            // Engine exceptions may contain credentials or server responses.
            currentCoroutineContext().ensureActive()
            if (error !is IOException) malformed()
            throw BackendException(BackendFailure.CONNECTIVITY)
        }
    }

    override fun close() = http.close()

    private companion object {
        const val DEFAULT_LIMIT = 64 * 1024
        const val SYNC = "/api/opentasks/v1/sync"
    }
}
