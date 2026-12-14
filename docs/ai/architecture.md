# OpenTasks Architecture

Load this when working on architecture, source layout, dependency flow, or cross-layer behavior.

## Stack

- Kotlin Multiplatform Compose targeting Android, iOS, and JVM Desktop.
- Room database with `BundledSQLiteDriver` and KSP code generation.
- Koin DI with `sharedModule` in common code and per-platform `platformModule` database builders.
- AndroidX Navigation 3 for app navigation.
- `kotlinx-datetime` for date/time logic.

## Layering

- Data layer owns models, DAOs, repositories, database setup, sync adapters, and date/time boundary conversion.
- Domain layer owns read UseCases and write Actions.
- ViewModels are per screen and inject UseCases/Actions, never repositories.
- Use feature-scoped MVI. Screen adapters dispatch sealed intents through synchronous exhaustive handlers. Keep interacting choices in explicit state transitions and expose read-only projections. A passive observer such as Appearance needs no artificial intent.
- Preserve admission-time ownership of account-bound operations. Keep critical results in state until their designated consumer claims the matching instance, request or revision.
- UI renders state and sends events. Filtering, sorting, grouping, and mapping belong in UseCases or ViewModels, not composables.
- Expensive screen projections and mode-specific UI state belong in the screen ViewModel. Keep transient view mode and selected-date state in memory unless there is an explicit persistence requirement. Calendar row/day projections are immutable, equality-reused values built on `Dispatchers.Default`; measured-height prefix selection is the only layout-boundary exception.

## UseCases And Actions

- Reads use one UseCase class per read operation. UseCases return `Flow` via `operator fun invoke()`.
- Writes use one Action class per write operation. Actions expose `suspend operator fun invoke(...)`.
- Actions handle timestamps with `localNow()`; repositories convert local values to UTC for persistence.
- New features should create or reuse UseCases/Actions first, then wire them into the relevant ViewModel.

## Source Layout

```text
composeApp/src/commonMain/kotlin/.../
├── data/          # Models, DAOs, repositories, DB, sync
├── domain/        # UseCases and Actions
├── viewmodel/     # Per-screen ViewModels + AppViewModel
├── ui/            # Screens, theme, composables
└── di/            # Koin modules
```

Platform directories are `androidMain/`, `iosMain/`, and `jvmMain/`. Use `expect`/`actual` only when shared common code cannot reasonably handle the behavior.

## Android App Boundary

- `composeApp` is the KMP shared library. It owns common code, Android `actual` implementations, and Room/KSP generation; its Android library namespace is `com.udnahc.opentasks.shared`.
- `androidApp` is the Android application shell. It owns the application ID/version/build types, manifest, `OpenTasksApplication`, `MainActivity`, notification receivers, sync worker, widget components, and Android resources.
- Android component packages remain `com.udnahc.opentasks...` so the manifest names, Room database location, widget bindings, notifications, and WorkManager class names stay stable.
- Build the Android APK with `./gradlew :androidApp:assembleDebug`.
- Release builds retain verbose application logging through `initKoin`. Sync conflict diagnostics report failure types and differing schema field names without logging record values or credentials.

## Key Files

| Purpose | Path |
| --- | --- |
| App entry and navigation | `App.kt` |
| ViewModels | `viewmodel/` |
| UseCases and Actions | `domain/usecase/`, `domain/action/` |
| Database | `data/database/AppDatabase.kt` |
| DI modules | `di/AppModule.kt` |
| Date utilities | `data/extensions/DateTimeUtils.kt` |
| Models | `data/model/` |
| Version catalog | `gradle/libs.versions.toml` |

## Optional sync

- Room 18 keeps one active library. A positive epoch scopes callbacks and sync state. Bind `LOCAL_ONLY` to the reserved owner or `FIREBASE` to a project, UID and supported schema. Bind `POCKETBASE_V1` to the canonical origin including its scheme, server instance, user and version. A legacy `POCKETBASE` value is upgrade evidence only. Never silently adopt or upload legacy data.
- Local only needs no client. Select one provider at runtime through `BackendSessionFactory`. Both use shared Ktor REST with platform engines and token stores. Firebase Authentication establishes the UID, Firestore stores per-user records and Cloud Storage holds private versioned images. PocketBase uses the [versioned server package](../runbooks/pocketbase-setup.md) for conditional transactions and protected files.
- Only local and authenticated sessions mount the navigation subtree. Serialize mutations and transitions through `AccountMutationGate`. Require an online final sync and no pending edits, reviews or files before logout or switch. Persist transition phases across process death.
- Connecting a local library requires a detached preview, unchanged local content and an atomic empty-account reservation. Seed and verify the same import before activation. Never clear a destination to make it eligible.
- Keep sync logic in `SyncService`, the owner-scoped gateway and adapters. Read [sync and storage](../features/common/sync-and-storage.md) and [data rules](data-sync-time.md) for checkpoints, completion history, recoverable edits and cleanup.
- Keep builds independent of provider settings. Follow [provider verification](../runbooks/sync-provider-verification.md) before release.

## External boundaries and cleanup

- External file/share data is bounded by byte count and decoded with strict UTF-8 before parsing or navigation. Rejections are typed and localized; raw platform exception text and user-authored content do not enter diagnostics.
- Native share handoffs carry user content through a bounded, single-use platform container. The iOS extension publishes a 24-hour pending envelope before reporting success and does not depend on opening the containing app. Launch, foreground activation, and exact-shape nonce URLs only signal one serialized scanner. It may claim while the app is active and the active account UI is mounted and idle, after reserving a ticket for that readiness generation and owner/epoch; backgrounding or another readiness change invalidates publication from that ticket. An established review lease survives ordinary background/resume. The shared consumer atomically acquires one review lease while removing the queue head and holds it through task-editor exit or the terminal confirmed ICS-import path.
- Every temporary or replaced native resource has one owner and one idempotent cleanup path. This includes provider sessions and Ktor HTTP engines, attachment files, and JVM Calendar child processes. Attachment file ownership is durably leased in Room before the first write; exact row rereads transfer a referenced lease, while deletion must prove absence before releasing an unreferenced lease.
- Cancellation remains cancellation across file import, export handoff, attachment work, sync, Settings, and authenticator sessions. Do not convert `CancellationException` into ordinary failure state or continue destructive work after cancellation.
- JVM Calendar commands use a timeout- and 16 MiB-output-bounded process runner that drains merged output without deadlock and destroys/forcibly destroys children on timeout, cancellation, or overflow.

## Quick Add

- Quick Add parsing is a pure common UseCase. The entry-scoped ViewModel owns the stable reference time, recognized/dismissed tokens, validation, save state, and captured active-cache boundary; composables never parse input.
- The parser is offline, deterministic, English-only, suffix/token-bounded, and limited to the grammar documented in `docs/features/tasks.md`. Do not add fuzzy matching, AI/network parsing, categories, tags, priorities, reminders, or arbitrary recurrence intervals without a new approved contract.
- Quick Add and the full task editor receive the same opening-surface category, priority, and optional Calendar civil date. Explicit parsed date/time/recurrence overrides only its corresponding inferred field. Persistence reuses `AddTaskAction`.

## Priority System

- `HIGH` = Urgent and Important, quadrant I, red.
- `MEDIUM` = Not Urgent and Important, quadrant II, amber.
- `LOW` = Urgent and Unimportant, quadrant III, blue.
- `NONE` = Not Urgent and Unimportant, quadrant IV, green.
