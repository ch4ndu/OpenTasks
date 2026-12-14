package com.udnahc.opentasks.data.sync

import com.udnahc.opentasks.data.auth.BackendSession
import com.udnahc.opentasks.data.auth.asAccountBoundary
import com.udnahc.opentasks.data.auth.syncOwner
import com.udnahc.opentasks.data.model.SyncOwner

/** A pass belongs to a single verified session and cache epoch. Only the reserving import can seed. */
internal class SyncPassContext(
    val session: BackendSession,
    val owner: SyncOwner = session.binding.syncOwner(),
    val importId: String? = null,
    unclaimed: Boolean = false,
) {
    init {
        require(owner == session.binding.syncOwner())
        require(importId == null || importId.isNotBlank())
        require(!unclaimed || importId == null)
    }

    val boundary = session.binding.asAccountBoundary()
    private val stores = session.stores(importId, unclaimed)
    val gateway = stores.gateway
    val transaction = stores.transaction
    val images = stores.images
    val namespace = session.namespace
}

internal interface FirebaseSyncAdapter {
    val collectionName: String

    suspend fun pull(pass: SyncPassContext)
    suspend fun push(pass: SyncPassContext)

    /** Stable content by document ID for preview comparison, including tombstones. Validate files here. */
    suspend fun localInventory(): Map<String, String>

    /** Copy the frozen source idempotently under the current reservation. */
    suspend fun seed(pass: SyncPassContext)

    /** Check the complete remote inventory and record acknowledgements before promotion. */
    suspend fun verifySeed(pass: SyncPassContext)
}
