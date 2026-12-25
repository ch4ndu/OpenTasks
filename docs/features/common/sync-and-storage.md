# Sync and storage

## Using the app

Room stores the active library on each device. Choose Get started for Local only, or Connect a backend for an existing Firebase or PocketBase account. See [setup](../../../README.md#optional-sync) and [end-to-end checks](../../runbooks/sync-provider-verification.md). The last verified settings can prefill setup after sign-out. Clear Local Data removes those settings.

Connecting a local library is optional. Sign in from Settings, check the destination and review the counts. If the account already contains data, keep using the local library, try another account, or open the cloud library on a clean installation. Neither copy replaces the other.

On confirmation OpenTasks checks the local content again and reserves an empty account. A marker in Firebase `users/{uid}` or PocketBase `ot_accounts` identifies the import while the app copies and verifies the library. Other clients must wait until the marker becomes ready. If interrupted, [retry from the original device](../../runbooks/firebase-import-recovery.md).

## Concurrent task changes

Each editing device keeps the version it started from. Changes to independent fields can merge. If two devices change the same value differently, **Review changes** shows the original value, the synced value and this device’s edit. Choose the desired value or leave the review for later. A newer edit can require a fresh comparison.

If a task was deleted elsewhere, it stays deleted. The device holding the unsynced edit keeps a local recovery draft, including its retained images. Open **Review changes** from the banner or Settings → Sync. **Save as new task** opens a prefilled editor. Cancel to leave the draft pending, or save to create a new task with a new ID. **Discard edit** requires confirmation. Drafts survive an app restart on that device. Clearing app storage or losing the device can lose a draft.

Categories, tags, notes, countdowns and habits still use the latest whole record by UTC update time, except that a deleted habit stays deleted. A device with an incorrect clock can win a simultaneous edit to one of these records. Review changes covers tasks only.

## Data and sync protocol

Room schema 18 adds per-record sync state, pull checkpoints, reviews and protected image references. One active cache is bound to a local owner or to a Firebase project and UID, or to a PocketBase origin, instance and user. A boundary epoch invalidates stale actions after a reset or switch. Old PocketBase credentials and records are never imported. Ambiguous or legacy caches stay blocked until explicitly reset on that device. Keep older installations and backups separate.

Shared Ktor clients use Firebase Authentication, Cloud Firestore and private Cloud Storage over HTTPS for Firebase. PocketBase uses its users collection and authenticated OpenTasks routes with conditional, transactional writes. The owner’s collections are `categories`, `tags`, `tasks`, `attachments`, `task_tags`, `notes`, `countdowns`, `task_completions`, `habits` and `habit_checks`. App preferences stay local. The ten collections are checked for emptiness, including deletion markers, before claiming an unused namespace.

Pulls are ordered by server change time and document ID. Revisions protect against reapplying delivered records. A write reads the current document in a transaction and carries its operation ID so the client can reconcile a lost reply. Server deletions are tombstones. A missing response or incomplete page cannot authorize resurrection. Task completion and its history event are committed together during normal sync. Images use private versioned objects and separate metadata. See [attachments](attachments.md).

If you mark an oversized task Done and delete it before it syncs, OpenTasks can send the deletion and completion together. If the two devices also have competing edits, you may see separate drafts in **Review changes**. Saving one as a new task leaves the other available. Shorten an oversized draft before syncing a new copy. The original device keeps the full history labels. If the history entry itself is too large, other devices may show an ellipsis for the title or list name.

If several completions are waiting, OpenTasks sends them in order. Another device syncing between those writes may briefly see the next occurrence before it receives the deletion. An oversized intermediate task may omit its description or other details. The original device keeps the full local copy.

Sign-out and account switch require a successful online sync and no pending local work. A confirmed transition blocks normal use until the replacement cache and file cleanup are safe. Local clear applies only to this installation. Switching accounts stays on the current backend. To select a different backend, sign out first. If the backend is permanently unavailable, sign-out may remain blocked to protect unsynced work.

## Platform credential storage

Android protects tokens with Android Keystore, iOS uses a device-only Keychain item and macOS uses the login keychain. Windows and Linux use an owner-only application file where supported and display a weaker-storage warning. Passwords are never persisted.
