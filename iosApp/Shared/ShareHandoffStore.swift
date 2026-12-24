import CoreFoundation
import Darwin
import Foundation
import Security

enum ShareHandoffPolicy {
    static let appGroupIdentifier = "group.com.udnahc.opentasks"
    static let maxDecodedPayloadBytes = 32 * 1024
    static let maxEnvelopeBytes = 64 * 1024
    static let maxEntries = 64
    static let maxAggregateBytes: Int64 = 4 * 1024 * 1024
    static let maxFilenameBytes = 255
    static let timeToLiveMillis: Int64 = 24 * 60 * 60 * 1000
    static let futureSkewMillis: Int64 = 60 * 1000
    static let defaultFilename = "shared.ics"

    static func accepts(_ payload: ShareHandoffPayload) -> Bool {
        guard payload.hasContent,
              utf8CountUpTo(payload.icsFileName, limit: maxFilenameBytes) <= maxFilenameBytes else {
            return false
        }

        var remaining = maxDecodedPayloadBytes
        for value in [payload.description, payload.url, payload.icsContent, payload.icsFileName] {
            let byteCount = utf8CountUpTo(value, limit: remaining)
            guard byteCount <= remaining else { return false }
            remaining -= byteCount
        }
        return true
    }

    static func utf8CountUpTo(_ value: String, limit: Int) -> Int {
        value.utf8.prefix(limit + 1).count
    }

    static func acceptsNonce(_ nonce: String) -> Bool {
        let bytes = Array(nonce.utf8)
        guard bytes.count == 64 else { return false }
        return bytes.allSatisfy { byte in
            (byte >= 48 && byte <= 57) || (byte >= 97 && byte <= 102)
        }
    }
}

enum ShareHandoffRejectionCode: String, CaseIterable {
    case tooLarge = "too_large"
    case tooManyItems = "too_many_items"
    case invalidUTF8 = "invalid_utf8"
    case unreadable = "unreadable"
}

struct ShareHandoffPayload {
    var description: String = ""
    var url: String = ""
    var icsContent: String = ""
    var icsFileName: String = ShareHandoffPolicy.defaultFilename

    var hasContent: Bool {
        !description.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ||
            !url.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ||
            !icsContent.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }
}

enum ShareHandoffClaimDisposition {
    case accepted
    case retryLater
    case dropInvalid
}

enum ShareHandoffClaimResult {
    case accepted
    case requeued
    case dropped
    case missing
}

enum ShareHandoffEnvelope {
    case accepted(ShareHandoffPayload)
    case rejected(ShareHandoffRejectionCode)
}

enum ShareHandoffStore {
    #if SHARE_HANDOFF_TEST
    nonisolated(unsafe) static var testContainerOverride: URL?
    nonisolated(unsafe) static var failNextOwnersSyncCount = 0
    nonisolated(unsafe) static var onAfterTempOwnerSync: ((String) -> Void)?
    nonisolated(unsafe) static var onBeforeLockJournalWrite: ((Int32, Data) -> Bool)?
    #endif

    static func publish(_ envelope: ShareHandoffEnvelope) throws -> String {
        let nonce = try generateNonce()

        return try withExclusiveLock { layout in
            let fileName = fileName(for: nonce)
            let temporaryURL = layout.temporary.appendingPathComponent(fileName, isDirectory: false)
            let pendingURL = layout.pending.appendingPathComponent(fileName, isDirectory: false)
            var ownsTemporary = false
            var ownsPending = false

            do {
                let createdAtMillis = try currentTimeMillis()
                let storedEnvelope = StoredEnvelope(
                    createdAtMillis: createdAtMillis,
                    envelope: envelope,
                    ownerAccountId: nil,
                    ownerBoundaryEpoch: nil
                )
                let data = try encode(storedEnvelope)
                guard data.count <= ShareHandoffPolicy.maxEnvelopeBytes else {
                    throw StoreFailure.limitExceeded
                }

                let pendingEntries = try recoverAndPrune(
                    layout: layout,
                    nowMillis: createdAtMillis
                )
                guard pendingEntries.count < ShareHandoffPolicy.maxEntries else {
                    throw StoreFailure.quotaExceeded
                }

                var aggregateBytes: Int64 = 0
                for entry in pendingEntries.values {
                    let (nextTotal, overflow) = aggregateBytes.addingReportingOverflow(entry.size)
                    guard !overflow else { throw StoreFailure.quotaExceeded }
                    aggregateBytes = nextTotal
                }
                let newSize = Int64(data.count)
                guard aggregateBytes <= ShareHandoffPolicy.maxAggregateBytes - newSize else {
                    throw StoreFailure.quotaExceeded
                }
                guard pendingEntries[nonce] == nil else { throw StoreFailure.invalidState }

                try writeOwnerOnly(data, to: temporaryURL) {
                    ownsTemporary = true
                }
                try syncDirectory(layout.temporary)
                guard try linkNoReplace(from: temporaryURL, to: pendingURL) else {
                    throw StoreFailure.invalidState
                }
                ownsPending = true
                try syncDirectory(layout.pending)
                try removeEntries([temporaryURL], from: layout.temporary)
                ownsTemporary = false
                return nonce
            } catch let originalError {
                var compensationFailed = false
                if ownsPending {
                    do {
                        try removeOwnedEntry(pendingURL, from: layout.pending)
                        ownsPending = false
                    } catch {
                        compensationFailed = true
                    }
                }
                if ownsTemporary {
                    do {
                        try removeOwnedEntry(temporaryURL, from: layout.temporary)
                        ownsTemporary = false
                    } catch {
                        compensationFailed = true
                    }
                }
                if compensationFailed {
                    throw StoreFailure.inputOutput
                }
                throw originalError
            }
        }
    }

    static func claim(nonce: String) throws -> ShareHandoffEnvelope? {
        var claimed: ShareHandoffEnvelope?
        let result = try claim(nonce: nonce) { envelope in
            claimed = envelope
            return .accepted
        }
        return result == .accepted ? claimed : nil
    }

    static func retire(nonce: String) throws {
        guard ShareHandoffPolicy.acceptsNonce(nonce) else { return }
        try withExclusiveLock { layout in
            _ = try recoverStructureOnly(layout: layout)
            try retire(nonce: nonce, layout: layout)
        }
    }

    /// Atomically selects the oldest pending share strictly from directory metadata (without
    /// reading any payload before owner acquisition), moves `pending` to `claimed` before writing
    /// the initial owner sidecar (so any pre-linkage failure or crash fails closed across restarts),
    /// durably transitions ownership to `.publishing` BEFORE invoking `publish` (so post-publish
    /// crashes or cleanup failures can never replay), and transitions back to `.retry` + restores
    /// `pending` only on explicit `.retryLater`.
    static func claimNext(
        ownerAccountId: String,
        ownerBoundaryEpoch: Int64,
        isStillReady: () -> Bool,
        publish: (String, ShareHandoffEnvelope) -> ShareHandoffClaimDisposition
    ) throws -> ShareHandoffClaimResult {
        guard !ownerAccountId.isEmpty, ownerBoundaryEpoch > 0 else {
            throw StoreFailure.invalidState
        }

        return try withExclusiveLock { layout in
            let nowMillis = try currentTimeMillis()
            let pendingEntries = try recoverStructureOnly(layout: layout)
            guard let pendingEntry = pendingEntries.values.min(by: { first, second in
                if first.modifiedSeconds != second.modifiedSeconds {
                    return first.modifiedSeconds < second.modifiedSeconds
                }
                if first.modifiedNanos != second.modifiedNanos {
                    return first.modifiedNanos < second.modifiedNanos
                }
                return first.nonce < second.nonce
            }) else {
                return .missing
            }

            return try claimEntryLocked(
                pendingEntry: pendingEntry,
                layout: layout,
                nowMillis: nowMillis,
                ownerAccountId: ownerAccountId,
                ownerBoundaryEpoch: ownerBoundaryEpoch,
                isStillReady: isStillReady
            ) { envelope in
                publish(pendingEntry.nonce, envelope)
            }
        }
    }

    /// Atomically binds the pending envelope to `(ownerAccountId, ownerBoundaryEpoch)` in a
    /// dedicated sidecar file before reading the payload or invoking `publish`.
    static func claim(
        nonce: String,
        ownerAccountId: String? = nil,
        ownerBoundaryEpoch: Int64? = nil,
        publish: (ShareHandoffEnvelope) -> ShareHandoffClaimDisposition
    ) throws -> ShareHandoffClaimResult {
        guard ShareHandoffPolicy.acceptsNonce(nonce) else { return .missing }
        if (ownerAccountId == nil) != (ownerBoundaryEpoch == nil) {
            throw StoreFailure.invalidState
        }
        if let accountId = ownerAccountId, let boundaryEpoch = ownerBoundaryEpoch {
            guard !accountId.isEmpty, boundaryEpoch > 0 else {
                throw StoreFailure.invalidState
            }
        }

        return try withExclusiveLock { layout in
            let nowMillis = try currentTimeMillis()
            let pendingEntries = try recoverStructureOnly(layout: layout)
            guard let pendingEntry = pendingEntries[nonce] else { return .missing }
            return try claimEntryLocked(
                pendingEntry: pendingEntry,
                layout: layout,
                nowMillis: nowMillis,
                ownerAccountId: ownerAccountId,
                ownerBoundaryEpoch: ownerBoundaryEpoch,
                isStillReady: { true },
                publish: publish
            )
        }
    }

