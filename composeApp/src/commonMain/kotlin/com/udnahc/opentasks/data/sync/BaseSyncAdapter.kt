package com.udnahc.opentasks.data.sync

import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import com.udnahc.opentasks.data.auth.CacheMode
import com.udnahc.opentasks.data.auth.FirebaseException
import com.udnahc.opentasks.data.auth.FirebaseFailure
import com.udnahc.opentasks.data.auth.malformed
import com.udnahc.opentasks.data.auth.syncOwner
import com.udnahc.opentasks.data.database.AppDatabase
import com.udnahc.opentasks.data.extensions.uuid4
import com.udnahc.opentasks.data.model.RecordSyncState
import com.udnahc.opentasks.data.model.SyncCheckpoint
import com.udnahc.opentasks.data.model.SyncOwner
import com.udnahc.opentasks.data.settings.AccountStateStore
import com.udnahc.opentasks.data.settings.RoomAccountStateStore
import com.udnahc.opentasks.data.sync.records.CategoryRecord
import com.udnahc.opentasks.data.sync.records.TagRecord
import com.udnahc.opentasks.data.sync.records.TaskRecord
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonObject

internal suspend fun <T> AppDatabase.recordTransaction(block: suspend () -> T): T =
    useWriterConnection { connection -> connection.immediateTransaction { block() } }

internal suspend fun <T> AppDatabase.writeRecord(collection: String, id: String, block: suspend () -> T): T =
    recordTransaction {
        val owner = RoomAccountStateStore(this).recordOwner()
        val result = block()
        if (owner != null) changed(owner, collection, id)
        result
    }

internal suspend fun AccountStateStore.recordOwner(): SyncOwner? {
    check(readTransition() == null)
    val binding = readCacheBinding() ?: return null
    if (binding.mode == CacheMode.LOCAL_ONLY) return null
    return binding.syncOwner()
}

internal suspend fun AccountStateStore.ensureSyncOwner(pass: SyncPassContext) {
    if (pass.importId != null || readCacheBinding()?.let(pass.boundary::matches) != true) {
        throw FirebaseException(FirebaseFailure.STALE)
    }
}

internal suspend fun AppDatabase.changed(owner: SyncOwner, collection: String, id: String) {
    val dao = syncStateDao()
    val old = dao.record(owner, collection, id)
    val state = old ?: RecordSyncState(owner, collection, id)
    check(dao.replaceRecord(old, state.copy(
        generation = state.generation + 1,
        // Images journal the upload intent here. The acknowledged pointer stays in its own column.
        original = if (collection == "attachments") state.original else state.original ?: state.acknowledgedSnapshot,
        pendingOperationId = uuid4(), pendingRevision = null,
    )))
}

internal fun RecordSyncState.attempt(): RecordSyncState {
    val op = pendingOperationId ?: uuid4()
    val next = acknowledgedRevision + 1
    return copy(
        pendingOperationId = op, pendingRevision = next,
        uncertainOperationId = op, uncertainRevision = next, uncertainGeneration = generation,
    )
}

internal fun RecordSyncState.observed(revision: Long, snapshot: String) = copy(
    acknowledgedRevision = revision, acknowledgedSnapshot = snapshot,
    uncertainGeneration = null, uncertainOperationId = null, uncertainRevision = null,
    original = null, pendingOperationId = null, pendingRevision = null,
)

internal fun checkParents(
    rows: Map<FirebaseKey, FirebaseRecord?>, parents: Set<FirebaseKey>, importId: String? = null,
) {
    for (key in parents) {
        val parent = rows[key] ?: throw FirebaseException(FirebaseFailure.STALE)
        if (parent.id != key.id || importId != null && (parent.importId != importId || parent.revision != 1L)) {
            throw FirebaseException(FirebaseFailure.STALE)
        }
        val deleted = when (key.collection) {
            "categories" -> parent.decode(CategoryRecord.serializer()).isDeleted
            "tasks" -> parent.decode(TaskRecord.serializer()).isDeleted
            "tags" -> parent.decode(TagRecord.serializer()).isDeleted
            else -> malformed()
        }
        if (deleted) throw FirebaseException(FirebaseFailure.STALE)
    }
}

