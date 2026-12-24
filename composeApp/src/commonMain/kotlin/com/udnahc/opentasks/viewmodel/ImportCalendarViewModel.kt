package com.udnahc.opentasks.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.udnahc.opentasks.data.auth.AccountBoundaryExecutor
import com.udnahc.opentasks.data.auth.withForegroundActionBoundary
import com.udnahc.opentasks.data.calendar.CalendarPermissionStatus
import com.udnahc.opentasks.data.calendar.CalendarProviderException
import com.udnahc.opentasks.data.calendar.CalendarProviderFailure
import com.udnahc.opentasks.data.extensions.nowUtcMillis
import com.udnahc.opentasks.domain.action.task.ImportCalendarEventsAction
import com.udnahc.opentasks.domain.usecase.settings.CheckCalendarPermissionUseCase
import com.udnahc.opentasks.domain.usecase.task.FetchCalendarEventsUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import org.lighthousegames.logging.logging
import kotlin.time.Instant

private val log = logging("ImportCalendarViewModel")

enum class ImportRangeUnit { DAYS, WEEKS, MONTHS, YEARS }

sealed interface ImportCalendarIntent {
    data object CheckPermission : ImportCalendarIntent
    data class PermissionResult(val granted: Boolean) : ImportCalendarIntent
    data class RangeText(val text: String) : ImportCalendarIntent
    data class RangeValue(val value: Int) : ImportCalendarIntent
    data class RangeUnit(val unit: ImportRangeUnit) : ImportCalendarIntent
    data object ImportEvents : ImportCalendarIntent
    data class Dismiss(val state: ImportCalendarUiState) : ImportCalendarIntent
}

data class ImportCalendarUiState(
    val permissionStatus: CalendarPermissionStatus = CalendarPermissionStatus.NOT_DETERMINED,
    val isLoading: Boolean = false,
    val importedCount: Int? = null,
    val error: ImportErrorState? = null,
    val rangeValue: Int = 1,
    val rangeText: String = "1",
    val rangeUnit: ImportRangeUnit = ImportRangeUnit.MONTHS,
) {
    val parsedRangeValue: Int?
        get() = rangeText.toIntOrNull()?.takeIf { it in 1..rangeUnit.maximumValue }

    val isRangeValid: Boolean
        get() = parsedRangeValue != null

    internal fun withRangeText(text: String): ImportCalendarUiState {
        if (isLoading || importedCount != null) return this
        if (!text.all(Char::isDigit)) return this
        val parsed = text.toIntOrNull()?.takeIf { it in 1..rangeUnit.maximumValue }
        return copy(
            rangeText = text,
            rangeValue = parsed ?: rangeValue,
        )
    }

    internal fun withRange(value: Int = rangeValue, unit: ImportRangeUnit = rangeUnit): ImportCalendarUiState {
        if (isLoading || importedCount != null) return this
        val coerced = value.coerceIn(1, unit.maximumValue)
        return copy(rangeValue = coerced, rangeText = coerced.toString(), rangeUnit = unit)
    }

    internal fun withUnit(unit: ImportRangeUnit): ImportCalendarUiState {
        if (isLoading || importedCount != null) return this
        val parsed = rangeText.toIntOrNull()
        return if (parsed != null && parsed > 0) {
            val coerced = parsed.coerceIn(1, unit.maximumValue)
            copy(rangeValue = coerced, rangeText = coerced.toString(), rangeUnit = unit)
        } else {
            copy(rangeUnit = unit)
        }
    }

    internal fun start(): ImportCalendarUiState =
        if (isLoading || importedCount != null || !isRangeValid) this else copy(isLoading = true, error = null)
}

