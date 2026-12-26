package com.udnahc.opentasks.ui.util

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.UIKitView
import com.udnahc.opentasks.data.attachment.AttachmentFilePolicy
import com.udnahc.opentasks.data.attachment.AttachmentFileTooLargeException
import com.udnahc.opentasks.data.attachment.AttachmentImageDecodeException
import com.udnahc.opentasks.data.attachment.PickedImage
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import platform.CoreGraphics.CGImageGetHeight
import platform.CoreGraphics.CGImageGetWidth
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSData
import platform.Foundation.NSFileHandle
import platform.Foundation.NSItemProvider
import platform.Foundation.NSURL
import platform.Foundation.fileHandleForReadingFromURL
import platform.PhotosUI.PHPickerConfiguration
import platform.PhotosUI.PHPickerFilter
import platform.PhotosUI.PHPickerResult
import platform.PhotosUI.PHPickerViewController
import platform.PhotosUI.PHPickerViewControllerDelegateProtocol
import platform.UniformTypeIdentifiers.UTTypeImage
import platform.UIKit.UIImage
import platform.UIKit.UIImageJPEGRepresentation
import platform.UIKit.UIImagePickerController
import platform.UIKit.UIImagePickerControllerDelegateProtocol
import platform.UIKit.UIImagePickerControllerEditedImage
import platform.UIKit.UIImagePickerControllerOriginalImage
import platform.UIKit.UIImagePickerControllerSourceType
import platform.UIKit.UIImageView
import platform.UIKit.UINavigationControllerDelegateProtocol
import platform.UIKit.UIGraphicsBeginImageContextWithOptions
import platform.UIKit.UIGraphicsEndImageContext
import platform.UIKit.UIGraphicsGetImageFromCurrentImageContext
import platform.UIKit.UIViewContentMode
import platform.UIKit.UIViewController
import platform.UIKit.accessibilityLabel
import platform.UIKit.isAccessibilityElement
import platform.darwin.NSObject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt

@Composable
actual fun rememberTaskImagePickerActions(
    onImagePicked: (PickedImage) -> Unit,
    onError: (String) -> Unit,
): TaskImagePickerActions {
    val scope = rememberCoroutineScope()
    val currentOnImagePicked = rememberUpdatedState(onImagePicked)
    val currentOnError = rememberUpdatedState(onError)
    val read = remember(scope) { TaskImageRead(scope) }
    val controller = remember(read) {
        IosImagePickerController(
            read = read,
            onPicked = { currentOnImagePicked.value(it) },
            onError = { currentOnError.value(it) },
        )
    }
    DisposableEffect(controller) { onDispose { controller.dispose() } }
    return remember(controller) {
        TaskImagePickerActions(
            pickFromGallery = controller::pickFromGallery,
            captureFromCamera = controller::captureFromCamera,
            busy = { controller.isBusy },
            cancel = controller::cancel,
        )
    }
}

private class IosImagePickerController(
    private val read: TaskImageRead,
    private val onPicked: (PickedImage) -> Unit,
    private val onError: (String) -> Unit,
) {
    private var activePicker: UIViewController? = null
    private var presenting by mutableStateOf(false)
    private var disposed = false

    val isBusy: Boolean
        get() {
            val isPresenting = presenting
            val isReading = read.isBusy
            return isPresenting || isReading
        }

    private val cameraPickerDelegate = IosCameraImagePickerDelegate(
        onFinished = {
            presenting = false
            activePicker = null
        },
        onImageSelected = { image ->
            if (disposed) return@IosCameraImagePickerDelegate
            read.start(
                onPicked = onPicked,
                onError = { onError("image_capture_failed") },
            ) {
                withContext(Dispatchers.Default) {
                    image?.preprocessForAttachment() ?: throw AttachmentImageDecodeException()
                }
            }
        },
    )

    private val photoPickerDelegate = IosPhotoPickerDelegate(
        onFinished = {
            presenting = false
            activePicker = null
        },
        onImageSelected = { result ->
            if (disposed) return@IosPhotoPickerDelegate
            read.start(
                onPicked = onPicked,
                onError = { onError("image_pick_failed") },
            ) { result.loadBoundedPickedImage() }
        },
    )

    fun pickFromGallery() {
        if (disposed || isBusy) return
        val picker = presentPhotoPicker(
            delegate = photoPickerDelegate,
            onUnavailable = { onError("gallery_unavailable") },
        )
        if (picker != null) {
            presenting = true
            activePicker = picker
        }
    }

    fun captureFromCamera() {
        if (disposed || isBusy) return
        val picker = presentCameraPicker(
            delegate = cameraPickerDelegate,
            onUnavailable = { onError("camera_unavailable") },
        )
        if (picker != null) {
            presenting = true
            activePicker = picker
        }
    }

    fun cancel() {
        read.cancel()
        val picker = activePicker
        presenting = false
        activePicker = null
        picker?.dismissViewControllerAnimated(flag = false, completion = null)
    }

    fun dispose() {
        disposed = true
        cancel()
    }
}

