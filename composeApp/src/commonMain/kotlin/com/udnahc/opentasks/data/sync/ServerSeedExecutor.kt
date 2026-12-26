package com.udnahc.opentasks.data.sync

import com.udnahc.opentasks.data.auth.AccountFailure
import com.udnahc.opentasks.data.auth.BackendException
import com.udnahc.opentasks.data.auth.BackendFailure
import com.udnahc.opentasks.data.auth.CacheMode
import com.udnahc.opentasks.data.auth.accountFailure
import com.udnahc.opentasks.data.sync.adapters.AttachmentSyncAdapter
import com.udnahc.opentasks.domain.action.task.sha256
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

internal fun List<FirebaseSyncAdapter>.inDependencyOrder(): List<FirebaseSyncAdapter> {
    val byName = associateBy { it.collectionName }
    require(size == firebaseCollections.size && byName.keys == firebaseCollections.toSet())
    return firebaseCollections.map(byName::getValue)
}

private val habitCollections = setOf("habits", "habit_checks")

internal data class UploadInventory(val counts: Map<String, Int>, val digest: String)

internal fun requirePocketBaseSeedSize(payload: String) {
    if (payload.length > POCKETBASE_SERIALIZED_LIMIT) throw BackendException(BackendFailure.TOO_LARGE)
}

internal class ServerSeedExecutor(adapters: List<FirebaseSyncAdapter>) {
    private val ordered = adapters.inDependencyOrder()

    suspend fun inventory(mode: CacheMode? = null): UploadInventory = withContext(Dispatchers.Default) {
        val counts = mutableMapOf<String, Int>()
        val digests = ordered.associate { adapter ->
            val rows = try {
                when {
                    mode != CacheMode.POCKETBASE_V1 -> adapter.localInventory()
                    adapter is BaseSyncAdapter<*> -> adapter.localInventory(pocketBase = true)
                    adapter is AttachmentSyncAdapter -> adapter.localInventory(checkPocketBasePayload = true)
                    else -> adapter.localInventory().also { it.values.forEach(::requirePocketBaseSeedSize) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                accountFailure(when {
                    error.hasBackendFailure(BackendFailure.TOO_LARGE) -> AccountFailure.TOO_LARGE
                    adapter.collectionName == "attachments" -> AccountFailure.INVALID_FILE
                    else -> AccountFailure.SOURCE_CHANGED
                })
            }
            counts[adapter.collectionName] = rows.size
            val entries = rows.entries.sortedBy { it.key }.associate { it.key to it.value }
            adapter.collectionName to sha256(Json.encodeToString(entries).encodeToByteArray()).toHexString()
        }
        // An upload frozen before habits existed must keep its original digest after the app upgrade.
        val hasHabits = habitCollections.any { (counts[it] ?: 0) > 0 }
        val included = digests.filterKeys { hasHabits || it !in habitCollections }.values
        UploadInventory(counts, sha256(included.joinToString("").encodeToByteArray()).toHexString())
    }

    suspend fun requireSource(digest: String, mode: CacheMode? = null) {
        if (inventory(mode).digest != digest) accountFailure(AccountFailure.SOURCE_CHANGED)
    }

    // A ready marker can be the lost reply to finish. It never authorizes another write.
    suspend fun resume(
        pass: SyncPassContext,
        digest: String,
        verifiedImportId: String? = null,
        onVerified: suspend () -> Unit = {},
    ) {
        val operation = requireNotNull(pass.importId)
        require(pass.boundary.matches(pass.session.binding))
        if (verifiedImportId != null && verifiedImportId != operation) accountFailure(AccountFailure.SETUP_IN_PROGRESS)
        val namespace = pass.namespace
        val marker = namespace.read()
        if (marker == null || marker.importId != operation) accountFailure(AccountFailure.SETUP_IN_PROGRESS)
        requireSource(digest, pass.boundary.mode)
        if (marker.state == FirebaseNamespaceState.READY) {
            // A verified import already has durable acknowledgements. Later edits belong to normal sync.
            if (verifiedImportId == null) {
                verify(pass, digest)
                if (namespace.read() != marker) accountFailure(AccountFailure.RETRY)
            }
            return
        }
        for (adapter in ordered) {
            currentCoroutineContext().ensureActive()
            adapter.seed(pass)
        }
        // Finish must compare against the sequence observed before verification.
        val seeded = namespace.read()
        if (seeded?.state != FirebaseNamespaceState.IMPORTING || seeded.importId != operation) {
            accountFailure(AccountFailure.SETUP_IN_PROGRESS)
        }
        verify(pass, digest)
        onVerified()
        namespace.finish(operation)
        val ready = namespace.read()
        if (ready == null || ready.state != FirebaseNamespaceState.READY || ready.importId != operation) {
            accountFailure(AccountFailure.SETUP_IN_PROGRESS)
        }
        requireSource(digest, pass.boundary.mode)
    }

    private suspend fun verify(pass: SyncPassContext, digest: String) {
        for (adapter in ordered) {
            currentCoroutineContext().ensureActive()
            adapter.verifySeed(pass)
        }
        requireSource(digest, pass.boundary.mode)
    }
}
