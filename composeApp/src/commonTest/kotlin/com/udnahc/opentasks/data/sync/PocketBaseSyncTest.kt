package com.udnahc.opentasks.data.sync

import com.udnahc.opentasks.data.auth.*
import com.udnahc.opentasks.data.database.AppDatabase
import com.udnahc.opentasks.data.model.AppConstants
import com.udnahc.opentasks.data.model.RecurrenceType
import com.udnahc.opentasks.data.model.TaskStatus
import com.udnahc.opentasks.data.settings.AccountStateStore
import com.udnahc.opentasks.data.sync.adapters.TagSyncAdapter
import com.udnahc.opentasks.data.sync.records.*
import com.udnahc.opentasks.testutil.testTask
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlinx.serialization.json.*
import kotlin.test.*

internal suspend fun withPocketBase(
    handler: MockRequestHandler,
    block: suspend (PocketBaseSession) -> Unit,
) {
    val config = pocketBaseConfig
    val token = PocketBaseToken("test-token", 0)
    val binding = config.binding("owner", 8)
    val tokens = TestFirebaseTokenStore(token.encode(binding))
    val http = pocketBaseHttp { request ->
        if (request.method == HttpMethod.Get) {
            assertEquals("${config.origin}/api/opentasks/v1/capabilities", request.url.toString())
            assertNull(request.headers[HttpHeaders.Authorization])
            respond(capability())
        } else handler.invoke(this, request)
    }
    PocketBaseClient(config.origin, http).use { client ->
        val auth = PocketBaseAuthenticator(
            config, client, tokens, MutexAccountMutationGate(), FakeAccountStateStore(binding), { null },
        ) { true }
        block(PocketBaseSession(auth, PocketBaseIdentity("owner", 8, BackendSlot.ACTIVE), null, token))
    }
}

internal suspend fun HttpRequestData.pocketBaseBody(): JsonObject {
    assertEquals(HttpMethod.Post, method)
    assertEquals("${pocketBaseConfig.origin}/api/opentasks/v1/sync", url.toString())
    assertEquals("test-token", headers[HttpHeaders.Authorization])
    val json = Json.parseToJsonElement(body.toByteArray().decodeToString()).jsonObject
    assertEquals(pocketBaseConfig.instanceId, json.requiredString("instance"))
    assertEquals("owner", json.requiredString("userId"))
    return json
}

internal fun pocketBaseRow(
    collection: String, fields: Map<String, JsonPrimitive>, revision: Long = 1, importId: String = "",
) = buildJsonObject {
    put("collection", collection)
    put("id", fields.getValue("id"))
    put("payload", JsonObject(fields).toString())
    put("operationId", "previous")
    put("importId", importId)
    put("changedAt", "9")
    put("revision", revision.toString())
}

private fun tag(id: String, revision: Long = 1, importId: String = "") = pocketBaseRow(
    "tags", TagRecord(id, "Home", null, false, 1, 2).fields(TagRecord.serializer()), revision, importId,
)

private val inboxCategory = FirebaseKey("categories", AppConstants.DEFAULT_INBOX_ID)

private fun JsonObject.pairedRead(task: JsonObject? = null): String {
    val row = when (requiredString("collection")) {
        "categories" -> {
            assertEquals(inboxCategory.id, requiredString("id"))
            val inbox = CategoryRecord(inboxCategory.id, "Inbox", "inbox", 0, false, 1, 2)
            pocketBaseRow("categories", inbox.fields(CategoryRecord.serializer()))
        }
        "tasks" -> task
        "task_completions" -> null
        else -> error("Unexpected paired read")
    }
    return pocketBaseResponse(""""record":$row""")
}

private fun page(vararg rows: JsonObject, more: Boolean = false) =
    pocketBaseResponse(""""records":${JsonArray(rows.toList())},"hasMore":$more""")

