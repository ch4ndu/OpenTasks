[Engineering Guide](../engineering/README.md) / Device integration

# Android widgets

OpenTasks provides three Android Glance widgets. For home screen setup, see [settings and widgets](../user-guide/settings.md). The implementation lives in [the Android widget package](../../androidApp/src/main/kotlin/com/udnahc/opentasks/widget/).

## Data and navigation

`WidgetDataProvider` reads DAOs directly for compact views outside the screen ViewModels. The summaries intentionally limit what fits.

| Widget | Data | Tap destination |
| --- | --- | --- |
| Task | Up to 15 unfinished tasks. Filter by **All**, **Today**, **Tomorrow**, **Next 7 Days** or list. Sort by date, priority or name. | **Open task** carries the task ID. **Go to list** opens the Tasks overview without a category. |
| Calendar | Up to two entries per day in the month. | Calendar on the selected civil date. |
| Week | Up to one entry per day. | Calendar on the selected civil date. |

Calendar and Week include completed tasks. They project recurring countdowns to the effective occurrence before grouping by day. Neither view edits tasks inline.

`MainActivity` publishes a new `WidgetNavigationEvent` for each tap, including repeated intents. Keep a pending event across recreation or a running bulk action. Acknowledge only that event after delivery or account rejection. Calendar applies the date before acknowledging it. Month navigation uses a distinct intent URI for the widget ID, direction and account boundary.

## Preferences and refresh

Widget reads, saves, refreshes and clicks check the active owner and epoch in Local only, Firebase and PocketBase. Reject stale callbacks after clear, upload, logout or switch. A failed preference write keeps the draft or filter for retry. A failed refresh after a successful write leaves the preference saved.

`WidgetRefreshCallbacks` connects app writes and sync to widget refreshes. Use widget helpers to update Glance state before calling `update()`. Load fresh data inside `provideContent` using `produceState` keyed on that state.

`SyncWorker` can maintain reminders and all three widget families offline. It skips network work in Local only and rechecks the same account after a remote pass. Ordinary network or widget failures allow independent local steps to run. Authentication rejection, cancellation or an account change stops later work.

See [Glance implementation rules](../ai/widgets.md) and [provider release checks](../runbooks/sync-provider-verification.md) for stale taps and account switches.
