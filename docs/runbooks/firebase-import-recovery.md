[Provider operations](../engineering/operations.md) / Upload recovery

# Recover an interrupted local upload

Use this procedure for Firebase or PocketBase after **Upload and connect**. A reservation can outlive the device that created it. If another device shows **Setup in progress**, leave it waiting. See [recovery in the app](../user-guide/sync/recovery.md) for the screen-by-screen path.

1. Preserve the originating installation, local files and credentials. Pause other writes. Do not sign out, clear storage, reinstall or change the destination.
2. Restore connectivity on that device. Reopen OpenTasks and retry the pending setup with the same account. The app must finish verification before normal sync resumes.
3. If blocked, compare the pending transition with the provider state below. Inspect identifiers privately. Keep credentials, user data and file paths out of reports.
4. Check the frozen source against the [ten-collection inventory](../features/common/sync-and-storage.md#collections-and-write-order), including tombstones, completion history, habits, checks and image bytes. Counts alone cannot establish a match.

| Provider | Evidence to compare |
| --- | --- |
| Firebase | Original project, bucket and authenticated UID. Compare the transition’s import ID with `importId` and `state` in `users/{uid}`. The source digest stays on the device. |
| PocketBase | Original origin including scheme, instance and user. Compare `phase`, `importId`, `digest` and the account sequence in `ot_accounts`. Stop if the sequence regressed. |

## Interpret the reservation

If setup returns to Local only before reservation, correct any reported attachment or size problem and review a fresh preview. Keep the source frozen throughout a pending upload.

- **Claim pending** · The app retries the original claim. If another operation won, the losing library stays local. Do not start another upload to the occupied account.
- **Importing** · Only the originating operation with the same frozen source may resume. `ServerSeedExecutor` verifies records and files, then records `verifiedImportId` locally before asking the server to finish.
- **Ready after a lost reply** · The app checks the import ID and source digest. With durable verification for this import, it leaves later server edits for normal sync. Otherwise it verifies the full inventory and rechecks the marker. A ready marker never authorizes a second transfer.

If the source is lost or the evidence differs, stop and preserve both stores. Leave the reservation locked. Never mark it ready by hand, delete the marker or infer abandonment from elapsed time. Use a separate fresh account for any new test.

After recovery, confirm a task and its image on a second device using the [shared release checks](sync-provider-verification.md).
