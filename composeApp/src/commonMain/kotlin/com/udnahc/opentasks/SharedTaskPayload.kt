package com.udnahc.opentasks

import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class SharedTaskPayload(
    val id: Long,
    val description: String = "",
    val url: String = "",
    val icsContent: String = "",
    val icsFileName: String = "shared.ics",
) {
    val hasTaskContent: Boolean get() = description.isNotBlank() || url.isNotBlank()
    val hasIcsContent: Boolean get() = icsContent.isNotBlank()
}

sealed interface SharedTaskPayloadEvent {
    val id: Long

    data class Accepted(val payload: SharedTaskPayload) : SharedTaskPayloadEvent {
        override val id: Long get() = payload.id
    }

    data class Rejected(val rejection: SharedTaskPayloadRejection) : SharedTaskPayloadEvent {
        override val id: Long get() = rejection.id
    }
}

data class SharedTaskPayloadRejection(val id: Long, val reason: ExternalInputFailure)

data class SharedTaskIntakeTicket(
    val id: Long,
    val readinessGeneration: Long,
    val accountId: String,
    val boundaryEpoch: Long,
)

enum class SharedTaskIntakePublishOutcome {
    PUBLISHED,
    PERMANENTLY_INVALID,
    RETRY_LATER,
    RETIRED_BOUNDARY,
}

data class SharedTaskIntakeStatus(
    val revision: Long,
    val readinessGeneration: Long,
    val accountId: String?,
    val boundaryEpoch: Long,
    val isAppActive: Boolean,
    val isMounted: Boolean,
    val isUiBusy: Boolean,
    val activeReviewId: Long?,
    val hasProcessPayload: Boolean,
    val mountedHostId: Long? = null,
)

private const val MAX_SHARED_TASK_PAYLOAD_SLOTS = 64

private data class IntakeBoundary(
    val generation: Long,
    val accountId: String,
    val epoch: Long,
)

private sealed interface PayloadSlot {
    val id: Long
    val boundary: IntakeBoundary?

    data class Reserved(override val id: Long, override val boundary: IntakeBoundary? = null) : PayloadSlot

    data class Published(
        val event: SharedTaskPayloadEvent,
        override val boundary: IntakeBoundary? = null,
    ) : PayloadSlot {
        override val id: Long get() = event.id
    }
}

private data class ActiveReview(val id: Long, val accountId: String, val epoch: Long)

private data class ResumedHost(
    val hostId: Long,
    val accountId: String,
    val epoch: Long,
    val isUiBusy: Boolean,
)

/** Uses identity equality so every CAS expectation names one exact queue revision. */
private class QueueSnapshot(
    val revision: Long,
    val generation: Long,
    val accountId: String?,
    val epoch: Long,
    val isAppActive: Boolean,
    val isMounted: Boolean,
    val isUiBusy: Boolean,
    val activeReview: ActiveReview?,
    slots: List<PayloadSlot>,
    val mountedHostId: Long? = null,
    resumedHosts: List<ResumedHost> = emptyList(),
) {
    val slots = slots.toList()
    val resumedHosts = resumedHosts.toList()

    fun next(
        generation: Long = this.generation,
        accountId: String? = this.accountId,
        epoch: Long = this.epoch,
        isAppActive: Boolean = this.isAppActive,
        isMounted: Boolean = this.isMounted,
        isUiBusy: Boolean = this.isUiBusy,
        activeReview: ActiveReview? = this.activeReview,
        slots: List<PayloadSlot> = this.slots,
        mountedHostId: Long? = this.mountedHostId,
        resumedHosts: List<ResumedHost> = this.resumedHosts,
    ) = QueueSnapshot(
        revision + 1L,
        generation,
        accountId,
        epoch,
        isAppActive,
        isMounted,
        isUiBusy,
        activeReview,
        slots,
        mountedHostId,
        resumedHosts,
    )

    fun isReady() = isAppActive && isMounted && !isUiBusy && !accountId.isNullOrBlank() && epoch > 0L
    fun canScan() = isReady() && activeReview == null && slots.isEmpty()
    fun head() = (slots.firstOrNull() as? PayloadSlot.Published)?.event
    fun status() = SharedTaskIntakeStatus(
        revision,
        generation,
        accountId,
        epoch,
        isAppActive,
        isMounted,
        isUiBusy,
        activeReview?.id,
        slots.isNotEmpty(),
        mountedHostId,
    )
}

