package com.udnahc.opentasks.ui.util

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.udnahc.opentasks.data.attachment.PickedImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

class TaskImagePickerActions(
    val pickFromGallery: () -> Unit,
    val captureFromCamera: () -> Unit,
    private val busy: () -> Boolean = { false },
    val cancel: () -> Unit = {},
) {
    val isBusy: Boolean get() = busy()
}

/** Owns admission and delivery on the UI thread, including a synchronous picker return. */
internal class TaskImageRead(private val scope: CoroutineScope) {
    private var active by mutableStateOf<Job?>(null)
    val isBusy: Boolean get() = active != null

    fun start(
        onPicked: (PickedImage) -> Unit,
        onError: () -> Unit,
        read: suspend () -> PickedImage?,
    ) {
        if (isBusy || !scope.isActive) return
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val request = coroutineContext.job
            active = request
            try {
                val image = try {
                    read()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    ensureActive()
                    onError()
                    return@launch
                }
                ensureActive()
                if (image != null) onPicked(image)
            } finally {
                if (active === request) active = null
            }
        }
    }

    fun cancel() {
        val request = active
        active = null
        request?.cancel()
    }
}

enum class AttachmentImageContentMode {
    Crop,
    Fit,
}

@Composable
expect fun rememberTaskImagePickerActions(
    onImagePicked: (PickedImage) -> Unit,
    onError: (String) -> Unit,
): TaskImagePickerActions

@Composable
expect fun LocalAttachmentImage(
    path: String,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    contentMode: AttachmentImageContentMode = AttachmentImageContentMode.Crop,
)
