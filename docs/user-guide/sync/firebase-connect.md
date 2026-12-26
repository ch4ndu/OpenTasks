[User Guide](../README.md) / [Sync](README.md)

# Connect to Firebase

Ask the project owner for the three Firebase client settings or a client JSON file, plus your own email and password for the project. Project owners can [find the client settings](firebase-setup.md#find-the-three-client-settings) or [set up a new project](firebase-setup.md). Never import a service account key or enter an administrator password.

## Choose where to start

- On Welcome in the development build, choose **Connect a backend** → **Firebase**. Use this to open an existing library or start with a new account. **Get started** creates a separate local library.
- If you already use **Local only**, open **Tasks** → **Settings** (gear). Under **Sync**, choose **Connect a backend** → **Firebase** to check whether you can upload to an empty account.

If you see **Sign in again**, **Previous data on this device** or the older **Use without sync** option, [check which steps apply](recovery.md) before continuing.

## Enter the client settings

1. Fill in **Project ID**, **Web API key** and **Default storage bucket**. Use the bucket name without `gs://`. Alternatively, choose **Import Firebase JSON** and select the file from the owner.
2. Check all three values against the same project, including any values already filled in. The bucket must match the project ID followed by `.firebasestorage.app` or `.appspot.com`. Use the actual suffix from the console.
3. Select **Continue**. Check **Firebase project** before entering **Email** and **Password**. If the project is wrong, choose **Back**.
4. Choose **Sign in**. From Welcome, let the library open. From Settings, [review the account and local counts](devices-and-accounts.md#upload-a-local-library) before you decide. **Upload and connect** cannot be cancelled once started.
5. From **Tasks**, open **Settings**. Under **Sync**, check the project and select **Sync**. Look for **Connected**, then [open a task and its image on a second device](devices-and-accounts.md#check-a-task-and-image-on-two-devices).

## If the file is rejected

Use a UTF-8 file up to 256 KiB. OpenTasks accepts a `google-services.json` with one distinct client key, or a JSON file with exactly these three fields. Replace the example values. A whole Web app configuration snippet contains extra fields.

```json
{
  "projectId": "example-tasks",
  "apiKey": "REPLACE_WITH_WEB_API_KEY",
  "storageBucket": "example-tasks.firebasestorage.app"
}
```

You can also type the three values directly. For sign-in errors or missing images, [find the message in sync recovery](recovery.md).
