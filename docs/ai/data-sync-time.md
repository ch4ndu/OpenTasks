# Data, Sync, And Date/Time Rules

Load this for Room, DAOs, repositories, migrations, sync, import/export, reminders, or timestamp work.

## Database

- Room uses `BundledSQLiteDriver` and KSP code generation.
- App database version changes require explicit migrations. Do not use destructive fallback.
- DAOs expose `Flow` for reads and `suspend` functions for writes.
- User-visible DAO queries filter `WHERE isDeleted = 0`.

## Repository Rules

- DAOs are wrapped by repository interfaces and implementations.
- Repositories are the only normal layer that converts between UTC and local timestamps.
- Reads convert UTC to local with `withLocalTimestamps()`.
- Writes convert local to UTC with `withUtcTimestamps()`.
- Inserts fill zero `createdAt` and `updatedAt` values with `localNow()`.
- Deletes are soft deletes: update the entity with `isDeleted = true` and `isSynced = false`.
- Countdown and note updates reread raw persisted truth inside the writer transaction under `AccountMutationGate`, reject missing or deleted rows, overlay editor fields while preserving identity, sync identity, and raw UTC creation time, and compute strictly increasing stored UTC update time with `strictlyIncreasingUtcUpdatedAt()`.
- Task write actions share post-write reminder reconciliation through `TaskReminderMaintenance.kt`.
- A retained soft-delete path must stamp `updatedAt` with `localNow()` before storage conversion. Remove repository delete methods with no callers rather than retaining stale write paths.
- Treat task display projections as partial records. Reload authoritative data before editing or writing. Keep timestamp conversion in repositories and use the dedicated link counts and active IDs for consumers that need only membership.
- Shortlist reads unfinished display fields without descriptions. Scope list and quadrant reads before fetching HTML. For date filters, use conservative UTC query bounds and apply the exact local predicate for the same civil day. Preserve converter fallbacks and completed rows wherever the filter includes them.
- Read `Flow`s apply `distinctUntilChanged()` after timestamp conversion so Room re-emissions with identical content do not propagate to ViewModels or trigger recomposition.

## Date/Time

- Database stores UTC epoch millis.
- UI, ViewModels, Actions, and UseCases should work with local millis unless explicitly at a system boundary.
- Actions use `localNow()` for timestamps.
- UI date pickers use `computeLocalMillis()`.
- Use `kotlinx-datetime` and `data/extensions/DateTimeUtils.kt` for date math.
- Do not use raw day millis literals such as `86400000L`; use utilities or named constants.
- Date-relative ViewModel projections consume the shared `LocalDaySignal`; it checks for local-day rollover while collected and is refreshed on app resume. Formatting projections also observe its independent formatting-context checks, so locale/hour-format changes invalidate text even when the civil date and task data are unchanged.
- Countdown recurrence is derived from the immutable stored target. Countdown mode projects the next occurrence, count-up mode projects the latest reached occurrence, and calendar projection emits one effective occurrence.
- One-shot active task queries filter tombstones; widget task-list reads additionally exclude DONE, while calendar/week range reads intentionally include DONE.

## Approved Boundary Exceptions

