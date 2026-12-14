package com.udnahc.opentasks.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.udnahc.opentasks.data.auth.AccountBoundaryExecutor
import com.udnahc.opentasks.data.auth.withForegroundActionBoundary
import com.udnahc.opentasks.domain.action.task.ImportCalendarEventsAction
import com.udnahc.opentasks.domain.usecase.task.ParseIcsUseCase
import com.udnahc.opentasks.ui.util.FileImportResult
import com.udnahc.opentasks.ui.util.ImportedFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.lighthousegames.logging.logging

private val log = logging("ImportIcsViewModel")

sealed interface ImportIcsIntent {
    class FileResult(val result: FileImportResult) : ImportIcsIntent
    data class Dismiss(val state: ImportIcsUiState) : ImportIcsIntent
}

data class ImportIcsUiState(
    val isLoading: Boolean = false,
    val importedCount: Int? = null,
    val error: ImportErrorState? = null,
    val fileName: String? = null,
) {
    internal val awaitingFile get() = !isLoading && importedCount == null && error == null
}

class ImportIcsViewModel(
    private val parseIcs: ParseIcsUseCase,
    private val importAction: ImportCalendarEventsAction,
    private val accountBoundaryExecutor: AccountBoundaryExecutor? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ImportIcsUiState())
    val uiState: StateFlow<ImportIcsUiState> = _uiState.asStateFlow()

    fun onIntent(intent: ImportIcsIntent) {
        when (intent) {
            is ImportIcsIntent.FileResult -> acceptFile(intent.result)
            is ImportIcsIntent.Dismiss -> if (!intent.state.isLoading && uiState.value === intent.state) {
                _uiState.value = ImportIcsUiState()
            }
        }
    }

    private fun acceptFile(result: FileImportResult) {
        if (!uiState.value.awaitingFile) return
        when (result) {
            FileImportResult.Cancelled -> Unit
            is FileImportResult.Error -> _uiState.value = ImportIcsUiState(error = result.reason.importError())
            is FileImportResult.Selected -> importFile(result.file)
        }
    }

    private fun importFile(file: ImportedFile) {
        val expectedBoundary = accountBoundaryExecutor?.captureForegroundBoundary()
        if (accountBoundaryExecutor != null && expectedBoundary == null) return
        val loading = ImportIcsUiState(isLoading = true, fileName = file.name)
        if (!_uiState.compareAndSet(ImportIcsUiState(), loading)) return
        viewModelScope.launch(ioDispatcher) {
            val finished = try {
                val events = parseIcs(file.content)
                if (events.isEmpty()) {
                    loading.copy(isLoading = false, error = ImportErrorState(ImportErrorType.EMPTY_ICS_FILE))
                } else {
                    val count = accountBoundaryExecutor.withForegroundActionBoundary(expectedBoundary) {
                        importAction(events)
                    }
                    loading.copy(isLoading = false, importedCount = count)
                }
            } catch (e: CancellationException) {
                _uiState.compareAndSet(loading, ImportIcsUiState())
                throw e
            } catch (_: Exception) {
                log.e { "ICS import failed" }
                loading.copy(isLoading = false, error = ImportErrorState(ImportErrorType.GENERIC))
            }
            _uiState.compareAndSet(loading, finished)
        }
    }
}
