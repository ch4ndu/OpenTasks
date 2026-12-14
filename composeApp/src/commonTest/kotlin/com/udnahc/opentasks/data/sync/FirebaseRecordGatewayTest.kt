package com.udnahc.opentasks.data.sync

import com.udnahc.opentasks.data.auth.FirebaseException
import com.udnahc.opentasks.data.auth.FirebaseFailure
import com.udnahc.opentasks.data.auth.firebaseTestClient
import com.udnahc.opentasks.data.auth.testSession
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

// Existing JVM adapter fixtures decode the Firestore commit body through the concrete gateway.
internal fun SyncRecordGateway.decode(document: JsonObject, name: String): FirebaseRecord =
    (this as FirebaseRecordGateway).decode(document, name)

class FirebaseRecordGatewayTest {
    private val root = "projects/test-project/databases/(default)/documents"
    private val name = "$root/users/owner/tasks/task"
    private val time = "2026-12-12T16:01:02.123456Z"
    private val absent = """{"error":{"status":"NOT_FOUND"}}"""
    private val committed = """{"writeResults":[{"updateTime":"$time","transformResults":[{"timestampValue":"$time"}]}]}"""

    private fun document(revision: Long, operation: String, id: String = "task", collection: String = "tasks") = """
        {"name":"$root/users/owner/$collection/$id","updateTime":"$time","fields":{
          "id":{"stringValue":"$id"},
          "revision":{"integerValue":"$revision"},"operationId":{"stringValue":"$operation"},
          "changedAt":{"timestampValue":"$time"},"title":{"stringValue":"remote"}
        }}
    """

    private fun row(id: String, changedAt: String = time): String {
        val record = document(2, "op", id)
            .replace(time, changedAt)
            .replace("\"title\":", """"isDeleted":{"booleanValue":false},"title":""")
        return """{"document":$record,"readTime":"$time"}"""
    }

    @Test
    fun tiedPageStartsInclusiveThenContinuesStrictlyEvenWhenAllRevisionsAreKnown() = runTest {
        var calls = 0
        firebaseTestClient { request ->
            assertEquals("/v1/$root/users/owner:runQuery", request.url.encodedPath)
            val query = Json.parseToJsonElement(request.body.toByteArray().decodeToString())
                .jsonObject.getValue("structuredQuery").jsonObject
            val cursor = if (++calls == 1) """{"before":true,"values":[{"timestampValue":"$time"}]}"""
            else """{"before":false,"values":[{"timestampValue":"$time"},{"referenceValue":"$root/users/owner/tasks/b"}]}"""
            assertEquals(Json.parseToJsonElement(cursor), query["startAt"])
            assertEquals(Json.parseToJsonElement("""[
                {"field":{"fieldPath":"changedAt"},"direction":"ASCENDING"},
                {"field":{"fieldPath":"__name__"},"direction":"ASCENDING"}]"""), query["orderBy"])
            if (calls == 1) respond("[${row("a")},${row("b")}]") else respond("[${row("c")}]")
        }.use { client ->
            val gateway = SyncPassContext(client.testSession()).gateway
            val first = gateway.page("tasks", FirebaseCursor(time), 2) { 2L }
            assertEquals(true, first.hasMore)
            assertEquals(0, first.records.size)
            assertEquals(FirebaseCursor(time, "b"), first.last)
            val second = gateway.page("tasks", first.last, 2) { 1L }
            assertEquals("c", second.records.single().id)
            assertEquals(false, second.hasMore)
        }
    }