class ImportCalendarViewModel(
    private val fetchCalendarEvents: FetchCalendarEventsUseCase,
    private val checkCalendarPermission: CheckCalendarPermissionUseCase,
    private val importAction: ImportCalendarEventsAction,
    private val accountBoundaryExecutor: AccountBoundaryExecutor? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val nowUtcMillisProvider: () -> Long = ::nowUtcMillis,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ImportCalendarUiState())
    val uiState: StateFlow<ImportCalendarUiState> = _uiState.asStateFlow()
    private var permissionCheck: Job? = null

    val isAvailable: Boolean = fetchCalendarEvents.isAvailable()
    val supportsExplicitImportWithoutPermissionRequest: Boolean =
        fetchCalendarEvents.supportsExplicitImportWithoutPermissionRequest()

    fun onIntent(intent: ImportCalendarIntent) {
        when (intent) {
            ImportCalendarIntent.CheckPermission -> checkPermission()
            is ImportCalendarIntent.PermissionResult -> {
                permissionCheck?.cancel()
                val status = if (intent.granted) CalendarPermissionStatus.GRANTED else CalendarPermissionStatus.DENIED
                _uiState.update { it.copy(permissionStatus = status) }
            }
            is ImportCalendarIntent.RangeText -> _uiState.update { it.withRangeText(intent.text) }
            is ImportCalendarIntent.RangeValue -> _uiState.update { it.withRange(value = intent.value) }
            is ImportCalendarIntent.RangeUnit -> _uiState.update { it.withUnit(intent.unit) }
            ImportCalendarIntent.ImportEvents -> importEvents()
            is ImportCalendarIntent.Dismiss -> if (!intent.state.isLoading && uiState.value === intent.state) {
                permissionCheck?.cancel()
                _uiState.value = ImportCalendarUiState(permissionStatus = intent.state.permissionStatus)
            }
        }
    }

    private fun checkPermission() {
        permissionCheck?.cancel()
        permissionCheck = viewModelScope.launch {
            try {
                val status = withContext(ioDispatcher) { checkCalendarPermission() }
                _uiState.update { it.copy(permissionStatus = status) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                log.e { "Calendar permission check failed" }
                _uiState.update { it.copy(permissionStatus = CalendarPermissionStatus.DENIED) }
            }
        }
    }

    private fun importEvents() {
        val expectedBoundary = accountBoundaryExecutor?.captureForegroundBoundary()
        if (accountBoundaryExecutor != null && expectedBoundary == null) return
        val selected = _uiState.getAndUpdate { it.start() }
        val validatedRangeValue = selected.parsedRangeValue ?: return
        if (selected.isLoading || selected.importedCount != null) return
        viewModelScope.launch(ioDispatcher) {
            try {
                val (startUtcMillis, endUtcMillis) = computeRangeBoundsUtcMillis(
                    nowUtcMillis = nowUtcMillisProvider(),
                    value = validatedRangeValue,
                    unit = selected.rangeUnit,
                )
                val events = fetchCalendarEvents(startUtcMillis, endUtcMillis)
                val count = accountBoundaryExecutor.withForegroundActionBoundary(expectedBoundary) {
                    importAction(events)
                }
                _uiState.update { it.copy(isLoading = false, importedCount = count) }
            } catch (e: CancellationException) {
                _uiState.update { it.copy(isLoading = false) }
                throw e
            } catch (error: Exception) {
                log.e { "Calendar import failed" }
                val type = (error as? CalendarProviderException)?.failure?.toImportErrorType() ?: ImportErrorType.GENERIC
                _uiState.update { it.copy(isLoading = false, error = ImportErrorState(type)) }
            }
        }
    }

    private fun computeRangeBoundsUtcMillis(
        nowUtcMillis: Long,
        value: Int,
        unit: ImportRangeUnit,
    ): Pair<Long, Long> {
        val safeValue = value.coerceIn(1, unit.maximumValue)
        val timeZone = TimeZone.currentSystemDefault()
        val nowLocal = Instant.fromEpochMilliseconds(nowUtcMillis).toLocalDateTime(timeZone)
        val startDate = when (unit) {
            ImportRangeUnit.DAYS -> nowLocal.date.minus(safeValue, DateTimeUnit.DAY)
            ImportRangeUnit.WEEKS -> nowLocal.date.minus(safeValue * 7, DateTimeUnit.DAY)
            ImportRangeUnit.MONTHS -> nowLocal.date.minus(safeValue, DateTimeUnit.MONTH)
            ImportRangeUnit.YEARS -> nowLocal.date.minus(safeValue, DateTimeUnit.YEAR)
        }
        val endDate = when (unit) {
            ImportRangeUnit.DAYS -> nowLocal.date.plus(safeValue, DateTimeUnit.DAY)
            ImportRangeUnit.WEEKS -> nowLocal.date.plus(safeValue * 7, DateTimeUnit.DAY)
            ImportRangeUnit.MONTHS -> nowLocal.date.plus(safeValue, DateTimeUnit.MONTH)
            ImportRangeUnit.YEARS -> nowLocal.date.plus(safeValue, DateTimeUnit.YEAR)
        }
        val startUtcMillis = LocalDateTime(startDate, nowLocal.time)
            .toInstant(timeZone)
            .toEpochMilliseconds()
        val endUtcMillis = LocalDateTime(endDate, nowLocal.time)
            .toInstant(timeZone)
            .toEpochMilliseconds()
        return startUtcMillis to endUtcMillis
    }
}

private val ImportRangeUnit.maximumValue: Int
    get() = if (this == ImportRangeUnit.YEARS) 10 else 99

private fun CalendarProviderFailure.toImportErrorType(): ImportErrorType = when (this) {
    CalendarProviderFailure.ACCESS_DENIED -> ImportErrorType.CALENDAR_ACCESS_DENIED
    CalendarProviderFailure.TRANSPORT -> ImportErrorType.CALENDAR_TRANSPORT
    CalendarProviderFailure.INVALID_RESPONSE -> ImportErrorType.CALENDAR_INVALID_RESPONSE
    CalendarProviderFailure.TOO_MANY_EVENTS -> ImportErrorType.CALENDAR_TOO_MANY_EVENTS
}
