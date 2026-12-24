package com.udnahc.opentasks.ui.util

import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import java.util.UUID

/** Keeps native picker work through configuration changes, without saving payloads in a Bundle. */
@Composable
internal inline fun <reified T : ViewModel> rememberAndroidPickerState(
    crossinline create: () -> T,
    crossinline abandon: (T) -> Unit,
    crossinline isAbandoned: (T) -> Boolean,
): T {
    val activity = LocalActivity.current as? ComponentActivity
        ?: error("An Android picker requires a ComponentActivity")
    val registry = viewModel<PickerStateRegistry>(viewModelStoreOwner = activity) { PickerStateRegistry() }
    // The saveable call site belongs to the account/dialog or task navigation entry. A different
    // owner receives a different token and cannot claim the previous owner's activity result.
    var token by rememberSaveable { mutableStateOf(UUID.randomUUID().toString()) }
    val owner = registry.owner(token)
    val state = viewModel<T>(viewModelStoreOwner = owner) { create() }
    val abandoned = isAbandoned(state)
    val ownerToken = token
    SideEffect {
        if (abandoned) {
            // A navigation entry may return after abandoning a picker. Retire its old result key too.
            registry.retire(ownerToken, owner)
            token = UUID.randomUUID().toString()
        }
    }
    DisposableEffect(activity, registry, owner, state) {
        onDispose {
            if (!activity.isChangingConfigurations) {
                // Clear the child's ViewModel scope as well as removing its retained store.
                // The callback may notify the screen only after native work has been retired.
                registry.retire(ownerToken, owner)
                abandon(state)
            }
        }
    }
    return state
}
