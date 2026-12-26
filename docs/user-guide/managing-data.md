[User Guide](README.md) / Managing data

# Keep your work safe

Check **Settings → Account** before importing or sharing. New items go into the current library. In **Local only**, this device holds your only copy unless you've saved another one. Clearing app storage, uninstalling or losing the device can cost you that work.

With [sync](sync/README.md), OpenTasks keeps a local copy and exchanges changes with the connected account. This includes tasks, lists, tags, task images, completion history, notes, countdowns, habits and habit entries. Deletions can reach other devices too. Keep separate backups and original files.

> **CSV and ICS are task exports.** Neither can restore a whole library. They leave out images, notes, note links, countdowns, habits and the completion logbook. Keep copies of anything you need before removing an installation.

## Export your tasks

1. Open **Settings → Export**. Both choices include completed and unfinished tasks from all lists, even if you opened Settings from a filtered view.
2. Choose a format below. Select a private destination in the system file picker and finish saving. Stay in Settings until the export finishes.
3. Check the exported count and any warnings. Open the saved file and check a few important tasks, dates and reminders before relying on it. The file can contain personal descriptions or locations.

| Choice | What to expect |
| --- | --- |
| **Export to CSV** | A table with titles, content, lists, dates, priorities, repeats and completion status. In-progress tasks export as unfinished. Only reminders expressed in whole minutes before or at the start fit. Watch for warnings about omitted reminders, including end-of-task alerts. |
| **Export to ICS** | Calendar events with dates, descriptions and available locations or URLs. Undated tasks use their creation time. Repeat rules and alarms aren't included. Check the last day of older all-day events. |

## Import calendar events

Import makes a one-time copy. Edits in OpenTasks don't change the original calendar. Later calendar changes won't automatically update your tasks.

1. On Android, iOS or macOS, choose **Settings → Import from Calendar**. Grant calendar access if prompted. On macOS, the system may ask to let OpenTasks control Calendar when you start the import.
2. Choose the range before and after today. Enter **1** and select **Weeks** to cover a week on each side. Select **Import**. If the range contains more than 10,000 events, choose a shorter range.
3. Check the count and choose **Done**. Open **Tasks → Calendar Imports**. Each imported event becomes a task with the **Imported** tag. Open one to check its dates and **More details**.

On Windows or Linux, export an `.ics` file from your calendar and use the file option below. This option also works on the other platforms.

## Import a calendar file or TickTick CSV

Keep the original file. Use a UTF-8 text file of **5 MiB or less**. Selecting a file starts the import.

1. In **Settings → Import**, choose **Import from .ics file** for calendar events or **Import CSV (TickTick)** for a TickTick task export.
2. Select **Choose File**, then pick the file. Wait for the imported count and choose **Done**.
3. For ICS, open **Tasks → Calendar Imports**. For CSV, check the lists named in the file. Missing list names go to **Inbox**. The CSV needs **Title** and **Due Date** headings. Rows with no title are skipped.

OpenTasks skips entries it recognizes from earlier imports, preserving your edits. A count of zero can mean they're already here. If an import stops early, check which tasks were saved before retrying. A changed file can produce new tasks.

## Share from another app

1. On Android or iOS, select text, a link or a calendar item in the other app. Choose **Share → OpenTasks**. Keep the original until you've checked the result.
2. On iOS, choose **Save**, then open OpenTasks. This saves the item for review. **Cancel** before saving leaves nothing to review.
3. For text or a link, enter a task title. Check the description, then expand **More details** to check the URL. Choose **Done** in Classic or **Save** in Reimagined. For **Import shared calendar?**, choose **Import** only if you want those events added to **Calendar Imports**.

Share one item at a time for predictable results. A share can include at most eight items and 32 KiB of combined text, links and calendar content including the filename. For a larger calendar, use the file importer. [Attach images inside a task](tasks.md#attach-an-image). If iOS stops accepting shares, [keep the originals and follow the recovery steps](troubleshooting.md#sharing-stopped-on-ios).

## Know what a reset removes

**Never clear data to fix an error.** If you see **Sign in again** or an interrupted upload, [recover access on the original device](sync/recovery.md).

| Action | What happens if you confirm |
| --- | --- |
| **Settings → Account → Clear local data** in Local only | Permanently deletes the local library, including files and history, and clears saved app preferences. There is no undo. |
| **Start fresh on this device → Erase device data** on **Previous data on this device** | Permanently erases local records and files, including unsynced work. The old server and app settings stay intact. Stop unless you intend this loss. |
| **Logout** from a connected account | Removes that account's local copy. Synced work stays on the service. Finish pending changes and uploads before signing out or switching accounts. |

Keep an older connected PocketBase installation intact. There is no in-app transfer from it or between services. If you see **Replace server data?**, stop before confirming and [check which build you're using](getting-started.md#before-you-install).

[Connect another device safely](sync/devices-and-accounts.md) · [Troubleshoot missing data](troubleshooting.md)
