[User Guide](../README.md) / Sync

# Where are your tasks now?

Sync lets you use the same library on several devices. A *backend* is the service that keeps the shared copy. You can also [use OpenTasks on one device](../getting-started.md) without an account.

> **Do not install over a connected legacy PocketBase copy.** Keep the original device, server and backups intact. The development build shows **Get started** and **Connect a backend** on Welcome. The v1.2.0 tag shows **Use without sync** at sign-in and **Connect to PocketBase** in Settings. Both builds can show 1.2.0. If you see **Replace server data?**, stop. Confirming can delete server data. [Read the upgrade advice](recovery.md#previous-data-on-this-device) before changing anything.

| My situation | What to do |
| --- | --- |
| My tasks already sync on another device | On Welcome, choose **Connect a backend** to [open the same account](devices-and-accounts.md#add-another-device). Skip **Get started**. |
| I have connection details and an account | [Connect to Firebase](firebase-connect.md) or [connect to PocketBase](pocketbase-connect.md). You can skip server setup. |
| My tasks are **Local only** | [Upload from Settings](devices-and-accounts.md#upload-a-local-library) to an empty account. A library already in the account stays separate. |
| I see **Sign in again** | [Restore the original account](recovery.md#sign-in-again). |
| I see **Previous data on this device** | [Protect your local files and unsynced work](recovery.md#previous-data-on-this-device). |

## Choose a service to set up

| Service | What you take on | Start here |
| --- | --- | --- |
| Local only | Keep your tasks on one device. You need no account or hosting. | [Create a first task](../getting-started.md#add-your-first-task) |
| Firebase | Google hosts the data. You manage a project, billing, access rules and users. Cloud Storage requires the pay-as-you-go Blaze plan. | [Set up Firebase](firebase-setup.md) |
| PocketBase | You or a trusted helper run a server, secure its address, manage users and maintain backups. You can try it on one computer first. | [Set up PocketBase](pocketbase-setup.md) |

Choose a service you trust with your tasks, notes and images. OpenTasks has no direct transfer between providers or from a legacy PocketBase installation. Changes and deletions can reach every connected device. Keep separate backups and [check what a task export includes](../managing-data.md).

Once connected, [check a task and image on two devices](devices-and-accounts.md#check-a-task-and-image-on-two-devices) or [find help by message](recovery.md).
