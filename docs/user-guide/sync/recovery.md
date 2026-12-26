[User Guide](../README.md) / [Sync](README.md)

# Fix sync and recover edits

Keep the original device, files, sign-in details and backups intact. **Do not clear data, reinstall or switch servers to fix a sync problem.** Find the screen or message below.

## Previous data on this device

**Before installing a new build**, stop if your old copy connects to PocketBase. Keep the old app and server available. Ask the owner to preserve the database and images together. OpenTasks has no in-app transfer from a legacy PocketBase installation or between providers.

The v1.2.0 tag shows **Use without sync** at sign-in and **Connect to PocketBase** in Settings. The development build shows **Get started** and **Connect a backend**. Both can display 1.2.0. If you see **Replace server data?**, stop. Confirming can delete the account's existing server data.

If **Previous data on this device** is already on screen, OpenTasks cannot safely connect that library. Nothing has been uploaded from this screen. Check **Unsynced records** and **Pending files**. **Unknown** means the app could not count them.

Stop at **Start fresh on this device**. If the confirmation is open, choose **Cancel**. **Erase device data** permanently removes all OpenTasks records and files on this device, including unsynced work. The old server and settings stay untouched. Only proceed if you intend that permanent loss. To keep the library, leave this installation alone and [use a separate device](../getting-started.md).

## Sign in again

1. Go online. Check the destination shown. If **Review settings** is missing or the original destination cannot be verified, choose **Retry**. If it still cannot be verified, stop and ask the owner for help.
2. Choose **Review settings** when available.
   - For Firebase, check the original **Project ID** and **Default storage bucket**. Enter the current **Web API key** for that project and choose **Continue**.
   - For PocketBase, check the original **Server address**. For HTTP, [review the warning and consent again](pocketbase-connect.md#when-the-address-starts-with-http). Choose **Test connection**.
3. Enter the original account's **Email** and **Password** and choose **Sign in again**. Wait for the library to open, then use **Settings** → **Sync** to check for **Connected** and your saved work.

**The destination has changed** means you should stop. Ask the owner to check the original project and bucket or the identity of the PocketBase server. A replacement server at the same address is a different destination. If the message says the backend is incompatible, check the app and server versions together before retrying.

## Setup in progress

An interrupted upload can leave an account reserved for the device that started it. If another device shows **Setup in progress**, leave that device waiting.

1. On the original device, preserve the local library, attachments and saved credentials. Restore the connection to the original service and reopen OpenTasks.
2. At **Completing account change** or **Restore session**, keep the app open. Select **Retry** if offered. If prompted, [sign in again](#sign-in-again) with the account used for the upload.
3. Wait for the library to open. Sync and [check a task and image](devices-and-accounts.md#check-a-task-and-image-on-two-devices) before resuming normal work on other devices.

If the original device is lost or setup stays blocked, keep both copies intact. Ask the owner to follow [interrupted upload recovery](../../runbooks/firebase-import-recovery.md). Waiting longer does not free the account. Never start a second upload or ask someone to mark a partial upload complete.

## Review changes

Changes to different parts of a task can sync together. If two devices move the same Friday deadline to different days, you decide which date to keep.

1. Choose **Review changes** in the banner or under **Settings** → **Sync** on the device with the pending edit. Select the task if a list appears.
2. Compare **Original** (Friday), **Synced** (for example, Tuesday) and **Mine** (Monday on this device). Check the reminders, repeat settings and completion status too. These travel with the date.
3. Choose **Use synced** for Tuesday or **Use mine** for Monday. Choose **Later** to keep the proposal on this device and return to it from Settings.
4. If you see **Waiting for sync**, reconnect and select **Sync**. Check the final value on both devices. If the task changed again, compare the latest values before choosing. If the editor stayed open, return to it and save again after the review syncs.

### Deleted task

The original stays deleted. A competing edit may still be on the device where you made it.

1. If the editor says the task was deleted elsewhere, save the edit before leaving. If prompted, **Save edit without new images** keeps your text. Keep the original images so you can add them again.
2. Open **Review changes** → the **Deleted task** entry → **Save as new task**. Check the list, tags and image count. If the old list is gone, choose another or keep **Inbox**.
3. Choose **Done** in Classic or **Save** in Reimagined. Add any new images again and sync the new task. Cancelling the copy leaves the draft available for later.

**Discard edit** followed by **Discard** permanently loses the local edit. Choose **Later** if unsure.

## Tasks sync but images do not

1. On the original device, open the task and its thumbnail. If the image was never added, keep the source file and retry adding it. If the icon says **Pending**, **Failed** or **Blocked**, keep the device online and select **Sync**. Preserve the original file while investigating.
2. For Firebase, ask the owner to check the default bucket, Blaze billing, [both published rules and Storage permission to read Firestore](firebase-setup.md#create-the-database-and-image-storage).
3. For PocketBase, ask the owner to check the [proxy configuration](pocketbase-setup.md#connect-other-devices-over-https), room for multipart uploads and access to the saved image files.
4. Sync the first device and then the second. Open the full image on the second device to confirm transfer.

## Other messages

| Message | What to do |
| --- | --- |
| **Account already in use** | Choose **Keep using locally**. [Review the options for an occupied account](devices-and-accounts.md#upload-a-local-library). |
| **Your local data changed** | If you are back in **Local only**, connect again and check the latest counts before confirming. |
| **An item is too large to sync** | Preserve a copy of the text. Split long notes or shorten large descriptions, then retry. |
| **A local attachment could not be uploaded** | Keep the original device and file. Check that the image opens locally before retrying. |
| **The email or password was rejected** | Check the destination and ordinary user account with the owner. Keep passwords private. |
| **Could not reach the backend** or **Sync failed** | Check connectivity, the server address and certificate. Restore any required VPN, then retry. |
| **Secure credential storage is unavailable** | Restore access to your device's keychain or private user storage before trying again. |
| **Finish reviewing changes and sync pending uploads** | [Resolve reviews](#review-changes) and finish image transfers. Sync online before [switching accounts or signing out](devices-and-accounts.md#switch-accounts-or-sign-out). |

For more help, [check common problems](../troubleshooting.md). Share the exact message, device type and step that failed. Leave out passwords, keys, private files and task content.