- Notification scheduling uses raw UTC through `getTaskByIdUtc()` and `getTasksWithDeadlines()`.
- `ScheduleTaskRemindersAction` may use UTC-specific reads.
- `ScheduleCountdownRemindersAction` may use UTC-specific reads and converts to local calendar recurrence before returning to the UTC scheduling boundary.
- Countdown reminder reconciliation uses the explicitly tombstone-inclusive `getAllCountdownsForReminderReconciliationUtc()` query so removed occurrences can be cancelled.
- `RescheduleAllRemindersAction` uses UTC task access for deadlines.
- `WidgetDataProvider` and `SyncService` may read DAOs directly.
- CSV and calendar imports normalize the task in local civil time so monthly and yearly recurrence anchors use the local date. At the import-only write boundary, overlay supplied UTC instants for start, inclusive end, completion, and creation onto the normalized database values. Use the supplied completion instant for completion history as well. Omitted timestamps follow the ordinary local defaults.
- Commit each new calendar task and its `Imported` tag link in one Room transaction, then signal sync. A duplicate skips the entire write, including the link. If a later record fails, reconcile reminders for earlier commits within the originating account and propagate the failure. Preserve cancellation.
- New all-day calendar/ICS imports normalize known-source endpoints to the final included millisecond when constructing the Task, after calculating the existing import identity. ICS/Android CalendarEvents retain their inclusive civil end and iOS/macOS retain their exclusive end for identity compatibility. Timed events, unknown legacy sources, and existing tasks keep their endpoints; legacy all-day records have no reliable inclusive/exclusive discriminator and must not be bulk-reinterpreted.
- User-visible calendar/task/widget formatting goes through the domain `LocalizedDateTimeFormatter`. Stored pseudo-local millis are always formatted in UTC so the formatter cannot apply the device offset a second time; platform actuals supply locale and time-cycle preferences.
- Calendar and CSV imports persist a canonical external identity from the first 16 bytes of a platform SHA-256 digest. Within one batch, a canonical match does not consume the legacy alias; otherwise at most one row may consume a matching legacy alias so formerly colliding rows can import under their canonical identities.
- For previously importable ICS events, use the historical UID, source, fallback fields, legacy alias, and source-order ordinal for deduplication. Use the historical canonical ID for both lookup and insertion. Advance historical ordinals even for rows skipped after correction. Newly importable events use their corrected identity without consuming historical ordinals. Build task content from direct `VEVENT` properties.
- For CSV reminder identity, hash the historically parsed reminder sequence and preserve identical-row ordinals. Interpret the exact historical OpenTasks token `-PT-1M` as at-end only when constructing task content.
- CSV parsing may improve the task recurrence without changing identity bytes. Derive transient `identityRecurrenceType` from the exact historical case-sensitive FREQ matcher and mapping, independently of the behavioral parser's case/spacing normalization and weekday interpretation. Hash that compatibility input while persisting the interpreted `recurrenceType`, including stable ordinals for identical source records.

## Reminder Queue

- Reminder-domain text is supplied through `ReminderTextProvider`; production uses localized resources and tests use a resource-free provider.
- Android schedules one recurring occurrence at a time. The final alarm in an occurrence bundle chains the next task or countdown occurrence after validating that the record and occurrence are still active.
- iOS rebuilds a unified task-and-countdown queue capped at 60 pending requests. Queue selection reserves complete nearest-occurrence bundles per event before filling remaining capacity by trigger time, and request IDs include the occurrence timestamp.
- `RebuildReminderQueueAction` owns launch, resume, boot/background, post-sync, and iOS record-change queue rebuilding. Do not create a separate iOS per-feature queue.
- iOS background work reports completion only after sync and every notification-queue add callback completes. Expiration cancels the Kotlin job; completion arbitration must call `setTaskCompleted` exactly once.
- Every reminder identity is `eventId + occurrence UTC millis + reminder kind + pre-filter ordinal`. Build the ordinal with `mapIndexed` before removing past/invalid triggers, and carry that same semantic key through queue selection, platform scheduling, delivery, actions, and cancellation.
- Android maps semantic keys to persisted positive request IDs in its SharedPreferences-backed reminder store. The store indexes event-to-key and tracks pending/displayed lifecycle; event cancellation must use that index rather than scanning fixed integer slots. Fixed-slot cleanup is permitted only by the versioned one-time legacy migration.
- Android alarm, tap, and action PendingIntents use the allocated ID plus a unique data URI containing the semantic key and role. Receivers must remove stale, inactive, denied, and action-consumed keys through the scheduler/store APIs.
- Keep the notification occurrence in UTC through the task write transaction. Recheck membership against the stored schedule before Mark Done. Only recurring credits use the occurrence in their history ID. One-off credits use a UUID and a null occurrence. iOS uses an absolute time-interval trigger so zone changes do not shift pending delivery.
- Advance timed recurrences by civil date and preserve elapsed UTC duration. Rebuilding midway through an occurrence must retain its future end reminder. Keep all-day boundaries in civil time.
- Validate edited ranges against the exact opening UTC endpoints for unchanged values, including across a repeated hour. A recovered draft keeps the zone in which the copy was prepared. Title-only edits retain the latest stored schedule.
- Android delivery validates the canonical delivery command before asynchronous account or DAO work, then validates raw-UTC persisted task/countdown occurrence truth before posting. Invalid payloads, inactive/stale records, and lookup failures never authorize a display.
- After persisted truth is current, prior-display cleanup and next-occurrence chaining are independent best-effort maintenance; neither can authorize, retry, or suppress the one current display attempt. Permission denial removes the exact fired key.
- Android alarm arming, all-day ongoing replacement, and pending-queue replacement hold the active account boundary through cleanup, allocation, PendingIntent construction, and platform arm/post. A queued caller must revalidate its captured boundary inside the shared mutation gate; cancellation-only cleanup remains ungated.
- Boot, time, and package receivers only enqueue the unique reminder-rebuild worker. The worker restores and holds the active cache boundary, retries rebuild failures after best-effort account-scoped cancellation, and lets cancellation escape.
- A reminder-key persistence failure prevents an alarm from being armed and propagates through the existing reminder-maintenance/background failure channels.