@Composable
actual fun LocalAttachmentImage(
    path: String,
    contentDescription: String?,
    modifier: Modifier,
    contentMode: AttachmentImageContentMode,
) {
    val decodedImage by produceState<UIImage?>(null, path) {
        value = null
        value = withContext(Dispatchers.Default) { UIImage.imageWithContentsOfFile(path) }
    }
    UIKitView(
        factory = {
            UIImageView().apply {
                this.contentMode = contentMode.toUIViewContentMode()
                clipsToBounds = true
                isAccessibilityElement = contentDescription != null
                accessibilityLabel = contentDescription
            }
        },
        update = { imageView ->
            imageView.contentMode = contentMode.toUIViewContentMode()
            if (imageView.image !== decodedImage) imageView.image = decodedImage
            imageView.isAccessibilityElement = contentDescription != null
            imageView.accessibilityLabel = contentDescription
        },
        onRelease = { imageView ->
            imageView.image = null
            imageView.accessibilityLabel = null
            imageView.isAccessibilityElement = false
        },
        modifier = modifier,
    )
}

private fun AttachmentImageContentMode.toUIViewContentMode(): UIViewContentMode =
    when (this) {
        AttachmentImageContentMode.Crop -> UIViewContentMode.UIViewContentModeScaleAspectFill
        AttachmentImageContentMode.Fit -> UIViewContentMode.UIViewContentModeScaleAspectFit
    }

private fun presentCameraPicker(
    delegate: IosCameraImagePickerDelegate,
    onUnavailable: () -> Unit,
): UIViewController? {
    val sourceType = UIImagePickerControllerSourceType.UIImagePickerControllerSourceTypeCamera
    if (!UIImagePickerController.isSourceTypeAvailable(sourceType)) {
        onUnavailable()
        return null
    }
    val presenter = activeViewController() ?: run {
        onUnavailable()
        return null
    }
    return try {
        val picker = UIImagePickerController()
        picker.sourceType = sourceType
        picker.delegate = delegate
        presenter.presentViewController(picker, animated = true, completion = null)
        picker
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        onUnavailable()
        null
    }
}

private fun presentPhotoPicker(
    delegate: IosPhotoPickerDelegate,
    onUnavailable: () -> Unit,
): UIViewController? {
    val presenter = activeViewController() ?: run {
        onUnavailable()
        return null
    }
    return try {
        val configuration = PHPickerConfiguration().apply {
            selectionLimit = 1L
            filter = PHPickerFilter.imagesFilter
        }
        val picker = PHPickerViewController(configuration)
        picker.delegate = delegate
        presenter.presentViewController(picker, animated = true, completion = null)
        picker
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        onUnavailable()
        null
    }
}

private class IosCameraImagePickerDelegate(
    private val onFinished: () -> Unit,
    private val onImageSelected: (UIImage?) -> Unit,
) : NSObject(), UIImagePickerControllerDelegateProtocol, UINavigationControllerDelegateProtocol {

    @OptIn(ExperimentalForeignApi::class)
    override fun imagePickerController(
        picker: UIImagePickerController,
        didFinishPickingMediaWithInfo: Map<Any?, *>
    ) {
        val image = didFinishPickingMediaWithInfo[UIImagePickerControllerEditedImage] as? UIImage
            ?: didFinishPickingMediaWithInfo[UIImagePickerControllerOriginalImage] as? UIImage
        onFinished()
        onImageSelected(image)
        picker.dismissViewControllerAnimated(true, completion = null)
    }

    override fun imagePickerControllerDidCancel(picker: UIImagePickerController) {
        onFinished()
        picker.dismissViewControllerAnimated(true, completion = null)
    }
}

private class IosPhotoPickerDelegate(
    private val onFinished: () -> Unit,
    private val onImageSelected: (PHPickerResult) -> Unit,
) : NSObject(), PHPickerViewControllerDelegateProtocol {
    override fun picker(
        picker: PHPickerViewController,
        didFinishPicking: List<*>,
    ) {
        onFinished()
        val result = didFinishPicking.firstOrNull() as? PHPickerResult
        if (result != null) onImageSelected(result)
        picker.dismissViewControllerAnimated(flag = true, completion = null)
    }
}

