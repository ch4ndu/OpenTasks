[Engineering Guide](engineering/README.md) / Architecture

# OpenTasks architecture

OpenTasks shares a Compose Multiplatform application across Android, iOS and JVM Desktop. Each installation has **one active library**. Screens read from Room, and edits commit there even when the device is offline. An authenticated session can exchange changes with Firebase or PocketBase. Local use needs neither service.

For build commands and dependency versions, start with [development](engineering/development.md). For a specific feature, use the [implementation references](engineering/README.md#feature-references).

## Where the application starts

| Host | Entry point | Responsibilities |
| --- | --- | --- |
| Android | [OpenTasksApplication](../androidApp/src/main/kotlin/com/udnahc/opentasks/OpenTasksApplication.kt) and [MainActivity](../androidApp/src/main/kotlin/com/udnahc/opentasks/MainActivity.kt) | Initialize Koin with the Android context, prepare Room, refresh widgets and route intents into Compose. The application module owns the manifest, receivers, workers and Glance widgets. |
| iOS | [iOSApp.swift](../iosApp/iosApp/iOSApp.swift) and [MainViewController](../composeApp/src/iosMain/kotlin/com/udnahc/opentasks/MainViewController.kt) | SwiftUI hosts the shared UIKit controller. Swift coordinates notifications and background task completion. The share extension runs separately. |
| Desktop | [main.kt](../composeApp/src/jvmMain/kotlin/com/udnahc/opentasks/main.kt) | Acquire the per-user `.opentasks/instance.lock` before opening storage or starting Koin. Hold it for the window's lifetime. If acquisition fails, exit before startup. |

The hosts call [`initKoin`](../composeApp/src/commonMain/kotlin/com/udnahc/opentasks/di/KoinInit.kt). Koin supplies dependencies through two modules.

- [`sharedModule`](../composeApp/src/commonMain/kotlin/com/udnahc/opentasks/di/AppModule.kt) registers the database and migrations, data access objects (DAOs), repositories, sync adapters, domain operations and ViewModels. It creates one process-wide `AccountMutationGate` to serialize writes, sync and account transitions.
- Each `platformModule` provides the database builder, credential store, file storage, calendar and notification services. Ktor uses OkHttp on [Android](../composeApp/src/androidMain/kotlin/com/udnahc/opentasks/di/PlatformModule.kt) and [Desktop](../composeApp/src/jvmMain/kotlin/com/udnahc/opentasks/di/PlatformModule.kt), and Darwin on [iOS](../composeApp/src/iosMain/kotlin/com/udnahc/opentasks/di/PlatformModule.kt).

## How screens acquire a library

[App.kt](../composeApp/src/commonMain/kotlin/com/udnahc/opentasks/App.kt) starts appearance observation and account restoration. It waits for the interface preference before drawing the themed UI. Only `LocalOnly` and `Authenticated` sessions mount library navigation. Restoration, sign-in, legacy blocking, transitions and reauthentication have their own screens.

A [cache binding](../composeApp/src/commonMain/kotlin/com/udnahc/opentasks/data/auth/AccountContracts.kt) identifies the owner and a positive `boundaryEpoch`. This number distinguishes successive uses of a library, even when the same user signs in again. [The ViewModel store](../composeApp/src/commonMain/kotlin/com/udnahc/opentasks/AccountEpochViewModelStoreOwner.kt) survives configuration changes and retires on sign-out, an epoch change or host destruction. Queued actions capture their original owner and epoch. They must still match inside the mutation gate before work can proceed.

Classic and Reimagined share the same Navigation 3 stack. [Screen keys](../composeApp/src/commonMain/kotlin/com/udnahc/opentasks/navigation/Screens.kt) describe destinations. [AppNavController](../composeApp/src/commonMain/kotlin/com/udnahc/opentasks/navigation/AppNavController.kt) handles pushes, Back and tab changes. The roots are Matrix, Tasks, Calendar, Notes and Track. Track hosts [habits](features/habits.md) and [countdowns](features/countdowns.md). Editor entries own their drafts. Changing window size or layout must preserve the active entry and its exit checks.

## Trace a task from input to storage

```mermaid
flowchart LR
    Screen[Compose screen] -->|intent| VM[ViewModel]
    VM -->|write| Action[Action]
    Action --> Repo[Repository]
    Repo -->|transaction| DB[(Room)]
    DB -->|DAO Flow| Repo
    Repo -->|observable rows| Read[UseCase]
    Read --> VM
    VM -->|StateFlow| Screen
    Repo -. after commit .-> Trigger[Sync trigger]
```

For example, enter `Buy milk today` in **Quick add** and select **Add**.

1. [QuickAddTaskViewModel](../composeApp/src/commonMain/kotlin/com/udnahc/opentasks/viewmodel/QuickAddTaskViewModel.kt) captures the opening time and account. The common parser resolves the English date suffix against that fixed time. The ViewModel tracks dismissed tokens and admits one save.
2. [AddTaskAction](../composeApp/src/commonMain/kotlin/com/udnahc/opentasks/domain/action/task/AddTaskAction.kt) sets local timestamps. `TaskWriteCoordinator` normalizes the task and passes it to the repository. Updates apply a specific change to the latest stored row so a partial list row cannot overwrite an editor's data.
3. [TaskRepositoryImpl](../composeApp/src/commonMain/kotlin/com/udnahc/opentasks/data/repository/TaskRepositoryImpl.kt) converts timestamps to UTC and inserts the task. For a remote owner it records the pending edit in the same transaction. Sync scheduling and reminder maintenance follow the commit. A warning at that point can accompany a successful save. Repeating the insert would create a duplicate.
4. Room emits updated rows. [ObserveTasksForFilterUseCase](../composeApp/src/commonMain/kotlin/com/udnahc/opentasks/domain/usecase/task/ObserveTasksForFilterUseCase.kt) applies the selected filter for the local day. The list ViewModel prepares the visible rows, previews and due labels. Compose displays the result in **Today**.

The same direction applies to other screens. ViewModels inject UseCases and Actions. Screen code sends typed events and collects read-only state. It owns focus, scrolling and animation. Expensive grouping, sorting and formatting run outside composition. See [tasks and completion history](features/tasks.md), [notes and linked tasks](features/notes.md) and [screen state conventions](ai/ui.md).

## What Room keeps

[AppDatabase](../composeApp/src/commonMain/kotlin/com/udnahc/opentasks/data/database/AppDatabase.kt) opens `opentasks.db` with the bundled SQLite driver. KSP generates the Room implementations per target. The database lives in Android application storage, the iOS app's Documents directory or the Desktop user's `~/.opentasks/` directory.

[Explicit migrations](../composeApp/src/commonMain/kotlin/com/udnahc/opentasks/data/database/Migrations.kt) cover versions 1 through **19**. Version 18 added per-owner record state, pull checkpoints, task conflicts and file references. Version 19 added `habits` and `habit_checks`. Compare [exported schemas](../composeApp/schemas) when changing a table. A destructive fallback would lose local work.

- **Records and history.** Normal deletion leaves a tombstone, a row marked deleted so peers can learn of the removal. Visible queries exclude those rows. Task completion history retains snapshots even after a task changes or disappears.
- **Time.** Store instants as UTC milliseconds. Repositories convert them for local display and editing. `LocalDaySignal` refreshes date-relative views at day changes and on resume. A habit check's `day` is a calendar day key and never shifts between time zones. Repeated hours require the original instant when validating reminder actions. See [calendar projections](features/calendar.md) and [time boundaries](ai/data-sync-time.md).
- **Files.** Room stores metadata and cleanup obligations. Image bytes live in platform storage. A durable lease records a path before a write. Transfer it only after confirming the stored reference. Cleanup respects files held for conflict recovery. See [task images](features/common/attachments.md).
- **Device state.** Settings, the current binding and interrupted transition phases remain on the installation. Task exports omit parts of a library. Local database and attachment contents have no app-level encryption. Android disables app backup and device transfer. See [data limits](user-guide/managing-data.md).

## How accounts change

[AccountRepositoryImpl](../composeApp/src/commonMain/kotlin/com/udnahc/opentasks/data/auth/AccountRepositoryImpl.kt) coordinates persistent account state, active and pending credentials, and the provider session. [BackendSessionFactory](../composeApp/src/commonMain/kotlin/com/udnahc/opentasks/data/auth/BackendSession.kt) selects the provider from runtime settings. A candidate session owns its client until activation or cleanup.

| Mode | Binding and behavior |
| --- | --- |
| `LOCAL_ONLY` | Reserved local owner. **Get started** creates this binding. No provider client or network sync is needed. |
| `FIREBASE` | Project, authenticated user ID and supported schema. Saved settings also pin the Storage bucket. Authentication supplies identity, Firestore stores records and Cloud Storage holds private images. |
| `POCKETBASE_V1` | Canonical origin including scheme, server instance, user and protocol version. The [OpenTasks server package](runbooks/pocketbase-setup.md) implements conditional writes and protected files. |
| Legacy `POCKETBASE` | Evidence of an old installation. It cannot authorize the current client or an automatic upload. Preserve the original installation and see [recovery](user-guide/sync/recovery.md). |

**Open an account.** On Welcome, **Connect a backend** can open an existing account. An initial pull precedes activation. A verified remote library can reopen offline after a connectivity failure. Missing credentials or rejected authentication require recovery against the original destination.

**Upload a local library.** Under **Settings → Sync**, the app previews the destination and counts while the local library stays active. Confirmation rechecks the source, files and destination under the mutation gate. Only an empty, unclaimed account is eligible.

The app records an import ID, freezes the source and reserves the destination. [ServerSeedExecutor](../composeApp/src/commonMain/kotlin/com/udnahc/opentasks/data/sync/ServerSeedExecutor.kt) uploads and verifies records and files before activation. A lost claim returns to local use. An interrupted transfer resumes on the original device with the same ID. Empty habit collections preserve the fingerprint of an upload started before Room 19.

**Switch or sign out.** Switching accounts uses the same backend. Changing providers requires signing out first. Both paths require an online final sync and no outstanding edits, reviews, operations or files. Durable phases separate the database change, attachment cleanup and destination activation so a restart can continue safely. There is no transfer between providers.

## How sync advances

[SyncService](../composeApp/src/commonMain/kotlin/com/udnahc/opentasks/data/sync/SyncService.kt) serializes passes for the active session. The sync trigger groups rapid writes into a single pass. Manual refresh can request one immediately. Both providers implement [the same storage interfaces](../composeApp/src/commonMain/kotlin/com/udnahc/opentasks/data/sync/SyncBackend.kt). The shared list named [`firebaseCollections`](../composeApp/src/commonMain/kotlin/com/udnahc/opentasks/data/sync/FirebaseRecordGateway.kt) determines the order of all ten logical collections for both.

```text
1  categories       6  notes
2  tags             7  countdowns
3  tasks            8  task_completions
4  attachments      9  habits
5  task_tags       10  habit_checks
```

The initial pass only pulls. During normal sync each adapter pulls before pushing. A failed task collection blocks attachments, task tags and completion history while independent work can continue. Rejected credentials, stale ownership or a confirmed destination change stop the pass.

Adapters apply received pages and advance checkpoints in Room. Per-record revisions and operation IDs distinguish an acknowledged write from a retry after a lost response. The [task journal](../composeApp/src/commonMain/kotlin/com/udnahc/opentasks/data/sync/TaskSyncJournal.kt) preserves edits, completion evidence and disputed fields for **Review changes**. Other records have their own merge rules. Clock skew can affect timestamp comparisons. A deleted habit or check takes precedence over a live copy.

See [sync and storage](features/common/sync-and-storage.md) for the shared protocol and [provider operations](engineering/operations.md) for deployment and recovery.

## Where platform behavior differs

- **Android.** WorkManager requests maintenance every two hours without requiring connectivity. Local reminders and the three [widget families](features/widgets.md) can refresh after an ordinary network failure. Stale account callbacks stop before touching another library. Shared navigation rechecks notification and widget taps after waiting for bulk work or image review.
- **iOS.** Swift handles background expiration and completes each request once. The shared [reminder queue](features/common/reminders.md) limits pending requests to 60. The share extension saves a pending item for up to 24 hours. The active app claims one item for the current account when the UI is ready. A URL can request a scan. Only the review flow can create a task or confirm an import. See [sharing and imports](features/common/import-export.md).
- **Desktop.** Reminder scheduling is disabled. Native file dialogs handle selection and saving. On macOS, Calendar commands run with a timeout and a 16 MiB output limit. Cancellation or overflow terminates the child process.

## Credentials and transport

Refresh credentials use Android Keystore protection, iOS Keychain or macOS Keychain. Windows and Linux use an owner-only file and display a warning. Keep passwords out of storage. Release logging can be verbose, so diagnostics must exclude credentials, content and private paths.

Firebase uses fixed HTTPS hosts. Public PocketBase servers require HTTPS. The [shared address parser](../composeApp/src/commonMain/kotlin/com/udnahc/opentasks/data/auth/BackendConfig.kt) restricts HTTP to loopback and supported private IP addresses. The user must opt in for each HTTP address. Changing the scheme changes the account binding. See [PocketBase network requirements](runbooks/pocketbase-setup.md).

## Change the architecture safely

Follow [engineering conventions](ai/architecture.md), select [verification by affected platform](engineering/verification.md) and update the [relevant references](ARCHI-rules.md). For packaging, signing and upgrade sequencing, see the [release guide](engineering/release.md).