private val queue = MutableStateFlow(
    QueueSnapshot(0L, 0L, null, 0L, true, false, true, null, emptyList(), null),
)

private val intakeHostIdCounter = MutableStateFlow(0L)

fun nextSharedTaskIntakeHostId(): Long {
    while (true) {
        val current = intakeHostIdCounter.value
        val next = current + 1L
        if (intakeHostIdCounter.compareAndSet(current, next)) return next
    }
}

private val platformScanRequestRevision = MutableStateFlow(0L)

internal val sharedTaskIntakeScanRequestRevision: Long
    get() = platformScanRequestRevision.value

@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
private object PayloadHeadFlow : StateFlow<SharedTaskPayloadEvent?> {
    override val value get() = queue.value.head()
    override val replayCache get() = listOf(value)

    override suspend fun collect(collector: FlowCollector<SharedTaskPayloadEvent?>): Nothing {
        var initialized = false
        var previous: SharedTaskPayloadEvent? = null
        return queue.collect { snapshot ->
            val head = snapshot.head()
            if (!initialized || head != previous) {
                initialized = true
                previous = head
                collector.emit(head)
            }
        }
    }
}

@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
private object IntakeStatusFlow : StateFlow<SharedTaskIntakeStatus> {
    override val value get() = queue.value.status()
    override val replayCache get() = listOf(value)

    override suspend fun collect(collector: FlowCollector<SharedTaskIntakeStatus>): Nothing =
        queue.collect { collector.emit(it.status()) }
}

val sharedTaskPayload: StateFlow<SharedTaskPayloadEvent?> = PayloadHeadFlow
val sharedTaskIntakeStatus: StateFlow<SharedTaskIntakeStatus> = IntakeStatusFlow

fun publishSharedTaskPayload(
    id: Long,
    description: String = "",
    url: String = "",
    icsContent: String = "",
    icsFileName: String = "shared.ics",
    accountId: String? = null,
    boundaryEpoch: Long = 0L,
) {
    val event = SharedTaskPayload(id, description, url, icsContent, icsFileName).validatedEvent() ?: return
    val boundary = if (!accountId.isNullOrBlank() && boundaryEpoch > 0L) {
        IntakeBoundary(0L, accountId, boundaryEpoch)
    } else null
    appendPublished(event, boundary)
}

fun publishSharedTaskPayloadRejection(
    id: Long,
    reason: ExternalInputFailure,
    accountId: String? = null,
    boundaryEpoch: Long = 0L,
) {
    val boundary = if (!accountId.isNullOrBlank() && boundaryEpoch > 0L) {
        IntakeBoundary(0L, accountId, boundaryEpoch)
    } else null
    appendPublished(rejectedEvent(id, reason), boundary)
}

fun publishSharedTaskPayloadRejectionCode(id: Long, reason: String) {
    ExternalInputFailure.fromWireValue(reason)?.let { publishSharedTaskPayloadRejection(id, it) }
}

fun reserveSharedTaskPayload(id: Long): Boolean {
    while (true) {
        val snapshot = queue.value
        if (snapshot.slots.size >= MAX_SHARED_TASK_PAYLOAD_SLOTS || snapshot.slots.any { it.id == id }) {
            return false
        }
        if (queue.compareAndSet(snapshot, snapshot.next(slots = snapshot.slots + PayloadSlot.Reserved(id)))) {
            return true
        }
    }
}

fun reserveSharedTaskIntake(id: Long): SharedTaskIntakeTicket? {
    while (true) {
        val snapshot = queue.value
        val accountId = snapshot.accountId
        if (!snapshot.canScan() || accountId.isNullOrBlank()) return null
        val boundary = IntakeBoundary(snapshot.generation, accountId, snapshot.epoch)
        if (queue.compareAndSet(snapshot, snapshot.next(slots = listOf(PayloadSlot.Reserved(id, boundary))))) {
            return SharedTaskIntakeTicket(id, boundary.generation, boundary.accountId, boundary.epoch)
        }
    }
}

fun releaseSharedTaskPayloadReservation(id: Long): Boolean = releaseReservation(id, signalScanner = true)

