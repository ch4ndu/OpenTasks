package com.udnahc.opentasks.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import opentasks.composeapp.generated.resources.Res
import opentasks.composeapp.generated.resources.saved_items_load_failed
import opentasks.composeapp.generated.resources.try_again
import org.jetbrains.compose.resources.stringResource
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.viewmodel.TaskFormDestinationState

@Composable
fun DestinationLoadingScreen() {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentAlignment = Alignment.Center,
    ) {
        CircularProgressIndicator()
    }
}

@Composable
fun MissingDestinationScreen(
    message: String,
    onBack: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        OpenTasksTopBar(
            title = "",
            navigationIcon = { OpenTasksBackButton(onClick = onBack) },
        )
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = message,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onBackground,
            )
        }
    }
}

@Composable
internal fun EditorReadRetry(onRetry: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(stringResource(Res.string.saved_items_load_failed))
        TextButton(onClick = onRetry) { Text(stringResource(Res.string.try_again)) }
    }
}

@Composable
internal fun TaskEditorDestination(
    state: TaskFormDestinationState,
    missingMessage: String,
    onBack: () -> Unit,
    onRetry: () -> Unit,
    editor: @Composable (Task) -> Unit,
) {
    when (state) {
        TaskFormDestinationState.Loading -> DestinationLoadingScreen()
        TaskFormDestinationState.Missing -> MissingDestinationScreen(missingMessage, onBack)
        TaskFormDestinationState.ReadError -> Column(Modifier.fillMaxSize()) {
            OpenTasksTopBar(title = "", navigationIcon = { OpenTasksBackButton(onClick = onBack) })
            ReimaginedReadStatus(loading = false, onRetry = onRetry)
        }
        is TaskFormDestinationState.Ready -> Column(Modifier.fillMaxSize()) {
            if (state.readFailed) EditorReadRetry(onRetry)
            editor(state.task)
        }
    }
}
