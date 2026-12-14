package com.udnahc.opentasks.data.attachment

object AttachmentFilePolicy {
    const val MAX_SOURCE_BYTES = 32L * 1024L * 1024L
    const val MAX_PENDING_BYTES = 2 * MAX_SOURCE_BYTES
    const val MAX_SOURCE_DIMENSION = 16_384
    const val MAX_SOURCE_PIXELS = 64_000_000L
    const val MAX_LONG_EDGE = 1600
    const val QUALITY = 80
    const val MAX_UPLOAD_BYTES = 5L * 1024L * 1024L
    const val THUMBNAIL_LONG_EDGE = 320

    internal fun fitsPendingBudget(
        images: List<PickedImage>,
        image: PickedImage,
        limit: Long,
    ): Boolean {
        var remaining = limit
        for (pending in images) {
            if (pending.bytes.size > remaining) return false
            remaining -= pending.bytes.size
        }
        return image.bytes.size <= remaining
    }

    fun acceptsSourceDimensions(width: Int, height: Int): Boolean =
        width > 0 &&
            height > 0 &&
            width <= MAX_SOURCE_DIMENSION &&
            height <= MAX_SOURCE_DIMENSION &&
            width.toLong() * height.toLong() <= MAX_SOURCE_PIXELS
}
