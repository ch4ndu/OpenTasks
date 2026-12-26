[User Guide](README.md) / Troubleshooting

# Troubleshooting and common questions

Keep the original installation and files while you investigate. Don't clear data or reinstall to fix an error. For **Sign in again**, **Previous data on this device**, interrupted uploads or conflicting edits, go to [sync and recovery](sync/recovery.md).

## Frequently asked questions

### Do I need an account?

No. On a new installation, **Get started** keeps your work on this device. If you already sync elsewhere, choose **Connect a backend** on Welcome to [open the same account](sync/devices-and-accounts.md). The option in Settings uploads local work to an empty account.

### Why are the buttons different?

If sign-in offers **Use without sync** or Settings shows **Connect to PocketBase**, you're using the older flow. Stop at **Replace server data?** and [check the upgrade guidance](getting-started.md#before-you-install). Confirming can erase server data.

In the development build, check **Settings → UI experience**. Classic and Reimagined put some actions in different places. In the full task editor, the top **Done** checkmark in Classic and **Save** in Reimagined both save the task.

### Can I restore everything from an export?

No. CSV and ICS carry selected task details. They omit notes, images, habits, countdowns and completion history. [Check what each format preserves](managing-data.md#export-your-tasks) before you remove anything.

### Why did a calendar change fail to reach OpenTasks?

[Calendar import](managing-data.md#import-calendar-events) copies events once. Open **Tasks → Calendar Imports** and update the copy. Importing again skips recognized entries and can add new ones.

## I can't find a task

1. Return to the **Tasks** overview. Check the original list or **Inbox**. Quick add from a view such as **Today** doesn't set that view's date. Check **No date**.
2. Look in **Completion logbook**. Completing a task removes it from the Shortlist. A repeating task may already have advanced to the next date.
3. If you see **Could not load your saved items**, choose **Try again** or **Retry**, whichever appears. If you see **Sync failed**, keep your saved items in place and [check the connection and account](sync/recovery.md).

## An item is too large to sync

Keep the original text somewhere safe before shortening a task description or splitting a long note. Save the smaller items, then try **Settings → Sync** again. If you have a pending edit, follow [Review changes](sync/recovery.md) before discarding anything.

## A reminder didn't arrive

Open the task or countdown and check its date, time and **Reminder** choice. **Quick add** doesn't set an advance reminder. On Android and iOS, [check notification permission](settings.md#allow-reminders-and-calendar-access). Android may delay alerts without exact timing access. Desktop doesn't send notifications.

With notifications allowed, you may still get an overdue alert when a task's deadline arrives. Android can also show an ongoing notification for an all-day task due today.

## The clocks went back and a repeating task changed

When clocks move back, a local time such as 1:30 AM can occur twice. If someone changes the schedule while **Complete recurring task** is open, the prompt can mistake the replacement for the original occurrence.

Choose **Cancel** to dismiss the prompt. Reopen the task and check its schedule before choosing **Complete this occurrence** or **Complete series**.

## My task saved without its images

1. If you see **Task saved, but some images were not added**, keep the editor open. The task already exists. Save again to retry the remaining images. **Discard** loses the pending retries.
2. If an image won't load, try a smaller copy. Keep source files within 32 MiB each and pending images within 64 MiB total. Save in smaller groups if necessary.
3. Keep the originals. OpenTasks resizes images for storage. Each processed image must fit within 5 MiB to sync. If it opens here but not on another device, see [sync and image recovery](sync/recovery.md).

## A note disappeared while I was writing

Choose **Save as new** to keep the draft under a new note. **Discard** loses the draft. If a saved note is missing from the library, clear the search and tag filters and check [Archive](notes.md#pin-tag-or-archive).

## Sharing stopped on iOS

1. **Keep the originals.** Saving in the share sheet queues the item for review. Launch OpenTasks, finish signing in if needed and save any open draft. Review each waiting item. If the share sheet couldn't save, use **Retry** after making room.
2. After an interrupted save, OpenTasks may be unable to tell which account owns a pending share. It can pause delivery and reject new shares to protect your content. Each pending item expires after 24 hours. The hold can last until **all matching items** have expired, including the newest.
3. After that window, reopen OpenTasks. Check what arrived and share any missing originals again.

OpenTasks records which account owns a share in a file called the ownership journal. If that file is corrupt, sharing can stay blocked indefinitely. Waiting 24 hours won't repair it. Keep the originals. You can [copy text into a task](tasks.md#make-a-list-and-add-details) or [import a calendar file](managing-data.md#import-a-calendar-file-or-ticktick-csv) directly.

[Return to the User Guide](README.md) · [Recover access to a synced library](sync/recovery.md)
