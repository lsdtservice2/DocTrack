# DocTrack — Never Miss a Renewal.

Version 1.0 · Offline-first document expiry & renewal reminder app for **Android and iOS**,
built with Kotlin Multiplatform and Compose Multiplatform.

Users sign in to a DocTrack account (backend: `DocTrackApi`, Go + MongoDB). The app always works from
its local database, so it is fully usable offline, and syncs documents, categories and attachments
with the server whenever it can reach it. Reminders, renewal history and settings stay on the device.

## Features

* Track documents (passport, licence, insurance, …) with categories, notes and attachments
  (photos, PDFs, files).
* Dashboard with expired / expiring-soon / valid counts and upcoming renewals.
* Calendar view with **AD and BS (Bikram Sambat)** date display and input.
* Configurable reminders delivered as local notifications.
* One-tap renewal that keeps a full renewal history.
* ZIP backup & restore with integrity checks.
* English and Nepali UI.
* Optional biometric / device-credential app lock.
* Account sign-in with two-way sync across devices (works offline, syncs when connected).

## Stack (stable versions only)

Kotlin 2.4.21 · Compose Multiplatform 1.12.2 · Material 3 1.9.0 · SQLDelight 2.4.1 · Koin 4.2.2 ·
kotlinx-coroutines 1.11.0 · kotlinx-datetime 0.8.0 · kotlinx-serialization 1.13.0 ·
Ktor client 3.6.2 (OkHttp on Android, Darwin on iOS) · Navigation Compose 2.10.0 · AGP 9.5.1 · Gradle 9.9.2

All versions are managed in [`gradle/libs.versions.toml`](gradle/libs.versions.toml).

| Platform | Minimum      | Target / Compile |
|----------|--------------|------------------|
| Android  | API 24 (7.0) | API 37           |
| iOS      | 18.2         | arm64 device + arm64 simulator |

## Requirements

* JDK 21 (the Gradle daemon toolchain is pinned to Azul 21 via `gradle/gradle-daemon-jvm.properties`;
  app bytecode targets JVM 11)
* Android Studio (recent stable) with Android SDK 37
* For iOS: a Mac with Xcode 16+ and the Kotlin Multiplatform plugin

## Project layout

```
shared/src/commonMain/kotlin/com/logisparktech/doctrack/
  app/            App.kt, navigation/, theme/, AppLockGate
  core/           calendar/ (exact AD<->BS), datetime/, localization/ (EN/NE), storage/ (ZIP),
                  notification/ (planner + sync), platform/ (expect pickers), database/, common/
  data/           repository/ (SQLDelight), mapper/, backup/,
                  remote/ (Ktor API client + DTOs), sync/ (SyncManager, session, account)
  domain/         model/, repository/, usecase/
  feature/        auth (sign in / register), account (Settings → Account), dashboard, documents,
                  document_details, add_document, calendar, reminders, renewal, settings, categories,
                  backup, attachments
  di/             Koin modules
shared/src/commonMain/sqldelight/   schema (.sq), migrations (.sqm) + databases/N.db snapshots for migration checks
shared/src/androidMain/             AlarmManager notifications, boot restore, pickers, FileProvider, BiometricPrompt
shared/src/iosMain/                 UNUserNotificationCenter, PHPicker/UIDocumentPicker, share sheet, LocalAuthentication
shared/src/commonTest/              AD/BS conversion, expiry & reminder rules, ZIP integrity
shared/src/androidHostTest/         database cascades, renewal history, backup/restore round-trip, sync
androidApp/                         Application + MainActivity
iosApp/                             SwiftUI host (calls initDocTrack() at launch)
```

> The module is still called `shared` (rather than `composeApp`) to keep the existing project setup intact.

## Local database

