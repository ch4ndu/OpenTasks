[Engineering Guide](../engineering/README.md) / Accounts and preferences

# Settings

`SettingsViewModel` owns installation preferences, permission checks, manual sync and export requests. `AuthViewModel` supplies account state and actions. Both use domain operations. See [change settings](../user-guide/settings.md) and [manage devices and accounts](../user-guide/sync/devices-and-accounts.md) for the controls.

## Entry points and account state

Identify the build by its Welcome screen. The development build offers **Get started** and **Connect a backend**. Tag v1.2.0 used **Use without sync** at sign-in and **Connect to PocketBase** in Settings. Both can display version 1.2.0. If **Replace server data?** appears, stop before confirmation. Preserve a connected legacy installation, its server and backups before any upgrade.

| State | Available path |
| --- | --- |
| Clean installation | **Get started** creates a local library. **Connect a backend** opens a pre-created Firebase or PocketBase account, including an existing cloud library. |
| Local only | **Settings → Sync → Connect a backend** checks a candidate for upload. Review the account, destination and counts. **Upload and connect** requires an empty destination and cannot be cancelled once started. For **Account already in use**, choose **Keep using locally** or **Try another account**. Open the cloud library on a separate clean installation. |
| Signed in | The **Sync** row requests a pass. **Connected** alone cannot establish a round trip. **Review changes** remains available for pending comparisons and drafts after the banner closes. **Switch account** stays on this backend. Use **Logout** before changing providers. |
| **Sign in again** | Use **Review settings** when offered and sign in to the original destination and account. If the destination cannot be verified, use **Retry**. |
| **Previous data on this device** | An ambiguous or legacy cache stays blocked. Stop before **Start fresh on this device** and **Erase device data**. Confirmation permanently deletes device records and files, including unsynced work. The old server is untouched. |

Local only has no manual network sync, connection error or network pull-to-refresh. Remote account changes require an online final sync and no pending work. The app offers no account creation, invitations, password reset, shared libraries or bypass for pending changes. See [sync and storage](common/sync-and-storage.md) and [recovery](../user-guide/sync/recovery.md).

## Preferences and device data

- Room stores **Theme**, **Text size** and **UI experience** for the installation. Classic is the default. Switching to Reimagined uses the same library.
- **Permissions** reflects notification, exact alarm and calendar access. Desktop disables both notification rows. See [reminder scheduling](common/reminders.md).
- Dedicated import ViewModels handle calendar, ICS and CSV input. Settings owns the [task export request](common/import-export.md) through native completion or cancellation.
- **Account → Clear local data** permanently deletes the Local only library and forgets the last backend settings. Logout can retain verified settings for the next setup. Neither action is a recovery procedure.

Local clear persists `LOCAL_CLEAR` in phase `PRE_RESET` under `AccountMutationGate`. The Room reset records `FILES_PENDING` atomically. A restart retries file cleanup before clearing credentials and publishing `SignedOut`. The previous cache cannot remount during cleanup.