    private static func claimEntryLocked(
        pendingEntry: QueueEntry,
        layout: Layout,
        nowMillis: Int64,
        ownerAccountId: String?,
        ownerBoundaryEpoch: Int64?,
        isStillReady: () -> Bool,
        publish: (ShareHandoffEnvelope) -> ShareHandoffClaimDisposition
    ) throws -> ShareHandoffClaimResult {
        let nonce = pendingEntry.nonce
        let file = fileName(for: nonce)
        let ownerURL = layout.owners.appendingPathComponent(file, isDirectory: false)
        let claimedURL = layout.claimed.appendingPathComponent(file, isDirectory: false)

        // 1) Inspect or durably acquire ownership BEFORE reading any pending payload bytes.
        //    For an unowned share, move pending -> claimed and unlink pending BEFORE writing
        //    the initial owner sidecar so a write failure followed by process termination leaves
        //    only an unowned claimed file that startup recovery retires fail-closed.
        let activeOwner: StoredOwner?
        if try pathExists(ownerURL) {
            let existingOwner: StoredOwner
            do {
                let ownerData = try readBoundedRegularFile(at: ownerURL, maxBytes: maxOwnerSidecarBytes)
                existingOwner = try decodeOwner(ownerData)
            } catch StoreFailure.invalidEnvelope {
                try retire(nonce: nonce, layout: layout)
                return .dropped
            } catch StoreFailure.limitExceeded {
                try retire(nonce: nonce, layout: layout)
                return .dropped
            }
            if existingOwner.state == .publishing ||
               existingOwner.state == .consumed ||
               existingOwner.accountId != ownerAccountId ||
               existingOwner.boundaryEpoch != ownerBoundaryEpoch {
                try retire(nonce: nonce, layout: layout)
                return .dropped
            }
            guard isStillReady() else {
                return .requeued
            }
            guard try linkNoReplace(from: pendingEntry.url, to: claimedURL) else {
                try retire(nonce: nonce, layout: layout)
                return .dropped
            }
            try syncDirectory(layout.claimed)
            try removeEntries([pendingEntry.url], from: layout.pending)
            activeOwner = existingOwner
        } else if let claimAccountId = ownerAccountId, let claimEpoch = ownerBoundaryEpoch {
            guard isStillReady() else {
                return .requeued
            }
            let newOwner = StoredOwner(
                accountId: claimAccountId,
                boundaryEpoch: claimEpoch,
                state: .reading
            )
            // Link `pending -> claimed` first so any interruption once `claimed` exists retires
            // fail-closed. If `claimed/` is unwritable, durably bind ownership via sidecar (keeping
            // any synced temp sidecar on `owners/` failure), retire `pending`, or record the binding
            // in the append-only lock journal.
            do {
                guard try linkNoReplace(from: pendingEntry.url, to: claimedURL) else {
                    try retire(nonce: nonce, layout: layout)
                    return .dropped
                }
                try syncDirectory(layout.claimed)
            } catch {
                var syncedReadingOwner = false
                if (try? writeOwnerSidecar(
                    newOwner,
                    nonce: nonce,
                    ownerURL: ownerURL,
                    layout: layout,
                    replaceExisting: false,
                    keepSyncedTempOnFailure: true,
                    onTempSynced: { syncedReadingOwner = true }
                )) == nil {
                    // Recovery can promote the synced owner only while the payload survives.
                    if syncedReadingOwner || (try? removeOwnedEntry(pendingEntry.url, from: layout.pending)) == nil {
                        try? persistLockJournalEntry(nonce: nonce, owner: newOwner, layout: layout)
                    }
                }
                throw error
            }
            try removeEntries([pendingEntry.url], from: layout.pending)
            try writeOwnerSidecar(
                newOwner,
                nonce: nonce,
                ownerURL: ownerURL,
                layout: layout,
                replaceExisting: false,
                keepSyncedTempOnFailure: true
            )
            activeOwner = newOwner
        } else {
            guard try linkNoReplace(from: pendingEntry.url, to: claimedURL) else {
                try retire(nonce: nonce, layout: layout)
                return .dropped
            }
            try syncDirectory(layout.claimed)
            try removeEntries([pendingEntry.url], from: layout.pending)
            activeOwner = nil
        }

        // 2) Read and validate the untouched envelope from claimed (never enlarged by owner metadata).
        let storedEnvelope: StoredEnvelope
        do {
            let data = try readBoundedRegularFile(
                at: claimedURL,
                maxBytes: ShareHandoffPolicy.maxEnvelopeBytes
            )
            storedEnvelope = try decode(data)
        } catch StoreFailure.invalidEnvelope {
            try retire(nonce: nonce, layout: layout)
            return .dropped
        } catch StoreFailure.limitExceeded {
            try retire(nonce: nonce, layout: layout)
            return .dropped
        }

        guard isFresh(storedEnvelope.createdAtMillis, nowMillis: nowMillis) else {
            try retire(nonce: nonce, layout: layout)
            return .dropped
        }

        // Honor any legacy inline owner fields if present in a previously written envelope.
        if let inlineOwner = storedEnvelope.ownerAccountId,
           let inlineEpoch = storedEnvelope.ownerBoundaryEpoch {
            guard inlineOwner == ownerAccountId && inlineEpoch == ownerBoundaryEpoch else {
                try retire(nonce: nonce, layout: layout)
                return .dropped
            }
        }

        if activeOwner != nil && !isStillReady() {
            guard try linkNoReplace(from: claimedURL, to: pendingEntry.url) else {
                throw StoreFailure.invalidState
            }
            try syncDirectory(layout.pending)
            try removeEntries([claimedURL], from: layout.claimed)
            return .requeued
        }

        // 3) Durably mark `.publishing` BEFORE invoking `publish` (with `pending` already unlinked
        //    and any prior lock-journal entry cleared). If this write fails before `publish` is
        //    invoked, restore the prior owner state, re-link `claimed -> pending`, or record the
        //    uninvoked rollback in the lock-file journal. Once `.publishing` is durable and
        //    `publish` runs, `pending` and the lock journal are both absent for `.accepted`/
        //    `.dropInvalid` so any crash or cleanup failure retires the entry without replay.
        if let owner = activeOwner {
            try removeLockJournalEntry(nonce: nonce, layout: layout)
            let publishingOwner = StoredOwner(
                accountId: owner.accountId,
                boundaryEpoch: owner.boundaryEpoch,
                state: .publishing
            )
            do {
                try writeOwnerSidecar(
                    publishingOwner,
                    nonce: nonce,
                    ownerURL: ownerURL,
                    layout: layout,
                    replaceExisting: true,
                    keepSyncedTempOnFailure: false
                )
            } catch {
                let rollbackOwner = StoredOwner(
                    accountId: owner.accountId,
                    boundaryEpoch: owner.boundaryEpoch,
                    state: .retry
                )
                if (try? writeOwnerSidecar(
                    rollbackOwner,
                    nonce: nonce,
                    ownerURL: ownerURL,
                    layout: layout,
                    replaceExisting: true,
                    keepSyncedTempOnFailure: true
                )) == nil {
                    let linkedPending = ((try? linkNoReplace(from: claimedURL, to: pendingEntry.url)) == true) &&
                        ((try? syncDirectory(layout.pending)) != nil)
                    if !linkedPending {
                        try? persistLockJournalEntry(nonce: nonce, owner: rollbackOwner, layout: layout)
                    }
                }
                throw error
            }
        }

        switch publish(storedEnvelope.envelope) {
        case .accepted:
            try removeOwnedEntry(claimedURL, from: layout.claimed)
            try removeOwnedEntry(ownerURL, from: layout.owners)
            return .accepted
        case .dropInvalid:
            try removeOwnedEntry(claimedURL, from: layout.claimed)
            try removeOwnedEntry(ownerURL, from: layout.owners)
            return .dropped
        case .retryLater:
            if let owner = activeOwner {
                let retryOwner = StoredOwner(
                    accountId: owner.accountId,
                    boundaryEpoch: owner.boundaryEpoch,
                    state: .retry
                )
                do {
                    try writeOwnerSidecar(
                        retryOwner,
                        nonce: nonce,
                        ownerURL: ownerURL,
                        layout: layout,
                        replaceExisting: true,
                        keepSyncedTempOnFailure: true
                    )
                } catch {
                    // Publication was explicitly declined. Retain any synced `temp/` retry sidecar,
                    // re-link `claimed -> pending` while keeping `claimed` so recovery heals `owners`
                    // back to `.retry`, or record `.retry` in the append-only lock journal if
                    // `pending/` is also unwritable.
                    let linkedPending = ((try? linkNoReplace(from: claimedURL, to: pendingEntry.url)) == true) &&
                        ((try? syncDirectory(layout.pending)) != nil)
                    if !linkedPending {
                        try? persistLockJournalEntry(nonce: nonce, owner: retryOwner, layout: layout)
                    }
                    throw error
                }
            }
            guard try linkNoReplace(from: claimedURL, to: pendingEntry.url) else {
                throw StoreFailure.invalidState
            }
            try syncDirectory(layout.pending)
            try removeEntries([claimedURL], from: layout.claimed)
            return .requeued
        }
    }