fun abandonSharedTaskIntakeReservation(id: Long): Boolean {
    while (true) {
        val snapshot = queue.value
        val index = snapshot.slots.indexOfFirst {
            it is PayloadSlot.Reserved && it.id == id && it.boundary != null
        }
        if (index < 0) return false
        val reserved = snapshot.slots[index] as PayloadSlot.Reserved
        val readinessChanged = reserved.boundary?.generation != snapshot.generation
        val successor = snapshot.next(slots = snapshot.slots.filterIndexed { i, _ -> i != index })
        if (queue.compareAndSet(snapshot, successor)) {
            if (readinessChanged) successor.signalIfReady()
            return true
        }
    }
}

private fun releaseReservation(
    id: Long,
    signalScanner: Boolean,
): Boolean {
    while (true) {
        val snapshot = queue.value
        val index = snapshot.slots.indexOfFirst {
            it is PayloadSlot.Reserved &&
                it.id == id
        }
        if (index < 0) return false
        val successor = snapshot.next(slots = snapshot.slots.filterIndexed { i, _ -> i != index })
        if (queue.compareAndSet(snapshot, successor)) {
            if (signalScanner) successor.signalIfReady()
            return true
        }
    }
}

fun publishReservedSharedTaskPayload(
    id: Long,
    description: String = "",
    url: String = "",
    icsContent: String = "",
    icsFileName: String = "shared.ics",
): Boolean {
    val event = SharedTaskPayload(id, description, url, icsContent, icsFileName).validatedEvent()
    if (event == null) {
        releaseSharedTaskPayloadReservation(id)
        return false
    }
    return publishReserved(id, event, null)
}

fun publishReservedSharedTaskPayloadRejectionCode(id: Long, reason: String): Boolean {
    val failure = ExternalInputFailure.fromWireValue(reason)
    if (failure == null) {
        releaseSharedTaskPayloadReservation(id)
        return false
    }
    return publishReserved(id, rejectedEvent(id, failure), null)
}

fun publishSharedTaskIntakeResult(
    id: Long,
    readinessGeneration: Long,
    accountId: String,
    boundaryEpoch: Long,
    description: String = "",
    url: String = "",
    icsContent: String = "",
    icsFileName: String = "shared.ics",
): SharedTaskIntakePublishOutcome {
    val event = SharedTaskPayload(id, description, url, icsContent, icsFileName).validatedEvent()
        ?: return SharedTaskIntakePublishOutcome.PERMANENTLY_INVALID
    return publishReservedOutcome(id, event, IntakeBoundary(readinessGeneration, accountId, boundaryEpoch))
}

fun publishSharedTaskIntake(
    id: Long,
    readinessGeneration: Long,
    accountId: String,
    boundaryEpoch: Long,
    description: String = "",
    url: String = "",
    icsContent: String = "",
    icsFileName: String = "shared.ics",
): Boolean = publishSharedTaskIntakeResult(
    id = id,
    readinessGeneration = readinessGeneration,
    accountId = accountId,
    boundaryEpoch = boundaryEpoch,
    description = description,
    url = url,
    icsContent = icsContent,
    icsFileName = icsFileName,
) == SharedTaskIntakePublishOutcome.PUBLISHED

fun publishSharedTaskIntakeRejectionCodeResult(
    id: Long,
    readinessGeneration: Long,
    accountId: String,
    boundaryEpoch: Long,
    reason: String,
): SharedTaskIntakePublishOutcome {
    val failure = ExternalInputFailure.fromWireValue(reason)
        ?: return SharedTaskIntakePublishOutcome.PERMANENTLY_INVALID
    return publishReservedOutcome(
        id,
        rejectedEvent(id, failure),
        IntakeBoundary(readinessGeneration, accountId, boundaryEpoch),
    )
}

fun publishSharedTaskIntakeRejectionCode(
    id: Long,
    readinessGeneration: Long,
    accountId: String,
    boundaryEpoch: Long,
    reason: String,
): Boolean = publishSharedTaskIntakeRejectionCodeResult(
    id = id,
    readinessGeneration = readinessGeneration,
    accountId = accountId,
    boundaryEpoch = boundaryEpoch,
    reason = reason,
) == SharedTaskIntakePublishOutcome.PUBLISHED

/**
 * Atomically captures one coherent ready intake snapshot (accountId, boundaryEpoch,
 * readinessGeneration) only when scanning is currently permitted, or null otherwise.
 */
fun captureReadySharedTaskIntakeSnapshot(): SharedTaskIntakeStatus? {
    val snapshot = queue.value
    return if (snapshot.canScan()) snapshot.status() else null
}