## Sync

- Use fixed HTTPS Firebase hosts or a tested PocketBase origin and instance. Disable redirects. Stage pending settings with the transition and promote them with the binding. Never change a bound destination in place. Keep Android application backup disabled.
- Prefer HTTPS. Require explicit consent for each HTTP PocketBase address before testing. Only `canonicalPocketBaseOrigin` may admit private or loopback IP literals, mapping HTTP `localhost` to IPv4 loopback without DNS. Keep HTTP owners and credentials separate from existing HTTPS owners. Android allows cleartext at the platform level for runtime addresses, so enforce the restriction in the shared client. Keep iOS ATS exceptions limited to the same IP ranges.
- Android release signing is all-or-nothing and external for production: all
  four configured signing inputs create the release config, an empty tuple
  uses the debug signing key only as a local/test convenience, and a partial
  tuple fails during configuration without printing values. Release builds
  enable optimized R8 and resource shrinking; add only evidence-backed
  ProGuard rules. Pull-request/manual CI runs JVM tests, Android unit tests,
  lint, and a debug assembly without credentials or service fixtures.
- Windows/Linux token persistence fails closed unless `.opentasks` is a real
  owner-only directory and the token is a real owner-only regular file. Use
  POSIX `0700`/`0600`, or apply and verify an equivalent single-owner ACL when
  POSIX attributes are unavailable. Secure and verify an empty temporary file
  before writing credentials; validate without following links before every
  read, replacement, or delete. Never retain raw filesystem/JSON failures in a
  `SecureTokenStoreException` cause.
