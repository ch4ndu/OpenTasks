[Engineering Guide](../engineering/README.md) / Architecture conventions

# OpenTasks architecture conventions

Use these rules for source layout, dependency direction and cross-layer changes. See [the architecture overview](../ARCHI.md) for startup, data flow and platform behavior.

## Stack

Prefer Kotlin and Compose Multiplatform in `commonMain`. Reuse Navigation 3, Koin, Room with `BundledSQLiteDriver` and KSP, and `kotlinx-datetime`. Keep dependency versions in the [catalog](../../gradle/libs.versions.toml). Follow the [dependency policy](audit.md#phase-5-dependency-and-lint-policy) when updating them.

## Layering

- Keep models, DAOs, repository implementations, database setup, sync adapters and time conversions in the data layer. Expose repositories through interfaces.
- Inject domain UseCases and Actions into screen ViewModels. Never inject repositories into ViewModels or call DAOs from composables.
- Use feature-scoped Model–View–Intent. Screen adapters send sealed intents. Handle them synchronously and exhaustively before launching asynchronous work. Model interacting choices as explicit state transitions. A passive observer such as Appearance needs no artificial intent.
- Publish read-only state. Keep critical outcomes until their designated consumer acknowledges the matching instance, request or revision. Distinguish a committed write with a maintenance warning from a failed write.
- Put filtering, sorting, grouping and formatting in UseCases or ViewModels. Keep transient view mode and selected dates in memory unless persistence is required. Follow [Compose conventions](ui.md) for subscriptions and state ownership. Calendar reuses unchanged day and row projections built on `Dispatchers.Default`. Only measured prefix selection belongs at the layout boundary.

## UseCases and Actions

- Reuse or add one focused UseCase per read. Observable reads return `Flow` through `operator fun invoke()`. Pure transformations such as parsing can return a value directly.
- Use a focused Action with `suspend operator fun invoke(...)` for each write. Use `localNow()` for ordinary timestamps. Repositories own UTC conversion. Preserve explicit import and notification exceptions and civil day keys in [data and time rules](data-sync-time.md).
- Register dependencies in `sharedModule`. Use the platform's `platformModule` for the Room builder and native services. Check Koin resolution when constructors change.

## Source layout

Use `expect` and `actual` only for behavior that needs platform support. Keep the implementations in `androidMain`, `iosMain` or `jvmMain`. See [project layout](../engineering/development.md#find-the-code-to-change) for host and resource locations.

### Key files

Under [the shared package](../../composeApp/src/commonMain/kotlin/com/udnahc/opentasks), follow the existing feature directories.

| Responsibility | Location |
| --- | --- |
| Composition, account routing and navigation | `App.kt`, `AccountEpochViewModelStoreOwner.kt`, `navigation/` |
| Screen state and events | `viewmodel/`, `ui/screens/`, `ui/theme/` |
| Reads, writes and date-relative projections | `domain/usecase/`, `domain/action/`, `domain/time/` |
| Persistence and conversion | `data/model/`, `data/database/`, `data/dao/`, `data/repository/`, `data/extensions/DateTimeUtils.kt` |
| Sessions, sync and file ownership | `data/auth/`, `data/sync/`, `data/attachment/` |
| Dependency registration | `di/AppModule.kt`, `di/KoinInit.kt` |

## Android app boundary

- Keep `composeApp` as the shared library. It owns Android platform implementations, previews and Room generation. Its Android namespace is `com.udnahc.opentasks.shared`.
- Keep application identity, version, build types, manifest, Application, Activity, receivers, workers, Glance components and Android application resources in `androidApp`.
- Preserve `com.udnahc.opentasks` and existing component class names. Installed widget bindings, reminders, WorkManager jobs and storage depend on stable identities. Follow [widget rules](widgets.md) for background reads and refresh.

## Optional sync

- Keep builds independent of provider settings. Select Firebase or PocketBase at runtime through `BackendSessionFactory`. Preserve shared Ktor clients, platform engines and credential stores. Local use needs no client.
- Keep one active Room library. Bind `LOCAL_ONLY` to the reserved owner, `FIREBASE` to the project and user, or `POCKETBASE_V1` to the canonical origin, instance and user. Validate the supported version and positive epoch. Treat legacy `POCKETBASE` only as upgrade evidence. Never silently adopt or upload an unverified cache.
- Mount library navigation only for local or authenticated sessions. Capture the owner and epoch when admitting work. Revalidate them inside the single `AccountMutationGate` before acting. Retire the old ViewModel store on epoch change or sign-out.
- Keep Room 19 migrations explicit. Scope checkpoints, record revisions, task reviews and file references to the owner and epoch. Use `SyncService`, the session's gateway and ordered adapters. Preserve all ten collections, including habits and checks, across inventory, sync and recovery.
- Preview local upload in a separate session. Revalidate the unchanged source and files, reserve an empty destination atomically and verify the same import before activation. Never clear or merge an occupied destination. Preserve transition phases across process death. Switch or sign out only after a successful online final sync with no outstanding work.

See [sync and storage](../features/common/sync-and-storage.md) for the protocol and [provider checks](../runbooks/sync-provider-verification.md) for release scenarios.

## External boundaries and cleanup

- Bound external file and share reads by bytes. Decode text strictly as UTF-8 before parsing. Return typed failures for localized feedback. Release logging can be verbose. Limit diagnostics to safe failure types and schema field names. Exclude raw platform errors, field values, credentials, private paths and user content.
- Keep native shares single-use. The iOS extension saves a pending envelope for up to 24 hours without relying on app launch. Launch, activation, readiness changes and validated nonce URLs signal one scanner. Claim only while the app is active and the mounted library is idle. Bind the claim to its owner and epoch before reading content. Recheck the readiness generation before publication. Preserve ambiguous ownership evidence.
- Remove the queue head and acquire the review lease atomically. Keep it through editor exit or the terminal calendar import result. Backgrounding invalidates an in-flight claim's readiness. An established review survives ordinary resume. See [share intake](../features/common/import-export.md).
- Give each temporary resource one owner and an idempotent cleanup path. Close abandoned provider sessions and engines. Lease attachment paths in Room before writing. Reread the exact stored references before transferring ownership. Confirm deletion before releasing an unreferenced lease.
- Preserve cancellation through imports, export handoffs, attachments, Settings, authentication and sync. Never turn `CancellationException` into ordinary failure or continue destructive work after cancellation. Keep JVM Calendar commands time-limited, drain merged output up to 16 MiB and terminate children on timeout, cancellation or overflow.

## Quick add

Use the deterministic offline parser and the [bounded English grammar](../features/tasks.md). The entry ViewModel owns the fixed reference time, recognized and dismissed tokens, validation, save state and opening account. Keep parsing out of composables. Fuzzy or network parsing, inferred categories, tags, priorities, reminders and arbitrary recurrence intervals require a separately approved contract.

Pass the same list, priority and optional Calendar date to Quick add and the full editor. Parsed date, time or recurrence overrides only the corresponding inferred field. Save through `AddTaskAction`. A transfer to the full editor initializes its draft once without saving.

## Priority system

Keep the existing mapping and use shared theme colors.

| Priority | Quadrant | Importance and urgency | Color |
| --- | --- | --- | --- |
| `HIGH` | I | Urgent & Important | Red |
| `MEDIUM` | II | Not Urgent & Important | Amber |
| `LOW` | III | Urgent & Unimportant | Blue |
| `NONE` | IV | Not Urgent & Unimportant | Green |

Before handoff, follow [implementation guidance](feature-implementation.md) and select [checks for the affected paths](../engineering/verification.md).