/**
 * Atomically verifies that [accountId]/[boundaryEpoch] (and optional [readinessGeneration]) is
 * still the active scannable boundary and publishes a disk-claimed share payload in one CAS.
 */
fun publishClaimedSharedTaskIntakeResult(
    id: Long,
    accountId: String,
    boundaryEpoch: Long,
    readinessGeneration: Long? = null,
    description: String = "",
    url: String = "",
    icsContent: String = "",
    icsFileName: String = "shared.ics",
): SharedTaskIntakePublishOutcome {
    val event = SharedTaskPayload(id, description, url, icsContent, icsFileName).validatedEvent()
        ?: return SharedTaskIntakePublishOutcome.PERMANENTLY_INVALID
    return publishClaimedOutcome(event, accountId, boundaryEpoch, readinessGeneration)
}

fun publishClaimedSharedTaskIntakeRejectionCodeResult(
    id: Long,
    accountId: String,
    boundaryEpoch: Long,
    readinessGeneration: Long? = null,
    reason: String,
): SharedTaskIntakePublishOutcome {
    val failure = ExternalInputFailure.fromWireValue(reason)
        ?: return SharedTaskIntakePublishOutcome.PERMANENTLY_INVALID
    return publishClaimedOutcome(rejectedEvent(id, failure), accountId, boundaryEpoch, readinessGeneration)
}

private fun publishClaimedOutcome(
    event: SharedTaskPayloadEvent,
    accountId: String,
    boundaryEpoch: Long,
    readinessGeneration: Long?,
): SharedTaskIntakePublishOutcome {
    if (accountId.isBlank() || boundaryEpoch <= 0L) {
        return SharedTaskIntakePublishOutcome.RETIRED_BOUNDARY
    }
    while (true) {
        val snapshot = queue.value
        if (snapshot.accountId != accountId || snapshot.epoch != boundaryEpoch) {
            return SharedTaskIntakePublishOutcome.RETIRED_BOUNDARY
        }
        if (!snapshot.canScan() || (readinessGeneration != null && snapshot.generation != readinessGeneration)) {
            return SharedTaskIntakePublishOutcome.RETRY_LATER
        }
        val boundary = IntakeBoundary(snapshot.generation, accountId, boundaryEpoch)
        val successor = snapshot.next(
            slots = listOf(PayloadSlot.Published(event, boundary)),
        )
        if (queue.compareAndSet(snapshot, successor)) {
            return SharedTaskIntakePublishOutcome.PUBLISHED
        }
    }
}

fun updateSharedTaskIntakeReadiness(
    accountId: String,
    boundaryEpoch: Long,
    isMounted: Boolean,
    isUiBusy: Boolean,
    hostId: Long = 0L,
) {
    val owner = accountId.takeIf { it.isNotBlank() }
    val epoch = boundaryEpoch.takeIf { it > 0L } ?: 0L
    val nextHostId = if (isMounted) hostId else null
    while (true) {
        val snapshot = queue.value
        val boundaryChanged = snapshot.accountId != owner || snapshot.epoch != epoch
        val baseHosts = if (boundaryChanged) {
            snapshot.resumedHosts.filter { it.accountId == owner && it.epoch == epoch }
        } else {
            snapshot.resumedHosts
        }
        val nextResumedHosts = when {
            isMounted && hostId != 0L && owner != null && epoch > 0L ->
                baseHosts.filterNot { it.hostId == hostId } + ResumedHost(hostId, owner, epoch, isUiBusy)
            !isMounted && hostId != 0L ->
                baseHosts.filterNot { it.hostId == hostId }
            !isMounted -> emptyList()
            else -> baseHosts
        }
        if (!isMounted && hostId != 0L && snapshot.mountedHostId != null && snapshot.mountedHostId != hostId) {
            if (nextResumedHosts == snapshot.resumedHosts) return
            val successor = snapshot.next(resumedHosts = nextResumedHosts)
            if (queue.compareAndSet(snapshot, successor)) return
            continue
        }
        val fallbackHost = if (!isMounted) nextResumedHosts.lastOrNull() else null
        val effectiveMounted = if (fallbackHost != null) true else isMounted
        val effectiveUiBusy = fallbackHost?.isUiBusy ?: isUiBusy
        val effectiveHostId = fallbackHost?.hostId ?: nextHostId
        if (snapshot.accountId == owner && snapshot.epoch == epoch &&
            snapshot.isMounted == effectiveMounted && snapshot.isUiBusy == effectiveUiBusy &&
            snapshot.mountedHostId == effectiveHostId && snapshot.resumedHosts == nextResumedHosts
        ) {
            return
        }
        val successor = snapshot.next(
            generation = snapshot.generation + 1L,
            accountId = owner,
            epoch = epoch,
            isMounted = effectiveMounted,
            isUiBusy = effectiveUiBusy,
            activeReview = if (boundaryChanged) null else snapshot.activeReview,
            slots = if (boundaryChanged) {
                snapshot.slots.filter { slot ->
                    val b = slot.boundary
                    b == null || (b.accountId == owner && b.epoch == epoch)
                }
            } else {
                snapshot.slots
            },
            mountedHostId = effectiveHostId,
            resumedHosts = nextResumedHosts,
        )
        if (queue.compareAndSet(snapshot, successor)) {
            if (!snapshot.canScan()) successor.signalIfReady()
            return
        }
    }
}