    @Test
    fun collectionReadsKeepCompoundIdentitiesScopedAndResumeAfterTheExactPair() = runTest {
        val id = "task:tag"
        val record = document(3, "op", id, "task_tags")
        val path = "$root/users/owner/task_tags/$id"
        firebaseTestClient { request ->
            if (request.method == HttpMethod.Get) {
                assertEquals("/v1/$path", request.url.encodedPath)
                respond(record)
            } else {
                val query = Json.parseToJsonElement(request.body.toByteArray().decodeToString())
                    .jsonObject.getValue("structuredQuery").jsonObject
                assertEquals(Json.parseToJsonElement("""[{"collectionId":"task_tags"}]"""), query["from"])
                val previous = "$root/users/owner/task_tags/task:a"
                val cursor = """{"before":false,"values":[{"timestampValue":"$time"},{"referenceValue":"$previous"}]}"""
                assertEquals(Json.parseToJsonElement(cursor), query["startAt"])
                respond("""[{"readTime":"$time","document":$record}]""")
            }
        }.use { client ->
            val gateway = FirebaseRecordGateway(client.testSession())
            assertEquals(id, gateway.read("task_tags", id)?.id)
            val page = gateway.page("task_tags", FirebaseCursor(time, "task:a"))
            assertEquals(3L, page.records.single().revision)
            assertEquals(FirebaseCursor(time, id), page.last)
            assertFailsWith<IllegalArgumentException> { gateway.read("users", "other") }
            assertFailsWith<IllegalArgumentException> { gateway.read("tags", "../tag") }
        }
    }

