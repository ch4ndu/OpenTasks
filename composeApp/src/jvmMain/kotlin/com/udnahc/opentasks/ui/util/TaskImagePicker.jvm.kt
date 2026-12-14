package com.udnahc.opentasks.ui.util

import org.jetbrains.compose.resources.stringResource
import opentasks.composeapp.generated.resources.dialog_select_image
import opentasks.composeapp.generated.resources.Res
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.decodeToImageBitmap
import com.udnahc.opentasks.data.attachment.AttachmentFilePolicy
import com.udnahc.opentasks.data.attachment.AttachmentFileTooLargeException
import com.udnahc.opentasks.data.attachment.PickedImage
import java.io.ByteArrayOutputStream
import java.awt.FileDialog
import java.io.File
import java.io.FilenameFilter
import java.io.InputStream
import javax.swing.SwingUtilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

@Composable
actual fun rememberTaskImagePickerActions(
    onImagePicked: (PickedImage) -> Unit,
    onError: (String) -> Unit,
): TaskImagePickerActions {
    val scope = rememberCoroutineScope()
    val currentOnImagePicked = rememberUpdatedState(onImagePicked)
    val currentOnError = rememberUpdatedState(onError)
    val dialogTitle = stringResource(Res.string.dialog_select_image)
    val read = remember(scope) { TaskImageRead(scope) }
    DisposableEffect(read) { onDispose { read.cancel() } }
    return remember(read, dialogTitle) {
        TaskImagePickerActions(
            pickFromGallery = {
                read.start(
                    onPicked = { currentOnImagePicked.value(it) },
                    onError = { currentOnError.value("image_pick_failed") },
                ) {
                    val file = selectImageFile(dialogTitle) ?: return@start null
                    val bytes = withContext(Dispatchers.IO) {
                        if (file.length() > AttachmentFilePolicy.MAX_SOURCE_BYTES) {
                            throw AttachmentFileTooLargeException(AttachmentFilePolicy.MAX_SOURCE_BYTES)
                        }
                        file.inputStream().use { it.readBoundedImageBytes() }
                    }
                    PickedImage(file.name, bytes)
                }
            },
            captureFromCamera = { currentOnError.value("camera_unavailable") },
            busy = { read.isBusy },
            cancel = read::cancel,
        )
    }
}

private suspend fun selectImageFile(title: String): File? = suspendCancellableCoroutine { continuation ->
    SwingUtilities.invokeLater {
        if (!continuation.isActive) return@invokeLater
        try {
            val dialog = FileDialog(null as java.awt.Frame?, title, FileDialog.LOAD)
            try {
                continuation.invokeOnCancellation { SwingUtilities.invokeLater { dialog.isVisible = false } }
                dialog.filenameFilter = FilenameFilter { _, name ->
                    name.endsWith(".jpg", true) || name.endsWith(".jpeg", true) ||
                        name.endsWith(".png", true) || name.endsWith(".webp", true)
                }
                dialog.isVisible = true
                val name = dialog.file
                val directory = dialog.directory
                val file = if (name != null && directory != null) File(directory, name) else null
                if (continuation.isActive) continuation.resume(file)
            } finally {
                dialog.dispose()
            }
        } catch (error: Exception) {
            if (continuation.isActive) continuation.resumeWithException(error)
        }
    }
}

private suspend fun InputStream.readBoundedImageBytes(): ByteArray {
    val maxBytes = AttachmentFilePolicy.MAX_SOURCE_BYTES
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var total = 0L
    while (total <= maxBytes) {
        currentCoroutineContext().ensureActive()
        val remaining = (maxBytes + 1L - total).coerceAtMost(buffer.size.toLong()).toInt()
        val read = read(buffer, 0, remaining)
        if (read < 0) break
        if (read == 0) {
            val byte = read()
            if (byte < 0) break
            total += 1L
            if (total > maxBytes) throw AttachmentFileTooLargeException(maxBytes)
            output.write(byte)
            continue
        }
        total += read
        if (total > maxBytes) throw AttachmentFileTooLargeException(maxBytes)
        output.write(buffer, 0, read)
    }
    currentCoroutineContext().ensureActive()
    return output.toByteArray()
}

@Composable
actual fun LocalAttachmentImage(
    path: String,
    contentDescription: String?,
    modifier: Modifier,
    contentMode: AttachmentImageContentMode,
) {
    val imageBitmap by produceState<ImageBitmap?>(initialValue = null, path) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                File(path).takeIf { it.isFile }
                    ?.readBytes()
                    ?.decodeToImageBitmap()
            }.getOrNull()
        }
    }
    val bitmap = imageBitmap
    if (bitmap != null) {
        Image(
            bitmap = bitmap,
            contentDescription = contentDescription,
            contentScale = when (contentMode) {
                AttachmentImageContentMode.Crop -> ContentScale.Crop
                AttachmentImageContentMode.Fit -> ContentScale.Fit
            },
            modifier = modifier,
        )
    } else {
        Box(modifier = modifier.background(MaterialTheme.colorScheme.surfaceVariant))
    }
}
