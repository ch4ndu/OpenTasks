[User Guide](README.md) / Getting started

# Get started with OpenTasks

## Where are your tasks now?

- **Already syncing on another device?** Keep the original installation intact. If you're using the current sync service, [open the same account on a fresh installation](sync/devices-and-accounts.md) before adding anything locally.
- **Only on this device?** Keep that installation. You can [upload your library to an empty account](sync/README.md) later.
- **Starting from scratch?** Choose **Get started** on Welcome. You can [add your first task](#add-your-first-task) without an account or internet access.

## Before you install

Once a newer build upgrades your library, **never open that library with an older build**. This applies even if you use OpenTasks without sync or both builds show **1.2.0**.

Desktop builds share data under the same computer login. To compare builds, use a separate login or another device.

> **If an older installation is connected to PocketBase, stop before upgrading over it.** Keep the original device, installation and backups intact. OpenTasks has no in-app transfer from legacy PocketBase or between providers.

These guides describe the development build. Android and Desktop can show version **1.2.0** for two different builds. Look for the sign-in options or the connection choice in Settings.

| Buttons | Which build you have |
| --- | --- |
| **Get started** and **Connect a backend** | The development build described here |
| **Use without sync** at sign-in or **Connect to PocketBase** in Settings | The older [v1.2.0 tag](https://github.com/ch4ndu/OpenTasks/tree/v1.2.0). Stop at **Replace server data?** Confirming can erase existing data on the server. |

## Get a build

There are currently no published builds on [GitHub Releases](https://github.com/ch4ndu/OpenTasks/releases). Ask someone you trust who builds OpenTasks for a copy for your device, or [build it from source](../engineering/development.md).

| Platform | What to ask for |
| --- | --- |
| Android 8.0 or later | A signed Android app package (APK). Open the file on your device and follow the installation prompts. |
| iOS 18.2 or later | A build signed for your device. Ask the builder to help install it using Xcode on a Mac. |
| macOS | A DMG. Open it and copy OpenTasks to Applications. |
| Windows | An MSI. Open it and follow the installer prompts. |
| Linux | A DEB on systems that accept Debian packages. Install it with your package manager. For other distributions, see the [source build instructions](../engineering/development.md). |

## Check the opening screen

Launch OpenTasks and follow the path that matches your screen.

| On Welcome | Choose one path |
| --- | --- |
| My tasks are in an existing account | Select **Connect a backend**. Follow the steps for [Firebase](sync/firebase-connect.md) or [PocketBase](sync/pocketbase-connect.md). |
| I want to run my own service | [Choose a service and set it up](sync/README.md), then return to **Connect a backend**. |
| I want to start on this device | Select **Get started**. Your work stays here. **Settings → Sync → Connect a backend** can upload it to an empty account. It cannot open an account that already contains your tasks. |

If you see either of these messages instead, keep your data in place and [follow the recovery guide](sync/recovery.md).

- **Previous data on this device** means OpenTasks can't safely connect this library. Stop at **Start fresh on this device**. Confirming **Erase device data** permanently deletes local records and files, including unsynced work.
- **Sign in again** means the existing session needs attention. Choose **Review settings** if offered. Check the original project and bucket or server, then use the original account. If the destination can't be verified, choose **Retry**.

## Add your first task

1. Open **Tasks**. In Classic, select **Add task** near the bottom. In Reimagined, select **+** at the top.
2. Choose **Quick add**. Type `Buy milk today` and leave the suggested date selected.
3. Select **Add**, then open **Today** in Tasks. You should see **Buy milk**. Open it to check its date and list (**Inbox**).

If the whole phrase became the title, find it in **Inbox**, shorten the title and set **Date and Reminder** to today. Confirm the date and save the task.

**Quick add** doesn't set an advance reminder. If you allow notifications, Android may still show an ongoing notification for this all-day task today.

[Set a reminder or organize your tasks](tasks.md) · [Find help](troubleshooting.md)
