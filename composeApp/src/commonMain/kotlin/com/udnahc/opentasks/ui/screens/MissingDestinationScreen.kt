package com.udnahc.opentasks.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = com.udnahc.opentasks.ui.theme.OpenTasksTheme.dimens.paddingXLarge),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = message,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onBackground,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
        }
    }
}

@Composable
internal fun EditorReadRetry(onRetry: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                horizontal = com.udnahc.opentasks.ui.theme.OpenTasksTheme.dimens.paddingXLarge,
                vertical = com.udnahc.opentasks.ui.theme.OpenTasksTheme.dimens.paddingMedium,
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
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
        TaskFormDestinationState.ReadError -> Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            OpenTasksTopBar(title = "", navigationIcon = { OpenTasksBackButton(onClick = onBack) })
            ReimaginedReadStatus(loading = false, onRetry = onRetry)
        }
        is TaskFormDestinationState.Ready -> Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            if (state.readFailed) EditorReadRetry(onRetry)
            editor(state.task)
        }
    }
}
