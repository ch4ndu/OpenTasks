[User Guide](../README.md) / [Sync](README.md)

# Set up Firebase for OpenTasks

Use this guide if you will manage the project. If someone already gave you connection details, [connect to Firebase](firebase-connect.md) instead.

**Check costs first.** OpenTasks uses Cloud Storage for images. [Cloud Storage requires the Blaze plan](https://firebase.google.com/docs/storage/faqs-storage-changes-announced-sept-2024), which bills for usage. [Budget alerts](https://docs.cloud.google.com/billing/docs/how-to/budgets) warn you about spending. They do **not** cap charges. If you cannot accept those costs, [choose another option](README.md).

You need a Google account with permission to create a project, link billing and publish rules. Use a new project dedicated to OpenTasks. Publishing these rules in a shared project could break access for other apps. Use files from the same development revision as your app. If you received a build from someone else, ask them for the matching files before continuing. This walkthrough still needs confirmation in a live project.

## Create the project and a sign-in

1. In the [Firebase console](https://console.firebase.google.com/), choose **Create a project**, enter a name and follow the prompts. Google Analytics is optional. Note the **Project ID**, which can differ from the name.
2. Open the project and choose **Upgrade**. Select **Blaze**, review the rates and link a billing account.
3. In [Google Cloud](https://console.cloud.google.com/), open **Billing** → **Budgets & alerts** → **Create budget**. Select this project, choose an amount and alert thresholds, and check who receives the alerts. Save the budget.
4. In Firebase, open **Authentication** → **Get started** → **Sign-in method**. Choose [Email/Password](https://firebase.google.com/docs/auth/web/password-auth), enable password sign-in and select **Save**.
5. Open **Authentication** → **Users** → **Add user**. Enter an email and a unique password, then choose **Add user**. Check that the user appears in the list. These are the credentials for OpenTasks. Keep your Google login private.

## Create the database and image storage

1. In Firebase, open **Firestore Database** → **Create database**. Choose **Standard** edition and the `(default)` database in [Firestore Native mode](https://firebase.google.com/docs/firestore/quickstart). Review the location before creating it. Start in **Production mode** so access is locked.
2. Open **Storage** → **Get started**. Create the default bucket, the place where Firebase stores your images. Check the location and costs, choose **Production mode** and finish setup. Record the bucket name. Leave both services empty. OpenTasks creates its own records.
3. Open [firestore.rules](../../../firebase/firestore.rules) and copy the entire file as plain text. On GitHub, use **Copy raw file** above the file contents. In **Firestore Database** → **Rules**, replace the editor contents with that text and choose **Publish**. Wait for confirmation.
4. Copy [storage.rules](../../../firebase/storage.rules) into **Storage** → **Rules** for the default bucket and choose **Publish**. When prompted, [allow Storage rules to read Firestore](https://firebase.google.com/docs/storage/security/rules-conditions). The rules look up the account and task before accepting an image. Finish publishing and check that both editors show the new rules.

**Stop if either set of rules fails to publish or the permission request fails.** Ask the project owner to resolve the error using [Firebase's rules guide](https://firebase.google.com/docs/rules/manage-deploy). Keep access locked. Never switch to test mode to get past an error.

## Add nine indexing exemptions

Firestore normally indexes fields for searches. OpenTasks excludes some long fields. Use [firestore.indexes.json](../../../firebase/firestore.indexes.json) as the list. Publishing rules does not apply these exemptions.

1. In [Google Cloud](https://console.cloud.google.com/), select the same project. Open **Firestore** → **Databases** → **(default)** → **Indexes** → **Automatic** → **Add Exemption**.
2. Enter one pair from the table in **Collection ID** and **Field path**. The first pair is `tasks` and `content`.
3. Disable **Ascending**, **Descending** and **Array-contains** for that field. Choose **Save Exemption**.
4. Choose **Add Exemption** again for each remaining pair. Check that all nine appear with indexing disabled. Leave the defaults for other fields alone. If you cannot save an exemption, [check the indexing instructions](https://docs.cloud.google.com/firestore/native/docs/standard-indexing) before connecting.

| Collection ID | Field path |
| --- | --- |
| `tasks` | `content` |
| `tasks` | `subtasks` |
| `tasks` | `attendees` |
| `tasks` | `dateReminders` |
| `tasks` | `durationReminders` |
| `notes` | `content` |
| `notes` | `tagIds` |
| `notes` | `linkedNoteIds` |
| `countdowns` | `reminders` |

## Find the three client settings

1. In Firebase, open the gear next to **Project Overview** → **Project settings** → **General** → **Your apps**. Select a Web app. If there is none, choose **Add app** → **Web** (`</>`), give it a nickname and choose [**Register app**](https://firebase.google.com/docs/web/setup). You can skip Hosting and the code installation steps.
2. Under **SDK setup and configuration**, select **Config**. Copy `projectId` for **Project ID**, `apiKey` for **Web API key** and `storageBucket` for **Default storage bucket**. Check the bucket against **Storage**. For example, `gs://example-tasks.firebasestorage.app` becomes `example-tasks.firebasestorage.app`.
3. Check [client key restrictions](https://firebase.google.com/docs/projects/api-keys) with the project owner. The key must allow email sign-in, account lookup and session renewal on each device. Give each user only the client settings and their own sign-in details through a private channel. Never send a service account file or private key.

## Connect and check an image

1. [Connect to Firebase](firebase-connect.md) with the user you created. If you plan to upload a local library, start on that device before adding anything to the account.
2. [Create a sample task with a small image](devices-and-accounts.md#check-a-task-and-image-on-two-devices) and select **Sync** in Settings.
3. On another device or a fresh profile, sign in with the same account and open the image. Seeing it on the first device alone cannot confirm transfer. If the task arrives without its image, [check Storage access](recovery.md#tasks-sync-but-images-do-not).
