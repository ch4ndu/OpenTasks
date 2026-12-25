# OpenTasks

A cross-platform task management app built with **Kotlin Multiplatform** and **Compose Multiplatform**, featuring Eisenhower Matrix prioritization to help you focus on what truly matters. Inspired by [TickTick](https://ticktick.com).

**Current release:** 1.2.0

Version 1.2.0 adds backend-free Local-only startup, bounded Quick Add, hardened import/share and process boundaries, bounded recurrence projection, and release-safe diagnostics and dependencies.

Reimagined Calendar keeps a stable Day hour gutter and offers full-day access from Week overflow and the Month agenda. Notes library search closes with system Back.

## Note
This project is built collaboratively with AI assistance (Claude Code). The code is reviewed, iterated on, and guided by me at every step — not auto-generated and dumped. Architecture decisions, feature design, and quality standards are human-driven; AI accelerates the implementation.

## Screenshots

<details>
<summary>View screenshots</summary>

<br>

**Core Screens**

<p>
  <img src="screenshots/matrix_dark.png" alt="Eisenhower Matrix" width="250">
  <img src="screenshots/tasklist_light.png" alt="Task List (Light)" width="250">
  <img src="screenshots/tasklist_dark.png" alt="Task List (Dark)" width="250">
  <img src="screenshots/notes_dark.png" alt="Notes" width="250">
  <img src="screenshots/settings_dark.png" alt="Settings" width="250">
</p>

**Calendar Views**

<p>
  <img src="screenshots/calendar_month_dark.png" alt="Month View" width="250">
  <img src="screenshots/calendar_week_light.png" alt="Week View (Light)" width="250">
  <img src="screenshots/calendar_week_dark.png" alt="Week View (Dark)" width="250">
  <img src="screenshots/three_day_light.png" alt="3-Day View (Light)" width="250">
  <img src="screenshots/three_day_dark.png" alt="3-Day View (Dark)" width="250">
  <img src="screenshots/calendar_year_light.png" alt="Year View (Light)" width="250">
  <img src="screenshots/calendar_year_dark.png" alt="Year View (Dark)" width="250">
  <img src="screenshots/calendar_options.png" alt="Calendar Options" width="250">
</p>

**Countdowns & Import**

<p>
  <img src="screenshots/countdown_dark.png" alt="Countdown" width="250">
  <img src="screenshots/create_countdown.png" alt="Create Countdown" width="250">
  <img src="screenshots/import_calendar.png" alt="Import Calendar" width="250">
  <img src="screenshots/import_ics.png" alt="Import ICS" width="250">
</p>

</details>

## Platforms

| Android | iOS | Desktop (JVM) |
|---------|-----|----------------|
| API 26+ (Android 8.0) | arm64 + Simulator | Linux, macOS, Windows |

## Documentation

See [docs/README.md](docs/README.md) for feature behavior and technical design notes.

## Features

### Interface choice
- **Classic or Reimagined** — Choose the interface in Settings → Appearance. Classic is the default; the choice is saved on this installation. Both interfaces use the same tasks, notes, countdowns, accounts, and sync.
- **Reimagined layouts** — Adaptive navigation, consistent Material topbars without repeated root-tab titles, a Notes writing workspace, an all-list Matrix including completed tasks, original Week and three-day Calendar layouts with a date picker and overlap lanes, and responsive Countdown screens. Existing theme and text-size preferences apply to both interfaces.

### Task Management
- **Eisenhower Matrix** — Visualize tasks across four priority quadrants (Urgent & Important, Not Urgent & Important, Urgent & Unimportant, Not Urgent & Unimportant)
- **Task Lists** — Organize tasks into custom categories (default "Inbox" included)
- **Quick Add** — Capture a title with bounded offline English date, time, and recurrence phrases, review removable inference chips, or choose the full editor
- **Habits** — Track daily habits on a weekly grid, including habits completed several times a day
- **Recurring Tasks** — Daily, weekly, monthly, yearly, or every weekday with configurable intervals
- **Reminders** — Configurable notifications (days/weeks/months before deadline), plus duration and date-based reminders
- **Tags** — Color-coded tags for flexible cross-category organization
- **Soft Deletes** — Non-destructive deletion with sync-safe tracking

The current source also includes Weekly review, a retained Completion logbook, bulk list/priority/Shortlist actions, and links between notes and tasks. This checkout supports locally configured Firebase and PocketBase sync. The release number above refers to the last published version.

### Calendar
- **6 Calendar Views** — Year, month, week, 3-day, day, and list views
- **Calendar Import** — Import events directly from your device calendar with configurable date range
- **ICS Import** — Choose and import standard `.ics` calendar files on Android, iOS, and Desktop
- **CSV Import** — Choose and import TickTick-format CSV files on Android, iOS, and Desktop
- **All-Day Events** — Full support for all-day and multi-day events

### Notes
- **Rich Notes** — Create, edit, and delete notes with title and content

### Countdowns
- **Event Countdowns** — Track days until (or since) important dates
- **Countdown Types** — Holiday, Birthday, Anniversary, and general Countdown
- **Count Up Mode** — Switch between counting down to a date or counting up from a past date
- **Smart List Visibility** — Configure when countdowns appear in the Countdowns tab (on the day, 3/7 days early, always, or hidden)
- **Countdown Reminders** — Schedule notifications at 9:00 AM local time on the effective date or configurable days before it
- **Recurring Countdowns** — Project the effective occurrence and continue reminders on daily, weekly, monthly, yearly, or weekday schedules

### Sync & Data
- **Local-Only Mode** — Use the complete local task app without configuring a backend
- **Optional Firebase or PocketBase sync** — Sign in with a pre-created account to sync tasks, images, categories, notes, countdowns, tags, task-tag assignments and completion history.
- **Automatic sync** — Authenticated devices refresh on resume and after writes. Manual sync is available in Settings.
- **Connect a local library** — Upload only to an empty account. A populated account and your local library stay separate.
- **Review changes** — Resolve competing task edits or save a deleted task’s draft as a new task.
- **Clear Local Data** — Reset option available in Settings
- **CSV / ICS Export** — Export all tasks to a user-chosen file on Android, iOS, and Desktop

### Platform & UI
- **Cross-Platform** — Android, iOS, and Desktop (JVM) from a single codebase
- **Material Design 3** — Modern theming with custom color palette and typography
- **Dark / Light / System Theme** — Configurable in Settings
- **Responsive Layout** — Adapts to compact, medium, and expanded screen sizes
- **Android Widgets** — Home screen widgets for quick task access

## Tech Stack

| Layer | Technology |
|-------|-----------|
| UI | Compose Multiplatform + Material 3 |
| State | Per-screen ViewModels with StateFlow |
| Database | Room + BundledSQLiteDriver |
| DI | Koin |
| Navigation | AndroidX Navigation 3 |
| Date/Time | kotlinx-datetime |

## Building & Running

**Prerequisites:** JDK 17, Android Studio with Android SDK 37 (for Android), Xcode (for iOS). Both JVM modules pin
the JDK 17 toolchain; the Gradle 9.4.1 wrapper distribution is checksum-verified.

```bash
# Quick compile check
./gradlew :composeApp:compileKotlinJvm

# Android
./gradlew :androidApp:assembleDebug

# Desktop
./gradlew :composeApp:run
```

### Android Release Signing

`:androidApp:assembleRelease` enables R8 minification and resource shrinking. With no release
signing inputs it uses the Android debug signing key as a local/test convenience, not a production
certificate. Provide all four inputs through nonblank Gradle properties or environment variables
to configure external production signing; a partial tuple fails during configuration and reports
only the missing input names.

| Gradle property | Environment fallback |
|---|---|
| `opentasks.android.signing.storeFile` | `OPENTASKS_ANDROID_KEYSTORE_PATH` |
| `opentasks.android.signing.storePassword` | `OPENTASKS_ANDROID_KEYSTORE_PASSWORD` |
| `opentasks.android.signing.keyAlias` | `OPENTASKS_ANDROID_KEY_ALIAS` |
| `opentasks.android.signing.keyPassword` | `OPENTASKS_ANDROID_KEY_PASSWORD` |

Keystore paths may be absolute or relative to `androidApp/`; keep local signing files out of Git.

### Bundle a macOS Release

Use JDK 17 or newer, Python 3 and the Xcode Command Line Tools. Packaging gives
the shared Java launcher an OpenTasks-specific UUID so macOS can distinguish the
app from other Java apps when applying Local Network permissions.

```bash
./gradlew :composeApp:packageReleaseDmg
```

The DMG is written to `composeApp/build/compose/binaries/main-release/dmg/`. The bundle targets the
architecture of the Mac and JDK used to build it. Its package name, version, icon, and release
ProGuard configuration come from `composeApp/build.gradle.kts`.

The launcher helper renews only ad hoc app signatures. The DMG is unsigned and
unnotarized. For Developer ID distribution, set the launcher UUID before signing
with the certificate and notarizing the package.

For **iOS**, open `iosApp/iosApp.xcodeproj` in Xcode and build the `iosApp` scheme. The minimum
deployment target remains iOS 18.2.

## Project Structure

```
androidApp/src/main/
├── AndroidManifest.xml     # Application identity and Android components
├── kotlin/.../             # Launcher, receivers, sync worker, widgets
└── res/                    # App icons, strings, styles, and widget resources

composeApp/src/
├── commonMain/          # Shared UI, data, domain, DI
│   ├── kotlin/.../
│   │   ├── App.kt              # Entry point & navigation
│   │   ├── viewmodel/          # Per-screen ViewModels + AppViewModel
│   │   ├── data/
│   │   │   ├── model/          # Task, Category, Note, Countdown, Tag, etc.
│   │   │   ├── database/       # Room database & converters
│   │   │   ├── dao/            # Data access objects
│   │   │   ├── repository/     # Repository interfaces & implementations
│   │   │   ├── sync/           # Shared sync adapters and provider clients
│   │   │   └── extensions/     # Date/time utilities
│   │   ├── domain/
│   │   │   ├── usecase/        # Read operations (task/, note/, settings/, etc.)
│   │   │   └── action/         # Write operations (task/, note/, settings/, etc.)
│   │   ├── di/                 # Koin modules
│   │   └── ui/
│   │       ├── screens/        # One composable per screen
│   │       │   └── calendar/   # Calendar view variants
│   │       └── theme/          # Colors, typography, dimensions
│   └── composeResources/       # Drawables, strings
├── androidMain/         # Android actual implementations and DB builder
├── iosMain/             # iOS DB builder, MainViewController
└── jvmMain/             # Desktop DB builder, main entry point
```

Platform-specific code uses Kotlin's `expect`/`actual` pattern and is kept to a minimum.

## Architecture

- **Repository pattern** wraps Room DAOs for data access
- **UseCase / Action pattern** — reads via UseCase classes (return `Flow`), writes via Action classes
- **Per-screen ViewModels** — `MatrixViewModel`, `TaskListViewModel`, `CalendarViewModel`, `NoteViewModel`, `CountdownViewModel`, plus `AppViewModel` for shared operations
- **Active-cache epoch lifecycle** — local-only and authenticated ViewModels/asynchronous mutations are cleared or rejected when the active owner/epoch boundary changes
- **UTC storage** — dates stored as UTC epoch millis in the database, converted to local time in the repository layer
- **Derived StateFlows** — filtering, sorting, and grouping happen in UseCases/ViewModels, not in composables
- **Strong skipping** — Compose compiler handles recomposition skipping; no manual `@Immutable` annotations needed
- **Optional authenticated sync** — Room stores pending work. One installation connects to one account at a time. Both providers use shared Ktor clients and the same conflict handling.

## Optional sync

**Get started** keeps your library on this device. Choose **Connect a backend** on Welcome or under **Settings → Sync** to connect an account. Every build accepts the same settings. A change of country does not change them. Your provider must be reachable from that network.

- **Firebase** — Enter your project ID, Web API key and default storage bucket, or import client JSON. Check the values before you continue. See [Firebase setup](docs/runbooks/firebase-verification.md) for the rules, billing and example file.
- **PocketBase** — Enter a trusted HTTPS server address and select **Test connection**. For a private or loopback IP such as `http://192.168.1.10:8090`, read the warning and select **Allow HTTP for this server** first. HTTP exposes credentials and synced data to interception. The [fresh OpenTasks server package](docs/runbooks/pocketbase-setup.md) is required.

Use an existing email and password supplied by the operator. From a local library, confirm the destination and counts before uploading. An account containing data stays separate. To change providers, finish pending work, sync and sign out online.

Keep older installations intact. There is no transfer from legacy PocketBase or between providers. Room upgrades to version 18. Never open an upgraded library with an older binary. See [sync and recovery](docs/features/common/sync-and-storage.md), [interrupted uploads](docs/runbooks/firebase-import-recovery.md) and the [release checklist](docs/runbooks/sync-provider-verification.md).

## License

This project is licensed under the [GNU General Public License v3.0](LICENSE).