All app data is stored in an on-device **SQLite** database file named `doctrack.db`, accessed through
**[SQLDelight](https://github.com/sqldelight/sqldelight) 2.4.1** (`app.cash.sqldelight`).

### Packages used

| Package | Where | Purpose |
|---------|-------|---------|
| `app.cash.sqldelight` (Gradle plugin) | build | Generates the type-safe `DocTrackDatabase` Kotlin API from the `.sq` files |
| `app.cash.sqldelight:android-driver` | `androidMain` | `AndroidSqliteDriver`: uses Android's built-in SQLite |
| `app.cash.sqldelight:native-driver` | `iosMain` | `NativeSqliteDriver`: uses iOS's system SQLite (via SQLiter) |
| `app.cash.sqldelight:coroutines-extensions` | `commonMain` | `asFlow()` / `mapToList()`: queries become `Flow`s so the UI updates automatically |
| `app.cash.sqldelight:sqlite-driver` | `androidHostTest` | JDBC in-memory SQLite for running database tests on the JVM |

### Why SQLDelight

* **Kotlin Multiplatform support.** One schema and one set of queries live in `commonMain` and are shared
  by Android and iOS. Only the small driver factory (`DatabaseDriverFactory`) is platform-specific.
* **SQL first, type-safe Kotlin out.** Tables and queries are written in plain SQL (`.sq` files), and
  SQLDelight generates Kotlin data classes and query functions. Bad SQL, wrong column names and type
  mismatches are caught **at compile time**, not at runtime.
* **Uses the platform's own SQLite.** There's no extra native engine to bundle, so the app stays small, and
  SQLite is proven, transactional and fully offline. That suits an offline-first app.
* **Reactive queries.** With the coroutines extensions, dashboard, list and calendar screens observe
  queries as `Flow`s and refresh whenever data changes.
* **Real relational features.** Foreign keys (`ON DELETE CASCADE` / `RESTRICT`), unique indexes and
  transactions keep documents, reminders, attachments and history consistent. Backup restore runs in a
  single transaction.
* **Safe schema evolution.** `verifyMigrations = true`, and schema snapshots (`databases/1.db` … `3.db`) let
  Gradle check future migrations against the shipped schema.

### Schema

Defined in `shared/src/commonMain/sqldelight/com/logisparktech/doctrack/db/`:

| Table | File | Contents |
|-------|------|----------|
| `DocumentCategories` | `DocumentCategory.sq` | Category name, icon, colour. 14 default categories are seeded (passport, driving licence, citizenship, insurance, …) |
| `Documents` | `Document.sq` | Name, number, category, issuing authority, issue/expiry/renewal dates, notes, archive flag |
| `DocumentReminders` | `DocumentReminder.sq` | "Days before expiry" reminders per document (unique per document + day) |
| `DocumentAttachments` | `DocumentAttachment.sq` | Metadata and relative path of attached files |
| `RenewalHistory` | `RenewalHistory.sq` | Previous and new issue/expiry dates recorded on each renewal |
| `AppSettings` | `AppSettings.sq` | Single row: language, calendar type (AD/BS), theme, default reminder days, warning threshold, reminder hour, biometric lock |
| `AuthSession` | `AuthSession.sq` | Single row: server address, signed-in account, API token, last sync time |
| `SyncTombstones` | `SyncTombstone.sq` | Server records deleted on this device that still have to be deleted on the server |

Categories, documents and attachments also carry `remoteId` (the server's id) and a `dirty` flag
(changed since the last push). Migration `2.sqm` adds these to existing installs.

Relationships: deleting a document cascades to its reminders, attachments and renewal history. A
category that still has documents can't be deleted (`RESTRICT`).

### Storage details

* **Foreign keys are switched on explicitly** on both platforms (SQLite leaves them off by default):
  `setForeignKeyConstraintsEnabled(true)` on Android and `foreignKeyConstraints = true` on iOS.
* **Dates** are stored as ISO-8601 `TEXT` (`yyyy-MM-dd`, Gregorian) so they sort and index correctly.
  Timestamps (`createdAt`, `updatedAt`) are epoch-millis `INTEGER`s.
* **Attachment files are not stored in the database.** They are copied into an app-private `attachments/`
  folder, and the table keeps only their relative path. This keeps the database small and fast.
* **Location**: the app's private data directory (Android `databases/`, iOS app sandbox). No other app,
  and no cloud backup, can read it.

## Key behaviours

* **Status is always computed** from the expiry date and the configurable "expiring soon" threshold.
* **Dates are stored as ISO Gregorian dates** and converted for display/input. BS conversion uses a
  month-length table (BS 1970–2090 ≈ AD 1913–Apr 2034) cross-checked against two independent datasets;
  dates outside that range are shown in AD.
* **Reminders**: any change to documents, reminders or settings triggers an idempotent re-plan that
  replaces all pending notifications (no duplicates). Android uses doze-friendly inexact alarms and
  restores them after reboot/update/time change. iOS schedules the soonest 60 (system limit is 64).
* **Renewal** writes a `RenewalHistory` row with the previous dates before updating the document.
* **Backup** is a ZIP (manifest with CRC-32 per file + `data.json` + attachments). Restore validates
  everything first, asks for confirmation, writes a safety copy of current data, then replaces data in
  one transaction.
* **Security**: app-private storage (iOS: complete file protection, excluded from iCloud backup;
  Android: `allowBackup=false`), optional biometric/device-credential lock.

## Backend sync

The app talks to the DocTrack API (`/api/v1`, see its `/api/v1/docs`) at
`ApiConfig.DEFAULT_SERVER_URL` (currently the LAN server `http://192.168.1.222:1234/api/v1`). The address is
not shown or editable in the app: change the constant before a release build.

* **Sign-in is required at launch.** After that, every screen reads and writes the local database, so
  the app works the same offline. If the server rejects the token (expired), the sign-in screen
  returns; local data is kept and syncs once the same account signs in again.
* **When it syncs**: right after sign-in, ~2 s after any local change, when the app comes to the
  foreground, every 5 minutes while open, and from **Settings → Account → Sync now**.
* **What syncs**: categories, documents and attachments, both ways. Reminders, renewal history and
  settings have no server API and stay on the device (pulled documents get this device's default
  reminders).
* **Conflicts**: a local change that hasn't been pushed yet wins; otherwise the server's version
  replaces the local one. A document edited here but deleted elsewhere is created again.
* **Categories**: built-ins are matched to the server's default categories by name (e.g. *Passport*);
  built-ins the server doesn't have are created as the user's own categories the first time a document
  uses them.
* **Attachments**: uploaded only if the server accepts them (JPEG, PNG, WebP, PDF, ≤ 20 MB, content
  checked); other files stay on the device. Downloads use the server's short-lived signed URLs.
* **Accounts**: data from before the first sign-in is uploaded to that account. Signing out pushes
  pending changes and then removes the account's data from the device. Signing in as a different
  account clears the previous account's data first.
* **Plain HTTP** is allowed for the LAN server (`network_security_config.xml`, iOS
  `NSAllowsLocalNetworking`). Use HTTPS and tighten both before shipping with a public server.

## Push notifications (FCM)

The DocTrack API sends the expiry reminders as Firebase Cloud Messaging pushes (API docs:
`/api/v1/docs`, tag *Notifications*). Which side reminds depends on the session:

* **Signed in**: the server reminds, on every device of the account, and the app schedules no local
  reminders (so nothing arrives twice). The schedule is per account: Settings → *Default reminders*
  (at most 10 days; none = off) and *Reminder time*, plus the device's time zone, kept in
  `/notifications/settings`. On sign-in an account's saved schedule replaces this device's; a new
  account gets this device's. Per-document reminders are not used, and documents with renewal in
  progress get none (both server rules). Tapping a reminder opens the document, pulling it first if
  this device does not have it yet.
* **Signed out**: reminders are scheduled on the device as before, per document, and work offline.

Firebase project: `doctrack-57fe1`. Both apps are registered as `com.logisparktech.doctrack`.

### Setup

Already in the repo: `androidApp/google-services.json`, `iosApp/iosApp/GoogleService-Info.plist`, the
`firebase-ios-sdk` Swift package (FirebaseCore + FirebaseMessaging) on the `iosApp` target, the Push
Notifications entitlement (`iosApp/iosApp/iosApp.entitlements`) and Background Modes → *Remote
notifications*. Without `google-services.json` the Android app still builds, just without push.

Still to do once:

1. **Apple team**: set `TEAM_ID` in `iosApp/Configuration/Config.xcconfig` (a paid Apple developer team;
   free teams cannot use push). Xcode's automatic signing then adds Push to the App ID.
2. **APNs key**: Apple Developer → Keys → create a key with *Apple Push Notifications service*, download
   the .p8, and upload it in Firebase → Project settings → Cloud Messaging → Apple app configuration
   (with the Key ID and Team ID). Without it iOS gets no pushes.
3. **Test** from Firebase → Messaging → *Send test message* with the device's FCM token. Debug builds log
   it: Logcat tag `DocTrackPush` on Android, the Xcode console on iOS. Use a real iPhone.

### App side

* `core/push/Push.kt` (shared): `PushTokenStore`, `PushRegistrar` (registers the token after sign-in and
  on token rotation; retries while offline; removes it on sign-out) and `PushMessageHandler` (opens
  reminders by server document id).
* `core/notification/AccountReminderSettings.kt`: keeps `/notifications/settings` and the app settings
  equal, and sends test pushes (Settings → *Send a test notification*, shown while signed in).
  `ReminderSyncService` schedules nothing while signed in.
* Android: `DocTrackMessagingService` and the notification channel `doctrack_alerts` (also the FCM
  default channel) in `androidMain/platform/AndroidPush.kt`.
* iOS: `iosApp/iosApp/AppDelegate.swift` (Firebase + APNs token) calls `PushBridge.kt`; taps and
  foreground pushes go through the shared `IosNotificationDelegate`. Firebase method swizzling is off
  (`FirebaseAppDelegateProxyEnabled = NO`).

### API used

| Call | When |
|---|---|
| `POST /notifications/devices` `{token, platform}` | After sign-in and on every token rotation. |
| `DELETE /notifications/devices` `{token}` | On sign-out. |
| `GET` / `PATCH /notifications/settings` | On sign-in / app start, and after each change of the reminder settings. |
| `POST /notifications/test` | Settings → *Send a test notification*. |

Push data (strings): `type` = `DOCUMENT_EXPIRY` (with `documentId`, `expiryDate`, `daysLeft`) or `TEST`.
The reminder text comes from the server.

## Getting started

```bash
git clone <repo-url>
cd DocTrack
```

Android Studio creates `local.properties` (pointing at your Android SDK) on first sync. It is
machine-specific and git-ignored — don't commit it.

### Android

```bash
./gradlew :androidApp:assembleDebug      # build a debug APK
./gradlew :androidApp:installDebug       # build and install on a connected device/emulator
```

On Windows use `gradlew.bat` instead of `./gradlew`. The APK is written to
`androidApp/build/outputs/apk/debug/`.

### iOS

1. Open `iosApp/iosApp.xcodeproj` in Xcode on a Mac.
2. Set your `TEAM_ID` in `iosApp/Configuration/Config.xcconfig` (needed for device builds).
3. Select a simulator or device and Run. Xcode builds the `Shared` framework through Gradle automatically.

### Tests

```bash
./gradlew :shared:testAndroidHostTest     # common + Android host tests
./gradlew :shared:iosSimulatorArm64Test   # common tests on the iOS simulator (macOS only)
```

Coverage: AD/BS conversion, expiry rules, reminder planning, dashboard stats, ZIP integrity,
database cascades, renewal history, backup/restore round-trip, and sync (against an in-memory fake
of the API: push, pull, deletions, conflicts, offline, expired session, sign-out).

To run the end-to-end check against a running API (it registers a throwaway account and removes the
data it creates):

```bash
DOCTRACK_LIVE_URL=http://192.168.1.222:1234/api/v1 ./gradlew :shared:testAndroidHostTest --tests '*LiveServerSyncTest*'
```

## Release builds

Signing configuration is not committed. Keep keystores (`*.jks`, `*.keystore`) and any
`keystore.properties` outside version control — they are covered by `.gitignore`.

## Privacy

Documents, categories and attachments are sent only to the DocTrack server the user signs in to.
Reminders, renewal history and settings never leave the device. Local data and the sign-in token live
in app-private storage with OS backups disabled. Backup ZIPs leave the device only when the user
exports them.
