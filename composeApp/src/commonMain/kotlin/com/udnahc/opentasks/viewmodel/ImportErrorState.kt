package com.udnahc.opentasks.viewmodel

import com.udnahc.opentasks.ExternalInputFailure

internal fun ExternalInputFailure.importError() = ImportErrorState(
    if (this == ExternalInputFailure.TOO_LARGE) ImportErrorType.FILE_TOO_LARGE else ImportErrorType.GENERIC,
)

enum class ImportErrorType {
    GENERIC,
    FILE_TOO_LARGE,
    EMPTY_CSV_FILE,
    EMPTY_ICS_FILE,
    CALENDAR_ACCESS_DENIED,
    CALENDAR_TRANSPORT,
    CALENDAR_INVALID_RESPONSE,
    CALENDAR_TOO_MANY_EVENTS,
}

data class ImportErrorState(
    val type: ImportErrorType,
    val detail: String? = null,
)