// The existing JVM Room fixture supplies a database and its account store.
internal suspend fun verifyPocketBaseAdapter(database: AppDatabase, state: AccountStateStore) {
    val adapter = TagSyncAdapter(database)
    val edit = TagRecord("a", "Local edit", null, false, 1, 4)
    val deletion = edit.copy(name = "Home", isDeleted = true, updatedAt = 3)
    val tombstone = JsonObject(pocketBaseRow("tags", deletion.fields(TagRecord.serializer()), revision = 2) +
        mapOf("changedAt" to JsonPrimitive("10"), "operationId" to JsonPrimitive("delete")))
    var result = page(tag("a"), tag("b", revision = 0))
    withPocketBase({ request ->
        val body = request.pocketBaseBody()
        when (body.requiredString("action")) {
            "page" -> {
                assertEquals("tags", body.requiredString("collection"))
                respond(result)
            }
            "get" -> {
                assertEquals("tags", body.requiredString("collection"))
                assertEquals("a", body.requiredString("id"))
                respond(pocketBaseResponse(""""record":$tombstone"""))
            }
            "write" -> {
                val check = body.getValue("checks").jsonArray.single().jsonObject
                assertEquals("2", check.requiredString("revision"))
                val write = body.getValue("writes").jsonArray.single().jsonObject
                assertEquals(JsonObject(edit.fields(TagRecord.serializer())).toString(), write.requiredString("payload"))
                val operation = body.requiredString("operationId")
                respond(pocketBaseResponse(""""receipt":{"operationId":"$operation","importId":"","changes":[
                    {"collection":"tags","id":"a","revision":"3","changedAt":"11"}]}""", 11))
            }
            else -> error("Unexpected action")
        }
    }) { session ->
        state.writeCacheBinding(session.binding)
        val pass = SyncPassContext(session)
        val states = database.syncStateDao()
        assertFailsWith<BackendException> { adapter.pull(pass) }
        assertNull(states.checkpoint(pass.owner, "tags"))
        assertNull(states.record(pass.owner, "tags", "a"))
        result = page(tag("a"), tag("b"))
        adapter.pull(pass)
        assertEquals("9", states.checkpoint(pass.owner, "tags")?.changedAt)
        assertEquals(1L, states.record(pass.owner, "tags", "a")?.acknowledgedRevision)
        assertTrue(adapter.localInventory().keys.containsAll(listOf("a", "b")))

        database.writeRecord("tags", "a") { database.tagDao().upsert(edit.toTag().copy(isSynced = false)) }
        result = page(tombstone)
        adapter.pull(pass)
        val pending = requireNotNull(states.record(pass.owner, "tags", "a"))
        assertEquals(2L, pending.acknowledgedRevision)
        assertNotNull(pending.pendingOperationId)
        assertEquals(edit.toTag().copy(isSynced = false), database.tagDao().getTagById("a"))
        adapter.push(pass)
        val synced = requireNotNull(states.record(pass.owner, "tags", "a"))
        assertEquals(3L, synced.acknowledgedRevision)
        assertNull(synced.pendingOperationId)
        assertEquals(edit.toTag(), database.tagDao().getTagById("a"))
    }
}