    static func discoverPendingNonce() throws -> String? {
        try withExclusiveLock { layout in
            let entries = try recoverAndPrune(
                layout: layout,
                nowMillis: try currentTimeMillis()
            )
            var candidates: [(createdAtMillis: Int64, nonce: String)] = []
            candidates.reserveCapacity(entries.count)
            for entry in entries.values {
                let data = try readBoundedRegularFile(
                    at: entry.url,
                    maxBytes: ShareHandoffPolicy.maxEnvelopeBytes
                )
                let storedEnvelope = try decode(data)
                candidates.append((storedEnvelope.createdAtMillis, entry.nonce))
            }
            return candidates.min { first, second in
                if first.createdAtMillis != second.createdAtMillis {
                    return first.createdAtMillis < second.createdAtMillis
                }
                return first.nonce < second.nonce
            }?.nonce
        }
    }

}

private extension ShareHandoffStore {
    enum StoreFailure: Error {
        case unavailable
        case invalidState
        case unsafeEntry
        case invalidEnvelope
        case limitExceeded
        case quotaExceeded
        case inputOutput
    }

    struct StoredEnvelope {
        let createdAtMillis: Int64
        let envelope: ShareHandoffEnvelope
        let ownerAccountId: String?
        let ownerBoundaryEpoch: Int64?
    }

    enum OwnerState: String {
        case reading
        case publishing
        case retry
        case consumed
    }

    struct StoredOwner {
        let accountId: String
        let boundaryEpoch: Int64
        let state: OwnerState
    }

    static let maxOwnerSidecarBytes = 4 * 1024
    static let maxLockJournalBytes = 32 * 1024

    struct QueueEntry {
        let nonce: String
        let url: URL
        let size: Int64
        let device: dev_t
        let inode: ino_t
        let modifiedSeconds: Int64
        let modifiedNanos: Int64
    }

    struct QueueSnapshot {
        let temporary: [String: QueueEntry]
        let pending: [String: QueueEntry]
        let claimed: [String: QueueEntry]
    }

    struct Layout {
        let container: URL
        let lockFile: URL
        let lockDescriptor: Int32
        let quotaRoot: URL
        let temporary: URL
        let pending: URL
        let claimed: URL
        let owners: URL

        func withLockDescriptor(_ descriptor: Int32) -> Layout {
            Layout(
                container: container,
                lockFile: lockFile,
                lockDescriptor: descriptor,
                quotaRoot: quotaRoot,
                temporary: temporary,
                pending: pending,
                claimed: claimed,
                owners: owners
            )
        }

        static func resolve() throws -> Layout {
            let container: URL
            #if SHARE_HANDOFF_TEST
            if let override = ShareHandoffStore.testContainerOverride {
                container = override
            } else {
                guard let appGroupContainer = FileManager.default.containerURL(
                    forSecurityApplicationGroupIdentifier: ShareHandoffPolicy.appGroupIdentifier
                ) else {
                    throw StoreFailure.unavailable
                }
                container = appGroupContainer
            }
            #else
            guard let appGroupContainer = FileManager.default.containerURL(
                forSecurityApplicationGroupIdentifier: ShareHandoffPolicy.appGroupIdentifier
            ) else {
                throw StoreFailure.unavailable
            }
            container = appGroupContainer
            #endif
            let quotaRoot = container.appendingPathComponent("share-handoffs", isDirectory: true)
            return Layout(
                container: container,
                lockFile: container.appendingPathComponent("share-handoffs.lock", isDirectory: false),
                lockDescriptor: -1,
                quotaRoot: quotaRoot,
                temporary: quotaRoot.appendingPathComponent("temp", isDirectory: true),
                pending: quotaRoot.appendingPathComponent("pending", isDirectory: true),
                claimed: quotaRoot.appendingPathComponent("claimed", isDirectory: true),
                owners: quotaRoot.appendingPathComponent("owners", isDirectory: true)
            )
        }
    }

    static let acceptedKeys: Set<String> = [
        "version",
        "createdAtMillis",
        "kind",
        "description",
        "url",
        "icsContent",
        "icsFileName",
    ]
    static let ownerSidecarStateKeys: Set<String> = [
        "ownerAccountId",
        "ownerBoundaryEpoch",
        "state",
    ]
    static let ownerSidecarLegacyKeys: Set<String> = [
        "ownerAccountId",
        "ownerBoundaryEpoch",
        "consumed",
    ]
    static let ownerKeys: Set<String> = [
        "ownerAccountId",
        "ownerBoundaryEpoch",
    ]
    static let rejectedKeys: Set<String> = [
        "version",
        "createdAtMillis",
        "kind",
        "rejectionCode",
    ]

    static func withExclusiveLock<T>(_ operation: (Layout) throws -> T) throws -> T {
        let layout = try Layout.resolve()
        try validateExistingDirectory(layout.container, requireOwnerOnly: false)

        let descriptor = Darwin.open(
            layout.lockFile.path,
            O_RDWR | O_CREAT | O_CLOEXEC | O_NOFOLLOW,
            mode_t(0o600)
        )
        guard descriptor >= 0 else { throw StoreFailure.unavailable }
        defer { Darwin.close(descriptor) }

        var information = stat()
        guard fstat(descriptor, &information) == 0,
              isRegular(information),
              hasOwnerOnlyPermissions(information),
              fchmod(descriptor, mode_t(0o600)) == 0 else {
            throw StoreFailure.unsafeEntry
        }

        while flock(descriptor, LOCK_EX) != 0 {
            guard errno == EINTR else { throw StoreFailure.inputOutput }
        }
        defer { flock(descriptor, LOCK_UN) }

        try ensureLayout(layout)
        return try operation(layout.withLockDescriptor(descriptor))
    }

    static func ensureLayout(_ layout: Layout) throws {
        let createdQuotaRoot = try ensureOwnerOnlyDirectory(layout.quotaRoot)
        if createdQuotaRoot {
            try syncDirectory(layout.container)
        }

        var createdStateDirectory = false
        for directory in [layout.temporary, layout.pending, layout.claimed, layout.owners] {
            createdStateDirectory = try ensureOwnerOnlyDirectory(directory) || createdStateDirectory
        }
        if createdStateDirectory {
            try syncDirectory(layout.quotaRoot)
        }

        let entries = try directoryNames(at: layout.quotaRoot, maximumCount: 4)
        guard Set(entries) == Set(["temp", "pending", "claimed", "owners"]) else {
            throw StoreFailure.unsafeEntry
        }
    }