fun updateSharedTaskIntakeAppActive(isActive: Boolean) {
    while (true) {
        val snapshot = queue.value
        if (snapshot.isAppActive == isActive) return
        val successor = snapshot.next(
            generation = snapshot.generation + 1L,
            isAppActive = isActive,
        )
        if (queue.compareAndSet(snapshot, successor)) {
            if (!snapshot.canScan()) successor.signalIfReady()
            return
        }
    }
}

/**
 * Detaches a UI host (e.g. during configuration change) without retiring account-bound
 * published shares or an active review belonging to the same account boundary.
 */
fun detachSharedTaskIntakeHost(hostId: Long, accountId: String, boundaryEpoch: Long) {
    while (true) {
        val snapshot = queue.value
        if (snapshot.accountId != accountId || snapshot.epoch != boundaryEpoch) return
        val remainingHosts = if (hostId != 0L) {
            snapshot.resumedHosts.filterNot { it.hostId == hostId }
        } else {
            emptyList()
        }
        if (hostId != 0L && snapshot.mountedHostId != hostId) {
            if (remainingHosts == snapshot.resumedHosts) return
            if (queue.compareAndSet(snapshot, snapshot.next(resumedHosts = remainingHosts))) return
            continue
        }
        val fallback = remainingHosts.lastOrNull { it.accountId == accountId && it.epoch == boundaryEpoch }
        val successor = if (fallback != null) {
            snapshot.next(
                generation = snapshot.generation + 1L,
                isMounted = true,
                isUiBusy = fallback.isUiBusy,
                mountedHostId = fallback.hostId,
                resumedHosts = remainingHosts,
            )
        } else {
            snapshot.next(
                generation = snapshot.generation + 1L,
                isMounted = false,
                isUiBusy = true,
                mountedHostId = null,
                resumedHosts = remainingHosts,
            )
        }
        if (queue.compareAndSet(snapshot, successor)) {
            if (!snapshot.canScan()) successor.signalIfReady()
            return
        }
    }
}

/**
 * Retires account-bound shares and active reviews whose owner/epoch does not match the
 * active boundary (or all account-bound shares when signed out / blocked / transitioning).
 */
fun retireSharedTaskIntakeUnlessBoundary(accountId: String?, boundaryEpoch: Long) {
    val owner = accountId?.takeIf { it.isNotBlank() }
    val epoch = boundaryEpoch.takeIf { it > 0L && owner != null } ?: 0L
    while (true) {
        val snapshot = queue.value
        val filteredSlots = snapshot.slots.filter { slot ->
            val b = slot.boundary
            b == null || (owner != null && b.accountId == owner && b.epoch == epoch)
        }
        val filteredHosts = if (owner != null && epoch > 0L) {
            snapshot.resumedHosts.filter { it.accountId == owner && it.epoch == epoch }
        } else {
            emptyList()
        }
        val boundaryMatches = snapshot.accountId == owner && snapshot.epoch == epoch
        val activeReviewMatches = snapshot.activeReview?.let {
            owner != null && it.accountId == owner && it.epoch == epoch
        } ?: true
        if (boundaryMatches && activeReviewMatches &&
            filteredSlots.size == snapshot.slots.size &&
            filteredHosts.size == snapshot.resumedHosts.size
        ) {
            return
        }
        val clearMount = owner == null || !boundaryMatches
        val successor = snapshot.next(
            generation = if (clearMount) snapshot.generation + 1L else snapshot.generation,
            accountId = if (clearMount) null else snapshot.accountId,
            epoch = if (clearMount) 0L else snapshot.epoch,
            isMounted = if (clearMount) false else snapshot.isMounted,
            isUiBusy = if (clearMount) true else snapshot.isUiBusy,
            activeReview = if (activeReviewMatches) snapshot.activeReview else null,
            slots = filteredSlots,
            mountedHostId = if (clearMount) null else snapshot.mountedHostId,
            resumedHosts = if (clearMount) emptyList() else filteredHosts,
        )
        if (queue.compareAndSet(snapshot, successor)) return
    }
}