- Production network work requires a verified session bound to the selected provider, destination, user and current cache epoch. Revalidate session ownership before using refresh results, persisting tokens, acknowledging writes or rejecting access. Use platform-protected refresh credentials. Do not persist passwords or log credentials, payloads or private paths.
- Keep Room 18’s checkpoints, record state, task reviews and file references scoped to that owner and epoch. Reject previous-provider cache bindings until explicit device-only reset. Retain valid local bindings. Only a previously verified remote binding may restore offline after a connectivity failure.
- For local upload, recheck the original content, every file, the marker and all ten collections, including tombstones. The upload digest includes the habit collections only when either has rows, so an upload frozen before Room 19 keeps its digest. Claim the empty namespace transactionally. Freeze the source, seed with the same import ID and verify all records and bytes before activation. Never wipe or merge a populated destination. See [recovery](../runbooks/firebase-import-recovery.md).
- Logout and switch require online source verification, a final sync and no pending local work. Preserve the durable transition until Room reset, attachment cleanup and destination activation are safe.
- One process-wide `AccountMutationGate` serializes account transitions, sync mutations, repository writes, task graph/attachment writes, and local-clear operations. Reentrant calls reuse the held gate; production code must not create per-repository gates.
- Account-bound reminders, notification actions/taps, widgets, and background work carry active owner ID plus boundary epoch and fail closed before DAO access when stale or while a transition exists.
- iOS share recovery must preserve unreadable ownership evidence. If a torn journal entry could match several pending shares, hold the entire set until all candidates expire under the 24-hour policy. Reject new publications during the hold.
- Work launched from an active foreground screen or account-state callback uses `withForegroundBoundary`. Independent local-capable background entry points use `withActiveCacheBoundary`, which restores a valid cache mode only when no valid live session exists. Network-only work uses `withAuthenticatedBoundary` or another authenticated guard.
- Scheduled maintenance captures one active-cache boundary before optional sync. Local-only mode makes no network call. After sync success or ordinary failure, it revalidates that same live boundary once and holds the foreground mutation gate while the reminder, task-widget, calendar-widget, and week-widget steps run independently. Authentication rejection, cancellation, or stale-boundary rejection stops later effects; ordinary local-step failures do not. Preserve the original sync failure and attach later maintenance failures as suppressed evidence.
- Repositories trigger sync automatically on inserts, updates, and deletes.
- Local-only Clear Local Data runs under `AccountMutationGate`, first persists and publishes `LOCAL_CLEAR/PRE_RESET`, then rejects sync, atomically replaces Room with a pristine unbound cache, and persists `FILES_PENDING`. Attachment cleanup is retried from `FILES_PENDING`; only success clears credentials/transition and publishes `SignedOut`. Never cancel this transition as though it were an uncommitted account switch.
- ViewModels and ordinary Actions should not call `TriggerSyncAction`.
- Approved direct sync triggers in either remote mode are Settings “Sync Now”, app resume sync, widget refresh callbacks, and `AppIntent.TriggerSync` for pull-to-refresh. Local-only UI must not install the network pull-to-refresh wrapper or report sync progress/success.
- `SyncService` uses DAOs directly to avoid sync loops during pull.
- Sync runs collection-by-collection in dependency order: categories, tags, tasks, attachments, task_tags, notes, countdowns, task_completions, habits, habit_checks.
- Deletion wins for `habits` and `habit_checks`, and both servers reject writes to their tombstones. Checks are immutable apart from deletion, carry a civil day key that is never converted, and declare no sync parent because a stale parent aborts the whole pass.
- Each collection pulls before pushing.
- Use the session’s gateway, transaction, namespace and image store. Derive identities with `syncOwner()`. Preserve Firebase owner encoding and isolate PocketBase by origin plus instance. Keep PocketBase hooks aligned with the record DTOs. Check the exact owner path, document identity, types, revision, server timestamp and operation. Mirror field changes in the rules and test fixtures.
- Pull in `changedAt` and document ID order. Apply an accepted page and checkpoint atomically. Use revisions to deduplicate overlap. An incomplete or malformed response cannot prove a deletion. Never hold a Room writer across HTTP or file I/O.
- Reconcile uncertain commits by operation and revision. Conditional acknowledgements must preserve any intervening local edit. Keep the earliest dirty task baseline until resolution. Merge independent changes and persist competing values for explicit review. Revalidate choices against the latest version.
- Task tombstones win. Preserve competing edits and protected image paths in a device-local draft. Discard only on confirmation. Saving a copy creates a fresh task and image identities, with draft removal in the same transaction. Cancel or failure retains the draft.
- Commit normal completion history and its task together, once per lifecycle or occurrence. History is append-only and independent of later task deletion. Imports can seed existing history under their reservation.
- Store optimized images in private versioned objects. Bound uploads and downloads by `AttachmentFilePolicy.MAX_UPLOAD_BYTES`. Check parent, owner, version, media type and size before publishing the pointer. Track uncertain transfer and cleanup through retries. Retain the predecessor files until the replacement is durable.
- Lease image and thumbnail paths in `attachment_file_cleanup` before the first write. Recheck the captured row in the writer transaction. Protect draft-owned paths in every cleanup route.
- Task deletion is a single Room writer-boundary graph mutation: tombstone active task-tag links and task attachments before tombstoning the task, then invoke the shared attachment cleanup owner only after commit. A failed database mutation leaves the complete graph and files unchanged; an uncertain file cleanup leaves the durable tombstone paths or cleanup-ledger entries recoverable.
- Cleanup-ledger entries are path-exact and account-owned. A referenced path drops only its ledger entry; an unreferenced path is released only after deletion and an authoritative absence check. Account cache replacement deletes ledger rows in the Room reset transaction because the durable `FILES_PENDING` transition then owns proof that the complete attachment directory is absent.
- A collection push must be skipped when that collection's pull failed; dependent pushes must also be skipped when parent pulls fail.
- Task-tag assignments sync through `task_tags` with derived `id = "$taskId:$tagId"` and local primary key `(taskId, tagId)`.
- Task-tag restore and tombstone writes preserve `createdAt` inside their DAO transaction; a repository-side read followed by upsert is not safe.
- `tasks.isShortlisted` is Shortlist membership. It is never a form field; only `TaskWriteIntent.SetShortlisted` sets it, the normalizer clears it whenever a task is persisted as DONE, and recurring advancement clears it.
- `tasks.subtasks` is a synced JSON array string for editor subtask state. Each entry must contain exactly `id`, `text`, and `isChecked`; blank subtask rows are dropped before save. Deleted-task recovery strictly validates those exact keys and scalar types (filtering blank rows) and rejects unknown properties without consuming or mutating the protected recovery draft. Existing task content is not automatically migrated into this field.

