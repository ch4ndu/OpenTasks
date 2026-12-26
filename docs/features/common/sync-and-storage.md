[Engineering Guide](../../engineering/README.md) / [Provider operations](../../engineering/operations.md)

# Sync and storage

Room 19 holds one active library per installation. Local only works offline. Firebase and PocketBase use the same collections and task conflict rules. For the controls, see [connect devices or change accounts](../../user-guide/sync/devices-and-accounts.md).

## Ownership and activation

`AccountRepositoryImpl` binds the cache to a local owner, a Firebase project and user ID, or a PocketBase origin, instance and user ID. Saved Firebase settings also pin the bucket. The origin includes the scheme. A changed server or account cannot take over a binding.

Shared Ktor clients use fixed HTTPS hosts for Firebase Authentication, Firestore and private Cloud Storage. PocketBase uses the tested origin, its `users` collection and the [OpenTasks routes](../../runbooks/pocketbase-setup.md#install-the-server-package). Neither client follows redirects.

- `AccountMutationGate` serializes writes, sync mutations and account transitions. An operation captures the owner and cache epoch when it starts. The epoch changes when the cache changes. Stale editors, workers, widgets and notification actions must stop before accessing the new library.
- A clean **Connect a backend** sign-in stages the settings and credentials, checks the destination and completes the initial pull before activation. Only a previously verified remote library can reopen offline after a connection failure. Rejected credentials require the original account.
- **Switch account** stays on the same backend. To change providers, use **Logout** first. Both transitions require online verification, a final sync and no pending work. Reviews and pending files can block even the final pass. An unavailable source can keep the transition blocked. Neither action transfers data between accounts.
- Room reset and attachment cleanup are separate durable phases. After a restart, finish pending file cleanup before mounting another library. See [Settings and reset behavior](../settings.md) for legacy data and local clear.

Android uses Keystore to protect credentials, iOS uses a device-only Keychain item and macOS uses the login keychain. Windows and Linux require an owner-only token file and display a storage warning. The app does not persist passwords. Keep tokens, file paths and payloads out of logs.

## Collections and write order

Room 18 introduced record state, checkpoints, task reviews and protected image references. Room 19 adds the two [habit collections](../habits.md). Installation preferences stay local. The ten collections run in this order.

| Order | Collection | Dependency or special handling |
| --- | --- | --- |
| 1–2 | `categories`, `tags` | Lists and the tag catalog |
| 3 | `tasks` | Depends on categories. Holds Shortlist, subtask JSON and the optional source note ID. |
| 4 | `attachments` | Depends on tasks. [Image bytes](attachments.md) travel separately. |
| 5 | `task_tags` | Depends on tasks and tags. The remote ID is `taskId:tagId`. |
| 6–7 | `notes`, `countdowns` | Note links and tags travel inside each note. |
| 8 | `task_completions` | Follows tasks. History survives deletion of the task or list. |
| 9–10 | `habits`, `habit_checks` | A check has no sync parent. Deleting a habit hides its checks. |

Repositories convert local timestamps to UTC milliseconds. A soft delete leaves a record marked as deleted, called a tombstone. Habit check day keys remain civil dates across time zones.

`SyncService` pulls each collection before pushing it. Initial sign-in only pulls. A pristine Inbox in an otherwise empty library does not trigger a cloud write. A failed pull prevents that collection’s push. A failed collection blocks dependent collections. Independent collections can continue after ordinary failures. A stale session, rejected credentials or changed destination stops the pass.

Pulls order records by `changedAt` and record ID. The client commits an accepted page and its checkpoint together, using revisions to ignore repeats. Missing or incomplete responses cannot establish deletion. Conditional writes carry an operation ID so a lost reply can be reconciled without acknowledging a newer local edit. Firebase uses Firestore transactions. PocketBase verifies the server instance and account sequence and retains operation receipts.

## Upload from Local only

1. **Settings → Sync → Connect a backend** authenticates a candidate separately. The preview counts all ten collections, including tombstones. A reservation or existing cloud data blocks upload. Open an existing cloud library from Welcome on a separate clean installation.
2. **Upload and connect** cannot be cancelled once started. The app rechecks the owner, content and image bytes, freezes the source and claims an empty account transactionally. Firebase checks the marker and all ten collections. PocketBase checks the account phase, records, files and operation receipts.
3. `ServerSeedExecutor` writes in dependency order with one import ID. It verifies records and image bytes before finalizing the reservation and activating the account. The source digest includes both habit collections if either contains rows. Omitting both when empty preserves uploads frozen before Room 19.
4. A competing claim leaves the losing library local. Interrupted work must [resume on the originating device](../../runbooks/firebase-import-recovery.md). Never merge libraries or replace a populated destination.

## Concurrent task changes

The client keeps the earliest unsynced baseline for each field group. Independent edits can merge. Dates, reminders, recurrence and completion status stay together. **Review changes** compares **Original**, **Synced** and **Mine**. **Later** keeps the choice pending. Resolution checks the latest server version again. A deferred title choice need not block an independent date or priority change.

Task deletion wins. A competing edit becomes a device-local recovery draft with protected image paths. **Save as new task** creates fresh task and image IDs and removes the draft in the same transaction. Cancelling or failing to save retains the draft. **Discard edit** requires confirmation. Losing that device or clearing storage can lose the draft.

A normal completion commits the task and its immutable [logbook event](../tasks.md#completion-logbook) together. Queued completions retain their order. A final completion can travel with a deletion. A second device can briefly see an intermediate occurrence. To fit a write limit, the client can reduce the intermediate payload or shorten history labels with an ellipsis. It keeps the full local deletion and can preserve both competing edits as separate drafts. Shorten an oversized recovered copy before syncing.

Categories, tags, notes, countdowns and habit definitions resolve competing edits as whole records by UTC update time. Clock skew can affect the winner. Deletion takes precedence for habits and their immutable checks. Only tasks use **Review changes**.

Next, run the [shared provider checks](../../runbooks/sync-provider-verification.md) or follow the [user recovery guide](../../user-guide/sync/recovery.md).
