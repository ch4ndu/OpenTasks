package com.udnahc.opentasks

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.udnahc.opentasks.data.auth.AccountSessionState
import com.udnahc.opentasks.data.auth.activeBindingOrNull

internal class AccountEpochViewModelStoreOwner(
    val boundaryEpoch: Long,
) : ViewModelStoreOwner {
    init {
        require(boundaryEpoch > 0L) { "An account ViewModel store requires a positive boundary epoch" }
    }

    override val viewModelStore = ViewModelStore()

    fun clear() {
        viewModelStore.clear()
    }
}

internal class AccountEpochStoreRegistry : ViewModel() {
    private var currentOwner: AccountEpochViewModelStoreOwner? = null

    fun ownerFor(boundaryEpoch: Long): AccountEpochViewModelStoreOwner {
        val existing = currentOwner
        if (existing != null && existing.boundaryEpoch == boundaryEpoch) return existing
        existing?.clear()
        return AccountEpochViewModelStoreOwner(boundaryEpoch).also { currentOwner = it }
    }

    fun retireUnlessEpoch(activeBoundaryEpoch: Long?) {
        val existing = currentOwner ?: return
        if (activeBoundaryEpoch != null && existing.boundaryEpoch == activeBoundaryEpoch) return
        existing.clear()
        currentOwner = null
    }

    override fun onCleared() {
        currentOwner?.clear()
        currentOwner = null
    }
}

private val AccountEpochStoreRegistryFactory = viewModelFactory {
    initializer { AccountEpochStoreRegistry() }
}

@Composable
internal fun AccountEpochRetirementEffect(sessionState: AccountSessionState) {
    val parentOwner = LocalViewModelStoreOwner.current ?: return
    val registry = remember(parentOwner) {
        ViewModelProvider.create(parentOwner, AccountEpochStoreRegistryFactory)[AccountEpochStoreRegistry::class]
    }
    LaunchedEffect(registry, sessionState) {
        val active = sessionState.activeBindingOrNull()
        if (active != null) {
            registry.retireUnlessEpoch(active.boundaryEpoch)
        } else if (sessionState == AccountSessionState.SignedOut) {
            registry.retireUnlessEpoch(null)
        }
    }
}

@Composable
internal fun AccountEpochViewModelStoreProvider(
    boundaryEpoch: Long,
    content: @Composable () -> Unit,
) {
    val parentOwner = LocalViewModelStoreOwner.current
    val owner = if (parentOwner != null) {
        val registry = remember(parentOwner) {
            ViewModelProvider.create(parentOwner, AccountEpochStoreRegistryFactory)[AccountEpochStoreRegistry::class]
        }
        remember(registry, boundaryEpoch) { registry.ownerFor(boundaryEpoch) }
    } else {
        val fallback = remember(boundaryEpoch) { AccountEpochViewModelStoreOwner(boundaryEpoch) }
        DisposableEffect(fallback) {
            onDispose(fallback::clear)
        }
        fallback
    }
    CompositionLocalProvider(LocalViewModelStoreOwner provides owner, content = content)
}
