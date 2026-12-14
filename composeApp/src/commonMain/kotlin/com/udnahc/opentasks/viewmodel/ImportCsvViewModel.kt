package com.udnahc.opentasks.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.udnahc.opentasks.data.auth.AccountBoundaryExecutor
import com.udnahc.opentasks.data.auth.withForegroundActionBoundary
import com.udnahc.opentasks.domain.action.task.ImportCsvTasksAction
import com.udnahc.opentasks.domain.usecase.task.ParseCsvUseCase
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

private val log = logging("ImportCsvViewModel")

sealed interface ImportCsvIntent {
    class FileResult(val result: FileImportResult) : ImportCsvIntent
    data class Dismiss(val state: ImportCsvUiState) : ImportCsvIntent
}

data class ImportCsvUiState(
    val isLoading: Boolean = false,
    val importedCount: Int? = null,
    val error: ImportErrorState? = null,
    val fileName: String? = null,
) {
    internal val awaitingFile get() = !isLoading && importedCount == null && error == null
}

class ImportCsvViewModel(
    private val parseCsv: ParseCsvUseCase,
    private val importAction: ImportCsvTasksAction,
    private val accountBoundaryExecutor: AccountBoundaryExecutor? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ImportCsvUiState())
    val uiState: StateFlow<ImportCsvUiState> = _uiState.asStateFlow()

    fun onIntent(intent: ImportCsvIntent) {
        when (intent) {
            is ImportCsvIntent.FileResult -> acceptFile(intent.result)
            is ImportCsvIntent.Dismiss -> if (!intent.state.isLoading && uiState.value === intent.state) {
                _uiState.value = ImportCsvUiState()
            }
        }
    }

    private fun acceptFile(result: FileImportResult) {
        if (!uiState.value.awaitingFile) return
        when (result) {
            FileImportResult.Cancelled -> Unit
            is FileImportResult.Error -> _uiState.value = ImportCsvUiState(error = result.reason.importError())
            is FileImportResult.Selected -> importFile(result.file)
        }
    }

    private fun importFile(file: ImportedFile) {
        val expectedBoundary = accountBoundaryExecutor?.captureForegroundBoundary()
        if (accountBoundaryExecutor != null && expectedBoundary == null) return
        val loading = ImportCsvUiState(isLoading = true, fileName = file.name)
        if (!_uiState.compareAndSet(ImportCsvUiState(), loading)) return
        viewModelScope.launch(ioDispatcher) {
            val finished = try {
                val tasks = parseCsv(file.content)
                if (tasks.isEmpty()) {
                    loading.copy(isLoading = false, error = ImportErrorState(ImportErrorType.EMPTY_CSV_FILE))
                } else {
                    val count = accountBoundaryExecutor.withForegroundActionBoundary(expectedBoundary) {
                        importAction(tasks)
                    }
                    loading.copy(isLoading = false, importedCount = count)
                }
            } catch (e: CancellationException) {
                _uiState.compareAndSet(loading, ImportCsvUiState())
                throw e
            } catch (_: Exception) {
                log.e { "CSV import failed" }
                loading.copy(isLoading = false, error = ImportErrorState(ImportErrorType.GENERIC))
            }
            _uiState.compareAndSet(loading, finished)
        }
    }
}