## Task workflows

- Compare a previously credited occurrence to the current stored UTC deadline. Only a matching anchor permits a schedule-only correction. An already credited projected reminder must leave the earlier occurrence available, even during an unrelated review. Keep an explicit Shortlist change for the next occurrence separate from automatic removal on completion.
- Pair an eligible final completion and deletion in one operation regardless of payload size. Fold only same-lifecycle edits. A moved recurring occurrence needs the correct UTC anchor on the server before its credit. Preserve the checked server version and any distinct competing proposal as separate recovery drafts before rebasing. The tombstone's `lifecycleId` identifies the immutable event. Keep the full local deletion, never rewrite an uncertain attempt and compare acknowledgements against the exact wire data.
- When a reopen sends only the schedule and Shortlist before deletion, compare the deletion against the acknowledged reopen. Local fields omitted from that write must not create a review. Preserve competing changes from another device before rebasing.
- Keep earlier completions in order before a queued deletion. If an intermediate task exceeds the write limit, reduce only its wire copy and use that exact copy for retries and acknowledgements. Preserve the full local deletion and its drafts.
- Once an uncertain attempt settles, combine later edits within the same lifecycle using each field group's earliest dirty baseline in UTC. A deferred title choice must not hold up an independent schedule and priority change.
- Group an ordinary completion with an earlier offline deadline change. During schedule review, show the synced deadline and status on the task and keep the proposed completion in review. Sync independent fields even when a moved recurring occurrence needs a separate anchor write.
- Show the final status and recurrence for a linked completion in **Review changes**. Check the current server schedule before committing. When a local ordinary completion wins against a newly recurring task, acknowledge the ordinary open schedule first, then pair the completion and event.
- Keep deferred completion decisions pending when only the intermediate date matches. If both choices show the same next deadline, identify the occurrence credited by the local choice.
- After Later, independent edits and Shortlist actions apply to the displayed task. For deleted-task recovery, preserve those edits and overlay the deferred proposal. A linked completion supplies its proposed schedule without replacing later title or description edits.
- Across a queue of completions and reopens, keep independent field changes in the order the user made them. Consume them once so an older saved value cannot undo a later reversal. Keep schedule, occurrence-specific Shortlist changes and history in lifecycle order.
- On partial acknowledgement, update both the displayed and stored UTC snapshots from the accepted record before combining later edits. Preserve the earlier values only for fields still under review.
- A recurring completion ID identifies the occurrence. When a newer edit obscures which device completed it, check the immutable event's operation ID and payload before treating the attempted title or other edits as confirmed. Fetch the event outside Room, recheck the owner and pending state inside the page transaction, and leave history reconciliation to the history pull.
- Retire a confirmed completion before comparing later active edits. Carry a deferred title or list choice across a subsequent independent completion. Retain the original event labels locally until acknowledgement. Use the visible labels for the attempted write and recalculate them after a rejected attempt. Never rewrite a committed event when a choice is resolved.
- Task completion snapshots are inserted in the same writer transaction as the accepted task change. `TaskWriteCoordinator` supplies completion intent; `TaskRepositoryImpl` resolves the list snapshot and converts timestamps. Do not infer recurring completion from arbitrary deadline edits, and do not generate events during remote pulls.
- `task_completions` has no task/category foreign key. Keep snapshots through reopening and deletion, but include them in active-account reset, unsynced counts, complete inventories and verified seed. Recurring event IDs use task ID plus occurrence UTC millis; ordinary recompletions have distinct IDs.
- `tasks.sourceNoteId` is a create-time association to a live note. Validate the note inside the task creation transaction; ordinary editor overlays and narrow bulk mutations retain the persisted link. Missing/deleted notes must not delete linked tasks.
- Bulk writes hold one foreground boundary and reread each task through the coordinator. Preserve unrelated fields, report partial failures, and do not automatically retry an uncertain/cancelled batch.

## Note organization

- Room 17 adds note pin/archive flags and JSON ID arrays for tags and outgoing note links. These references are part of the whole-note payload, with no new collections or independent relation synchronization. Backlinks are derived from active saved notes. Resolve IDs only against the active cache; missing targets are retained as unavailable links and deleted tags are ignored in display/filter membership.
- Note update/delete reread persisted truth under the shared mutation gate, preserve raw UTC creation time and sync identity, and advance raw UTC update time strictly. Editor saves overlay content and organization; deleting uses current stored organization.