class PocketBaseSyncTest {
    @Test
    fun oversizedPageRetainsTheCursorAndValidatesTheReducedLimitDownToOne() = runTest {
        val limits = mutableListOf<Int>()
        val oversized = headersOf(HttpHeaders.ContentLength, (16 * 1024 * 1024 + 1).toString())
        var response: String? = page(tag("c"), tag("d"), more = true)
        withPocketBase({ request ->
            val body = request.pocketBaseBody()
            assertEquals("page", body.requiredString("action"))
            assertEquals("tags", body.requiredString("collection"))
            assertEquals("9", body.requiredString("changedAt"))
            assertEquals("b", body.requiredString("afterId"))
            val limit = body.getValue("limit").jsonPrimitive.int
            limits += limit
            val result = response
            if (limit > 2 || result == null) respond("", headers = oversized) else respond(result)
        }) { session ->
            val gateway = SyncPassContext(session).gateway
            val cursor = FirebaseCursor("9", "b")
            val accepted = gateway.page("tags", cursor, 8) { if (it == "c") 1L else null }
            assertEquals(listOf(8, 4, 2), limits)
            assertEquals(listOf("d"), accepted.records.map { it.id })
            assertTrue(accepted.hasMore)
            assertEquals(FirebaseCursor("9", "d"), accepted.last)

            limits.clear()
            response = page(tag("c"), tag("d"), tag("e"))
            assertEquals(BackendFailure.MALFORMED, assertFailsWith<BackendException> {
                gateway.page("tags", cursor, 4)
            }.failure)
            assertEquals(listOf(4, 2), limits)

            limits.clear()
            response = null
            assertEquals(BackendFailure.TOO_LARGE, assertFailsWith<BackendException> {
                gateway.page("tags", cursor, 4)
            }.failure)
            assertEquals(listOf(4, 2, 1), limits)
        }
    }

    @Test
    fun overlapTiedContinuationAndMalformedOrRegressedPages() = runTest {
        var result = page(tag("a"), tag("b"), more = true)
        var after = ""
        withPocketBase({ request ->
            val body = request.pocketBaseBody()
            assertEquals("page", body.requiredString("action"))
            assertEquals("9", body.requiredString("changedAt"))
            assertEquals(after, body.wireString("afterId"))
            assertEquals(JsonPrimitive(2), body["limit"])
            respond(result)
        }) { session ->
            val gateway = SyncPassContext(session).gateway
            val first = gateway.page("tags", FirebaseCursor("9"), 2) { if (it == "a") 1L else null }
            assertEquals(listOf("b"), first.records.map { it.id })
            assertTrue(first.hasMore)
            assertEquals(FirebaseCursor("9", "b"), first.last)
            after = "b"
            for (bad in listOf(page(tag("b")), page(tag("c"), more = true), page(tag("d"), tag("c")),
                page(tag("c"), tag("c")), page(tag("c")).replace("\"revision\":\"1\"", "\"revision\":\"01\""))) {
                result = bad
                assertEquals(BackendFailure.MALFORMED, assertFailsWith<BackendException> {
                    gateway.page("tags", first.last, 2)
                }.failure)
            }
            result = page(tag("c"))
            assertEquals(BackendFailure.STALE, assertFailsWith<BackendException> {
                gateway.page("tags", first.last, 2) { 2L }
            }.failure)
            assertEquals("c", gateway.page("tags", first.last, 2).records.single().id)
        }
    }

    @Test
    fun confirmedContentionReentersMergeAndOnlyTheNewRevisionCanCommit() = runTest {
        val key = FirebaseKey("tags", "a")
        var revision = 1L
        val seen = mutableListOf<Long?>()
        withPocketBase({ request ->
            val body = request.pocketBaseBody()
            when (body.requiredString("action")) {
                "get" -> respond(pocketBaseResponse(""""record":${tag("a", revision)}"""))
                "write" -> {
                    val check = body.getValue("checks").jsonArray.single().jsonObject
                    assertEquals(revision.toString(), check.requiredString("revision"))
                    if (revision++ == 1L) respond("""{"error":"stale"}""", HttpStatusCode.Conflict)
                    else respond(pocketBaseResponse(""""receipt":{"operationId":"edit","importId":"","changes":[
                        {"collection":"tags","id":"a","revision":"3","changedAt":"10"}]}"""))
                }
                else -> error("Unexpected action")
            }
        }) { session ->
            val result = SyncPassContext(session).transaction.writeRecords(setOf(key), "edit") { rows ->
                seen += rows[key]?.revision
                val remote = requireNotNull(rows[key]).decode(TagRecord.serializer())
                mapOf(key to remote.copy(name = "Edited").fields(TagRecord.serializer()))
            }
            assertEquals(listOf<Long?>(1, 2), seen)
            assertEquals(mapOf(key.path to 3L), result)
        }
    }

