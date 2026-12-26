[User Guide](../README.md) / [Sync](README.md)

# Use your library on more than one device

These steps use the development build with **Get started** and **Connect a backend**. If you see **Use without sync**, **Previous data on this device** or **Sign in again**, [check your starting screen](recovery.md) first.

## Add another device

1. On the device that already syncs, open **Tasks** → **Settings** (gear). Check the project or server under **Sync** and **Current account** under **Account**. Select the **Sync** row and wait for **Connected**. If an upload is still in progress, [finish it here](recovery.md#setup-in-progress) first.
2. Use a clean installation on the other device. On Welcome, choose **Connect a backend**. **Get started** creates a separate local library. If the second device already has local work, keep it intact and use a different device or a fresh user profile.
3. Follow [Connect to Firebase](firebase-connect.md) with the same project and bucket or [Connect to PocketBase](pocketbase-connect.md) with the same server address. Use the same account. An identical email on another server opens a different library.
4. Wait for the library to open. Select **Sync** in Settings and look for a familiar task. If it is missing, check the account and destination on both devices before adding anything.

## Upload a local library

Use this path only if **Settings** → **Account** says **Local only**. You need an empty account and a reliable connection. Keep other devices out of that account until the upload finishes.

1. From **Tasks**, open **Settings** → **Sync** → **Connect a backend**. Follow the [Firebase](firebase-connect.md) or [PocketBase](pocketbase-connect.md) sign-in steps. **Sign in** checks the account before anything uploads.
2. At **Upload to this account?**, verify the email, project or server, then scroll through **On this device**. Check the counts for tasks, attachments, notes and other records. Counts can include deleted entries kept for sync. Choose **Cancel** if the destination or counts look wrong.
3. **You cannot cancel once the upload starts.** If everything is correct, choose **Upload and connect**. Keep this device online and OpenTasks open while it copies and checks the records and images.
4. When your library opens, check **Current account** and select **Sync**. After **Connected**, [check the library on another device](#check-a-task-and-image-on-two-devices).

**Account already in use** means the app cannot upload this library there. Choose **Keep using locally** or **Try another account** with an empty account. Even an account with no visible tasks can contain other records. To open an existing cloud library, [sign in from Welcome on another device](#add-another-device). OpenTasks keeps the two libraries separate.

If the message says **Setup in progress**, [resume on the original device](recovery.md#setup-in-progress).

## Check a task and image on two devices

**Connected** reports the result of a sync on this device. To check that both devices received the changes, try this example with a small, nonprivate JPEG. A separate, fresh user profile signed in to the same account can stand in for the second device.

1. On the first device, open the **Tasks** overview. Choose **Add task** (the plus button) → **Full task**. Enter **Check packing list** and leave it in **Inbox**.
2. Choose the paperclip (**Add from gallery**). Select the image and wait for it to load. Choose the **Done** checkmark in Classic or **Save** in Reimagined.
3. Open **Settings** and select the **Sync** row. Wait for **Connected**, then [add the second device](#add-another-device) if needed and sync there too.
4. On the second device, open **Tasks** → **Inbox** → **Check packing list**. Select the middle of the thumbnail to open the full image. The small × on the thumbnail removes the image. If only the title arrives, [check image sync](recovery.md#tasks-sync-but-images-do-not).
5. Close the full image, change the title to **Check packing list together** and save. Sync the second device, then the first. Look for the new title on the first device.

## Work offline

Finish signing in online first. Open any images you will need before disconnecting. After OpenTasks has verified the account, you can work with saved items offline. Edits stay on that device until sync succeeds. Initial sign-in and unfinished account changes need a connection.

When you reconnect, open **Settings** and select **Sync**. Look for **Connected** and [review competing edits](recovery.md#review-changes) if prompted. Check the result on the other device before relying on it.

## Switch accounts or sign out

Both actions remove the previous account's local copy, including downloaded images. Synced data stays on the service. Neither action transfers data between accounts or providers.

1. Stay online. Save your edits, finish image uploads and resolve **Review changes** under **Settings** → **Sync**. Select **Sync**. OpenTasks verifies the current account and runs a final sync before the change.
2. To use a different account on the **same** project or server, choose **Settings** → **Account** → **Switch account**. Check the destination, enter the other user's **Email** and **Password**, then choose **Switch account**. Check **Current account** and the new library before editing.
3. To sign out, choose **Settings** → **Account** → **Logout** and confirm **Logout**. Wait for Welcome. To change projects, servers or providers, choose **Connect a backend** there.

If the change is blocked, [resolve the message](recovery.md) while the original device and account are still available.
