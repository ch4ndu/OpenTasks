package com.udnahc.opentasks.ui.util

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import com.udnahc.opentasks.ExternalInputFailure
import com.udnahc.opentasks.ExternalInputPolicy
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import platform.Foundation.NSData
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSURL
import platform.Foundation.create
import platform.UIKit.UIApplication
import platform.UIKit.UIDocumentPickerDelegateProtocol
import platform.UIKit.UIDocumentPickerMode
import platform.UIKit.UIDocumentPickerViewController
import platform.UIKit.UIViewController
import platform.UIKit.UIWindow
import platform.darwin.NSObject

@Composable
actual fun rememberFileImportLauncher(
    onResult: (FileImportResult) -> Unit,
): (ImportFileType) -> Unit {
    val currentOnResult = rememberUpdatedState(onResult)
    val scope = rememberCoroutineScope()
    val launcher = remember {
        IosFileImportLauncher(
            onResult = { currentOnResult.value(it) },
            readFile = { url, type, onDone ->
                scope.launch {
                    try {
                        val result = try {
                            withContext(Dispatchers.Default) {
                                readImportedFile(url, type)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            FileImportResult.Error(ExternalInputFailure.UNREADABLE)
                        }
                        currentCoroutineContext().ensureActive()
                        currentOnResult.value(result)
                    } finally {
                        onDone()
                    }
                }
            },
        )
    }
    DisposableEffect(launcher) {
        onDispose { launcher.dispose() }
    }
    return remember(launcher) { { type -> launcher.launch(type) } }
}

private class IosFileImportLauncher(
    private val onResult: (FileImportResult) -> Unit,
    private val readFile: (NSURL, ImportFileType, () -> Unit) -> Unit,
) {
    private var activeDelegate: IosDocumentImportDelegate? = null
    private var activePicker: UIDocumentPickerViewController? = null
    private var busy = false
    private var disposed = false

    fun launch(type: ImportFileType) {
        if (disposed || busy) return
        val presenter = activeViewController()
        if (presenter == null) {
            onResult(FileImportResult.Error())
            return
        }
        val documentTypes = when (type) {
            ImportFileType.FIREBASE_JSON -> listOf("public.json")
            ImportFileType.CSV -> listOf("public.comma-separated-values-text", "public.plain-text")
            ImportFileType.ICS -> listOf("com.apple.ical.ics", "public.calendar-event", "public.plain-text")
        }
        val picker = UIDocumentPickerViewController(
            documentTypes = documentTypes,
            // Read client settings in place without importing a copy into the app container.
            inMode = if (type == ImportFileType.FIREBASE_JSON) UIDocumentPickerMode.UIDocumentPickerModeOpen
                else UIDocumentPickerMode.UIDocumentPickerModeImport,
        )
        busy = true
        activePicker = picker
        val delegate = IosDocumentImportDelegate(
            expectedType = type,
            onResult = { result ->
                activeDelegate = null
                activePicker = null
                busy = false
                if (!disposed) onResult(result)
            },
            readFile = { url, expectedType ->
                activeDelegate = null
                activePicker = null
                if (disposed) {
                    busy = false
                } else {
                    readFile(url, expectedType) { busy = false }
                }
            },
        )
        activeDelegate = delegate
        picker.delegate = delegate
        presenter.presentViewController(picker, animated = true, completion = null)
    }

    fun dispose() {
        disposed = true
        activeDelegate = null
        val picker = activePicker
        activePicker = null
        busy = false
        picker?.dismissViewControllerAnimated(flag = false, completion = null)
    }
}

private class IosDocumentImportDelegate(
    private val expectedType: ImportFileType,
    private val onResult: (FileImportResult) -> Unit,
    private val readFile: (NSURL, ImportFileType) -> Unit,
) : NSObject(), UIDocumentPickerDelegateProtocol {

    @OptIn(ExperimentalForeignApi::class)
    override fun documentPicker(
        controller: UIDocumentPickerViewController,
        didPickDocumentsAtURLs: List<*>,
    ) {
        val url = didPickDocumentsAtURLs.firstOrNull() as? NSURL
        if (url == null) {
            onResult(FileImportResult.Error())
        } else {
            readFile(url, expectedType)
        }
    }

    override fun documentPickerWasCancelled(controller: UIDocumentPickerViewController) {
        onResult(FileImportResult.Cancelled)
    }
}

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private suspend fun readImportedFile(url: NSURL, expectedType: ImportFileType): FileImportResult {
    val accessing = url.startAccessingSecurityScopedResource()
    return try {
        val fileName = url.lastPathComponent ?: "import.${expectedType.extension}"
        if (!expectedType.accepts(fileName)) {
            return FileImportResult.Error(ExternalInputFailure.INVALID_FILE_TYPE)
        }
        val path = url.path ?: return FileImportResult.Error(ExternalInputFailure.UNREADABLE)
        when (val result = readBoundedFile(path, expectedType.maxBytes)) {
            BoundedRead.TooLarge -> FileImportResult.Error(ExternalInputFailure.TOO_LARGE)
            BoundedRead.InvalidUtf8 -> FileImportResult.Error(ExternalInputFailure.INVALID_UTF8)
            BoundedRead.Unreadable -> FileImportResult.Error(ExternalInputFailure.UNREADABLE)
            is BoundedRead.Success -> FileImportResult.Selected(
                ImportedFile(name = fileName, content = result.content),
            )
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        FileImportResult.Error(ExternalInputFailure.UNREADABLE)
    } finally {
        if (accessing) url.stopAccessingSecurityScopedResource()
    }
}

private sealed interface BoundedRead {
    data class Success(val content: String) : BoundedRead
    data object TooLarge : BoundedRead
    data object InvalidUtf8 : BoundedRead
    data object Unreadable : BoundedRead
}

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private suspend fun readBoundedFile(path: String, maxBytes: Int): BoundedRead {
    val file = platform.posix.fopen(path, "rb") ?: return BoundedRead.Unreadable
    return try {
        val chunkSize = minOf(maxBytes + 1, 8192)
        val buffer = ByteArray(chunkSize)
        var contentBytes = ByteArray(minOf(maxBytes, 8192).coerceAtLeast(1))
        var total = 0
        while (total <= maxBytes) {
            currentCoroutineContext().ensureActive()
            val requested = minOf(buffer.size, maxBytes + 1 - total)
            val count = buffer.usePinned { pinned ->
                platform.posix.fread(
                    pinned.addressOf(0),
                    1.convert(),
                    requested.convert(),
                    file,
                ).toInt()
            }
            if (count < 0) return BoundedRead.Unreadable
            if (count == 0) {
                if (platform.posix.ferror(file) != 0) return BoundedRead.Unreadable
                break
            }
            if (count > maxBytes - total) return BoundedRead.TooLarge
            val required = total + count
            if (required > contentBytes.size) {
                val nextSize = maxOf(required, minOf(maxBytes, contentBytes.size * 2))
                contentBytes = contentBytes.copyOf(nextSize)
            }
            buffer.copyInto(contentBytes, destinationOffset = total, endIndex = count)
            total += count
        }
        currentCoroutineContext().ensureActive()
        val bytes = if (total == contentBytes.size) contentBytes else contentBytes.copyOf(total)
        if (!ExternalInputPolicy.isStrictUtf8(bytes)) return BoundedRead.InvalidUtf8
        if (bytes.isEmpty()) return BoundedRead.Success("")
        val data = bytes.usePinned { pinned ->
            NSData.create(bytes = pinned.addressOf(0), length = bytes.size.convert())
        }
        val content = NSString.create(data = data, encoding = NSUTF8StringEncoding)?.toString()
            ?: return BoundedRead.InvalidUtf8
        BoundedRead.Success(content)
    } finally {
        platform.posix.fclose(file)
    }
}

internal fun activeViewController(): UIViewController? {
    val application = UIApplication.sharedApplication
    val root = application.keyWindow?.rootViewController
        ?: application.windows.firstOrNull()?.let { it as? UIWindow }?.rootViewController
        ?: return null
    var active: UIViewController = root
    while (true) {
        val presented = active.presentedViewController ?: break
        active = presented
    }
    return active
}
