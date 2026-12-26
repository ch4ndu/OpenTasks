package com.udnahc.opentasks.viewmodel

import com.udnahc.opentasks.SharedTaskPayload

sealed interface AppIntent {
    data object TriggerSync : AppIntent
    data class TrackSharedTaskReview(val reviewId: Long) : AppIntent
    data class CompleteSharedTaskReview(val reviewId: Long) : AppIntent

    sealed interface SharedIcs : AppIntent
    data class RequestSharedIcsImport(val payload: SharedTaskPayload) : SharedIcs
    data class ConfirmSharedIcsImport(val payloadId: Long) : SharedIcs
    data class DismissSharedIcsImport(val payloadId: Long) : SharedIcs
    data class ConsumeSharedIcsImportResult(val result: SharedIcsImportResult) : SharedIcs
}

data class SharedIcsState(
    val confirmationId: Long? = null,
    val activeId: Long? = null,
    val result: SharedIcsImportResult? = null,
) {
    val isBusy: Boolean get() = confirmationId != null || activeId != null

    internal fun completed(outcome: SharedIcsImportResult): SharedIcsState =
        if (activeId == outcome.payloadId && result == null) copy(result = outcome) else this
}