    /// Structural recovery without reading pending payload bytes:
    /// - reconciles valid synchronized `.reading`/`.retry` owner sidecars in `temp/` before
    ///   pruning remaining interrupted temp files,
    /// - retires any `.publishing` or corrupt owner entries (preventing post-restart replay)
    ///   unless durable rollback evidence (`pending`+`claimed` same inode, lock journal `.retry`,
    ///   or synchronized `temp/` `.retry`) proves publication did not succeed,
    /// - restores `claimed -> pending` ONLY when a valid `.reading`/`.retry` owner sidecar exists,
    /// - retires any unowned `claimed` entry fail-closed (preventing cross-account reassignment
    ///   when an initial owner write fails before linkage and the process terminates),
    /// - removes orphan owner sidecars and compacts/trims the append-only lock journal safely.
    static func recoverStructureOnly(layout: Layout) throws -> [String: QueueEntry] {
        let snapshot = try scan(layout: layout)
        let journalRead = try readLockJournal(lockDescriptor: layout.lockDescriptor)
        let lockJournal = journalRead.entries

        var ownerEntries = try scanStateDirectory(layout.owners)

        // Inspect `temp/` for synchronized `.reading`/`.retry` owner sidecars before pruning.
        // Operational read errors on a live nonce's temporary file must fail closed rather than
        // deleting potential ownership/retry evidence.
        var tempOwners: [String: (entry: QueueEntry, owner: StoredOwner)] = [:]
        var tempToPruneEarly: [URL] = []
        for (nonce, tempEntry) in snapshot.temporary {
            guard snapshot.pending[nonce] != nil || snapshot.claimed[nonce] != nil else {
                tempToPruneEarly.append(tempEntry.url)
                continue
            }
            do {
                let data = try readBoundedRegularFile(at: tempEntry.url, maxBytes: maxOwnerSidecarBytes)
                let tempOwner = try decodeOwner(data)
                if tempOwner.state == .reading || tempOwner.state == .retry {
                    tempOwners[nonce] = (tempEntry, tempOwner)
                } else {
                    tempToPruneEarly.append(tempEntry.url)
                }
            } catch StoreFailure.invalidEnvelope {
                tempToPruneEarly.append(tempEntry.url)
            } catch StoreFailure.limitExceeded {
                tempToPruneEarly.append(tempEntry.url)
            }
        }
        var retireNonces = Set<String>()
        if let prefix = journalRead.tornNoncePrefix {
            let candidates = snapshot.pending.values.filter {
                $0.nonce.hasPrefix(prefix) && ownerEntries[$0.nonce] == nil &&
                    tempOwners[$0.nonce] == nil && lockJournal[$0.nonce] == nil
            }
            // A failed retry or a synced temporary binding can also explain a short append.
            let otherPossibleTarget = snapshot.claimed.keys.contains { $0.hasPrefix(prefix) } ||
                tempOwners.keys.contains { $0.hasPrefix(prefix) }
            if candidates.count > 1 || (prefix.utf8.count < 64 && otherPossibleTarget) {
                // Keep the whole set until expiry. Removing just the oldest could make the
                // next recovery mistake the last fresh candidate for a unique match.
                let nowMillis = try currentTimeMillis()
                for entry in candidates {
                    let (secondsMillis, overflow) = entry.modifiedSeconds.multipliedReportingOverflow(by: 1000)
                    let (modifiedMillis, sumOverflow) = secondsMillis.addingReportingOverflow(entry.modifiedNanos / 1_000_000)
                    if !overflow && !sumOverflow && isFresh(modifiedMillis, nowMillis: nowMillis) {
                        throw StoreFailure.unavailable
                    }
                }
            }
            retireNonces.formUnion(candidates.map(\.nonce))
        }

        if !tempToPruneEarly.isEmpty {
            try removeEntries(tempToPruneEarly, from: layout.temporary)
        }

        var recoverableOwners: [String: StoredOwner] = [:]
        for ownerEntry in ownerEntries.values {
            do {
                let data = try readBoundedRegularFile(at: ownerEntry.url, maxBytes: maxOwnerSidecarBytes)
                let owner = try decodeOwner(data)
                switch owner.state {
                case .consumed:
                    retireNonces.insert(ownerEntry.nonce)
                case .publishing:
                    // `.publishing` is written only after `pending` is unlinked and the lock
                    // journal entry is cleared. Either same-inode `pending` + `claimed`, a `.retry`
                    // entry in the append-only lock journal, or a synchronized `.retry` sidecar in
                    // `temp/` proves publication never succeeded.
                    let hasSameInodeRollback: Bool
                    if let pendingEntry = snapshot.pending[ownerEntry.nonce],
                       let claimedEntry = snapshot.claimed[ownerEntry.nonce],
                       pendingEntry.device == claimedEntry.device,
                       pendingEntry.inode == claimedEntry.inode {
                        hasSameInodeRollback = true
                    } else {
                        hasSameInodeRollback = false
                    }
                    let healedOwner = StoredOwner(
                        accountId: owner.accountId,
                        boundaryEpoch: owner.boundaryEpoch,
                        state: .retry
                    )
                    var journalRetry = snapshot.claimed[ownerEntry.nonce] != nil &&
                        lockJournal[ownerEntry.nonce]?.state == .retry &&
                        lockJournal[ownerEntry.nonce]?.accountId == owner.accountId &&
                        lockJournal[ownerEntry.nonce]?.boundaryEpoch == owner.boundaryEpoch
                    // Only the exact retry for this claim can stand without its final newline.
                    if !journalRetry, snapshot.claimed[ownerEntry.nonce] != nil,
                       let tail = journalRead.tornTail, journalRead.tornNoncePrefix == ownerEntry.nonce {
                        journalRetry = try encodeLockJournalEntry(nonce: ownerEntry.nonce, owner: healedOwner) == tail
                    }
                    let matchingTempRetry: QueueEntry?
                    if snapshot.claimed[ownerEntry.nonce] != nil,
                       let tempInfo = tempOwners[ownerEntry.nonce],
                       tempInfo.owner.state == .retry,
                       tempInfo.owner.accountId == owner.accountId,
                       tempInfo.owner.boundaryEpoch == owner.boundaryEpoch {
                        matchingTempRetry = tempInfo.entry
                    } else {
                        matchingTempRetry = nil
                    }
                    if let tempRetryEntry = matchingTempRetry {
                        guard Darwin.rename(tempRetryEntry.url.path, ownerEntry.url.path) == 0 else {
                            throw StoreFailure.inputOutput
                        }
                        try syncDirectory(layout.owners)
                        try syncDirectory(layout.temporary)
                        tempOwners.removeValue(forKey: ownerEntry.nonce)
                        recoverableOwners[ownerEntry.nonce] = healedOwner
                    } else if hasSameInodeRollback || journalRetry {
                        if let staleTemp = tempOwners.removeValue(forKey: ownerEntry.nonce) {
                            try removeEntries([staleTemp.entry.url], from: layout.temporary)
                        }
                        try writeOwnerSidecar(
                            healedOwner,
                            nonce: ownerEntry.nonce,
                            ownerURL: ownerEntry.url,
                            layout: layout,
                            replaceExisting: true,
                            keepSyncedTempOnFailure: false
                        )
                        recoverableOwners[ownerEntry.nonce] = healedOwner
                    } else {
                        retireNonces.insert(ownerEntry.nonce)
                    }
                case .reading, .retry:
                    recoverableOwners[ownerEntry.nonce] = owner
                }
            } catch StoreFailure.invalidEnvelope {
                retireNonces.insert(ownerEntry.nonce)
            } catch StoreFailure.limitExceeded {
                retireNonces.insert(ownerEntry.nonce)
            }
        }

        // Promote synchronized temporary `.reading` owner sidecars when no owner sidecar exists yet.
        var promotedTempOwner = false
        for (nonce, tempInfo) in tempOwners {
            guard tempInfo.owner.state == .reading, ownerEntries[nonce] == nil else { continue }
            let ownerURL = layout.owners.appendingPathComponent(fileName(for: nonce), isDirectory: false)
            guard try linkNoReplace(from: tempInfo.entry.url, to: ownerURL) else {
                throw StoreFailure.invalidState
            }
            promotedTempOwner = true
            recoverableOwners[nonce] = tempInfo.owner
            retireNonces.remove(nonce)
        }
        if promotedTempOwner {
            try syncDirectory(layout.owners)
            ownerEntries = try scanStateDirectory(layout.owners)
        }
        if !tempOwners.isEmpty {
            try removeEntries(tempOwners.values.map(\.entry.url), from: layout.temporary)
        }

        // Reconcile any remaining lock-file journal bindings (e.g. initial claim when all
        // state directories were simultaneously unwritable).
        for (nonce, journalOwner) in lockJournal {
            guard ownerEntries[nonce] == nil,
                  snapshot.pending[nonce] != nil || snapshot.claimed[nonce] != nil else { continue }
            let ownerURL = layout.owners.appendingPathComponent(fileName(for: nonce), isDirectory: false)
            try writeOwnerSidecar(
                journalOwner,
                nonce: nonce,
                ownerURL: ownerURL,
                layout: layout,
                replaceExisting: false,
                keepSyncedTempOnFailure: false
            )
            recoverableOwners[nonce] = journalOwner
        }
        ownerEntries = try scanStateDirectory(layout.owners)

        var pendingToRemove: [URL] = []
        for (nonce, pendingEntry) in snapshot.pending {
            if retireNonces.contains(nonce) {
                pendingToRemove.append(pendingEntry.url)
                continue
            }
            if let claimedEntry = snapshot.claimed[nonce] {
                if pendingEntry.device == claimedEntry.device &&
                   pendingEntry.inode == claimedEntry.inode &&
                   recoverableOwners[nonce] != nil {
                    continue
                }
                pendingToRemove.append(pendingEntry.url)
            }
        }
        if !pendingToRemove.isEmpty {
            try removeEntries(pendingToRemove, from: layout.pending)
        }

        var claimedToRemove: [URL] = []
        var restoredPending = false
        for (nonce, claimedEntry) in snapshot.claimed {
            if !retireNonces.contains(nonce) &&
               snapshot.pending[nonce] == nil &&
               recoverableOwners[nonce] != nil {
                let pendingURL = layout.pending.appendingPathComponent(fileName(for: nonce), isDirectory: false)
                guard try linkNoReplace(from: claimedEntry.url, to: pendingURL) else {
                    throw StoreFailure.invalidState
                }
                restoredPending = true
            }
            claimedToRemove.append(claimedEntry.url)
        }
        if restoredPending {
            try syncDirectory(layout.pending)
        }
        if !claimedToRemove.isEmpty {
            try removeEntries(claimedToRemove, from: layout.claimed)
        }

        let pendingEntries = try scanStateDirectory(layout.pending)
        let orphanOwners = ownerEntries.values
            .filter { pendingEntries[$0.nonce] == nil || retireNonces.contains($0.nonce) }
            .map(\.url)
        if !orphanOwners.isEmpty {
            try removeEntries(orphanOwners, from: layout.owners)
        }
        // All live bindings now have durable sidecars and unsafe entries are gone.
        if journalRead.fileSize > 0 {
            try truncateLockJournal(to: 0, lockDescriptor: layout.lockDescriptor)
        }
        return pendingEntries
    }