    @Test
    fun absentReceiptRetriesTheSameProposalWithoutRecomputing() = runTest {
        var proposal: JsonObject? = null
        var computes = 0
        withPocketBase({ request ->
            val body = request.pocketBaseBody()
            when (body.requiredString("action")) {
                "get" -> respond(pocketBaseResponse(""""record":null"""))
                "operation" -> respond(pocketBaseResponse(""""receipt":null"""))
                "write" -> {
                    if (proposal == null) {
                        proposal = body
                        throw IOException("lost")
                    }
                    assertEquals(proposal, body)
                    respond(pocketBaseResponse(""""receipt":{"operationId":"create","importId":"","changes":[
                        {"collection":"tags","id":"a","revision":"1","changedAt":"10"}]}"""))
                }
                else -> error("Unexpected action")
            }
        }) { session ->
            val key = FirebaseKey("tags", "a")
            val result = SyncPassContext(session).transaction.writeRecords(setOf(key), "create") {
                computes++
                mapOf(key to TagRecord("a", "Home", null, false, 1, 2).fields(TagRecord.serializer()))
            }
            assertEquals(1, computes)
            assertEquals(mapOf(key.path to 1L), result)
        }
    }

    @Test
    fun recurringCreditCanEndTheSeriesOrAdvanceFromAnEditedOrProjectedDeadline() = runTest {
        val day = 86_400_000L
        val series = testTask("t", deadline = day, recurrenceType = RecurrenceType.DAILY, recurrenceInterval = 1)
        val head = pocketBaseRow("tasks", series.toTaskRecord().fields(TaskRecord.serializer()))
        val task = FirebaseKey("tasks", series.id)
        for ((occurrence, anchor) in listOf(day to null, day to 4 * day, 3 * day to 3 * day)) {
            val time = occurrence + 1
            val event = FirebaseKey("task_completions", "t:$occurrence")
            val next = if (anchor == null) {
                series.copy(status = TaskStatus.DONE, completedAt = time, recurrenceType = RecurrenceType.NONE,
                    recurrenceInterval = 0, updatedAt = time)
            } else {
                series.copy(deadline = anchor + day, updatedAt = time)
            }
            val record = next.toTaskRecord(event.id, event.id, anchor).writeFields(TaskRecord.serializer())
            val history = TaskCompletionRecord(
                event.id, series.id, series.title, series.categoryId, "Inbox", time, occurrence, false, time, time,
            ).writeFields(TaskCompletionRecord.serializer())
            withPocketBase({ request ->
                val body = request.pocketBaseBody()
                when (body.requiredString("action")) {
                    "get" -> respond(body.pairedRead(head))
                    "write" -> {
                        assertEquals(listOf("1", "0", "1"), body.getValue("checks").jsonArray.map {
                            it.jsonObject.requiredString("revision")
                        })
                        assertEquals(listOf(JsonObject(history).toString(), JsonObject(record).toString()),
                            body.getValue("writes").jsonArray.map { it.jsonObject.requiredString("payload") })
                        respond(pocketBaseResponse(""""receipt":{"operationId":"credit","importId":"","changes":[
                            {"collection":"tasks","id":"t","revision":"2","changedAt":"10"},
                            {"collection":"task_completions","id":"${event.id}","revision":"1","changedAt":"10"}]}"""))
                    }
                    else -> error("Unexpected action")
                }
            }) { session ->
                val result = SyncPassContext(session).transaction.writeRecords(
                    setOf(task, event), "credit", setOf(inboxCategory),
                ) {
                    mapOf(task to record, event to history)
                }
                assertEquals(mapOf(task.path to 2L, event.path to 1L), result)
            }
        }
    }

