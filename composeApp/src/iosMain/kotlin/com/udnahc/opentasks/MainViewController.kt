package com.udnahc.opentasks

import androidx.compose.ui.window.ComposeUIViewController
import com.udnahc.opentasks.di.initKoin
import platform.Foundation.NSLock

private val koinInitializationLock = NSLock()
private var isKoinInitialized = false
private var accountBoundaryObserver: ((Boolean) -> Unit)? = null

fun initializeOpenTasksKoin() {
    koinInitializationLock.lock()
    try {
        if (isKoinInitialized) return
        initKoin()
        isKoinInitialized = true
    } finally {
        koinInitializationLock.unlock()
    }
}

fun setOnAccountBoundaryChanged(observer: (Boolean) -> Unit) {
    koinInitializationLock.lock()
    try {
        accountBoundaryObserver = observer
    } finally {
        koinInitializationLock.unlock()
    }
}

fun MainViewController(): platform.UIKit.UIViewController {
    initializeOpenTasksKoin()
    return ComposeUIViewController {
        App(
            onAccountBoundaryChanged = { binding ->
                val observer = run {
                    koinInitializationLock.lock()
                    try {
                        accountBoundaryObserver
                    } finally {
                        koinInitializationLock.unlock()
                    }
                }
                observer?.invoke(binding != null)
            },
        )
    }
}
