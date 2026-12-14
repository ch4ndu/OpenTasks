package com.udnahc.opentasks.domain.attachment

import com.udnahc.opentasks.data.attachment.PickedImage
import com.udnahc.opentasks.data.auth.AccountBoundary
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

/** Only the next edit entry can claim a failed create's images. */
class PendingTaskImageHandoff {
    private data class Transfer(val taskId: String, val owner: AccountBoundary?, val images: List<PickedImage>)

    private val pending = MutableStateFlow<Transfer?>(null)

    fun put(taskId: String, images: List<PickedImage>, owner: AccountBoundary? = null) {
        pending.value = if (images.isEmpty()) null else Transfer(taskId, owner, images)
    }

    fun take(taskId: String, owner: AccountBoundary? = null): List<PickedImage> =
        pending.getAndUpdate { null }?.takeIf { it.taskId == taskId && it.owner == owner }?.images.orEmpty()

    fun retireUnlessOwner(current: AccountBoundary?) {
        pending.update { transfer -> transfer?.takeIf { current != null && current == it.owner } }
    }
}
