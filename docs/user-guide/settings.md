[User Guide](README.md) / Settings

# Adjust OpenTasks and add Android widgets

Open the **Tasks** overview and select the **Settings** gear. On wide screens in Reimagined, you can also use the gear in the navigation bar on the left.

## Choose how the app looks

1. Under **Appearance → UI experience**, choose **Classic** or **Reimagined**. Both use the same library on this device.
2. Choose **Theme**. **System** follows your device. **Light** and **Dark** keep the selected appearance.
3. Choose **Text size → Small**, **Medium** or **Large**. Return to **Tasks** to check the result.

Classic places the add button near the bottom. Reimagined puts **+** at the top of the main screens and can show the Notes library beside the editor. You can switch back in **Settings**.

## Allow reminders and calendar access

Under **Permissions**, check the feature you want to use.

| Setting | What to do |
| --- | --- |
| **Notifications** | On Android or iOS, select the row if it says **Not granted**. Allow notifications when prompted. If no prompt appears, enable them in your device's settings for OpenTasks. |
| **Exact reminder timing** | On Android, select this row if it says **Permission needed**. Allow access in the system settings to avoid delays. If you see **Available** or **Not required on this device**, you're set. |
| **Calendar** | Grant access to [import calendar events](managing-data.md#import-calendar-events). iOS requests full calendar access. On macOS, start the import to trigger the system's Automation request. |

On Android and iOS, return to Settings to check permission status. On macOS, Settings can't confirm calendar access. Check the import count and look for the events in **Tasks → Calendar Imports**.

On Desktop, **Notifications** and **Exact reminder timing** show **Not supported**. Desktop can display a schedule but won't send reminders. Windows and Linux users can import calendar files instead of reading a device calendar.

## Add an Android home screen widget

These widgets are available on Android only. Open OpenTasks and finish choosing your library first.

1. Press and hold an empty area on the home screen. Open your launcher's widget picker, usually called **Widgets**, and find **OpenTasks**.
2. Add the task list, month calendar or week view. In the widget's settings, choose **Theme** and **Font Size**.
3. For the task list, use **List / Tag** to choose a list or a date filter. Choose **Sort by** and whether to **Hide Due Date**. Under **On task click**, choose **Open task** for the editor or **Go to list** for the Tasks overview.
4. Select the **Save** checkmark. Look for the widget on the home screen. Use its gear to change those settings later.

On the task widget, select the filter name to change it or **+** to open the full task editor. The widget shows up to 15 unfinished tasks. Its **Today** filter only includes tasks due today. The app's **Today** view also includes overdue work.

Use the month or week arrows to change periods. Select a day to open Calendar in OpenTasks. If the display is stale, use the circular refresh arrow. If saving fails, select **Save** again or reselect the filter that failed.

## Check your account

**Account → Local only** means your work stays on this device. To upload it to an empty account, [choose a sync service](sync/README.md). If your tasks already sync, see [devices and accounts](sync/devices-and-accounts.md) before switching accounts or signing out.

[Import or export tasks and understand data loss](managing-data.md) · [Troubleshoot reminders](troubleshooting.md)