internal abstract class BaseSyncAdapter<R : SyncRecord>(
    protected val database: AppDatabase,
    final override val collectionName: String,
    protected val serializer: KSerializer<R>,
    protected val stateStore: AccountStateStore = RoomAccountStateStore(database),
) : FirebaseSyncAdapter {
    protected val states = database.syncStateDao()

    protected abstract suspend fun all(): List<R>
    protected abstract suspend fun pending(): List<R>
    protected abstract suspend fun find(id: String): R?
    protected abstract suspend fun store(row: R, synced: Boolean)
    protected open suspend fun store(owner: SyncOwner, row: R, synced: Boolean) = store(row, synced)
    protected abstract suspend fun markSeeded(row: R): Int
    protected open fun parents(row: R): Set<FirebaseKey> = emptySet()

    protected fun snapshot(row: R, pocketBase: Boolean = false) =
        syncRecordJson.encodeToString(serializer, row, pocketBase)

    protected suspend fun ensureOwner(pass: SyncPassContext) = stateStore.ensureSyncOwner(pass)

    protected suspend fun <T> local(pass: SyncPassContext, block: suspend () -> T): T =
        database.useWriterConnection { connection ->
            connection.immediateTransaction {
                ensureOwner(pass)
                block()
            }
        }

    final override suspend fun pull(pass: SyncPassContext) {
        ensureOwner(pass)
        val start = states.checkpoint(pass.owner, collectionName)?.let { FirebaseCursor(it.changedAt) }
        pages(pass, start) { page ->
            val changes = page.records.map { prepareReceive(pass, it) }
            local(pass) {
                for (apply in changes) apply()
                states.putCheckpoint(SyncCheckpoint(pass.owner, collectionName, checkNotNull(page.last).changedAt))
            }
        }
    }

    private suspend fun pages(pass: SyncPassContext, start: FirebaseCursor?, accept: suspend (FirebasePage) -> Unit) {
        var cursor = start
        var limit = 50
        while (true) {
            val page = try {
                pass.gateway.page(collectionName, cursor, limit)
            } catch (failure: FirebaseException) {
                // Several valid rich-text documents can exceed the response limit together.
                if (failure.failure != FirebaseFailure.TOO_LARGE || limit == 1) throw failure
                limit /= 2
                continue
            }
            if (page.records.isEmpty()) return
            accept(page)
            if (!page.hasMore) return
            cursor = checkNotNull(page.last)
        }
    }

    protected suspend fun receive(pass: SyncPassContext, remote: FirebaseRecord) {
        val apply = prepareReceive(pass, remote)
        local(pass, apply)
    }

    // Fetch dependencies before opening the writer. Recheck the current row inside the page transaction.
    private suspend fun prepareReceive(pass: SyncPassContext, remote: FirebaseRecord): suspend () -> Unit {
        val record = remote.decode(serializer)
        val apply = prepareMerge(pass, record, remote)
        return {
            val old = states.record(pass.owner, collectionName, record.id)
            if (old != null && remote.revision <= old.acknowledgedRevision) {
                if (remote.revision == old.acknowledgedRevision &&
                    old.acknowledgedSnapshot != snapshot(record, pass.owner.isPocketBase)) malformed()
            } else {
                if (old != null && remote.operationId == old.uncertainOperationId &&
                    remote.revision != old.uncertainRevision) malformed()
                apply(old)
            }
        }
    }

    protected open suspend fun prepareMerge(
        pass: SyncPassContext, row: R, remote: FirebaseRecord,
    ): suspend (RecordSyncState?) -> Unit = { old -> merge(pass.owner, old, row, remote) }

    protected open suspend fun merge(owner: SyncOwner, old: RecordSyncState?, row: R, remote: FirebaseRecord) {
        val current = find(row.id)
        val state = old ?: RecordSyncState(owner, collectionName, row.id)
        val pocketBase = owner.isPocketBase
        val received = snapshot(row, pocketBase)
        val confirming = remote.operationId == state.uncertainOperationId && state.uncertainGeneration == state.generation
        if (confirming && (current == null || snapshot(current, pocketBase) != received)) malformed()
        val next = state.observed(remote.revision, received)
        val winner = winner(current, row, state)
        val synced = winner == row
        // A compacted wire tombstone can confirm the full local deletion after a lost reply.
        if (synced && pocketBase && row.isDeleted && current?.isDeleted == true && current != row &&
            (confirming || snapshot(current, pocketBase) == received)) {
            check(markSeeded(current) == 1)
        } else {
            store(owner, winner, synced)
        }
        check(states.replaceRecord(old, if (synced) next else next.copy(
            original = state.original ?: next.acknowledgedSnapshot, pendingOperationId = uuid4(),
        )))
    }

    protected open suspend fun winner(current: R?, remote: R, state: RecordSyncState): R =
        if (current != null && current.updatedAt > remote.updatedAt) current else remote

    override suspend fun push(pass: SyncPassContext) {
        ensureOwner(pass)
        for (candidate in pending()) pushRow(pass, candidate)
    }

    private suspend fun pushRow(pass: SyncPassContext, candidate: R) {
        val key = FirebaseKey(collectionName, candidate.id)
        val pocketBase = pass.owner.isPocketBase
        val values = candidate.writeFields(serializer, pocketBase)
        val sent = snapshot(candidate, pocketBase)
        repeat(3) {
            val previous = states.record(pass.owner, collectionName, key.id)
            if (previous?.uncertainOperationId != null) {
                val current = pass.gateway.read(collectionName, key.id)
                if ((current?.revision ?: 0L) < previous.acknowledgedRevision) malformed()
                if (current != null && current.revision > previous.acknowledgedRevision) {
                    receive(pass, current)
                    return@repeat
                }
            }
            val attempt = local(pass) {
                if (find(key.id) != candidate) return@local null
                val old = states.record(pass.owner, collectionName, key.id)
                if (old != previous) return@local null
                val state = old ?: RecordSyncState(pass.owner, collectionName, key.id, generation = 1)
                if (old != null && old.pendingOperationId == null && old.acknowledgedSnapshot == sent) {
                    store(candidate, true)
                    return@local null
                }
                state.attempt().also { check(states.replaceRecord(old, it)) }
            } ?: return
            val parents = parents(candidate)
            val revisions = pass.transaction.writeRecords(
                setOf(key), checkNotNull(attempt.pendingOperationId), parents,
            ) { rows ->
                val head = rows[key]
                if ((head?.revision ?: 0L) != attempt.acknowledgedRevision) return@writeRecords emptyMap()
                if (head != null && snapshot(head.decode(serializer), pocketBase) != attempt.acknowledgedSnapshot) {
                    malformed()
                }
                checkParents(rows, parents)
                mapOf(key to values)
            }
            if (revisions.isNotEmpty()) {
                val revision = revisions.getValue(key.path)
                if (revision != attempt.pendingRevision) malformed()
                local(pass) {
                    if (find(key.id) == candidate && states.acknowledge(
                            attempt, checkNotNull(attempt.pendingOperationId), revision, sent,
                        )) store(candidate, true)
                }
                return
            }
            // A concurrent commit won. Re-read before rebasing the pending edit.
            val head = pass.gateway.read(collectionName, key.id) ?: throw FirebaseException(FirebaseFailure.STALE)
            receive(pass, head)
        }
        throw FirebaseException(FirebaseFailure.CONTENTION)
    }

    final override suspend fun localInventory() = localInventory(pocketBase = false)

    suspend fun localInventory(pocketBase: Boolean): Map<String, String> = all().sortedBy { it.id }
        .associate { it.id to JsonObject(it.writeFields(serializer, pocketBase)).toString() }

    private suspend fun seedInventory(pass: SyncPassContext, source: Map<String, R>): Set<String> {
        val operation = requireNotNull(pass.importId)
        val pocketBase = pass.owner.isPocketBase
        val seen = mutableSetOf<String>()
        pages(pass, null) { page ->
            for (row in page.records) {
                if (!seen.add(row.id) || row.importId != operation || row.revision != 1L ||
                    source[row.id]?.fields(serializer, pocketBase) != row.decode(serializer).fields(serializer, pocketBase)) {
                    throw FirebaseException(FirebaseFailure.STALE)
                }
            }
        }
        return seen
    }

    final override suspend fun seed(pass: SyncPassContext) {
        val source = all().associateBy { it.id }
        val seen = seedInventory(pass, source)
        for ((id, row) in source) {
            if (id in seen) continue
            val key = FirebaseKey(collectionName, id)
            val parents = parents(row)
            pass.transaction.writeRecords(setOf(key), uuid4(), parents, importId = pass.importId) { rows ->
                if (rows[key] != null) throw FirebaseException(FirebaseFailure.STALE)
                checkParents(rows, parents, pass.importId)
                mapOf(key to row.writeFields(serializer, pass.owner.isPocketBase))
            }
        }
    }

    final override suspend fun verifySeed(pass: SyncPassContext) {
        val source = all().associateBy { it.id }
        check(seedInventory(pass, source) == source.keys)
        database.recordTransaction {
            check(all().associateBy { it.id } == source)
            for ((id, row) in source) {
                val old = states.record(pass.owner, collectionName, id)
                val ack = RecordSyncState(pass.owner, collectionName, id, 1, snapshot(row, pass.owner.isPocketBase))
                check(old == null || old == ack)
                check(states.replaceRecord(old, ack))
                check(markSeeded(row) == 1)
            }
        }
    }
}