    static func recoverAndPrune(layout: Layout, nowMillis: Int64) throws -> [String: QueueEntry] {
        var pendingEntries = try recoverStructureOnly(layout: layout)
        var entriesToPrune: [URL] = []
        for entry in pendingEntries.values {
            do {
                let data = try readBoundedRegularFile(
                    at: entry.url,
                    maxBytes: ShareHandoffPolicy.maxEnvelopeBytes
                )
                let storedEnvelope = try decode(data)
                if !isFresh(storedEnvelope.createdAtMillis, nowMillis: nowMillis) {
                    entriesToPrune.append(entry.url)
                }
            } catch StoreFailure.invalidEnvelope {
                entriesToPrune.append(entry.url)
            } catch StoreFailure.limitExceeded {
                entriesToPrune.append(entry.url)
            }
        }
        if !entriesToPrune.isEmpty {
            try removeEntries(entriesToPrune, from: layout.pending)
            pendingEntries = try scanStateDirectory(layout.pending)
            let ownerEntries = try scanStateDirectory(layout.owners)
            let orphanOwners = ownerEntries.values
                .filter { pendingEntries[$0.nonce] == nil }
                .map(\.url)
            if !orphanOwners.isEmpty {
                try removeEntries(orphanOwners, from: layout.owners)
            }
        }
        return pendingEntries
    }

    static func scan(layout: Layout) throws -> QueueSnapshot {
        QueueSnapshot(
            temporary: try scanStateDirectory(layout.temporary),
            pending: try scanStateDirectory(layout.pending),
            claimed: try scanStateDirectory(layout.claimed)
        )
    }

    static func scanStateDirectory(_ directory: URL) throws -> [String: QueueEntry] {
        try validateExistingDirectory(directory, requireOwnerOnly: true)
        var entries: [String: QueueEntry] = [:]
        for name in try directoryNames(
            at: directory,
            maximumCount: ShareHandoffPolicy.maxEntries
        ) {
            guard let nonce = nonce(fromFileName: name) else { throw StoreFailure.unsafeEntry }
            let url = directory.appendingPathComponent(name, isDirectory: false)
            let information = try fileInformation(at: url)
            guard isRegular(information),
                  hasOwnerOnlyPermissions(information),
                  information.st_size >= 0,
                  entries[nonce] == nil else {
                throw StoreFailure.unsafeEntry
            }
            entries[nonce] = QueueEntry(
                nonce: nonce,
                url: url,
                size: Int64(information.st_size),
                device: information.st_dev,
                inode: information.st_ino,
                modifiedSeconds: Int64(information.st_mtimespec.tv_sec),
                modifiedNanos: Int64(information.st_mtimespec.tv_nsec)
            )
        }
        return entries
    }

    static func retire(nonce: String, layout: Layout) throws {
        let name = fileName(for: nonce)
        let pendingURL = layout.pending.appendingPathComponent(name, isDirectory: false)
        let claimedURL = layout.claimed.appendingPathComponent(name, isDirectory: false)
        let ownerURL = layout.owners.appendingPathComponent(name, isDirectory: false)

        if try pathExists(pendingURL) {
            try removeEntries([pendingURL], from: layout.pending)
        }
        if try pathExists(claimedURL) {
            try removeEntries([claimedURL], from: layout.claimed)
        }
        if try pathExists(ownerURL) {
            try removeEntries([ownerURL], from: layout.owners)
        }
        try removeLockJournalEntry(nonce: nonce, layout: layout)
    }

    struct LockJournalRead {
        let entries: [String: StoredOwner]
        let fileSize: Int64
        let tornNoncePrefix: String?
        var tornTail: Data? = nil
    }

    static let lockJournalBindKeys: Set<String> = [
        "nonce",
        "ownerAccountId",
        "ownerBoundaryEpoch",
        "state",
    ]
    static let lockJournalClearKeys: Set<String> = [
        "nonce",
        "state",
    ]
    // Use the writer's exact escapes, including its hex casing and slash policy.
    static let journalEscapes: [[UInt8]] = {
        let scalars = Array(0...31) + [34, 47, 92, 0x2028, 0x2029]
        return scalars.compactMap { value in
            guard let scalar = Unicode.Scalar(value),
                  let encoded = try? JSONSerialization.data(withJSONObject: [String(scalar)]) else { return nil }
            let bytes = encoded.dropFirst(2).dropLast(2)
            return bytes.first == 0x5C ? Array(bytes) : nil
        }
    }()

    static func parseTornLockJournalTail(_ tail: [UInt8]) -> (valid: Bool, noncePrefix: String) {
        guard !tail.isEmpty else { return (false, "") }
        let n = tail.count
        var i = 0

        func matchLiteral(_ literal: String) -> Bool? {
            let expected = Array(literal.utf8)
            for byte in expected {
                if i == n { return nil } // valid torn prefix ended cleanly
                if tail[i] != byte { return false }
                i += 1
            }
            return true
        }

        switch matchLiteral("{\"nonce\":\"") {
        case nil: return (true, "")
        case false: return (false, "")
        case true: break
        }

        var hexBytes: [UInt8] = []
        hexBytes.reserveCapacity(64)
        while hexBytes.count < 64 {
            if i == n {
                return (true, String(bytes: hexBytes, encoding: .utf8) ?? "")
            }
            let b = tail[i]
            guard (b >= 48 && b <= 57) || (b >= 97 && b <= 102) else { return (false, "") }
            hexBytes.append(b)
            i += 1
        }
        let noncePrefix = String(bytes: hexBytes, encoding: .utf8) ?? ""

        switch matchLiteral("\",\"") {
        case nil: return (true, noncePrefix)
        case false: return (false, "")
        case true: break
        }

        if i == n { return (true, noncePrefix) }
        if tail[i] == UInt8(ascii: "s") {
            switch matchLiteral("state\":\"clear\"}") {
            case nil: return (true, noncePrefix)
            case true: return (i == n, noncePrefix)
            case false: return (false, "")
            }
        }

        // Otherwise must be a canonical bind record:
        // ownerAccountId":"<non-empty-json-str>","ownerBoundaryEpoch":<pos-int>,"state":"<reading|retry>"}
        switch matchLiteral("ownerAccountId\":\"") {
        case nil: return (true, noncePrefix)
        case false: return (false, "")
        case true: break
        }

        // Scan JSON string value for ownerAccountId (must be non-empty before closing quote,
        // valid JSON escapes, valid UTF-8 allowing an incomplete multi-byte sequence ONLY at EOF).
        let accountStart = i
        while i < n {
            let b = tail[i]
            if b == 0x22 { break }
            if b == 0x5C {
                let remaining = tail[i...]
                if let escape = journalEscapes.first(where: { remaining.starts(with: $0) }) {
                    i += escape.count
                } else {
                    return (journalEscapes.contains { $0.starts(with: remaining) }, noncePrefix)
                }
            } else if b < 0x20 || (b == 0x2F && journalEscapes.contains([0x5C, 0x2F])) {
                return (false, "")
            } else if b < 0x80 {
                i += 1
            } else {
                // Validate UTF-8 multi-byte sequence (allowing truncation ONLY at the very end of tail).
                let seqLen: Int
                if b >= 0xC2 && b <= 0xDF {
                    seqLen = 2
                } else if b >= 0xE0 && b <= 0xEF {
                    seqLen = 3
                } else if b >= 0xF0 && b <= 0xF4 {
                    seqLen = 4
                } else {
                    return (false, "")
                }
                let remaining = n - i
                let checkCount = min(seqLen, remaining)
                for k in 1..<checkCount {
                    let cont = tail[i + k]
                    guard cont >= 0x80 && cont <= 0xBF else { return (false, "") }
                }
                if checkCount >= 2 {
                    let b1 = tail[i + 1]
                    if (b == 0xE0 && b1 < 0xA0) || (b == 0xED && b1 > 0x9F) ||
                       (b == 0xF0 && b1 < 0x90) || (b == 0xF4 && b1 > 0x8F) {
                        return (false, "")
                    }
                }
                if remaining < seqLen {
                    return (true, noncePrefix) // truncated mid-UTF-8 character at EOF
                }
                i += seqLen
            }
        }
        if i == n { return (true, noncePrefix) }
        guard i > accountStart else { return (false, "") }
        i += 1

        switch matchLiteral(",\"ownerBoundaryEpoch\":") {
        case nil: return (true, noncePrefix)
        case false: return (false, "")
        case true: break
        }

        if i == n { return (true, noncePrefix) }
        guard tail[i] >= UInt8(ascii: "1") && tail[i] <= UInt8(ascii: "9") else { return (false, "") }
        let epochStart = i
        while i < n && tail[i] >= UInt8(ascii: "0") && tail[i] <= UInt8(ascii: "9") {
            i += 1
        }
        guard Int64(String(decoding: tail[epochStart..<i], as: UTF8.self)) != nil else { return (false, "") }
        if i == n { return (true, noncePrefix) }

        switch matchLiteral(",\"state\":\"") {
        case nil: return (true, noncePrefix)
        case false: return (false, "")
        case true: break
        }

        let stateSuffix = Array(tail[i...])
        let readingExpected = Array("reading\"}".utf8)
        let retryExpected = Array("retry\"}".utf8)
        let matchesReading = stateSuffix.count <= readingExpected.count && readingExpected.starts(with: stateSuffix)
        let matchesRetry = stateSuffix.count <= retryExpected.count && retryExpected.starts(with: stateSuffix)
        return (matchesReading || matchesRetry, noncePrefix)
    }

