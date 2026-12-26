import Foundation
import OSLog
import SwiftUI
import UserNotifications
import BackgroundTasks
import ComposeApp

private let backgroundSyncLogger = Logger(
    subsystem: "com.udnahc.opentasks",
    category: "BackgroundSync"
)

private final class BackgroundSyncExecution {
    private let task: BGAppRefreshTask
    private let scheduleNextSync: () -> Bool
    private let lock = NSLock()
    private var handle: BackgroundSyncHandle?
    private var isStarted = false
    private var isFinished = false
    private var isExpired = false

    init(task: BGAppRefreshTask, scheduleNextSync: @escaping () -> Bool) {
        self.task = task
        self.scheduleNextSync = scheduleNextSync
    }

    func start() {
        lock.lock()
        if isExpired || isFinished {
            lock.unlock()
            completeOnce(success: false)
            return
        }
        isStarted = true
        lock.unlock()

        let newHandle = BackgroundSyncHelper.shared.performSync(
            onActiveBoundary: { [self] in
                KotlinBoolean(bool: scheduleNextIfNotExpired())
            },
            completion: { [self] success in
                // Kotlin's invokeOnCompletion fires only after sync AND any NonCancellable
                // reminder rollback callbacks finish. Force false if expiration won.
                completeOnce(success: success.boolValue)
            }
        )

        lock.lock()
        let shouldCancel = isExpired || isFinished
        if !shouldCancel {
            handle = newHandle
        }
        lock.unlock()

        if shouldCancel {
            newHandle.cancel()
        }
    }

    private func scheduleNextIfNotExpired() -> Bool {
        lock.lock()
        defer { lock.unlock() }
        guard !isExpired && !isFinished else { return false }
        return scheduleNextSync()
    }

    func expire() {
        lock.lock()
        guard !isFinished else {
            lock.unlock()
            return
        }
        isExpired = true
        let started = isStarted
        let runningHandle = handle
        handle = nil
        lock.unlock()

        if let runningHandle {
            // Cancel outside the lock; Kotlin job completion calls completeOnce(false)
            // after NonCancellable reminder rollback finishes.
            runningHandle.cancel()
        } else if !started {
            completeOnce(success: false)
        }
    }

    private func completeOnce(success: Bool) {
        lock.lock()
        guard !isFinished else {
            lock.unlock()
            return
        }
        let finalSuccess = success && !isExpired
        isFinished = true
        handle = nil
        lock.unlock()

        task.expirationHandler = nil
        task.setTaskCompleted(success: finalSuccess)
    }
}

class AppDelegate: NSObject, UIApplicationDelegate, UNUserNotificationCenterDelegate {

    private var isActive = false

    static let syncTaskIdentifier = "com.udnahc.opentasks.sync"
    private static let notificationEventIdKey = "notification_event_id"
    private static let notificationOccurrenceDeadlineUtcKey = "notification_occurrence_deadline_utc"
    private static let notificationAtUtcKey = "notification_at_utc"
    private static let notificationSemanticKey = "notification_semantic_key"
    private static let notificationAccountIdKey = "notification_account_id"
    private static let notificationBoundaryEpochKey = "notification_boundary_epoch"

    func application(_ application: UIApplication,
                     didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil) -> Bool {
        MainViewControllerKt.initializeOpenTasksKoin()
        SharedTaskPayloadKt.updateSharedTaskIntakeAppActive(isActive: false)
        SharedHandoffReceiver.start()
        UNUserNotificationCenter.current().delegate = self

        BGTaskScheduler.shared.register(
            forTaskWithIdentifier: Self.syncTaskIdentifier,
            using: nil
        ) { [weak self] task in
            guard let refreshTask = task as? BGAppRefreshTask else {
                task.setTaskCompleted(success: false)
                return
            }
            self?.handleSyncTask(refreshTask)
        }

        MainViewControllerKt.setOnAccountBoundaryChanged { [weak self] _ in
            self?.scheduleNextSyncForForegroundBoundary()
        }

        scheduleNextSyncIfActiveBoundary()
        return true
    }

    func applicationDidBecomeActive(_ application: UIApplication) {
        handleDidBecomeActive()
    }

