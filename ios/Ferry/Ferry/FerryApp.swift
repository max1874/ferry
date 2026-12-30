import SwiftUI
import UIKit
import UserNotifications

@main
struct FerryApp: App {
    @UIApplicationDelegateAdaptor(FerryAppDelegate.self) private var appDelegate
    @State private var model: AppModel
    @Environment(\.scenePhase) private var scenePhase

    init() {
        let model = AppModel(shareFile: ShareConnection.location, outbox: .shared)
        ShareOutbox.shared.onSettled { Task { @MainActor in model.sharesSettled() } }
        _model = State(initialValue: model)
        // A notification tap can arrive before any view exists (a launch from the notification).
        FerryAppDelegate.model = model
    }

    var body: some Scene {
        let refreshing = model // The background task closure is Sendable: it captures the model, not the app.
        WindowGroup {
            RootView(model: model)
                .ferryTextLimit()
                .onChange(of: scenePhase, initial: true) { _, phase in
                    model.setActive(phase == .active)
                    if phase == .background { model.didBackground() }
                    model.notificationScene(active: phase == .active, background: phase == .background)
                }
                .onChange(of: model.localLock.locked) { _, locked in
                    if !locked && scenePhase == .active { model.setActive(true) }
                }
                // Notifications: iOS is asked only after an explicit action, and a tapped timeline opens once the chat can switch.
                .onChange(of: model.notificationPermissionWanted) { Task { await model.requestNotificationAccess() } }
                .onChange(of: model.notificationRouteState) { model.resolveNotificationRoute() }
        }
        // Opportunistic checks; iOS decides when (and whether) this runs, and SwiftUI cancels it on expiry.
        .backgroundTask(.appRefresh(FerryBackgroundRefresh.identifier)) {
            await refreshing.backgroundRefresh()
        }
    }
}

/// Lets banners show while Ferry is open and hands a tapped notification's timeline to the model.
final class FerryAppDelegate: NSObject, UIApplicationDelegate, UNUserNotificationCenterDelegate {
    static var model: AppModel?

    func application(_ application: UIApplication,
                     didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil) -> Bool {
        UNUserNotificationCenter.current().delegate = self
        return true
    }

    /// iOS started the app because uploads from the share sheet ended.
    func application(_ application: UIApplication, handleEventsForBackgroundURLSession identifier: String,
                     completionHandler: @escaping () -> Void) {
        nonisolated(unsafe) let done = completionHandler // Called once, on the main queue.
        ShareOutbox.shared.wake(identifier) { done() }
    }

    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification,
                                            withCompletionHandler completionHandler: @escaping @Sendable (UNNotificationPresentationOptions) -> Void) {
        // The extension cannot know that the app is on screen, where it says the same itself.
        guard notification.request.identifier != ShareOutbox.notification else {
            completionHandler([])
            Task { @MainActor in FerryAppDelegate.model?.showShareOutcomes() }
            return
        }
        completionHandler([.banner, .list, .sound])
    }

    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse,
                                            withCompletionHandler completionHandler: @escaping @Sendable () -> Void) {
        let info = response.notification.request.content.userInfo
        let origin = info[NotifyNotice.originKey] as? String
        let timeline = info[NotifyNotice.timelineKey] as? String
        let opened = response.actionIdentifier == UNNotificationDefaultActionIdentifier
        completionHandler()
        guard opened, let origin, let timeline else { return }
        Task { @MainActor in FerryAppDelegate.model?.openNotification(origin: origin, timeline: timeline) }
    }
}
