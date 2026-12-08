import UIKit
import Shared
import FirebaseCore
import FirebaseMessaging

/// Push notifications through Firebase Cloud Messaging (the server's expiry reminders).
///
/// Notification display and taps are handled by the shared Kotlin UNUserNotificationCenter delegate
/// (IosNotificationDelegate), so Firebase's method swizzling is disabled in Info.plist
/// (FirebaseAppDelegateProxyEnabled = NO) and the APNs token is handed to Firebase here.
class AppDelegate: NSObject, UIApplicationDelegate, MessagingDelegate {
    func application(
        _ application: UIApplication,
        didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil
    ) -> Bool {
        guard Bundle.main.path(forResource: "GoogleService-Info", ofType: "plist") != nil else {
            print("DocTrack: GoogleService-Info.plist is missing; push notifications are off.")
            return true
        }
        FirebaseApp.configure()
        Messaging.messaging().delegate = self
        application.registerForRemoteNotifications()
        return true
    }

    func application(_ application: UIApplication, didRegisterForRemoteNotificationsWithDeviceToken deviceToken: Data) {
        Messaging.messaging().apnsToken = deviceToken
    }

    func application(_ application: UIApplication, didFailToRegisterForRemoteNotificationsWithError error: Error) {
        // Usually: no Apple team selected, or the provisioning profile lacks the Push Notifications capability.
        print("DocTrack: APNs registration failed: \(error.localizedDescription)")
    }

    /// Pushes with `content-available`, also while the app is in the background.
    func application(
        _ application: UIApplication,
        didReceiveRemoteNotification userInfo: [AnyHashable: Any],
        fetchCompletionHandler completionHandler: @escaping (UIBackgroundFetchResult) -> Void
    ) {
        Messaging.messaging().appDidReceiveMessage(userInfo)
        PushBridgeKt.onRemoteNotification(userInfo: userInfo) { synced in
            completionHandler(synced.boolValue ? .newData : .noData)
        }
    }

    // MARK: MessagingDelegate

    /// Called at every launch with the current token, and again whenever Firebase rotates it.
    func messaging(_ messaging: Messaging, didReceiveRegistrationToken fcmToken: String?) {
        guard let token = fcmToken else { return }
        #if DEBUG
        print("DocTrack: FCM token: \(token)") // for test messages from the Firebase console
        #endif
        PushBridgeKt.onPushToken(token: token)
    }
}