    func handleDidBecomeActive() {
        guard isActive != true else { return }
        isActive = true
        SharedTaskPayloadKt.updateSharedTaskIntakeAppActive(isActive: true)
        SharedHandoffReceiver.enqueueScan()
        NotificationBoundaryHelper.shared.runWithinActiveBoundary(
            onActive: { [weak self] accountId, boundaryEpochText in
                guard !accountId.isEmpty,
                      let boundaryEpoch = Int64(boundaryEpochText),
                      boundaryEpoch > 0 else { return }
                self?.scheduleNextSync()
                self?.removeOlderDeliveredRemindersPerEvent(
                    accountId: accountId,
                    boundaryEpoch: boundaryEpoch
                )
            },
            onInactive: {
                BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: Self.syncTaskIdentifier)
            }
        )
    }

    func applicationWillResignActive(_ application: UIApplication) {
        handleWillResignActive()
    }

    func handleWillResignActive() {
        guard isActive != false else { return }
        isActive = false
        SharedTaskPayloadKt.updateSharedTaskIntakeAppActive(isActive: false)
    }

    func userNotificationCenter(_ center: UNUserNotificationCenter,
                                willPresent notification: UNNotification,
                                withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void) {
        let userInfo = notification.request.content.userInfo
        let eventId = userInfo[Self.notificationEventIdKey] as? String
        let accountId = userInfo[Self.notificationAccountIdKey] as? String
        let boundaryEpoch = Int64(userInfo[Self.notificationBoundaryEpochKey] as? String ?? "") ?? 0
        guard let eventId = eventId,
              !eventId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              let accountId = accountId,
              !accountId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              boundaryEpoch > 0 else {
            completionHandler([])
            return
        }

        NotificationBoundaryHelper.shared.validate(
            accountId: accountId,
            boundaryEpoch: boundaryEpoch
        ) { [weak self] allowed in
            guard allowed.boolValue else {
                completionHandler([])
                return
            }
            self?.removeDeliveredReminders(
                for: eventId,
                accountId: accountId,
                boundaryEpoch: boundaryEpoch,
                keepingIdentifier: notification.request.identifier
            )
            completionHandler([.banner, .sound, .badge])
        }
    }

    func userNotificationCenter(_ center: UNUserNotificationCenter,
                                didReceive response: UNNotificationResponse,
                                withCompletionHandler completionHandler: @escaping () -> Void) {
        let userInfo = response.notification.request.content.userInfo
        let eventId = userInfo[Self.notificationEventIdKey] as? String
        let accountId = userInfo[Self.notificationAccountIdKey] as? String
        let boundaryEpoch = Int64(userInfo[Self.notificationBoundaryEpochKey] as? String ?? "") ?? 0
        NotificationBoundaryHelper.shared.validate(
            accountId: accountId,
            boundaryEpoch: boundaryEpoch
        ) { [weak self] allowed in
            guard allowed.boolValue,
                  let self = self,
                  let eventId = eventId,
                  let accountId = accountId,
                  !eventId.isEmpty,
                  !accountId.isEmpty,
                  boundaryEpoch > 0 else {
                completionHandler()
                return
            }

            self.removeDeliveredReminders(
                for: eventId,
                accountId: accountId,
                boundaryEpoch: boundaryEpoch
            )
            NotificationDeepLinkKt.publishNotificationDeepLinkEvent(
                eventId: eventId,
                occurrenceDeadlineUtcMillis: Int64(userInfo[Self.notificationOccurrenceDeadlineUtcKey] as? String ?? "") ?? 0,
                notificationAtUtcMillis: Int64(userInfo[Self.notificationAtUtcKey] as? String ?? "") ?? 0,
                semanticKey: userInfo[Self.notificationSemanticKey] as? String,
                accountId: accountId,
                boundaryEpoch: boundaryEpoch
            )
            completionHandler()
        }
    }

    private func handleSyncTask(_ task: BGAppRefreshTask) {
        let execution = BackgroundSyncExecution(task: task) { [weak self] in
            self?.scheduleNextSync() ?? false
        }
        task.expirationHandler = {
            execution.expire()
        }
        execution.start()
    }

    private func scheduleNextSyncIfActiveBoundary() {
        NotificationBoundaryHelper.shared.runWithinActiveBoundary(
            onActive: { [weak self] _, _ in
                _ = self?.scheduleNextSync()
            },
            onInactive: {
                BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: Self.syncTaskIdentifier)
            }
        )
    }

    private func scheduleNextSyncForForegroundBoundary() {
        NotificationBoundaryHelper.shared.runWithinForegroundBoundary(
            onActive: { [weak self] _, _ in
                _ = self?.scheduleNextSync()
            },
            onInactive: {
                BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: Self.syncTaskIdentifier)
            }
        )
    }

    @discardableResult
    private func scheduleNextSync() -> Bool {
        let request = BGAppRefreshTaskRequest(identifier: Self.syncTaskIdentifier)
        request.earliestBeginDate = Date(timeIntervalSinceNow: 2 * 60 * 60) // 2 hours
        do {
            try BGTaskScheduler.shared.submit(request)
            return true
        } catch {
            backgroundSyncLogger.error("Failed to schedule background sync task: \(error.localizedDescription, privacy: .public)")
            return false
        }
    }

    private func eventId(for notification: UNNotification) -> String? {
        notification.request.content.userInfo[Self.notificationEventIdKey] as? String
    }

    private func accountId(for notification: UNNotification) -> String? {
        notification.request.content.userInfo[Self.notificationAccountIdKey] as? String
    }

    private func boundaryEpoch(for notification: UNNotification) -> Int64 {
        Int64(notification.request.content.userInfo[Self.notificationBoundaryEpochKey] as? String ?? "") ?? 0
    }

    private func notificationBelongsToBoundary(
        _ notification: UNNotification,
        expectedEventId: String,
        expectedAccountId: String,
        expectedBoundaryEpoch: Int64
    ) -> Bool {
        NotificationDeepLinkKt.notificationOwnershipMatches(
            eventId: eventId(for: notification),
            accountId: accountId(for: notification),
            boundaryEpoch: boundaryEpoch(for: notification),
            expectedEventId: expectedEventId,
            expectedAccountId: expectedAccountId,
            expectedBoundaryEpoch: expectedBoundaryEpoch
        )
    }

    private func removeDeliveredReminders(
        for eventId: String,
        accountId: String,
        boundaryEpoch: Int64,
        keepingIdentifier: String? = nil
    ) {
        UNUserNotificationCenter.current().getDeliveredNotifications { [weak self] notifications in
            guard let self = self else { return }
            let identifiers = notifications.compactMap { notification -> String? in
                guard self.notificationBelongsToBoundary(
                    notification,
                    expectedEventId: eventId,
                    expectedAccountId: accountId,
                    expectedBoundaryEpoch: boundaryEpoch
                ) else { return nil }
                guard notification.request.identifier != keepingIdentifier else { return nil }
                return notification.request.identifier
            }
            guard !identifiers.isEmpty else { return }
            UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: identifiers)
        }
    }

    private func removeOlderDeliveredRemindersPerEvent(accountId: String, boundaryEpoch: Int64) {
        UNUserNotificationCenter.current().getDeliveredNotifications { [weak self] notifications in
            guard let self = self else { return }

            var newestByOwnership: [DeliveredReminderOwnership: UNNotification] = [:]
            var identifiersToRemove: [String] = []

            for notification in notifications {
                guard let eventId = self.eventId(for: notification) else { continue }
                guard self.notificationBelongsToBoundary(
                    notification,
                    expectedEventId: eventId,
                    expectedAccountId: accountId,
                    expectedBoundaryEpoch: boundaryEpoch
                ) else { continue }
                let ownership = DeliveredReminderOwnership(
                    eventId: eventId,
                    accountId: accountId,
                    boundaryEpoch: boundaryEpoch
                )
                guard let newest = newestByOwnership[ownership] else {
                    newestByOwnership[ownership] = notification
                    continue
                }

                if notification.date > newest.date {
                    identifiersToRemove.append(newest.request.identifier)
                    newestByOwnership[ownership] = notification
                } else {
                    identifiersToRemove.append(notification.request.identifier)
                }
            }

            guard !identifiersToRemove.isEmpty else { return }
            UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: identifiersToRemove)
        }
    }
}

private struct DeliveredReminderOwnership: Hashable {
    let eventId: String
    let accountId: String
    let boundaryEpoch: Int64
}

@main
struct iOSApp: App {
    @Environment(\.scenePhase) private var scenePhase
    @UIApplicationDelegateAdaptor(AppDelegate.self) var delegate

    var body: some Scene {
        WindowGroup {
            ContentView()
                .onOpenURL { url in
                    handleOpenTasksURL(url)
                }
        }
        .onChange(of: scenePhase, initial: true) { _, phase in
            switch phase {
            case .active:
                delegate.handleDidBecomeActive()
            case .inactive, .background:
                delegate.handleWillResignActive()
            @unknown default:
                break
            }
        }
    }
}
