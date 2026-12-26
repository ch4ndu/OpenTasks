[Engineering Guide](../../engineering/README.md) / [Tasks](../tasks.md)

# Task image attachments

The `attachments` table supports ordered images on tasks. Each row identifies its task through `ownerType = "task"` and `ownerId`, with `kind = "image"`. Notes, habits and countdowns have no attachment controls. See [add and view task images](../../user-guide/tasks.md).

## Save and retry

`ObserveTaskImagesUseCase` supplies the editor and full-screen viewer. `ObserveTaskImageSummariesUseCase` supplies the indicators on task list and Matrix rows. The editor uses `AddTaskImageAction` and `RemoveTaskImageAction`.

The picker stays busy until result delivery. Save and Delete wait for it. A new task must have an ID before images can be attached, so the form commits the task first. Edits also commit before pending images. If a new task saves but an image fails, the edit screen receives the failed selection once for that task and account epoch. Retry there without creating a duplicate task.

## Image limits and storage

`AttachmentFilePolicy` limits each source to 32 MiB, 16,384 pixels per side and 64 million pixels in total. Pending images share a 64 MiB budget per draft. The storage layer checks dimensions before full decoding. It optimizes the long edge to at most 1,600 pixels and creates a 320-pixel thumbnail at quality 80. Uploads and downloads are capped at 5 MiB per image.

| Platform | Intake and local storage |
| --- | --- |
| Android | Gallery or camera. Apply EXIF orientation. Store WebP on Android 11 and later, JPEG on earlier releases, under the app’s files directory. |
| iOS | Copy one `PHPicker` representation while its URL is valid. Read at most 32 MiB plus one byte to detect overflow. ImageIO checks dimensions and orientation. Camera capture uses `UIImage` preprocessing. Store JPEG under the app’s Documents directory. |
| Desktop | Choose a file. Skia resizes and encodes WebP with JPEG fallback under `~/.opentasks/attachments/images`. Camera capture is unavailable. |

## Transfer and cleanup

`AttachmentSyncAdapter` separates metadata from immutable image versions. Firebase stores metadata in Firestore and bytes in private Storage objects at `users/{uid}/attachments/{attachmentId}/{version}`. PocketBase stores records and protected `ot_images` files behind the authenticated sync route. Local paths and thumbnails stay on the device.

- Validate the owner, parent task, version, media type and size before publishing a pointer. Retries check existing bytes and metadata. Recheck the row and remote revision before installing a download. A missing file leaves a retryable transfer and cannot delete a task.
- Register both paths in the account’s `attachment_file_cleanup` table before the first write. Drop the entry when an exact row reference is confirmed, or after deletion and a check that the file is absent. Failed, cancelled, superseded and competing downloads remain recoverable after restart.
- Task deletion commits attachment and task-tag tombstones with the task in one Room transaction. File cleanup follows commit. Preserve paths held by recovery drafts. Verify the remote attachment tombstone and object generation before removing a version.

To check transfer, [open the image on a second device](../../runbooks/firebase-verification.md#exercise-two-devices). For failed uploads, see [sync recovery](../../user-guide/sync/recovery.md).
