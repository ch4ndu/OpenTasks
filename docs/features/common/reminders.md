[Engineering Guide](../../engineering/README.md) / [Settings](../settings.md)

# Reminders and notification actions

[Task reminders](../../user-guide/tasks.md) and [countdown reminders](../../user-guide/track.md) are stored with their records. Each device schedules its own notifications. Delivery depends on [permissions](../../user-guide/settings.md) and the operating system.

## Scheduling from saved data

`ScheduleTaskRemindersAction` reads the task in UTC. An edit that leaves reminders untouched preserves the latest stored `dateReminders`, `durationReminders`, `notifyBeforeValue` and `notifyBeforeUnit`, including changes synced while the editor was open. An explicit selection or clear replaces them. Permission checks use the committed result.

Date and duration offsets refer to the start. A duration offset of `-1` targets the end. The legacy value and unit apply when both newer fields are blank. A future deadline without a matching date alert can still produce an overdue notification. Completing or deleting a task, or removing its deadline, cancels its reminders.

`ScheduleCountdownRemindersAction` measures the countdown’s own reminder offsets from 09:00 local time on the occurrence date. A `ReminderIdentity` combines the event ID, occurrence UTC time, kind and ordinal. This keeps separate alerts for the same occurrence distinct.

## Platform behavior

`RebuildReminderQueueAction` reconciles both types after startup, sync and maintenance. A failure after a committed change can leave reminders needing repair. The saved change still stands.

- **Android** schedules changes directly through `NotificationScheduler`. Without exact alarm access, it can fall back to inexact delivery. **Settings → Permissions → Exact reminder timing** opens system settings when access is needed. Boot, time and package receivers enqueue `ReminderRebuildWorker`. Alarm creation holds the active account boundary and requires a durable reminder key.
- **iOS** rebuilds a shared queue of up to 60 pending requests. `selectFairReminderQueue` first tries to fit each event’s complete nearest occurrence, then fills remaining slots by trigger time.
- **Desktop** saves reminder fields but delivers no notifications. **Notifications** and **Exact reminder timing** are disabled.

## Taps and stale events

Task taps route to the Matrix home tab and a task sheet. **Edit** opens the task. **Mark Done** uses `MarkTaskNotificationDoneAction` and `TaskWriteIntent.NotificationMarkDone` to validate and complete the notified occurrence. **Got It** dismisses the ongoing all-day alert for today without completing the task or cancelling future reminders. Countdown taps open countdown detail.

Recheck the owner, epoch and occurrence before acting. A previous account’s notification must never modify the active library. See [task completion](../tasks.md#completion-logbook) and [account boundaries](sync-and-storage.md#ownership-and-activation).