@OptIn(ExperimentalForeignApi::class)
private suspend fun PHPickerResult.loadBoundedPickedImage(): PickedImage =
    suspendCancellableCoroutine { continuation ->
        val provider: NSItemProvider = itemProvider
        val progress = provider.loadFileRepresentationForTypeIdentifier(
            typeIdentifier = UTTypeImage.identifier,
        ) { url: NSURL?, error ->
            if (!continuation.isActive) return@loadFileRepresentationForTypeIdentifier
            if (error != null || url == null) {
                continuation.resumeWithException(AttachmentImageDecodeException())
                return@loadFileRepresentationForTypeIdentifier
            }
            try {
                val handle = NSFileHandle.fileHandleForReadingFromURL(url, error = null)
                    ?: throw AttachmentImageDecodeException()
                val data = try {
                    handle.readDataUpToLength(
                        length = (AttachmentFilePolicy.MAX_SOURCE_BYTES + 1L).toULong(),
                        error = null,
                    ) ?: throw AttachmentImageDecodeException()
                } finally {
                    handle.closeAndReturnError(null)
                }
                if (data.length.toLong() > AttachmentFilePolicy.MAX_SOURCE_BYTES) {
                    throw AttachmentFileTooLargeException(AttachmentFilePolicy.MAX_SOURCE_BYTES)
                }
                val bytes = data.toByteArray() ?: throw AttachmentImageDecodeException()
                val fileName = provider.suggestedName ?: url.lastPathComponent ?: "ios-image"
                if (continuation.isActive) continuation.resume(PickedImage(fileName, bytes))
            } catch (failure: Exception) {
                if (continuation.isActive) continuation.resumeWithException(failure)
            }
        }
        continuation.invokeOnCancellation { progress.cancel() }
    }

@OptIn(ExperimentalForeignApi::class)
private suspend fun UIImage.preprocessForAttachment(): PickedImage {
    currentCoroutineContext().ensureActive()
    val nativeImage = CGImage ?: throw AttachmentImageDecodeException()
    val sourceWidth = CGImageGetWidth(nativeImage).toLong()
    val sourceHeight = CGImageGetHeight(nativeImage).toLong()
    if (sourceWidth !in 1..Int.MAX_VALUE.toLong() ||
        sourceHeight !in 1..Int.MAX_VALUE.toLong() ||
        !AttachmentFilePolicy.acceptsSourceDimensions(sourceWidth.toInt(), sourceHeight.toInt())
    ) {
        throw AttachmentImageDecodeException()
    }

    val (displayWidth, displayHeight) = size.useContents { width to height }
    val displayLongEdge = maxOf(displayWidth, displayHeight)
    if (!displayWidth.isFinite() ||
        !displayHeight.isFinite() ||
        displayWidth <= 0.0 ||
        displayHeight <= 0.0 ||
        !displayLongEdge.isFinite()
    ) {
        throw AttachmentImageDecodeException()
    }
    val scale = if (displayLongEdge > AttachmentFilePolicy.MAX_LONG_EDGE.toDouble()) {
        AttachmentFilePolicy.MAX_LONG_EDGE.toDouble() / displayLongEdge
    } else {
        1.0
    }
    val targetWidth = (displayWidth * scale).roundToInt().coerceAtLeast(1)
    val targetHeight = (displayHeight * scale).roundToInt().coerceAtLeast(1)
    currentCoroutineContext().ensureActive()
    UIGraphicsBeginImageContextWithOptions(
        platform.CoreGraphics.CGSizeMake(targetWidth.toDouble(), targetHeight.toDouble()),
        false,
        1.0,
    )
    val renderedImage = try {
        drawInRect(CGRectMake(0.0, 0.0, targetWidth.toDouble(), targetHeight.toDouble()))
        UIGraphicsGetImageFromCurrentImageContext() ?: throw AttachmentImageDecodeException()
    } finally {
        UIGraphicsEndImageContext()
    }
    currentCoroutineContext().ensureActive()
    val data = UIImageJPEGRepresentation(renderedImage, 0.8)
        ?: throw AttachmentImageDecodeException()
    val length = data.length.toLong()
    if (length > AttachmentFilePolicy.MAX_SOURCE_BYTES) {
        throw AttachmentFileTooLargeException(AttachmentFilePolicy.MAX_SOURCE_BYTES)
    }
    currentCoroutineContext().ensureActive()
    val bytes = data.toByteArray() ?: throw AttachmentImageDecodeException()
    currentCoroutineContext().ensureActive()
    return PickedImage("ios-image.jpg", bytes)
}

@OptIn(ExperimentalForeignApi::class)
private fun NSData.toByteArray(): ByteArray? {
    val rawBytes = bytes ?: return null
    return rawBytes.reinterpret<ByteVar>().readBytes(length.toInt())
}
