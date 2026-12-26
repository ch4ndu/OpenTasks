package com.udnahc.opentasks.data.sync

import com.udnahc.opentasks.data.auth.FirebaseException
import com.udnahc.opentasks.data.auth.FirebaseFailure
import com.udnahc.opentasks.data.auth.firebaseTestClient
import com.udnahc.opentasks.data.auth.testSession
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class FirebaseTransactionTest {
    private val root = "projects/test-project/databases/(default)/documents/users/owner/tasks"
    private val time = "2026-12-12T12:34:56.000123Z"
    private val result = """{"updateTime":"$time","transformResults":[{"timestampValue":"$time"}]}"""
    private val ids = setOf("a", "b")
    private val owner = root.removeSuffix("/tasks")

    private fun task(id: String, revision: Int, operation: String) = """
        {"name":"$root/$id","updateTime":"$time","fields":{
        "id":{"stringValue":"$id"},"title":{"stringValue":"title"},"isDeleted":{"booleanValue":false},
        "revision":{"integerValue":"$revision"},"operationId":{"stringValue":"$operation"},
        "changedAt":{"timestampValue":"$time"}}}
    """

    private fun found(id: String, revision: Int, operation: String) =
        """{"found":${task(id, revision, operation)},"readTime":"$time"}"""

    private fun missing(path: String) = """{"missing":"$owner/$path","readTime":"$time"}"""

    @Test
    fun firstWriteClaimsReadyAndCreatesRecordInOneCommit() = runTest {
        val tag = FirebaseKey("tags", "a")
        var queries = 0
        firebaseTestClient { request ->
            when (request.url.encodedPath.substringAfterLast(':')) {
                "beginTransaction" -> respond("""{"transaction":"tx"}""")
                "batchGet" -> respond("""[{"missing":"$owner","readTime":"$time"},${missing(tag.path)}]""")
                "runQuery" -> {
                    queries++
                    respond("""[{"readTime":"$time"}]""")
                }
                "commit" -> {
                    val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                    assertEquals(JsonPrimitive("tx"), body["transaction"])
                    val writes = body.getValue("writes").jsonArray
                    assertEquals(2, writes.size)
                    val marker = writes.first().jsonObject
                    val update = marker.getValue("update").jsonObject
                    assertEquals(JsonPrimitive(owner), update["name"])
                    assertEquals(JsonPrimitive(false), marker.getValue("currentDocument").jsonObject["exists"])
                    val fields = update.getValue("fields").jsonObject
                    assertEquals(JsonPrimitive("ready"), fields.getValue("state").jsonObject["stringValue"])
                    assertEquals(JsonPrimitive("1"), fields.getValue("schemaVersion").jsonObject["integerValue"])
                    assertEquals(JsonPrimitive("$owner/tags/a"), writes.last().jsonObject.getValue("update").jsonObject["name"])
                    respond("""{"writeResults":[{"updateTime":"$time"},$result]}""")
                }
                else -> error("Unexpected request")
            }
        }.use { client ->
            val revisions = FirebaseTransaction(client.testSession()).writeRecords(setOf(tag), "first") {
                mapOf(tag to mapOf("id" to JsonPrimitive(tag.id)))
            }
            assertEquals(mapOf("tags/a" to 1L), revisions)
            assertEquals(10, queries)
        }
    }

    @Test
    fun completionAndTaskCommitTogetherWithoutRewritingTheReadOnlyCategory() = runTest {
        val taskKey = FirebaseKey("tasks", "a")
        val category = FirebaseKey("categories", "a")
        val event = FirebaseKey("task_completions", "a:123")
        val marker = markerDocument(owner, time, "ready")
        val parent = found("a", 7, "parent").replace("/tasks/", "/categories/")
        val current = found("a", 2, "base")
        firebaseTestClient { request ->
            val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            when (request.url.encodedPath.substringAfterLast(':')) {
                "beginTransaction" -> respond("""{"transaction":"tx"}""")
                "batchGet" -> {
                    val names = listOf(owner, "$owner/${taskKey.path}", "$owner/${event.path}", "$owner/${category.path}")
                    assertEquals(names.map { JsonPrimitive(it) }.toSet(), body.getValue("documents").jsonArray.toSet())
                    respond("""[$parent,${missing(event.path)},$current,{"found":$marker,"readTime":"$time"}]""")
                }
                "commit" -> {
                    val writes = body.getValue("writes").jsonArray
                    val paths = writes.map { it.jsonObject.getValue("update").jsonObject["name"] }
                    assertEquals(listOf(JsonPrimitive("$root/a"), JsonPrimitive("$owner/${event.path}")), paths)
                    assertEquals(JsonPrimitive(time), writes.first().jsonObject.getValue("currentDocument").jsonObject["updateTime"])
                    assertEquals(JsonPrimitive(false), writes.last().jsonObject.getValue("currentDocument").jsonObject["exists"])
                    respond("""{"writeResults":[$result,$result]}""")
                }
                else -> error("Unexpected request")
            }
        }.use { client ->
            val revisions = SyncPassContext(client.testSession()).transaction.writeRecords(
                setOf(taskKey, event), "complete", dependencies = setOf(category),
            ) { rows ->
                assertEquals(7L, rows[category]?.revision)
                mapOf(
                    taskKey to requireNotNull(rows[taskKey]).fields,
                    event to mapOf("id" to JsonPrimitive(event.id), "taskId" to JsonPrimitive(taskKey.id)),
                )
            }
            assertEquals(mapOf(taskKey.path to 3L, event.path to 1L), revisions)
        }
    }

    @Test
    fun confirmedTaskDeletionBlocksResurrectionBeforeCommit() = runTest {
        val task = FirebaseKey("tasks", "a")
        val deleted = found("a", 3, "deleted").replace("false", "true")
        val marker = markerDocument(owner, time, "ready")
        val actions = mutableListOf<String>()
        firebaseTestClient { request ->
            val action = request.url.encodedPath.substringAfterLast(':')
            actions += action
            when (action) {
                "beginTransaction" -> respond("""{"transaction":"tx"}""")
                "batchGet" -> respond("""[$deleted,{"found":$marker,"readTime":"$time"}]""")
                "rollback" -> respond("{}")
                else -> error("No commit is permitted after deletion")
            }
        }.use { client ->
            val transaction = SyncPassContext(client.testSession()).transaction
            val failure = withContext(Dispatchers.Default) {
                assertFailsWith<FirebaseException> {
                    transaction.writeRecords(setOf(task), "late") { rows ->
                        val fields = requireNotNull(rows[task]).fields
                        mapOf(task to fields + ("isDeleted" to JsonPrimitive(false)))
                    }
                }
            }
            assertEquals(FirebaseFailure.STALE, failure.failure)
            assertEquals(listOf("beginTransaction", "batchGet", "rollback"), actions)
        }
    }

    @Test
    fun onlyTheReservedSeedCanCreateHistoryWithoutAParentWrite() = runTest {
        val event = FirebaseKey("task_completions", "legacy:a")
        val marker = markerDocument(owner, time, "importing", "seed")
        var commits = 0
        firebaseTestClient { request ->
            when (request.url.encodedPath.substringAfterLast(':')) {
                "beginTransaction" -> respond("""{"transaction":"tx"}""")
                "batchGet" -> respond("""[${missing(event.path)},{"found":$marker,"readTime":"$time"}]""")
                "commit" -> {
                    commits++
                    val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                    val update = body.getValue("writes").jsonArray.single().jsonObject.getValue("update").jsonObject
                    val fields = update.getValue("fields").jsonObject
                    assertEquals(JsonPrimitive("seed"), fields.getValue("importId").jsonObject["stringValue"])
                    respond("""{"writeResults":[$result]}""")
                }
                "rollback" -> respond("{}")
                else -> error("Unexpected request")
            }
        }.use { client ->
            val transaction = SyncPassContext(client.testSession(), importId = "seed").transaction
            for (wrong in listOf(null, "other")) {
                val failure = assertFailsWith<FirebaseException> {
                    transaction.writeRecords(setOf(event), "op", importId = wrong) { error("Wrong reservation") }
                }
                assertEquals(FirebaseFailure.STALE, failure.failure)
            }
            val revisions = transaction.writeRecords(setOf(event), "op", importId = "seed") {
                mapOf(event to mapOf("id" to JsonPrimitive(event.id), "taskId" to JsonPrimitive("a")))
            }
            assertEquals(mapOf(event.path to 1L), revisions)
            assertEquals(1, commits)
        }
    }

    @Test
    fun lostRecordCommitWithMalformedRereadPreservesOnlyTheAttemptedRevision() = runTest {
        val target = FirebaseKey("tasks", "a")
        val dependency = FirebaseKey("tasks", "b")
        val marker = markerDocument(owner, time, "ready")
        var commits = 0
        firebaseTestClient { request ->
            when (request.url.encodedPath.substringAfterLast(':')) {
                "beginTransaction" -> respond("""{"transaction":"tx"}""")
                "batchGet" -> if (commits == 0) {
                    respond("""[${found("a", 2, "base")},${found("b", 7, "other")},{"found":$marker,"readTime":"$time"}]""")
                } else {
                    val invalid = found("a", 3, "ours").replace("\"integerValue\":\"3\"", "\"integerValue\":3")
                    respond("[$invalid]")
                }
                "commit" -> {
                    commits++
                    throw IOException("lost")
                }
                "rollback" -> respond("{}")
                else -> error("Unexpected request")
            }
        }.use { client ->
            val failure = assertFailsWith<FirebaseException> {
                FirebaseTransaction(client.testSession()).writeRecords(setOf(target), "ours", setOf(dependency)) {
                    mapOf(target to requireNotNull(it[target]).fields)
                }
            }
            assertEquals(FirebaseFailure.UNCERTAIN, failure.failure)
            assertEquals(mapOf(target.path to 3L), failure.uncertainRevisions)
            assertEquals(1, commits)
        }
    }

    @Test
    fun competingClientForcesNewTransactionAndRereadBeforeAtomicCommit() = runTest {
        withContext(Dispatchers.Default) {
            var won = false
            var begins = 0
            var rollbacks = 0
            val bases = mutableListOf<Long>()
            firebaseTestClient { request ->
                if (request.url.encodedPath.endsWith(":commit")) {
                    won = true
                    respond("""{"writeResults":[$result]}""")
                } else respond(task("a", 1, "initial"))
            }.use { competing ->
                firebaseTestClient { request ->
                    val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                    when (request.url.encodedPath.substringAfterLast(':')) {
                        "beginTransaction" -> respond("""{"transaction":"tx${++begins}"}""")
                        "batchGet" -> {
                            assertEquals(JsonPrimitive("tx$begins"), body["transaction"])
                            assertEquals(setOf(JsonPrimitive("$root/a"), JsonPrimitive("$root/b")),
                                body.getValue("documents").jsonArray.toSet())
                            val first = if (won) found("a", 2, "other") else found("a", 1, "initial")
                            respond("""[{"missing":"$root/b","readTime":"$time"},$first]""")
                        }
                        "commit" -> {
                            assertEquals(JsonPrimitive("tx$begins"), body["transaction"])
                            val writes = body.getValue("writes").jsonArray
                            assertEquals(2, writes.size)
                            assertEquals(JsonPrimitive(time), writes[0].jsonObject.getValue("currentDocument").jsonObject["updateTime"])
                            assertEquals(JsonPrimitive(false), writes[1].jsonObject.getValue("currentDocument").jsonObject["exists"])
                            if (!won) {
                                FirebaseRecordGateway(competing.testSession()).write("tasks", "a", "other") {
                                    requireNotNull(it).fields
                                }
                                respond("""{"error":{"status":"ABORTED"}}""", HttpStatusCode.Conflict)
                            } else respond("""{"writeResults":[$result,$result]}""")
                        }
                        "rollback" -> {
                            rollbacks++
                            respond("{}")
                        }
                        else -> error("Unexpected operation")
                    }
                }.use { client ->
                    val revisions = FirebaseTransaction(client.testSession()).write(ids, "ours") { rows ->
                        val a = requireNotNull(rows["a"])
                        bases += a.revision
                        mapOf("a" to a.fields, "b" to a.fields + ("id" to JsonPrimitive("b")))
                    }
                    assertEquals(listOf(1L, 2L), bases)
                    assertEquals(mapOf("a" to 3L, "b" to 1L), revisions)
                    assertEquals(2, begins)
                    assertEquals(1, rollbacks)
                }
            }
        }
    }

    @Test
    fun lostCommitNeedsBothMatchingRevisionsAndOperationIds() = runTest {
        for (both in listOf(true, false)) {
            var commits = 0
            firebaseTestClient { request ->
                when (request.url.encodedPath.substringAfterLast(':')) {
                    "beginTransaction" -> respond("""{"transaction":"tx"}""")
                    "batchGet" -> if (commits == 0) {
                        respond("[${found("a", 1, "initial")},${found("b", 1, "initial")}]")
                    } else {
                        val b = if (both) found("b", 2, "ours") else found("b", 3, "other")
                        respond("[${found("a", 2, "ours")},$b]")
                    }
                    "commit" -> {
                        commits++
                        throw IOException("lost")
                    }
                    else -> respond("{}")
                }
            }.use { client ->
                suspend fun write() = FirebaseTransaction(client.testSession()).write(ids, "ours") { records ->
                    records.mapValues { requireNotNull(it.value).fields }
                }
                val expected = mapOf("a" to 2L, "b" to 2L)
                if (both) assertEquals(expected, write()) else {
                    val failure = assertFailsWith<FirebaseException> { write() }
                    assertEquals(FirebaseFailure.UNCERTAIN, failure.failure)
                    assertEquals(expected, failure.uncertainRevisions)
                }
                assertEquals(1, commits)
            }
        }
    }

    @Test
    fun incompleteBatchRollsBackWithoutComputingOrWriting() = runTest {
        withContext(Dispatchers.Default) {
            val actions = mutableListOf<String>()
            firebaseTestClient { request ->
                val action = request.url.encodedPath.substringAfterLast(':')
                actions += action
                when (action) {
                    "beginTransaction" -> respond("""{"transaction":"tx"}""")
                    "batchGet" -> respond("[${found("a", 1, "initial")}]")
                    else -> respond("{}")
                }
            }.use { client ->
                val error = assertFailsWith<FirebaseException> {
                    FirebaseTransaction(client.testSession()).write(ids, "op") { error("Incomplete input") }
                }
                assertEquals(FirebaseFailure.MALFORMED, error.failure)
                assertEquals(listOf("beginTransaction", "batchGet", "rollback"), actions)
            }
        }
    }

    @Test
    fun cancellationAfterBeginRollsBackAndNeverCommits() = runTest {
        withContext(Dispatchers.Default) {
            val reading = CompletableDeferred<Unit>()
            var rolledBack = false
            firebaseTestClient { request ->
                when (request.url.encodedPath.substringAfterLast(':')) {
                    "beginTransaction" -> respond("""{"transaction":"tx"}""")
                    "batchGet" -> {
                        reading.complete(Unit)
                        awaitCancellation()
                    }
                    "rollback" -> {
                        assertEquals("""{"transaction":"tx"}""", request.body.toByteArray().decodeToString())
                        rolledBack = true
                        respond("", HttpStatusCode.ServiceUnavailable)
                    }
                    else -> error("Unexpected commit")
                }
            }.use { client ->
                val job = launch { FirebaseTransaction(client.testSession()).write(ids, "op") { error("No snapshot") } }
                reading.await()
                job.cancelAndJoin()
                assertEquals(true, rolledBack)
            }
        }
    }
}