    static func readLockJournal(lockDescriptor: Int32) throws -> LockJournalRead {
        guard lockDescriptor >= 0 else {
            return LockJournalRead(entries: [:], fileSize: 0, tornNoncePrefix: nil)
        }
        var information = stat()
        guard fstat(lockDescriptor, &information) == 0 else { throw StoreFailure.inputOutput }
        guard isRegular(information),
              information.st_size >= 0 else {
            throw StoreFailure.unsafeEntry
        }
        if information.st_size == 0 {
            return LockJournalRead(entries: [:], fileSize: 0, tornNoncePrefix: nil)
        }
        if information.st_size > Int64(maxLockJournalBytes) {
            throw StoreFailure.unsafeEntry
        }
        guard Darwin.lseek(lockDescriptor, 0, SEEK_SET) == 0 else {
            throw StoreFailure.inputOutput
        }
        var data = Data()
        var buffer = [UInt8](repeating: 0, count: 4 * 1024)
        while data.count <= maxLockJournalBytes {
            let requested = min(buffer.count, maxLockJournalBytes + 1 - data.count)
            let count = buffer.withUnsafeMutableBytes { bytes in
                Darwin.read(lockDescriptor, bytes.baseAddress, requested)
            }
            if count < 0 {
                guard errno == EINTR else { throw StoreFailure.inputOutput }
                continue
            }
            if count == 0 { break }
            data.append(contentsOf: buffer[0..<count])
            if data.count > maxLockJournalBytes { throw StoreFailure.unsafeEntry }
        }
        guard Int64(data.count) == information.st_size else { throw StoreFailure.inputOutput }

        let bytes = Array(data)
        var result: [String: StoredOwner] = [:]
        var cursor = 0

        while cursor < bytes.count {
            if let newlineOffset = bytes[cursor...].firstIndex(of: 0x0A) {
                let lineData = Data(bytes[cursor..<newlineOffset])
                guard !lineData.isEmpty,
                      String(data: lineData, encoding: .utf8) != nil,
                      let object = try? JSONSerialization.jsonObject(with: lineData),
                      let dictionary = object as? [String: Any],
                      let nonce = dictionary["nonce"] as? String,
                      ShareHandoffPolicy.acceptsNonce(nonce),
                      let rawState = dictionary["state"] as? String else {
                    throw StoreFailure.unsafeEntry
                }
                let keys = Set(dictionary.keys)
                if keys == lockJournalClearKeys && rawState == "clear" {
                    result.removeValue(forKey: nonce)
                } else if keys == lockJournalBindKeys,
                          let accountId = dictionary["ownerAccountId"] as? String,
                          !accountId.isEmpty,
                          let epoch = exactInt64(dictionary["ownerBoundaryEpoch"]),
                          epoch > 0,
                          let parsedState = OwnerState(rawValue: rawState),
                          parsedState == .reading || parsedState == .retry {
                    result[nonce] = StoredOwner(
                        accountId: accountId,
                        boundaryEpoch: epoch,
                        state: parsedState
                    )
                } else {
                    throw StoreFailure.unsafeEntry
                }
                cursor = newlineOffset + 1
            } else {
                // Incomplete trailing line (no terminating newline). Accept ONLY a strict grammar
                // prefix of our canonical sorted-key journal records; reject impossible suffixes
                // or invalid UTF-8 as `unsafeEntry`.
                let tail = Array(bytes[cursor...])
                let parsed = parseTornLockJournalTail(tail)
                guard parsed.valid else {
                    throw StoreFailure.unsafeEntry
                }
                return LockJournalRead(
                    entries: result,
                    fileSize: Int64(bytes.count),
                    tornNoncePrefix: parsed.noncePrefix,
                    tornTail: Data(tail)
                )
            }
        }

        return LockJournalRead(
            entries: result,
            fileSize: Int64(bytes.count),
            tornNoncePrefix: nil
        )
    }

    static func truncateLockJournal(to length: off_t, lockDescriptor: Int32) throws {
        guard lockDescriptor >= 0 else { return }
        guard Darwin.lseek(lockDescriptor, 0, SEEK_SET) == 0,
              Darwin.ftruncate(lockDescriptor, length) == 0 else {
            throw StoreFailure.inputOutput
        }
        try syncDescriptor(lockDescriptor)
    }

    static func appendLockJournalLine(_ line: Data, lockDescriptor: Int32) throws {
        guard lockDescriptor >= 0 else { return }
        let readResult = try readLockJournal(lockDescriptor: lockDescriptor)
        guard readResult.tornNoncePrefix == nil else { throw StoreFailure.unavailable }
        let endOffset = Darwin.lseek(lockDescriptor, 0, SEEK_END)
        guard endOffset >= 0 else { throw StoreFailure.inputOutput }
        guard Int64(endOffset) + Int64(line.count) <= Int64(maxLockJournalBytes) else {
            throw StoreFailure.limitExceeded
        }
        #if SHARE_HANDOFF_TEST
        if let hook = ShareHandoffStore.onBeforeLockJournalWrite, hook(lockDescriptor, line) {
            throw StoreFailure.inputOutput
        }
        #endif
        try line.withUnsafeBytes { buffer in
            guard let baseAddress = buffer.baseAddress else { throw StoreFailure.inputOutput }
            var offset = 0
            while offset < buffer.count {
                let written = Darwin.write(lockDescriptor, baseAddress.advanced(by: offset), buffer.count - offset)
                if written < 0 {
                    guard errno == EINTR else { throw StoreFailure.inputOutput }
                    continue
                }
                guard written > 0 else { throw StoreFailure.inputOutput }
                offset += written
            }
        }
        try syncDescriptor(lockDescriptor)
    }

    static func encodeLockJournalEntry(nonce: String, owner: StoredOwner) throws -> Data {
        guard ShareHandoffPolicy.acceptsNonce(nonce),
              !owner.accountId.isEmpty,
              owner.boundaryEpoch > 0,
              owner.state == .reading || owner.state == .retry else {
            throw StoreFailure.invalidEnvelope
        }
        let object: [String: Any] = [
            "nonce": nonce,
            "ownerAccountId": owner.accountId,
            "ownerBoundaryEpoch": owner.boundaryEpoch,
            "state": owner.state.rawValue,
        ]
        guard JSONSerialization.isValidJSONObject(object),
              let data = try? JSONSerialization.data(withJSONObject: object, options: [.sortedKeys]) else {
            throw StoreFailure.invalidEnvelope
        }
        return data
    }

    static func persistLockJournalEntry(nonce: String, owner: StoredOwner, layout: Layout) throws {
        var data = try encodeLockJournalEntry(nonce: nonce, owner: owner)
        data.append(0x0A)
        try appendLockJournalLine(data, lockDescriptor: layout.lockDescriptor)
    }

    static func removeLockJournalEntry(nonce: String, layout: Layout) throws {
        let current = try readLockJournal(lockDescriptor: layout.lockDescriptor)
        guard current.entries[nonce] != nil else { return }
        let object: [String: Any] = [
            "nonce": nonce,
            "state": "clear",
        ]
        guard JSONSerialization.isValidJSONObject(object),
              var data = try? JSONSerialization.data(withJSONObject: object, options: [.sortedKeys]) else {
            throw StoreFailure.invalidEnvelope
        }
        data.append(0x0A)
        try appendLockJournalLine(data, lockDescriptor: layout.lockDescriptor)
    }

