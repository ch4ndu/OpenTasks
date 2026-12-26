[Provider operations](../engineering/operations.md) / Firebase

# Firebase setup and end-to-end checks

Use a disposable project, clean installation profiles and synthetic data. Preserve existing installations and backups. These are pending live checks. See the [Firebase setup walkthrough](../user-guide/sync/firebase-setup.md) for console steps and the [shared sync contract](../features/common/sync-and-storage.md) for expected behavior.

**Before upgrading clients to habits**, preserve the existing rules and back up Firestore records and Storage objects together. Keep their original account IDs. Publish the current [Firestore rules](../../firebase/firestore.rules). Older rules reject the two habit collections, which can block initial sign-in as well as sync. Verify access with the updated clients before rollout.

## Prepare the project

1. Review [Blaze billing for Cloud Storage](https://firebase.google.com/docs/storage/faqs-storage-changes-announced-sept-2024), costs and locations before provisioning. Create a test project in the [Firebase console](https://console.firebase.google.com/). Enable Email/Password under Authentication. Create disposable users A and B. Keep passwords out of builds, logs and source control.
2. Enable the required billing plan. Create the default Cloud Firestore database in Native mode and the default Cloud Storage bucket. Start with access locked.
3. Publish the [Firestore rules](../../firebase/firestore.rules) and [Storage rules](../../firebase/storage.rules). Grant Storage permission to read Firestore for rule evaluation when prompted. Apply all nine [single-field index exemptions](../../firebase/firestore.indexes.json) across tasks, notes and countdowns. Stop on compilation, publishing or permission errors. Leave both users’ data empty. The app creates the account markers.
4. Check [client key restrictions](https://firebase.google.com/docs/projects/api-keys) for email sign-in, account lookup and token renewal on every target. Use the same project and bucket on each device.
5. Build from the same revision on Desktop, Android and iOS. Test **Get started** offline on a separate profile without client settings. Record the revision, OS, build type and results without secrets or personal data.

## Enter settings

On each clean profile, choose **Connect a backend → Firebase**. Enter **Project ID**, **Web API key** and **Default storage bucket**. The bucket must be the project ID followed by `.appspot.com` or `.firebasestorage.app`, without `gs://`. Alternatively, **Import Firebase JSON** accepts UTF-8 files up to 256 KiB. Use a `google-services.json` with one distinct client key or replace the example values in this three-field file.

```json
{
  "projectId": "example-tasks",
  "apiKey": "REPLACE_WITH_WEB_API_KEY",
  "storageBucket": "example-tasks.firebasestorage.app"
}
```

Review the values and choose **Continue**, then **Sign in** with an ordinary test account. No rebuild is needed. The app saves verified client settings locally. Never supply an administrator key, password or service account file as configuration. To repair a previous build or rotated key, use the same project, bucket and account. Test an incorrect project and verify the original library stays protected. See [connect to Firebase](../user-guide/sync/firebase-connect.md).

## Exercise two devices

Use two clean profiles signed in as A. Let the initial sync finish on each. Use **Settings → Sync → Sync** to request a pass. **Connected** alone cannot establish image transfer. Open the image on the receiving device.

For each offline edit, start from a task both devices have already received. Disconnect the phone before the first change. Sync Desktop before reconnecting the phone. Repeat the conflict checks in the reverse order and in both interface modes.

| Action | Expected observation |
|---|---|
| Create a task and attach a small image on Desktop. Sync, open on the phone, then restart offline. | Task, image and thumbnail remain usable. A queued edit survives restart and arrives on Desktop once connectivity returns. |
| Edit a title on one device and change priority on the other. | Both edits survive. No review is required. |
| Move the same Friday deadline to Monday and Tuesday. | Review changes shows original, synced and proposed values. Later keeps it pending. Reopen from Settings after restart. Exercise both choices and verify convergence. |
| On the phone move Friday to Monday and save. In a second save, set High priority and mark it Done. On Desktop move Friday to Tuesday and leave it open. | After reconnecting and choosing Later, both devices show Tuesday, open and High. Review changes retains Monday and Done across restart. Use mine creates one completion. Repeat with Use synced and verify no completion. |
| Repeat with Desktop also turning on daily recurrence. Then try an existing daily task with the phone moving it to Monday and choosing Complete series. | Before choosing, check that the phone proposal shows Monday, Done and no recurrence. Use mine must finish the task once. Use synced must retain the active Tuesday series without creating a completion. |
| Choose Later on the series conflict. On Desktop move the open series to Monday and sync. | The task stays open after restart. The proposal to complete the series remains in review until you decide. |
| On a daily task move the phone deadline to Monday and complete just that occurrence. Move the Desktop deadline to Tuesday. | Both next deadlines can be Tuesday. The phone proposal identifies the Monday completion. Use mine records it once. Use synced leaves it out of the logbook. |
| After choosing Later, add the displayed open task to Shortlist, then choose Use synced for the schedule. | Shortlist membership survives sync and restart. The rejected completion leaves no logbook entry. |
| Interrupt a Done write before commit and star the completed task offline. Move its deadline on Desktop. Reconnect, choose Later, unstar it, then choose Use synced. Repeat with Complete series and Complete this occurrence, changing only the reminder on Desktop. | The star can sync while the schedule choice waits. After the reversal and a restart, both devices show an open, unstarred task and no new completion. The daily task keeps its original date and the synced reminder. |
| Offline, complete a task, reopen it and star it. Change its deadline on Desktop. Reconnect, defer review, unstar the task and choose Use synced. | The latest star choice survives restart and another sync. The task stays open on the synced deadline with no extra history. |
| Defer a series completion, then rename the displayed task offline. Delete it on Desktop and reconnect the phone. | Save as new task shows the latest local title and the proposed schedule. Saving the copy leaves the original deleted. |
| Edit again on Desktop while the phone has the comparison open. | A stale choice cannot overwrite the third change. A fresh comparison shows current values. |
| Delete on Desktop and edit the title offline on the phone. | The task stays deleted. Dismiss the banner, restart and open Settings → Sync → Review changes. Cancel Save as new task, then retry and save. Exactly one new task appears with the edited title and retained images. Repeat with a second task and confirm Discard edit. |
| Rename a completed task while reopening it offline, then delete it before reconnecting. | After sync and restart, expect no review, no pending edits and one original completion. Repeat with a competing rename on the other device. Both titles should be recoverable and the task should stay deleted. |
| Complete one recurring occurrence on both devices. | One history entry and one advance. Reopen and complete a nonrecurring task again to check distinct history. |
| On the phone, edit a note and a countdown. Use **Settings → Import from .ics file** to import a new calendar event. Attach an image to the imported task and mark it Done. Sync both devices and check Desktop before deleting the task on the phone. Sync both again. | Desktop shows both edits and the task in **Calendar Imports**. Open its image. Inspect Desktop’s Room database read-only. The `task_tags` row linking the task to **Imported** changes from `isDeleted = 0` before deletion to `isDeleted = 1` afterward. The list and tag remain. The task stays hidden, its logbook entry remains and cleanup removes the remote image. |
| Add checks for the same habit offline on both devices. Sync, then delete the habit on one while the other adds another check offline. | Both independent checks survive the first sync. After deletion the habit and its checks stay hidden. Other records still sync. |
| Sign out or switch with pending work. Retry after resolving and syncing. | Pending work blocks the transition. After switching to B, no A data appears in the app, files, widgets or reminders. Stale taps cannot modify B. |

## Test a local library

Use a clean Local only profile with a task, note, image, habit and check. Try connecting to populated A. Verify that A receives zero writes and the local profile still holds all its content. Try an empty account. Confirm the upload on one device while a second device attempts a competing upload. Only one can reserve the account. Interrupt the winner during transfer and restart it. Verify the ten collection counts, each record and the image bytes, then sign in on another device. Follow [upload recovery](firebase-import-recovery.md) if setup stops.

## Release checks

- Exercise denied signed-out and B access to A’s records and objects, including listing, creation, overwrite and deletion. Use test identities with ordinary client privileges. Verify the original data from A after each denial. Check invalid schema, revision, parent, image type, size and import ID.
- With a test client, attempt an open-to-Done update without history, a separate event with no matching task operation, a second event on a completed task, a reused lifecycle on reopen, a mismatched recurring occurrence ID and an occurrence that fails to advance. Expect each write to be denied. Also reject unknown status, priority and recurrence values, an invalid recurrence anchor, a deleted Inbox, an end without a start, a reversed range, a completed task on the shortlist and a completion timestamp on an open task. Confirm a legitimate completion, reopen, re-completion and import of prior history still succeed.
- Move a daily task from July 10 to July 1 and complete the occurrence in the same save. Expect a July 2 deadline and one history entry for the July 10 occurrence. Repeat with a later date. Also move July 10 to July 9 and complete the occurrence. Check that the next actionable date skips the already completed July 10. Sync both devices, reopen offline and complete again. Verify distinct history and a working series.
- Use a synthetic description over the client size limit. Confirm that upload stops before reservation, the original value is editable and a deleted oversized task does not block later sync. Retry a dropped response and reopen. Verify the deletion and the next independent edit on the other device.
- Repeat with a completed task deleted offline before sync, both for a new task and for one already on the server. Check that the deletion and one immutable history entry commit together. Reject a history write with a different operation, a reused lifecycle or another user's task. Drop the reply and restart. Verify one completion, no active task and a successful subsequent sync.
- On a synced task, change the deadline and add an oversized description in one offline edit. Change the title from A to B, complete the task and delete it. On another device, sync title C before the first device reconnects. Restart after sync. In **Review changes**, open **Save as new task** for each draft and verify both B and C are available. Cancel each time. Confirm the original remains deleted, there is one completion and an unrelated task still syncs.
- Repeat with two edits that fit separately but exceed the limit together, such as a large local description and a large synced title. Verify the recovery editor offers the original server description with the synced title. For a daily task, change its reminder, choose **Complete series**, then delete offline. Verify one history entry for the original occurrence after reconnecting.
- Interrupt a pull after a daily task due July 9 arrives but before its existing July 10 completion does. Mark the July 10 reminder done and edit the title differently on both devices. Reconnect, choose Later and restart. July 9 must still be actionable. Complete it and add July 11 to Shortlist before sync. Verify the next occurrence stays on Shortlist and each completed date has one history entry.
- On a new daily task with an oversized description, complete one occurrence, complete the series and delete it before the first sync. Drop the first reply and restart. Verify two history entries, no active task and no pending writes. Repeat with a second device renaming the intermediate occurrence before the first device reconnects. Recover the rename in **Review changes**. Repeat on an existing task with competing titles and check both drafts.
- Drop a title update before commit, change the deadline and priority together offline and set a competing title on the other device. Reconnect and defer review. Verify the synced title, new deadline and priority on both devices and the proposed title in Review changes after restart.
- Repeat on an ordinary task and mark it Done in the same offline save. While the title choice waits, verify both devices show Done with the new deadline and priority. Check for one completion with the synced title, including after resolving the title choice.
- Before that completion commits, change the competing title and list again on the other device. Check that the logbook shows the labels accepted with the completion. Repeat with both devices agreeing on the same values. No comparison should remain.
- With title, list and deadline in dispute, choose **Use synced** for title and list. Sync and restart, then choose **Use mine** for the deadline. Verify the accepted labels in the task and its single logbook entry. Repeat with the choices in the opposite order.
- Rename a daily task from A to B while completing an occurrence. Lose the reply after commit. On the second device, sync and change B back to A. Reconnect the first device. Verify A survives a restart and another sync, with exactly one completion and no repeated rename.
- On a daily task titled A, rename to B while completing an occurrence. Interrupt the write before it commits. Offline, rename to C, complete the series and delete. Have the other device complete the original occurrence and rename it to B. Reconnect. Verify one completion per occurrence, a deleted task and separate recoverable titles B and C.
- Check lost network responses, concurrent writes, tied timestamps, rejected credentials, token refresh and an offline cold start. An incomplete pull must leave the checkpoint retryable.
- Verify the Local only upgrade and blocked legacy cache on disposable profiles. Confirm that no old data is exposed, uploaded or erased before explicit reset.
- Repeat the relevant checks on packaged macOS, Windows MSI and Linux Deb builds. Check Android widgets, notifications and scheduled sync, iOS background refresh and share intake, and Desktop resume.

Stop rollout on an access leak, data loss, unintended resurrection, duplicate completion, unsafe recovery or unsupported target. Keep both original and test stores available for diagnosis.

Complete the [shared provider release checks](sync-provider-verification.md) before distribution.
