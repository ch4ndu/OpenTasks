import ComposeApp
import Foundation

enum SharedHandoffReceiver {
    private static let intakeNotification = Notification.Name("OpenTasksSharedTaskIntakeReady")
    private static let queue = DispatchQueue(label: "com.udnahc.opentasks.share.claim")
    private static let stateLock = NSLock()
    private static var observer: NSObjectProtocol?
    private static var isRunning = false
    private static var isRequested = false
    private static var lastEventID: Int64 = 0
    private static var deliveredNonces = Set<String>()

    static func start() {
        stateLock.lock()
        if observer == nil {
            observer = NotificationCenter.default.addObserver(
                forName: intakeNotification,
                object: nil,
                queue: nil,
            ) { _ in
                SharedHandoffReceiver.enqueueScan()
            }
        }
        stateLock.unlock()
        enqueueScan()
    }

    static func enqueueScan() {
        stateLock.lock()
        isRequested = true
        guard !isRunning else {
            stateLock.unlock()
            return
        }
        isRunning = true
        stateLock.unlock()

        queue.async {
            SharedHandoffReceiver.drainRequests()
        }
    }

    private static func drainRequests() {
        while true {
            stateLock.lock()
            guard isRequested else {
                isRunning = false
                stateLock.unlock()
                return
            }
            isRequested = false
            stateLock.unlock()
            scanOnce()
        }
    }

    private static func scanOnce() {
        while let status = SharedTaskPayloadKt.captureReadySharedTaskIntakeSnapshot(),
              let accountId = status.accountId,
              !accountId.isEmpty,
              status.boundaryEpoch > 0 {
            let readinessGeneration = status.readinessGeneration
            let boundaryEpoch = status.boundaryEpoch
            guard let eventID = nextEventID() else { return }

            var claimedNonce: String?
            let claimResult: ShareHandoffClaimResult
            do {
                claimResult = try ShareHandoffStore.claimNext(
                    ownerAccountId: accountId,
                    ownerBoundaryEpoch: boundaryEpoch,
                    isStillReady: {
                        guard let current = SharedTaskPayloadKt.captureReadySharedTaskIntakeSnapshot() else {
                            return false
                        }
                        return current.accountId == accountId &&
                            current.boundaryEpoch == boundaryEpoch &&
                            current.readinessGeneration == readinessGeneration
                    }
                ) { nonce, envelope in
                    claimedNonce = nonce
                    if isDelivered(nonce) {
                        return .dropInvalid
                    }
                    switch envelope {
                    case .accepted(let payload):
                        guard payload.hasContent else { return .dropInvalid }
                        let outcome = SharedTaskPayloadKt.publishClaimedSharedTaskIntakeResult(
                            id: eventID,
                            accountId: accountId,
                            boundaryEpoch: boundaryEpoch,
                            readinessGeneration: KotlinLong(value: readinessGeneration),
                            description: payload.description,
                            url: payload.url,
                            icsContent: payload.icsContent,
                            icsFileName: payload.icsFileName
                        )
                        if outcome == .published {
                            markDelivered(nonce)
                        }
                        return disposition(for: outcome)
                    case .rejected(let rejectionCode):
                        let outcome = SharedTaskPayloadKt.publishClaimedSharedTaskIntakeRejectionCodeResult(
                            id: eventID,
                            accountId: accountId,
                            boundaryEpoch: boundaryEpoch,
                            readinessGeneration: KotlinLong(value: readinessGeneration),
                            reason: rejectionCode.rawValue
                        )
                        if outcome == .published {
                            markDelivered(nonce)
                        }
                        return disposition(for: outcome)
                    }
                }
            } catch {
                return
            }

            if let nonce = claimedNonce, claimResult == .accepted || claimResult == .dropped {
                clearDelivered(nonce)
            }

            // Continue immediately if an invalid/expired/mismatched/consumed head entry was dropped.
            if claimResult != .dropped {
                return
            }
        }
    }

    private static func isDelivered(_ nonce: String) -> Bool {
        stateLock.lock()
        defer { stateLock.unlock() }
        return deliveredNonces.contains(nonce)
    }

    private static func markDelivered(_ nonce: String) {
        stateLock.lock()
        deliveredNonces.insert(nonce)
        stateLock.unlock()
    }

    private static func clearDelivered(_ nonce: String) {
        stateLock.lock()
        deliveredNonces.remove(nonce)
        stateLock.unlock()
    }

    private static func disposition(
        for outcome: SharedTaskIntakePublishOutcome
    ) -> ShareHandoffClaimDisposition {
        switch outcome {
        case .published:
            return .accepted
        case .permanentlyInvalid, .retiredBoundary:
            return .dropInvalid
        case .retryLater:
            return .retryLater
        default:
            return .retryLater
        }
    }

    private static func nextEventID() -> Int64? {
        let (minimumNext, overflow) = lastEventID.addingReportingOverflow(1)
        guard !overflow else { return nil }

        let wallClockMilliseconds = Date().timeIntervalSince1970 * 1000
        let wallClockID: Int64?
        if wallClockMilliseconds.isFinite,
           wallClockMilliseconds >= 0,
           wallClockMilliseconds <= Double(Int64.max) {
            wallClockID = Int64(wallClockMilliseconds)
        } else {
            wallClockID = nil
        }

        let eventID = max(minimumNext, wallClockID ?? minimumNext)
        lastEventID = eventID
        return eventID
    }
}

func handleOpenTasksURL(_ url: URL) {
    guard let components = URLComponents(url: url, resolvingAgainstBaseURL: false),
          components.scheme == "opentasks",
          components.host == "share",
          components.user == nil,
          components.password == nil,
          components.port == nil,
          components.path.isEmpty,
          components.fragment == nil,
          let queryItems = components.queryItems,
          queryItems.count == 1,
          queryItems[0].name == "nonce",
          let nonce = queryItems[0].value,
          ShareHandoffPolicy.acceptsNonce(nonce),
          url.absoluteString == "opentasks://share?nonce=\(nonce)" else {
        return
    }

    SharedHandoffReceiver.enqueueScan()
}
