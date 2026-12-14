package com.udnahc.opentasks.data.sync

import com.udnahc.opentasks.data.auth.FirebaseAccountAuthenticator
import com.udnahc.opentasks.data.auth.FirebaseClient
import com.udnahc.opentasks.data.auth.FirebaseClientOptions
import com.udnahc.opentasks.data.auth.FirebaseService
import com.udnahc.opentasks.data.auth.FirebaseSession
import com.udnahc.opentasks.data.auth.MutexAccountMutationGate
import com.udnahc.opentasks.data.auth.TestFirebaseTokenStore
import com.udnahc.opentasks.data.extensions.uuid4
import com.udnahc.opentasks.di.createFirebaseClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.util.Base64
import java.util.Properties
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Ignore
import kotlin.test.Test

// After live approval, remove @Ignore locally and run only this class. Restore @Ignore immediately.
// OPENTASKS_FIREBASE_ variables: LIVE=checkpoint-B, PROJECT, A_EMAIL, A_PASSWORD, B_EMAIL, B_PASSWORD.
@Ignore
class FirebaseCheckpointTest {
    @Test
    fun syntheticAccounts() {
        check(System.getenv("CI") == null && System.getenv("GITHUB_ACTIONS") == null)
        check(System.getenv("OPENTASKS_FIREBASE_LIVE") == "checkpoint-B")
        val confirmed = env("PROJECT")
        check(env("A_EMAIL") != env("B_EMAIL"))
        env("A_PASSWORD")
        env("B_PASSWORD")
        val cwd = File(System.getProperty("user.dir"))
        val root = if (cwd.name == "composeApp") cwd.parentFile else cwd
        val properties = Properties()
        File(root, ".local/firebase-checkpoint.properties").inputStream().use { properties.load(it) }
        check(properties.getProperty("projectId") == confirmed)
        val bucket = properties.getProperty("bucket")
        check(bucket == "$confirmed.firebasestorage.app" || bucket == "$confirmed.appspot.com")
        val options = FirebaseClientOptions(confirmed, properties.getProperty("apiKey"), bucket)
        try {
            runBlocking {
                createFirebaseClient(options).use { first ->
                    createFirebaseClient(options).use { second ->
                        val a = first.login("A")
                        val b = first.login("B")
                        val peer = second.login("A")
                        check(a.uid == peer.uid && a.uid != b.uid)
                        fixture(a, peer, b)
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw CancellationException("Checkpoint cancelled")
        } catch (_: Exception) {
            error("Firebase checkpoint failed. Inspect only the disposable project.")
        }
    }

    private fun env(key: String) = requireNotNull(System.getenv("OPENTASKS_FIREBASE_$key")?.takeIf { it.isNotBlank() })

    private suspend fun FirebaseClient.login(account: String): FirebaseSession {
        val auth = FirebaseAccountAuthenticator(this, TestFirebaseTokenStore(), MutexAccountMutationGate()) { true }
        val session = auth.signIn(env("${account}_EMAIL"), env("${account}_PASSWORD"), 1)
        val name = "${FirebaseRecordGateway(session).documents}/users/${session.uid}"
        val marker = session.request(FirebaseService.FIRESTORE, "v1/$name")
        marker.requireSuccess()
        val data = marker.json()
        check(data["name"] == JsonPrimitive(name))
        val fields = data.getValue("fields").jsonObject
        check(fields.getValue("checkpoint").jsonObject["booleanValue"] == JsonPrimitive(true))
        check(fields.getValue("state").jsonObject["stringValue"] == JsonPrimitive("ready"))
        return session
    }

    private suspend fun fixture(a: FirebaseSession, peer: FirebaseSession, b: FirebaseSession) {
        val id = uuid4()
        val ids = setOf(id, "${id}_tie")
        val version = uuid4()
        val records = FirebaseRecordGateway(a)
        val files = FirebaseImageStore(a)
        val transaction = FirebaseTransaction(a)
        val png = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=")
        val create = uuid4()
        val revisions = transaction.write(ids, create) { source ->
            check(source.values.all { it == null })
            ids.associateWith { mapOf("id" to JsonPrimitive(it), "title" to JsonPrimitive("fixture"), "isDeleted" to JsonPrimitive(false)) }
        }
        var image: FirebaseImageVersion? = null
        try {
            check(transaction.write(ids, create, revisions) { error("Duplicate write") } == revisions)
            val time = requireNotNull(records.task(id)).changedAt
            val first = records.taskPage(FirebaseCursor(time), 1)
            val next = records.taskPage(requireNotNull(first.last), 1)
            check(first.records.single().id == id && next.records.single().id == "${id}_tie")
            check(next.records.single().changedAt == time)
            race(id, records, FirebaseRecordGateway(peer))
            check(files.metadata(id, version) == null)
            val uploaded = files.upload(id, version, "image/png", png)
            image = uploaded
            records.write("tasks", id, uuid4()) { requireNotNull(it).fields + ("imageVersion" to JsonPrimitive(version)) }
            val task = requireNotNull(records.task(id))
            check(task.revision == 4L && task.fields["title"] == JsonPrimitive("fixture12"))
            check(files.metadata(id, version)?.generation == uploaded.generation)
            check(files.download(id, version).contentEquals(png))
            denials(a, b, task, version, png)
            check(records.task(id)?.operationId == task.operationId)
            check(files.metadata(id, version)?.generation == uploaded.generation)
            check(files.download(id, version).contentEquals(png))
        } finally {
            val tombstones = transaction.write(ids, uuid4()) { rows ->
                rows.mapValues { (key, row) ->
                    val fields = requireNotNull(row).fields + ("isDeleted" to JsonPrimitive(true))
                    if (key == id && image != null) fields + ("imageVersion" to JsonPrimitive(version)) else fields
                }
            }
            image?.let { files.delete(id, version, it, tombstones.getValue(id)) }
        }
    }

    private suspend fun race(id: String, first: FirebaseRecordGateway, second: FirebaseRecordGateway) = coroutineScope {
        val read = CountDownLatch(1)
        val committed = CountDownLatch(1)
        val loser = async(Dispatchers.IO) {
            var attempts = 0
            val revision = second.write("tasks", id, uuid4()) { current ->
                val task = requireNotNull(current)
                if (++attempts == 1) {
                    check(task.revision == 1L)
                    read.countDown()
                    check(committed.await(30, TimeUnit.SECONDS))
                }
                task.fields + ("title" to JsonPrimitive(task.fields.getValue("title").content + "2"))
            }
            check(attempts == 2 && revision == 3L)
        }
        try {
            check(read.await(30, TimeUnit.SECONDS))
            check(first.write("tasks", id, uuid4()) {
                check(it?.revision == 1L)
                requireNotNull(it).fields + ("title" to JsonPrimitive("fixture1"))
            } == 2L)
        } finally {
            committed.countDown()
        }
        loser.await()
    }

    private suspend fun denials(a: FirebaseSession, b: FirebaseSession, task: FirebaseRecord, version: String, png: ByteArray) {
        val gateway = FirebaseRecordGateway(a)
        val name = gateway.taskName(task.id)
        val base = "v0/b/${a.options.bucket}/o"
        val key = "users/${a.uid}/attachments/${task.id}/$version"
        val objectPath = "$base/${key.encodeURLParameter()}"
        val write = gateway.writeJson(name, task.updateTime, task.revision + 1, uuid4(), task.fields)
        val body = """{"writes":[$write]}""".encodeToByteArray()
        val invalid = gateway.writeJson(
            name, task.updateTime, task.revision + 1, uuid4(), task.fields + ("title" to JsonPrimitive("")),
        )
        val commit = "v1/${gateway.documents}:commit"
        check(a.request(FirebaseService.FIRESTORE, commit, """{"writes":[$invalid]}""".encodeToByteArray()).status == 403)
        HttpClient(OkHttp) {
            followRedirects = false
            engine {
                config {
                    followRedirects(false)
                    followSslRedirects(false)
                    retryOnConnectionFailure(false)
                }
            }
        }.use { anonymous ->
            for (actor in listOf(b, null)) {
                suspend fun denied(
                    service: FirebaseService,
                    path: String,
                    payload: ByteArray? = null,
                    delete: Boolean = false,
                    type: ContentType = ContentType.Application.Json,
                ) {
                    val status = if (actor != null) {
                        actor.request(service, path, payload, type, delete = delete).status
                    } else {
                        anonymous.prepareRequest("https://${service.host}/$path") {
                            method = if (delete) HttpMethod.Delete else if (payload == null) HttpMethod.Get else HttpMethod.Post
                            if (payload != null) {
                                if (service == FirebaseService.STORAGE) headers.append("X-Goog-Upload-Protocol", "multipart")
                                contentType(type)
                                setBody(payload)
                            }
                        }.execute { it.status.value }
                    }
                    check(status == 403 || (actor == null && status == 401))
                }
                denied(FirebaseService.FIRESTORE, "v1/$name")
                denied(FirebaseService.FIRESTORE, "v1/${name.substringBeforeLast('/')}?pageSize=1")
                denied(FirebaseService.FIRESTORE, commit, body)
                denied(FirebaseService.STORAGE, "$objectPath?alt=media")
                denied(FirebaseService.STORAGE, "$base?prefix=${key.substringBeforeLast('/').encodeURLParameter()}")
                denied(FirebaseService.STORAGE, objectPath, delete = true)
                for (target in listOf(key, "${key}_other")) {
                    val prefix = "--probe\r\nContent-Type: application/json\r\n\r\n{\"name\":\"$target\",\"contentType\":\"image/png\"}\r\n" +
                        "--probe\r\nContent-Type: image/png\r\n\r\n"
                    denied(FirebaseService.STORAGE, "$base?name=${target.encodeURLParameter()}",
                        prefix.encodeToByteArray() + png + "\r\n--probe--\r\n".encodeToByteArray(),
                        type = ContentType("multipart", "related").withParameter("boundary", "probe"))
                }
                check(FirebaseImageStore(a).metadata(task.id, "${version}_other") == null)
            }
        }
    }
}