    static func writeOwnerSidecar(
        _ owner: StoredOwner,
        nonce: String,
        ownerURL: URL,
        layout: Layout,
        replaceExisting: Bool,
        keepSyncedTempOnFailure: Bool = false,
        onTempSynced: (() -> Void)? = nil
    ) throws {
        let ownerData = try encodeOwner(owner)
        let tempOwnerURL = layout.temporary.appendingPathComponent(fileName(for: nonce), isDirectory: false)
        var ownsTemporary = false
        var tempSynced = false
        do {
            try writeOwnerOnly(ownerData, to: tempOwnerURL) {
                ownsTemporary = true
            }
            try syncDirectory(layout.temporary)
            tempSynced = true
            onTempSynced?()
            #if SHARE_HANDOFF_TEST
            ShareHandoffStore.onAfterTempOwnerSync?(owner.state.rawValue)
            #endif
            if replaceExisting {
                guard Darwin.rename(tempOwnerURL.path, ownerURL.path) == 0 else {
                    throw StoreFailure.inputOutput
                }
                ownsTemporary = false
                #if SHARE_HANDOFF_TEST
                if ShareHandoffStore.failNextOwnersSyncCount > 0 {
                    ShareHandoffStore.failNextOwnersSyncCount -= 1
                    throw StoreFailure.inputOutput
                }
                #endif
                try syncDirectory(layout.owners)
            } else {
                guard try linkNoReplace(from: tempOwnerURL, to: ownerURL) else {
                    throw StoreFailure.invalidState
                }
                try syncDirectory(layout.owners)
                try removeEntries([tempOwnerURL], from: layout.temporary)
                ownsTemporary = false
            }
        } catch {
            if ownsTemporary && !(keepSyncedTempOnFailure && tempSynced) {
                try? removeOwnedEntry(tempOwnerURL, from: layout.temporary)
            }
            throw error
        }
    }

    static func encodeOwner(_ owner: StoredOwner) throws -> Data {
        guard !owner.accountId.isEmpty, owner.boundaryEpoch > 0 else {
            throw StoreFailure.invalidEnvelope
        }
        let object: [String: Any] = [
            "ownerAccountId": owner.accountId,
            "ownerBoundaryEpoch": owner.boundaryEpoch,
            "state": owner.state.rawValue,
        ]
        guard JSONSerialization.isValidJSONObject(object),
              let data = try? JSONSerialization.data(withJSONObject: object, options: [.sortedKeys]),
              data.count <= maxOwnerSidecarBytes else {
            throw StoreFailure.invalidEnvelope
        }
        return data
    }

    static func decodeOwner(_ data: Data) throws -> StoredOwner {
        guard !data.isEmpty,
              data.count <= maxOwnerSidecarBytes,
              String(data: data, encoding: .utf8) != nil,
              let object = try? JSONSerialization.jsonObject(with: data),
              let dictionary = object as? [String: Any],
              let accountId = dictionary["ownerAccountId"] as? String,
              !accountId.isEmpty,
              let epoch = exactInt64(dictionary["ownerBoundaryEpoch"]),
              epoch > 0 else {
            throw StoreFailure.invalidEnvelope
        }
        let keys = Set(dictionary.keys)
        let state: OwnerState
        if keys == ownerSidecarStateKeys {
            guard let rawState = dictionary["state"] as? String,
                  let parsed = OwnerState(rawValue: rawState),
                  parsed != .consumed else {
                throw StoreFailure.invalidEnvelope
            }
            state = parsed
        } else if keys == ownerSidecarLegacyKeys {
            guard let number = dictionary["consumed"] as? NSNumber,
                  CFGetTypeID(number) == CFBooleanGetTypeID() else {
                throw StoreFailure.invalidEnvelope
            }
            state = number.boolValue ? .consumed : .retry
        } else if keys == ownerKeys {
            state = .retry
        } else {
            throw StoreFailure.invalidEnvelope
        }
        return StoredOwner(accountId: accountId, boundaryEpoch: epoch, state: state)
    }

    static func writeOwnerOnly(
        _ data: Data,
        to url: URL,
        didCreate: () -> Void
    ) throws {
        guard !data.isEmpty else { throw StoreFailure.invalidEnvelope }
        let descriptor = Darwin.open(
            url.path,
            O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC | O_NOFOLLOW,
            mode_t(0o600)
        )
        guard descriptor >= 0 else { throw StoreFailure.inputOutput }
        didCreate()
        defer { Darwin.close(descriptor) }

        var information = stat()
        guard fstat(descriptor, &information) == 0,
              isRegular(information),
              fchmod(descriptor, mode_t(0o600)) == 0 else {
            throw StoreFailure.unsafeEntry
        }

        try data.withUnsafeBytes { buffer in
            guard let baseAddress = buffer.baseAddress else { throw StoreFailure.inputOutput }
            var offset = 0
            while offset < buffer.count {
                let written = Darwin.write(
                    descriptor,
                    baseAddress.advanced(by: offset),
                    buffer.count - offset
                )
                if written < 0 {
                    guard errno == EINTR else { throw StoreFailure.inputOutput }
                    continue
                }
                guard written > 0 else { throw StoreFailure.inputOutput }
                offset += written
            }
        }
        try syncDescriptor(descriptor)
    }

    static func readBoundedRegularFile(at url: URL, maxBytes: Int) throws -> Data {
        let descriptor = Darwin.open(url.path, O_RDONLY | O_CLOEXEC | O_NOFOLLOW)
        guard descriptor >= 0 else { throw StoreFailure.inputOutput }
        defer { Darwin.close(descriptor) }

        var information = stat()
        guard fstat(descriptor, &information) == 0 else { throw StoreFailure.inputOutput }
        guard isRegular(information),
              hasOwnerOnlyPermissions(information),
              information.st_size >= 0 else {
            throw StoreFailure.unsafeEntry
        }
        if information.st_size > Int64(maxBytes) {
            throw StoreFailure.limitExceeded
        }

        var data = Data()
        var buffer = [UInt8](repeating: 0, count: 8 * 1024)
        while data.count <= maxBytes {
            let requested = min(buffer.count, maxBytes + 1 - data.count)
            let count = buffer.withUnsafeMutableBytes { bytes in
                Darwin.read(descriptor, bytes.baseAddress, requested)
            }
            if count < 0 {
                guard errno == EINTR else { throw StoreFailure.inputOutput }
                continue
            }
            if count == 0 { break }
            data.append(contentsOf: buffer[0..<count])
            if data.count > maxBytes { throw StoreFailure.limitExceeded }
        }
        guard Int64(data.count) == information.st_size else { throw StoreFailure.inputOutput }
        return data
    }

    static func linkNoReplace(from source: URL, to destination: URL) throws -> Bool {
        if Darwin.link(source.path, destination.path) == 0 {
            return true
        }
        if errno == EEXIST { return false }
        throw StoreFailure.inputOutput
    }

    static func removeEntries(_ urls: [URL], from directory: URL) throws {
        guard !urls.isEmpty else { return }
        for url in urls {
            let information = try fileInformation(at: url)
            guard isRegular(information), hasOwnerOnlyPermissions(information) else {
                throw StoreFailure.unsafeEntry
            }
        }
        for url in urls {
            guard Darwin.unlink(url.path) == 0 else { throw StoreFailure.inputOutput }
        }
        try syncDirectory(directory)
        for url in urls {
            try proveAbsent(url)
        }
    }

    static func removeOwnedEntry(_ url: URL, from directory: URL) throws {
        if try pathExists(url) {
            try removeEntries([url], from: directory)
        } else {
            try syncDirectory(directory)
            try proveAbsent(url)
        }
    }

    static func ensureOwnerOnlyDirectory(_ url: URL) throws -> Bool {
        var information = stat()
        if Darwin.lstat(url.path, &information) == 0 {
            guard isDirectory(information), hasOwnerOnlyPermissions(information) else {
                throw StoreFailure.unsafeEntry
            }
            return false
        }
        guard errno == ENOENT else { throw StoreFailure.inputOutput }
        if Darwin.mkdir(url.path, mode_t(0o700)) != 0, errno != EEXIST {
            throw StoreFailure.inputOutput
        }
        try validateExistingDirectory(url, requireOwnerOnly: true)
        return true
    }

    static func validateExistingDirectory(_ url: URL, requireOwnerOnly: Bool) throws {
        let information = try fileInformation(at: url)
        guard isDirectory(information),
              !requireOwnerOnly || hasOwnerOnlyPermissions(information) else {
            throw StoreFailure.unsafeEntry
        }
    }

    static func directoryNames(at url: URL, maximumCount: Int) throws -> [String] {
        guard maximumCount >= 0 else { throw StoreFailure.invalidState }

        var enumerationFailed = false
        guard let enumerator = FileManager.default.enumerator(
            at: url,
            includingPropertiesForKeys: nil,
            options: [.skipsSubdirectoryDescendants],
            errorHandler: { _, _ in
                enumerationFailed = true
                return false
            }
        ) else {
            throw StoreFailure.inputOutput
        }

        var names: [String] = []
        while let object = enumerator.nextObject() {
            guard !enumerationFailed,
                  names.count < maximumCount,
                  let entryURL = object as? URL else {
                throw StoreFailure.unsafeEntry
            }
            names.append(entryURL.lastPathComponent)
        }
        guard !enumerationFailed else { throw StoreFailure.inputOutput }
        return names.sorted()
    }

    static func fileInformation(at url: URL) throws -> stat {
        var information = stat()
        guard Darwin.lstat(url.path, &information) == 0 else {
            throw StoreFailure.inputOutput
        }
        return information
    }