fun deactivateSharedTaskIntake(accountId: String, boundaryEpoch: Long) {
    while (true) {
        val snapshot = queue.value
        if (snapshot.accountId != accountId || snapshot.epoch != boundaryEpoch) return
        val successor = snapshot.next(
            generation = snapshot.generation + 1L,
            accountId = null,
            epoch = 0L,
            isMounted = false,
            isUiBusy = true,
            activeReview = null,
            slots = snapshot.slots.filter { it.boundary == null },
            mountedHostId = null,
            resumedHosts = emptyList(),
        )
        if (queue.compareAndSet(snapshot, successor)) return
    }
}

fun canScanSharedTaskIntake(): Boolean = queue.value.canScan()

fun claimSharedTaskPayloadForReview(
    id: Long,
    accountId: String,
    boundaryEpoch: Long,
    hostId: Long = 0L,
) = claimForReview(id, accountId, boundaryEpoch, hostId) { it.hasTaskContent && !it.hasIcsContent }

fun claimSharedIcsPayloadForReview(
    id: Long,
    accountId: String,
    boundaryEpoch: Long,
    hostId: Long = 0L,
) = claimForReview(id, accountId, boundaryEpoch, hostId) { it.hasIcsContent }

fun claimSharedTaskRejectionForReview(
    id: Long,
    accountId: String,
    boundaryEpoch: Long,
    hostId: Long = 0L,
): SharedTaskPayloadRejection? {
    while (true) {
        val snapshot = queue.value
        if (!snapshot.isReady() || snapshot.accountId != accountId || snapshot.epoch != boundaryEpoch ||
            snapshot.activeReview != null ||
            (hostId != 0L && snapshot.mountedHostId != hostId)
        ) {
            return null
        }
        val slot = snapshot.slots.firstOrNull() as? PayloadSlot.Published ?: return null
        val slotBoundary = slot.boundary
        if (slotBoundary != null && (slotBoundary.accountId != accountId || slotBoundary.epoch != boundaryEpoch)) {
            return null
        }
        val event = slot.event as? SharedTaskPayloadEvent.Rejected ?: return null
        if (event.id != id) return null
        val successor = snapshot.next(
            activeReview = ActiveReview(id, accountId, boundaryEpoch),
            slots = snapshot.slots.drop(1),
        )
        if (queue.compareAndSet(snapshot, successor)) return event.rejection
    }
}

fun completeSharedTaskReview(id: Long): Boolean {
    while (true) {
        val snapshot = queue.value
        if (snapshot.activeReview?.id != id) return false
        val successor = snapshot.next(activeReview = null)
        if (queue.compareAndSet(snapshot, successor)) {
            successor.signalIfReady()
            return true
        }
    }
}

/** Legacy unbound claim retained for callers that do not use native intake tickets. */
fun claimSharedIcsPayload(id: Long): SharedTaskPayload? {
    while (true) {
        val snapshot = queue.value
        val slot = snapshot.slots.firstOrNull() as? PayloadSlot.Published ?: return null
        val event = slot.event as? SharedTaskPayloadEvent.Accepted ?: return null
        if (event.id != id || !event.payload.hasIcsContent) return null
        if (queue.compareAndSet(snapshot, snapshot.next(slots = snapshot.slots.drop(1)))) {
            return event.payload
        }
    }
}

fun clearSharedTaskPayload(id: Long) {
    while (true) {
        val snapshot = queue.value
        val head = snapshot.slots.firstOrNull() as? PayloadSlot.Published ?: return
        if (head.id != id) return
        val successor = snapshot.next(slots = snapshot.slots.drop(1))
        if (queue.compareAndSet(snapshot, successor)) {
            successor.signalIfReady()
            return
        }
    }
}

