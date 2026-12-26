package com.udnahc.opentasks.data.sync

import com.udnahc.opentasks.data.auth.AccountBoundary
import com.udnahc.opentasks.data.auth.BackendException
import com.udnahc.opentasks.data.auth.BackendFailure

class SyncAdapterException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

class SyncDegradedException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

class SyncAuthenticationRejectedException(
    cause: Throwable? = null,
) : Exception("Authentication was rejected during sync", cause)

data class SyncCollectionFailure(
    val collectionName: String,
    val operation: String,
    val cause: Throwable,
    val boundary: AccountBoundary? = null,
)

class SyncException(
    val failures: List<SyncCollectionFailure>,
    val boundary: AccountBoundary? = failures.firstOrNull()?.boundary,
) : Exception(
    failures.joinToString(
        prefix = "Sync failed: ",
        separator = "; ",
    ) { it.safeDiagnosticLabel() },
    failures.firstOrNull()?.cause,
)

// SyncException.cause points only to the first failed collection.
private fun Throwable.syncCauses(depth: Int = 12): Sequence<Throwable> = sequence {
    yield(this@syncCauses)
    if (depth <= 1) return@sequence
    if (this@syncCauses is SyncException) {
        for (failure in failures) yieldAll(failure.cause.syncCauses(depth - 1))
    } else {
        cause?.let { yieldAll(it.syncCauses(depth - 1)) }
    }
}

internal fun Throwable.hasBackendFailure(reason: BackendFailure): Boolean =
    syncCauses().any { it is BackendException && it.failure == reason }

internal fun Throwable.hasFirebaseFailure(reason: BackendFailure): Boolean = hasBackendFailure(reason)

/** Only confirmed credential rejection may unmount a signed-in cache. */
fun Throwable.findSyncAuthenticationRejected(): SyncAuthenticationRejectedException? {
    for (error in syncCauses()) {
        if (error is SyncAuthenticationRejectedException) return error
        if (error is BackendException && error.failure == BackendFailure.REJECTED) {
            return SyncAuthenticationRejectedException(error)
        }
    }
    return null
}

fun Throwable.rethrowSyncAuthenticationRejected() {
    findSyncAuthenticationRejected()?.let { throw it }
}

private fun SyncCollectionFailure.safeDiagnosticLabel(): String {
    val safeOperation = operation.takeIf(SAFE_SYNC_OPERATIONS::contains) ?: "operation"
    val safeCollection = collectionName.takeIf(SAFE_SYNC_COLLECTIONS::contains) ?: "collection"
    return "$safeOperation $safeCollection"
}

private val SAFE_SYNC_OPERATIONS = setOf("initial_pull", "pull", "push", "verify")
private val SAFE_SYNC_COLLECTIONS = setOf(
    "categories",
    "tags",
    "tasks",
    "attachments",
    "task_tags",
    "notes",
    "countdowns",
    "task_completions",
    "habits",
    "habit_checks",
)