    static func pathExists(_ url: URL) throws -> Bool {
        var information = stat()
        if Darwin.lstat(url.path, &information) == 0 {
            guard isRegular(information), hasOwnerOnlyPermissions(information) else {
                throw StoreFailure.unsafeEntry
            }
            return true
        }
        if errno == ENOENT { return false }
        throw StoreFailure.inputOutput
    }

    static func proveAbsent(_ url: URL) throws {
        var information = stat()
        if Darwin.lstat(url.path, &information) == 0 {
            throw StoreFailure.invalidState
        }
        guard errno == ENOENT else { throw StoreFailure.inputOutput }
    }

    static func syncDirectory(_ url: URL) throws {
        let descriptor = Darwin.open(
            url.path,
            O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW
        )
        guard descriptor >= 0 else { throw StoreFailure.inputOutput }
        defer { Darwin.close(descriptor) }

        var information = stat()
        guard fstat(descriptor, &information) == 0, isDirectory(information) else {
            throw StoreFailure.unsafeEntry
        }
        try syncDescriptor(descriptor)
    }

    static func syncDescriptor(_ descriptor: Int32) throws {
        while Darwin.fsync(descriptor) != 0 {
            guard errno == EINTR else { throw StoreFailure.inputOutput }
        }
    }

    static func isRegular(_ information: stat) -> Bool {
        information.st_mode & mode_t(S_IFMT) == mode_t(S_IFREG)
    }

    static func isDirectory(_ information: stat) -> Bool {
        information.st_mode & mode_t(S_IFMT) == mode_t(S_IFDIR)
    }

    static func hasOwnerOnlyPermissions(_ information: stat) -> Bool {
        information.st_mode & mode_t(0o077) == 0
    }

    static func encode(_ storedEnvelope: StoredEnvelope) throws -> Data {
        var object: [String: Any]
        switch storedEnvelope.envelope {
        case .accepted(let payload):
            guard ShareHandoffPolicy.accepts(payload) else { throw StoreFailure.invalidEnvelope }
            object = [
                "version": 1,
                "createdAtMillis": storedEnvelope.createdAtMillis,
                "kind": "accepted",
                "description": payload.description,
                "url": payload.url,
                "icsContent": payload.icsContent,
                "icsFileName": payload.icsFileName,
            ]
        case .rejected(let rejectionCode):
            object = [
                "version": 1,
                "createdAtMillis": storedEnvelope.createdAtMillis,
                "kind": "rejected",
                "rejectionCode": rejectionCode.rawValue,
            ]
        }

        if let ownerAccountId = storedEnvelope.ownerAccountId,
           let ownerBoundaryEpoch = storedEnvelope.ownerBoundaryEpoch {
            guard !ownerAccountId.isEmpty, ownerBoundaryEpoch > 0 else {
                throw StoreFailure.invalidEnvelope
            }
            object["ownerAccountId"] = ownerAccountId
            object["ownerBoundaryEpoch"] = ownerBoundaryEpoch
        } else if storedEnvelope.ownerAccountId != nil || storedEnvelope.ownerBoundaryEpoch != nil {
            throw StoreFailure.invalidEnvelope
        }

        guard JSONSerialization.isValidJSONObject(object),
              let data = try? JSONSerialization.data(withJSONObject: object, options: [.sortedKeys]),
              data.count <= ShareHandoffPolicy.maxEnvelopeBytes else {
            throw StoreFailure.invalidEnvelope
        }
        return data
    }

    static func decode(_ data: Data) throws -> StoredEnvelope {
        guard !data.isEmpty,
              data.count <= ShareHandoffPolicy.maxEnvelopeBytes,
              String(data: data, encoding: .utf8) != nil,
              let object = try? JSONSerialization.jsonObject(with: data),
              let dictionary = object as? [String: Any],
              exactInt64(dictionary["version"]) == 1,
              let createdAtMillis = exactInt64(dictionary["createdAtMillis"]),
              createdAtMillis >= 0,
              let kind = dictionary["kind"] as? String else {
            throw StoreFailure.invalidEnvelope
        }

        let keys = Set(dictionary.keys)
        let hasOwnerAccount = dictionary["ownerAccountId"] != nil
        let hasOwnerEpoch = dictionary["ownerBoundaryEpoch"] != nil
        guard hasOwnerAccount == hasOwnerEpoch else {
            throw StoreFailure.invalidEnvelope
        }
        let ownerAccountId: String?
        let ownerBoundaryEpoch: Int64?
        if hasOwnerAccount {
            guard let accountId = dictionary["ownerAccountId"] as? String,
                  !accountId.isEmpty,
                  let epoch = exactInt64(dictionary["ownerBoundaryEpoch"]),
                  epoch > 0 else {
                throw StoreFailure.invalidEnvelope
            }
            ownerAccountId = accountId
            ownerBoundaryEpoch = epoch
        } else {
            ownerAccountId = nil
            ownerBoundaryEpoch = nil
        }

        let expectedOwnerKeys = hasOwnerAccount ? ownerKeys : []
        let storedEnvelope: StoredEnvelope
        switch kind {
        case "accepted":
            guard keys == acceptedKeys.union(expectedOwnerKeys),
                  let description = dictionary["description"] as? String,
                  let url = dictionary["url"] as? String,
                  let icsContent = dictionary["icsContent"] as? String,
                  let icsFileName = dictionary["icsFileName"] as? String else {
                throw StoreFailure.invalidEnvelope
            }
            let payload = ShareHandoffPayload(
                description: description,
                url: url,
                icsContent: icsContent,
                icsFileName: icsFileName
            )
            guard ShareHandoffPolicy.accepts(payload) else { throw StoreFailure.invalidEnvelope }
            storedEnvelope = StoredEnvelope(
                createdAtMillis: createdAtMillis,
                envelope: .accepted(payload),
                ownerAccountId: ownerAccountId,
                ownerBoundaryEpoch: ownerBoundaryEpoch
            )
        case "rejected":
            guard keys == rejectedKeys.union(expectedOwnerKeys),
                  let rawCode = dictionary["rejectionCode"] as? String,
                  let rejectionCode = ShareHandoffRejectionCode(rawValue: rawCode) else {
                throw StoreFailure.invalidEnvelope
            }
            storedEnvelope = StoredEnvelope(
                createdAtMillis: createdAtMillis,
                envelope: .rejected(rejectionCode),
                ownerAccountId: ownerAccountId,
                ownerBoundaryEpoch: ownerBoundaryEpoch
            )
        default:
            throw StoreFailure.invalidEnvelope
        }

        return storedEnvelope
    }

    static func exactInt64(_ value: Any?) -> Int64? {
        guard let number = value as? NSNumber,
              CFGetTypeID(number) != CFBooleanGetTypeID(),
              !CFNumberIsFloatType(number) else {
            return nil
        }
        let text = number.stringValue
        guard let result = Int64(text), String(result) == text else { return nil }
        return result
    }

    static func isFresh(_ createdAtMillis: Int64, nowMillis: Int64) -> Bool {
        if createdAtMillis > nowMillis {
            let (difference, overflow) = createdAtMillis.subtractingReportingOverflow(nowMillis)
            return !overflow && difference <= ShareHandoffPolicy.futureSkewMillis
        }
        let (difference, overflow) = nowMillis.subtractingReportingOverflow(createdAtMillis)
        return !overflow && difference <= ShareHandoffPolicy.timeToLiveMillis
    }

    static func currentTimeMillis() throws -> Int64 {
        let milliseconds = Date().timeIntervalSince1970 * 1000
        guard milliseconds.isFinite,
              milliseconds >= 0,
              milliseconds <= Double(Int64.max) else {
            throw StoreFailure.invalidState
        }
        return Int64(milliseconds)
    }

    static func generateNonce() throws -> String {
        var bytes = [UInt8](repeating: 0, count: 32)
        let status = bytes.withUnsafeMutableBytes { buffer -> Int32 in
            guard let baseAddress = buffer.baseAddress else { return errSecParam }
            return SecRandomCopyBytes(kSecRandomDefault, buffer.count, baseAddress)
        }
        guard status == errSecSuccess else { throw StoreFailure.unavailable }

        let digits = Array("0123456789abcdef".utf8)
        var encoded = [UInt8]()
        encoded.reserveCapacity(64)
        for byte in bytes {
            encoded.append(digits[Int(byte >> 4)])
            encoded.append(digits[Int(byte & 0x0f)])
        }
        guard let nonce = String(bytes: encoded, encoding: .utf8),
              ShareHandoffPolicy.acceptsNonce(nonce) else {
            throw StoreFailure.invalidState
        }
        return nonce
    }

    static func fileName(for nonce: String) -> String {
        "\(nonce).json"
    }

    static func nonce(fromFileName fileName: String) -> String? {
        guard fileName.hasSuffix(".json") else { return nil }
        let nonce = String(fileName.dropLast(5))
        return ShareHandoffPolicy.acceptsNonce(nonce) ? nonce : nil
    }
}
