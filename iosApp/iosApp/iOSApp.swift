import SwiftUI
import Shared

@main
struct iOSApp: App {
    /// Push notifications (Firebase Cloud Messaging); see AppDelegate.swift.
    @UIApplicationDelegateAdaptor(AppDelegate.self) var appDelegate

    init() {
        // Start DocTrack's local database, reminder sync and notification delegate early.
        MainViewControllerKt.doInitDocTrack()
    }

    var body: some Scene {
        WindowGroup {
            ContentView()
        }
    }
}