    @Test
    fun ordinaryCreditRequiresAnOpenHeadAndANewLifecycle() = runTest {
        val task = FirebaseKey("tasks", "t")
        val event = FirebaseKey("task_completions", "new")
        val done = testTask("t", status = TaskStatus.DONE).copy(completedAt = 150)
        val next = done.toTaskRecord("new", "new").writeFields(TaskRecord.serializer())
        val history = TaskCompletionRecord("new", "t", done.title, done.categoryId, "Inbox", 150, null, false, 150, 150)
            .writeFields(TaskCompletionRecord.serializer())
        for (previous in listOf(done.toTaskRecord("old", "old"), testTask("t").toTaskRecord("new"))) {
            val head = pocketBaseRow("tasks", previous.fields(TaskRecord.serializer()))
            withPocketBase({ request ->
                val body = request.pocketBaseBody()
                assertEquals("get", body.requiredString("action"))
                respond(body.pairedRead(head))
            }) { session ->
                assertEquals(BackendFailure.STALE, assertFailsWith<BackendException> {
                    SyncPassContext(session).transaction.writeRecords(
                        setOf(task, event), "credit", setOf(inboxCategory),
                    ) {
                        mapOf(task to next, event to history)
                    }
                }.failure)
            }
        }
    }

    @Test
    fun lostPairedReplyNeedsExactReceiptEvenAfterAnotherEdit() = runTest {
        val task = FirebaseKey("tasks", "t")
        val event = FirebaseKey("task_completions", "e")
        val time = 9_007_199_254_740_993L
        val done = testTask("t", status = TaskStatus.DONE).copy(completedAt = time)
        val completed = done.toTaskRecord("e", "e").fields(TaskRecord.serializer())
        val history = TaskCompletionRecord("e", "t", done.title, done.categoryId, "Inbox", time, null, false, time, time)
            .fields(TaskCompletionRecord.serializer())
        val parents = setOf(inboxCategory)
        val expected = mapOf(task.path to 1L, event.path to 1L)
        var eventRevision = "2"
        var writes = 0
        var replaced = false
        val authenticated = mutableListOf<String>()
        withPocketBase({ request ->
            val body = request.pocketBaseBody()
            val action = body.requiredString("action")
            authenticated += action
            when (action) {
                "state" -> respond(pocketBaseResponse(""""phase":"ready","importId":"","digest":"""""))
                "get" -> respond(body.pairedRead())
                "page" -> respond(page())
                "write" -> {
                    writes++
                    assertEquals("pair", body.requiredString("operationId"))
                    val checks = body.getValue("checks").jsonArray
                    assertEquals(listOf("categories", "task_completions", "tasks"),
                        checks.map { it.jsonObject.requiredString("collection") })
                    assertEquals(listOf("1", "0", "0"), checks.map { it.jsonObject.requiredString("revision") })
                    assertEquals(listOf(JsonObject(history).toString(), JsonObject(completed).toString()),
                        body.getValue("writes").jsonArray.map { it.jsonObject.requiredString("payload") })
                    replaced = true
                    throw IOException("lost")
                }
                "operation" -> {
                    assertEquals("pair", body.requiredString("operationId"))
                    if (replaced) respond("""{"error":"instance"}""", HttpStatusCode.Conflict)
                    else respond(pocketBaseResponse(""""receipt":{"operationId":"pair","importId":"","changes":[
                        {"collection":"tasks","id":"t","revision":"1","changedAt":"10"},
                        {"collection":"task_completions","id":"e","revision":"$eventRevision","changedAt":"10"}]}""", 20))
                }
                else -> error("Unexpected action")
            }
        }) { session ->
            val pass = SyncPassContext(session)
            val warnings = mutableListOf<Boolean>()
            val adapters = testAdapters { operation, current ->
                when (operation) {
                    "push:tasks" -> current.transaction.writeRecords(setOf(task, event), "pair", parents) {
                        mapOf(task to completed, event to history)
                    }
                    "pull:notes" -> current.gateway.page("notes")
                }
            }
            val service = SyncService(
                adapters, MutexAccountMutationGate(), { pass }, { false }, { false },
                onDestinationChanged = { current, changed ->
                    assertSame(pass, current)
                    warnings += changed
                },
            )
            val interrupted = assertFailsWith<SyncException> { service.syncAll() }
            val cause = assertIs<BackendException>(interrupted.failures.single().cause)
            assertEquals(BackendFailure.DENIED, cause.failure)
            assertTrue(cause.destinationChanged)
            assertEquals(listOf(true), warnings)
            assertEquals(listOf("state", "get", "get", "get", "write", "operation"), authenticated)

            // Once the original instance returns, recover the pending pair without another write.
            replaced = false
            pass.namespace.read()
            val transaction = pass.transaction
            val failure = assertFailsWith<BackendException> {
                transaction.writeRecords(setOf(task, event), "pair", parents, uncertainRevisions = expected) {
                    error("Never recompute an unresolved operation")
                }
            }
            assertEquals(BackendFailure.UNCERTAIN, failure.failure)
            assertEquals(expected, failure.uncertainRevisions)
            eventRevision = "1"
            val result = transaction.writeRecords(setOf(event, task), "pair", parents, uncertainRevisions = expected) {
                error("Never recompute a confirmed operation")
            }
            assertEquals(expected, result)
            assertEquals(1, writes)
        }
    }