    @Test
    fun invalidRecordIdentityAndAmbiguousTypedValuesAreRejected() = runTest {
        val valid = document(1, "op", "note", "notes")
        for (response in listOf(
            valid.replace("owner/notes", "other/notes"),
            valid.replace("owner/notes", "owner/tags"),
            valid.replace("""{"stringValue":"note"}""", """{"stringValue":"different"}"""),
            valid.replace(""""id":""", """"other":"""),
            valid.replace(""""stringValue":"remote"""", """"stringValue":"remote","integerValue":"1""""),
        )) {
            firebaseTestClient { respond(response) }.use { client ->
                val error = assertFailsWith<FirebaseException> {
                    FirebaseRecordGateway(client.testSession()).read("notes", "note")
                }
                assertEquals(FirebaseFailure.MALFORMED, error.failure)
            }
        }
    }

    @Test
    fun partialHttpResponseCannotAdvanceEvenWithAnOtherwiseValidDocument() = runTest {
        firebaseTestClient { respond("[${row("a")}]", HttpStatusCode.PartialContent) }.use { client ->
            val error = assertFailsWith<FirebaseException> {
                FirebaseRecordGateway(client.testSession()).taskPage()
            }
            assertEquals(FirebaseFailure.MALFORMED, error.failure)
        }
    }

    @Test
    fun malformedPartialSkippedForeignAndNonAdvancingPagesPublishNothing() = runTest {
        val good = row("b")
        val cursor = FirebaseCursor(time, "a")
        for (response in listOf(
            "[]", "[$good,{}", "[$good,{\"error\":{}}]", "[${row("a")}]", "[$good,$good]",
            "[${row("c")},$good]", "[${row("d", time.replace("456Z", "455Z"))}]",
            "[${good.replace("/owner/", "/other/")}]", "[${good.replaceFirst("{", "{\"skippedResults\":1,")}]",
            "[${good.replaceFirst("{", "{\"done\":false,")}]",
        )) {
            firebaseTestClient { respond(response) }.use { client ->
                var accepted = 0
                val error = assertFailsWith<FirebaseException> {
                    FirebaseRecordGateway(client.testSession()).taskPage(cursor, 2) {
                        accepted++
                        null
                    }
                }
                assertEquals(FirebaseFailure.MALFORMED, error.failure)
                assertEquals(0, accepted)
            }
        }
    }

    @Test
    fun racingCreateRereadsThenRecomputesWithExactPreconditionAndTypedValues() = runTest {
        var calls = 0
        val bases = mutableListOf<Long?>()
        firebaseTestClient { request ->
            assertEquals("firestore.googleapis.com", request.url.host)
            assertEquals("Bearer test-id-token", request.headers[HttpHeaders.Authorization])
            calls++
            if (request.method == HttpMethod.Get) {
                assertEquals("/v1/$name", request.url.encodedPath)
                if (calls == 1) respond(absent, HttpStatusCode.NotFound) else respond(document(1, "race"))
            } else {
                assertEquals(HttpMethod.Post, request.method)
                assertEquals("/v1/$root:commit", request.url.encodedPath)
                val create = calls == 2
                val condition = if (create) """{"exists":false}""" else """{"updateTime":"$time"}"""
                val expected = """
                    {"writes":[{
                        "update":{"name":"$name","fields":{
                            "id":{"stringValue":"task"},
                            "title":{"stringValue":"${if (create) "new" else "remote"}"},
                            "done":{"booleanValue":false},"due":{"nullValue":null},
                            "count":{"integerValue":"42"},"revision":{"integerValue":"${if (create) 1 else 2}"},
                            "operationId":{"stringValue":"operation"}
                        }},
                        "currentDocument":$condition,
                        "updateTransforms":[{"fieldPath":"changedAt","setToServerValue":"REQUEST_TIME"}]
                    }]}
                """
                assertEquals(Json.parseToJsonElement(expected), Json.parseToJsonElement(request.body.toByteArray().decodeToString()))
                if (create) respond("""{"error":{"status":"ALREADY_EXISTS"}}""", HttpStatusCode.Conflict)
                else respond(committed)
            }
        }.use { client ->
            val revision = FirebaseRecordGateway(client.testSession()).write("tasks", "task", "operation") { prior ->
                bases += prior?.revision
                mapOf(
                    "id" to JsonPrimitive("task"),
                    "title" to (prior?.fields?.get("title") ?: JsonPrimitive("new")),
                    "done" to JsonPrimitive(false),
                    "due" to JsonNull,
                    "count" to JsonPrimitive(42),
                )
            }
            assertEquals(2L, revision)
            assertEquals(listOf(null, 1L), bases)
            assertEquals(4, calls)
        }
    }

    @Test
    fun uncertainRetryStopsBeforeRecomputingWhenContentionRevealsALaterWrite() = runTest {
        var reads = 0
        var commits = 0
        var computations = 0
        firebaseTestClient { request ->
            if (request.method == HttpMethod.Get) {
                if (++reads == 1) respond(document(1, "base")) else respond(document(3, "other"))
            } else {
                assertEquals(HttpMethod.Post, request.method)
                commits++
                respond("""{"error":{"status":"ABORTED"}}""", HttpStatusCode.Conflict)
            }
        }.use { client ->
            val gateway = FirebaseRecordGateway(client.testSession())
            val error = assertFailsWith<FirebaseException> {
                gateway.write("tasks", "task", "ours", uncertainRevision = 2L) {
                    computations++
                    mapOf("id" to JsonPrimitive("task"), "title" to JsonPrimitive("local"))
                }
            }
            assertEquals(FirebaseFailure.UNCERTAIN, error.failure)
            assertEquals(2L, error.uncertainRevision)
            assertEquals(2, reads)
            assertEquals(1, computations)
            assertEquals(1, commits)
        }
    }

    @Test
    fun lostReplyRequiresBothExactOperationAndRevisionWithoutRepeatingTheCommit() = runTest {
        for ((operation, revision) in listOf("ours" to 1L, "other" to 1L, "ours" to 2L)) {
            var calls = 0
            firebaseTestClient { request ->
                when (++calls) {
                    1 -> respond(absent, HttpStatusCode.NotFound)
                    2 -> {
                        assertEquals(HttpMethod.Post, request.method)
                        throw IOException("lost reply")
                    }
                    else -> {
                        assertEquals(HttpMethod.Get, request.method)
                        respond(document(revision, operation))
                    }
                }
            }.use { client ->
                val gateway = FirebaseRecordGateway(client.testSession())
                suspend fun write() = gateway.write("tasks", "task", "ours") {
                    mapOf("id" to JsonPrimitive("task"), "title" to JsonPrimitive("remote"))
                }
                if (operation == "ours" && revision == 1L) {
                    assertEquals(1L, write())
                } else {
                    val error = assertFailsWith<FirebaseException> { write() }
                    assertEquals(FirebaseFailure.UNCERTAIN, error.failure)
                    assertEquals(1L, error.uncertainRevision)
                }
                assertEquals(3, calls)
            }
        }
    }

    @Test
    fun rejectsForeignDocumentBeforeComputingAWrite() = runTest {
        firebaseTestClient { respond(document(1, "race").replace("/owner/", "/other/")) }.use { client ->
            val error = assertFailsWith<FirebaseException> {
                FirebaseRecordGateway(client.testSession()).write("tasks", "task", "ours") { error("Foreign snapshot") }
            }
            assertEquals(FirebaseFailure.MALFORMED, error.failure)
        }
    }
}
