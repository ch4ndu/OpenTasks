# Feature Implementation

Load this for new features, bug fixes, UI work, and significant refactors.

## Before Editing

- Read `AGENTS.md`, then load only the task-relevant focused docs.
- Explore existing code for reusable UseCases, Actions, repositories, composables, utilities, strings, and icons.
- Identify whether the change belongs in `commonMain` or requires platform-specific code.
- Keep the change minimal and aligned with existing architecture.

## Data Layer

For a new persisted entity or schema change:

- Add model in `data/model/`.
- Add DAO in `data/dao/`; reads return `Flow`, writes are `suspend`.
- User-visible DAO queries filter out soft-deleted rows with `isDeleted = 0`.
- Add repository interface and implementation in `data/repository/`.
- Repository reads convert UTC to local with `withLocalTimestamps()`.
- Repository writes convert local to UTC with `withUtcTimestamps()`.
- Repository inserts fill zero timestamps with `localNow()` via default timestamp handling.
- Repository deletes are soft deletes, setting `isDeleted = true` and `isSynced = false`.
- Add sync adapter and record in `data/sync/` for a synced entity. Cover both providers, the Firebase rules and the PocketBase hook schema.
- Update `AppDatabase.kt` entities, DAO accessors, and version with explicit migrations.
- Register repositories and sync adapters in `di/AppModule.kt`.

## Domain And ViewModels

- Add or reuse one UseCase per read in `domain/usecase/{entity}/`.
- Add or reuse one Action per write in `domain/action/{entity}/`.
- Put derived and filtered flows in UseCases where possible.
- Register UseCases and Actions in `di/AppModule.kt`.
- Define the feature's intent and render state beside its screen ViewModel. Keep passive composable callbacks and translate them at the screen or navigation boundary. Reuse existing domain Actions.
- Test the observable outcome of each meaningful transition, including the relevant retry, stale response or cancellation case.
- Use `AppViewModel` only for shared sheet operations such as create/edit task or note.
- Register ViewModels in `di/AppModule.kt` with `viewModel { ... }`.

## UI

- Add screens and composables under `ui/screens/`.
- Use `koinViewModel()` at the call site in `App.kt`.
- Wire new tabs or destinations in `App.kt`.
- Follow `docs/ai/ui.md` for theme, strings, dimensions, previews, and recomposition rules.

## Platform Document Flows

- CSV/ICS import and export use the shared Compose launcher contracts in `ui/util`: platform pickers own selection/presentation, while parsing and export generation remain in common ViewModels/Actions.
- Cancellation is a neutral result. Report success only after the selected source was read or the destination write/export callback completed.
- Keep blocking file reads and writes off Android, UIKit, and AWT UI threads. iOS security-scoped access and temporary export files must be released or removed on every terminal path.
- Allow only one export preparation/picker flow at a time so result metadata and platform delegates cannot be overwritten. `FileExportLauncher.isBusy` covers pending native work and unconsumed results; both the current UI and ViewModel must honor it after recreation. `launch` returns explicit admission, and a rejected request must not be treated as handed off.
- Effective export busy state participates in Settings' shared-intake readiness. On nonconfiguration disposal, retire the native owner before notifying `onAbandoned`; the caller cancels its preparation and clears its accepted-result wait. Preparation cleanup must be generation-checked, and retired native callbacks must not complete or unlock a newer request. Abandonment is neutral, not a successful export.
- Android document/image picker request owners survive configuration recreation using a saveable identity token and retained native state. Keep large payloads out of saved-state Bundles, consume terminal results only through the current started call site, and retire requests on nonconfiguration abandonment. One Activity-owned registry retains removable per-token stores; retirement removes and clears the child store rather than accumulating abandoned ViewModels in the Activity store. Process-death recovery is outside this contract.

## Delegated Workflow Authority and Evidence

Apply these rules when a context agent or implementation worker assists the manager:

- Treat a context agent as advisory and read-only. Current repository files, user messages, and fresh command results outrank retained context or handoff notes.
- Keep the manager responsible for user communication, scope, integration, finding disposition, and completion. Do not let a worker or context agent declare overall completion.
- Keep plan review, code review, and final verification independent from implementation and context-agent conclusions; provide authoritative paths and evidence, not inherited verdicts.
- TRIP Explorer agent selections live in `.agents/trip-explorer/config.json` under `roles` and `profiles`. Model or reasoning changes require matching live preflight evidence before workflow execution; historical receipts must not be relabeled to validate a new selection.
- Preserve every finding with its evidence and manager disposition, including resolved findings. Require explicit user approval before implementation and separate authorization for Git publication or release actions.
- Report request/behavior verification separately from build/test verification and identify deliberately unrun checks or residual uncertainty.

## Verification

- Before calling a coding change complete, run a focused audit pass:
  - Load `docs/ai/audit.md` and apply it to the changed files and affected call paths.
  - If UI or Compose changed, also load `docs/ai/ui.md`.
  - If Room, repositories, sync, timestamps, date/time, or migrations changed, also load `docs/ai/data-sync-time.md`.
  - Treat unresolved audit findings as incomplete work unless the user explicitly accepts the gap.
- Run `./gradlew :composeApp:compileKotlinJvm` for normal changes.
- For macOS packaging changes, build `:composeApp:createDistributable` and
  `:composeApp:createReleaseDistributable`. Both launchers must use the same
  OpenTasks UUID for a given JDK, distinct from the stock `jpackage` launcher.
  Check `dwarfdump --uuid`, the PocketBase local network description, and
  `codesign --verify --deep --strict` on both apps.
- For shared domain, ViewModel, parser/import/export, sync, or settings changes, run `./gradlew :composeApp:jvmTest`.
- For broad shared-core changes, prefer `./gradlew :composeApp:allTests` when the local Kotlin/Native/iOS toolchain is available.
- For platform-sensitive changes, also run the relevant Android or iOS compile task.
- For broad shared changes, prefer `./gradlew :composeApp:compileKotlinJvm :composeApp:compileKotlinIosSimulatorArm64`.
- For coverage-sensitive changes, run the Kover report task in report-only mode and inspect the generated report before proposing threshold changes.
- Search changed code for `!!`, raw day millis such as `86400000`, hardcoded user-visible strings, and calendar filtering that removes completed tasks.
- After running Gradle, stop daemons with `./gradlew --stop`.
