package com.udnahc.opentasks.data.sync

import com.udnahc.opentasks.data.auth.FirebaseException
import com.udnahc.opentasks.data.auth.FirebaseFailure
import com.udnahc.opentasks.data.auth.firebaseTestClient
import com.udnahc.opentasks.data.auth.testSession
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

internal fun markerDocument(owner: String, time: String, state: String, importId: String? = null): String {
    val token = if (importId == null) "" else ""","importId":{"stringValue":"$importId"}"""
    return """{"name":"$owner","updateTime":"$time","fields":{
        "schemaVersion":{"integerValue":"1"},"state":{"stringValue":"$state"}$token}}"""
}

class FirebaseNamespaceTest {
    private val owner = "projects/test-project/databases/(default)/documents/users/owner"
    private val time = "2026-12-12T12:00:00.123456Z"
    private val empty = """[{"readTime":"$time"}]"""
    private val missing = """{"missing":"$owner","readTime":"$time"}"""

    @Test
    fun emptyPreviewRequiresAllEightCollectionsAndNoMarkerBeforeOrAfter() = runTest {
        for (populated in listOf(false, true)) {
            var reads = 0
            val collections = mutableListOf<String>()
            firebaseTestClient { request ->
                if (request.url.encodedPath == "/v1/$owner") {
                    reads++
                    respond("""{"error":{"status":"NOT_FOUND"}}""", HttpStatusCode.NotFound)
                } else {
                    assertEquals("/v1/$owner:runQuery", request.url.encodedPath)
                    val query = Json.parseToJsonElement(request.body.toByteArray().decodeToString())
                        .jsonObject.getValue("structuredQuery").jsonObject
                    assertFalse("orderBy" in query || "where" in query)
                    assertEquals(JsonPrimitive(1), query["limit"])
                    val collection = query.getValue("from").jsonArray.single().jsonObject
                        .getValue("collectionId").jsonPrimitive.content
                    collections += collection
                    if (populated && collection == "habit_checks") {
                        respond("""[{"readTime":"$time","document":{"name":"$owner/$collection/old"}}]""")
                    } else respond(empty)
                }
            }.use { client ->
                assertEquals(!populated, FirebaseNamespace(client.testSession()).isEmpty())
                assertEquals(listOf("categories", "tags", "tasks", "attachments", "task_tags", "notes",
                    "countdowns", "task_completions", "habits", "habit_checks"), collections)
                assertEquals(if (populated) 1 else 2, reads)
            }
        }
    }

    @Test
    fun incompleteInventoryOrUnknownMarkerCannotAuthorizeImport() = runTest {
        val marker = markerDocument(owner, time, "ready")
        for (response in listOf(
            marker.replace("/owner", "/other"), marker.replace("\"1\"", "\"2\""),
            markerDocument(owner, time, "importing"), "[]",
        )) {
            firebaseTestClient { request ->
                if (response == "[]" && request.url.encodedPath == "/v1/$owner") {
                    respond("""{"error":{"status":"NOT_FOUND"}}""", HttpStatusCode.NotFound)
                } else respond(response)
            }.use { client ->
                val failure = assertFailsWith<FirebaseException> { FirebaseNamespace(client.testSession()).isEmpty() }
                assertEquals(FirebaseFailure.MALFORMED, failure.failure)
            }
        }
    }

    @Test
    fun reservationRechecksInventoryInTransactionAndLosesToACompetingClaim() = runTest {
        var commits = 0
        var queries = 0
        val rival = markerDocument(owner, time, "importing", "other")
        firebaseTestClient { request ->
            val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            when (request.url.encodedPath.substringAfterLast(':')) {
                "beginTransaction" -> respond("""{"transaction":"tx"}""")
                "batchGet" -> if (commits == 0) respond("[$missing]")
                    else respond("""[{"found":$rival,"readTime":"$time"}]""")
                "runQuery" -> {
                    queries++
                    assertEquals(JsonPrimitive("tx"), body["transaction"])
                    respond(empty)
                }
                "commit" -> {
                    commits++
                    val write = body.getValue("writes").jsonArray.single().jsonObject
                    assertEquals(JsonPrimitive(false), write.getValue("currentDocument").jsonObject["exists"])
                    val update = write.getValue("update").jsonObject
                    assertEquals(JsonPrimitive(owner), update["name"])
                    val fields = update.getValue("fields").jsonObject
                    assertEquals(JsonPrimitive("ours"), fields.getValue("importId").jsonObject["stringValue"])
                    assertEquals(JsonPrimitive("importing"), fields.getValue("state").jsonObject["stringValue"])
                    respond("""{"error":{"status":"ABORTED"}}""", HttpStatusCode.Conflict)
                }
                "rollback" -> respond("{}")
                else -> error("Unexpected request")
            }
        }.use { client ->
            val failure = assertFailsWith<FirebaseException> { FirebaseNamespace(client.testSession()).reserve("ours") }
            assertEquals(FirebaseFailure.STALE, failure.failure)
            assertEquals(10, queries)
            assertEquals(1, commits)
        }
    }

    @Test
    fun lostFinalizationAcknowledgementRequiresTheSameImportAndReadyState() = runTest {
        for (observedId in listOf("ours", "other")) {
            val marker = markerDocument(owner, time, "importing", "ours")
            var commits = 0
            firebaseTestClient { request ->
                when (request.url.encodedPath.substringAfterLast(':')) {
                    "beginTransaction" -> respond("""{"transaction":"tx"}""")
                    "batchGet" -> respond("""[{"found":$marker,"readTime":"$time"}]""")
                    "commit" -> {
                        commits++
                        val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                        val write = body.getValue("writes").jsonArray.single().jsonObject
                        assertEquals(JsonPrimitive(time), write.getValue("currentDocument").jsonObject["updateTime"])
                        val fields = write.getValue("update").jsonObject.getValue("fields").jsonObject
                        assertEquals(JsonPrimitive("ready"), fields.getValue("state").jsonObject["stringValue"])
                        assertEquals(JsonPrimitive("ours"), fields.getValue("importId").jsonObject["stringValue"])
                        throw IOException("lost")
                    }
                    "rollback" -> respond("{}")
                    else -> {
                        assertEquals("/v1/$owner", request.url.encodedPath)
                        respond(markerDocument(owner, time, "ready", observedId))
                    }
                }
            }.use { client ->
                val namespace = SyncPassContext(client.testSession(), importId = "ours").namespace
                if (observedId == "ours") namespace.finish("ours") else {
                    val failure = assertFailsWith<FirebaseException> { namespace.finish("ours") }
                    assertEquals(FirebaseFailure.STALE, failure.failure)
                }
                assertEquals(1, commits)
            }
        }
    }
}
