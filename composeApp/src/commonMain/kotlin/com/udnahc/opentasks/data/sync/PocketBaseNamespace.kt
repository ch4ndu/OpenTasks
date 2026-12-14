package com.udnahc.opentasks.data.sync

import com.udnahc.opentasks.data.auth.PocketBaseSession
import com.udnahc.opentasks.data.auth.decimal
import com.udnahc.opentasks.data.auth.malformed
import com.udnahc.opentasks.data.auth.requiredString
import com.udnahc.opentasks.data.auth.stalePocketBase
import com.udnahc.opentasks.data.auth.wireString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun pocketBaseMarker(
    response: JsonObject, importId: String?, digest: String?, stateQuery: Boolean = true,
): FirebaseMarker? {
    val sequence = response.requiredString("sequence")
    decimal(sequence)
    val actualId = response.wireString("importId")
    val actualDigest = response.wireString("digest")
    val state = when (response.requiredString("phase")) {
        "empty" -> {
            if (!stateQuery || actualId.isNotEmpty() || actualDigest.isNotEmpty()) malformed()
            return null
        }
        "importing" -> FirebaseNamespaceState.IMPORTING
        "ready" -> FirebaseNamespaceState.READY
        else -> malformed()
    }
    // State redacts both fields for a competing claim. Only a mutation's exact echo can confirm it.
    if (stateQuery && actualId.isEmpty() && actualDigest.isEmpty()) return FirebaseMarker(state, null, sequence)
    if (importId.isNullOrBlank() || actualId != importId || digest.isNullOrBlank() || actualDigest != digest) {
        stalePocketBase()
    }
    return FirebaseMarker(state, importId, sequence)
}

internal class PocketBaseNamespace(
    private val session: PocketBaseSession,
    val importId: String?,
    val digest: String?,
) : SyncNamespace {
    private var observed: FirebaseMarker? = null
    private var verificationSequence: String? = null

    fun checkActivation(verified: FirebaseMarker?) {
        if (verified?.state == FirebaseNamespaceState.IMPORTING) stalePocketBase()
        if (importId == null) return
        if (verified?.importId != importId || observed?.importId != importId ||
            observed?.state != FirebaseNamespaceState.READY
        ) stalePocketBase()
    }

    fun checkAccess(action: String, verified: FirebaseMarker?) {
        if (action == "state") return
        if (importId == null) {
            if (verified?.state == FirebaseNamespaceState.IMPORTING || action == "reserve" || action == "ready") {
                stalePocketBase()
            }
            return
        }
        // A refresh may observe a competing claim after an earlier matching read.
        if (action == "reserve") {
            if (verified != null && verified.importId != importId) stalePocketBase()
            return
        }
        if (verified?.importId != importId) stalePocketBase()
        val marker = observed?.takeIf { it.importId == importId } ?: stalePocketBase()
        if (action == "write" || action == "upload") {
            if (marker.state != FirebaseNamespaceState.IMPORTING) stalePocketBase()
            verificationSequence = null
        }
    }

    override suspend fun read(): FirebaseMarker? {
        if (session.namespace !== this) stalePocketBase()
        verificationSequence = null
        observed = null
        val marker = pocketBaseMarker(session.sync("state", importId), importId, digest)
        observed = marker
        // Only this explicit snapshot precedes the inventory and byte comparisons.
        verificationSequence = marker?.takeIf { it.importId != null }?.updateTime
        return marker
    }

    override suspend fun isEmpty(): Boolean = read() == null

    override suspend fun reserve(importId: String) {
        verificationSequence = null
        observed = null
        observed = change("reserve", importId)
    }

    override suspend fun finish(importId: String) {
        val snapshot = verificationSequence ?: stalePocketBase()
        val ready = change("ready", importId, snapshot)
        if (ready.state != FirebaseNamespaceState.READY) malformed()
        observed = ready
    }

    private suspend fun change(action: String, id: String, snapshot: String? = null): FirebaseMarker {
        if (session.namespace !== this || id.isBlank() || id != importId || digest.isNullOrBlank()) stalePocketBase()
        val response = session.sync(action, id, buildJsonObject {
            put("digest", digest)
            if (snapshot != null) put("expectedSequence", snapshot)
        })
        return pocketBaseMarker(response, id, digest, stateQuery = false) ?: malformed()
    }
}