    @Test
    fun seedSuppliesBothLiveParentChecksAndPromotesOnlyAfterReadingTheSnapshot() = runTest {
        val key = FirebaseKey("task_tags", "t:g")
        val link = TaskTagRecord(key.id, "t", "g", false, 1, 2)
        val task = testTask("t").toTaskRecord().fields(TaskRecord.serializer())
        var ready = false
        withPocketBase({ request ->
            val body = request.pocketBaseBody()
            assertEquals("seed", body.requiredString("importId"))
            when (body.requiredString("action")) {
                "state" -> respond(pocketBaseResponse(""""phase":"importing","importId":"seed","digest":"source""""))
                "get" -> {
                    val row = when (body.requiredString("collection")) {
                        "tasks" -> pocketBaseRow("tasks", task, importId = "seed")
                        "tags" -> tag("g", importId = "seed")
                        else -> null
                    }
                    respond(pocketBaseResponse(""""record":$row"""))
                }
                "write" -> {
                    assertEquals(mapOf("tasks" to "1", "tags" to "1", "task_tags" to "0"),
                        body.getValue("checks").jsonArray.associate {
                            it.jsonObject.requiredString("collection") to it.jsonObject.requiredString("revision")
                        })
                    respond(pocketBaseResponse(""""receipt":{"operationId":"link","importId":"seed","changes":[
                        {"collection":"task_tags","id":"t:g","revision":"1","changedAt":"10"}]}"""))
                }
                "ready" -> {
                    assertEquals("10", body.requiredString("expectedSequence"))
                    ready = true
                    respond(pocketBaseResponse(""""phase":"ready","importId":"seed","digest":"source""""))
                }
                else -> error("Unexpected action")
            }
        }) { session ->
            session.advance(AccountTransition(
                LOCAL_CACHE_OWNER_ID, "owner", pocketBaseConfig.origin, pocketBaseConfig.instanceId, 1, session.epoch,
                AccountTransitionPhase.EXACT_SEED_PENDING, AccountTransitionPurpose.LOCAL_UPLOAD,
                sourceEpoch = 7, importId = "seed", sourceDigest = "source", mode = pocketBaseConfig.mode,
            ))
            val pass = SyncPassContext(session, importId = "seed")
            pass.namespace.read()
            assertFailsWith<BackendException> { SyncPassContext(session).gateway.read("tags", "g") }
            pass.transaction.writeRecords(setOf(key), "link", importId = "seed") {
                mapOf(key to link.fields(TaskTagRecord.serializer()))
            }
            pass.namespace.read()
            pass.namespace.finish("seed")
            assertTrue(ready)
        }
    }
}