private fun claimForReview(
    id: Long,
    accountId: String,
    boundaryEpoch: Long,
    hostId: Long = 0L,
    accepts: (SharedTaskPayload) -> Boolean,
): SharedTaskPayload? {
    while (true) {
        val snapshot = queue.value
        if (!snapshot.isReady() || snapshot.accountId != accountId || snapshot.epoch != boundaryEpoch ||
            snapshot.activeReview != null ||
            (hostId != 0L && snapshot.mountedHostId != hostId)
        ) {
            return null
        }
        val slot = snapshot.slots.firstOrNull() as? PayloadSlot.Published ?: return null
        val slotBoundary = slot.boundary
        if (slotBoundary != null && (slotBoundary.accountId != accountId || slotBoundary.epoch != boundaryEpoch)) {
            return null
        }
        val event = slot.event as? SharedTaskPayloadEvent.Accepted ?: return null
        if (event.id != id || !accepts(event.payload)) return null
        val successor = snapshot.next(
            activeReview = ActiveReview(id, accountId, boundaryEpoch),
            slots = snapshot.slots.drop(1),
        )
        if (queue.compareAndSet(snapshot, successor)) return event.payload
    }
}

private fun SharedTaskPayload.validatedEvent(): SharedTaskPayloadEvent? {
    if (!hasTaskContent && !hasIcsContent) return null
    val failure = ExternalInputPolicy.validateSharePayload(description, url, icsContent, icsFileName)
    return failure?.let { rejectedEvent(id, it) } ?: SharedTaskPayloadEvent.Accepted(this)
}

private fun rejectedEvent(id: Long, reason: ExternalInputFailure) =
    SharedTaskPayloadEvent.Rejected(SharedTaskPayloadRejection(id, reason))

private fun appendPublished(event: SharedTaskPayloadEvent, boundary: IntakeBoundary? = null) {
    while (true) {
        val snapshot = queue.value
        if (snapshot.slots.size >= MAX_SHARED_TASK_PAYLOAD_SLOTS || snapshot.slots.any { it.id == event.id }) return
        if (boundary != null && snapshot.accountId != null &&
            (snapshot.accountId != boundary.accountId || snapshot.epoch != boundary.epoch)
        ) {
            return
        }
        if (queue.compareAndSet(
                snapshot,
                snapshot.next(slots = snapshot.slots + PayloadSlot.Published(event, boundary)),
            )
        ) {
            return
        }
    }
}

private fun publishReserved(id: Long, event: SharedTaskPayloadEvent, boundary: IntakeBoundary?): Boolean =
    publishReservedOutcome(id, event, boundary) == SharedTaskIntakePublishOutcome.PUBLISHED

private fun publishReservedOutcome(
    id: Long,
    event: SharedTaskPayloadEvent,
    boundary: IntakeBoundary?,
): SharedTaskIntakePublishOutcome {
    while (true) {
        val snapshot = queue.value
        val index = snapshot.slots.indexOfFirst { it is PayloadSlot.Reserved && it.id == id }
        if (index < 0) {
            return if (boundary != null) {
                SharedTaskIntakePublishOutcome.RETIRED_BOUNDARY
            } else {
                SharedTaskIntakePublishOutcome.RETRY_LATER
            }
        }
        val reserved = snapshot.slots[index] as PayloadSlot.Reserved
        if (reserved.boundary != boundary) return SharedTaskIntakePublishOutcome.RETIRED_BOUNDARY
        if (boundary != null) {
            if (snapshot.accountId != boundary.accountId || snapshot.epoch != boundary.epoch) {
                return SharedTaskIntakePublishOutcome.RETIRED_BOUNDARY
            }
            if (!snapshot.isReady() || snapshot.generation != boundary.generation) {
                return SharedTaskIntakePublishOutcome.RETRY_LATER
            }
        }
        val successor = snapshot.next(
            slots = snapshot.slots.mapIndexed { i, slot ->
                if (i == index) PayloadSlot.Published(event, boundary) else slot
            },
        )
        if (queue.compareAndSet(snapshot, successor)) return SharedTaskIntakePublishOutcome.PUBLISHED
    }
}

private fun QueueSnapshot.signalIfReady() {
    if (!canScan()) return
    while (true) {
        val revision = platformScanRequestRevision.value
        if (platformScanRequestRevision.compareAndSet(revision, revision + 1L)) break
    }
    requestPlatformSharedTaskIntakeScan()
}
