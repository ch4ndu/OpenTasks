package com.udnahc.opentasks.data.auth

enum class AccountFailure {
    INVALID_CREDENTIALS, UNAVAILABLE, UNCONFIGURED, UNSUPPORTED, SETUP_IN_PROGRESS,
    POPULATED, PENDING_CHANGES, SOURCE_CHANGED, INVALID_FILE, TOO_LARGE, STORAGE, RETRY,
}

class AccountProblem(val reason: AccountFailure) : IllegalStateException(reason.name)

internal fun accountFailure(reason: AccountFailure): Nothing = throw AccountProblem(reason)

internal enum class BackendFailure {
    REJECTED, CONNECTIVITY, TEMPORARY, MALFORMED, DENIED, STALE, TOO_LARGE, CONTENTION, UNCERTAIN,
}

internal class BackendException(
    val failure: BackendFailure,
    val uncertainRevision: Long? = null,
    val uncertainRevisions: Map<String, Long>? = null,
    val destinationChanged: Boolean = false,
) : IllegalStateException(failure.name)

internal fun malformed(): Nothing = throw BackendException(BackendFailure.MALFORMED)

typealias FirebaseAccountFailure = AccountFailure
typealias FirebaseAccountProblem = AccountProblem
internal typealias FirebaseFailure = BackendFailure
internal typealias FirebaseException = BackendException
