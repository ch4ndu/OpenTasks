[Engineering Guide](../engineering/README.md) / Planning

# Calendar

[Use Calendar](../user-guide/calendar.md) explains navigation. Both layouts show dated tasks and one effective all-day occurrence per [countdown](countdowns.md). Task rows open the editor. Countdown rows open detail. **Settings → Import → Import from Calendar** [copies events into tasks](common/import-export.md#calendar-and-ics-import). Edits never write back to the device calendar.

## Date and view behavior

Classic places a task on its start day. Reimagined shows a continuation on each intersecting civil date. Midnight endings exclude that date, including older imported exclusive ends. Each segment keeps the original task ID and clips its displayed times to that day.

Reimagined offers **Go to date**, year selection, **Today** and strict `YYYY-MM-DD` entry. Invalid dates and dates beyond the active pager range show a dismissible error. The date remains unchanged.

| Mode | Rendering contract |
| --- | --- |
| Year | Compute occupied dates without formatting rows. Reimagined adjusts the column count to window width. |
| Month | Reimagined keeps the grid and the selected date’s agenda visible at compact and wide widths. |
| Week | A swipeable two-column grid holds a mini month and seven day cells. Select a day or open a task bar. In Reimagined, **+N** opens the full day. |
| 3 Day | Keep three columns and the hour gutter at every width. A horizontal swipe advances one day. |
| Day | Keep hour labels on empty days. Reimagined Day and 3 Day separate overlapping items into lanes and offer a full list for dense schedules. |
| List | Persist timeline or card display independently of the selected calendar view. |

## Projection and state

`CalendarViewModel` combines `ObserveTasksByDayUseCase`, `ObserveAllCountdownsUseCase`, preferences and `LocalDaySignal`. A single render state supplies the mode, today, selected date, occupied dates, rows and hour labels. This keeps a widget jump or preference change from combining different snapshots.

- Limit expansion to the visible window and neighboring pages, even for spans of many years. `CalendarDayLookup` and `CalendarProjectionCache` reuse data across page and selection changes.
- Build immutable day and row projections on `Dispatchers.Default`. Reuse unchanged rows, refresh task references on metadata changes and move today’s flags and countdowns together at rollover. Formatting changes can invalidate labels independently.
- Reimagined timeline lanes account for the minimum bar height while retaining real endpoints. Leave room to reach an item starting at 23:59. Only the layout knows the available height, so it can select a prefix of prepared rows without sorting or formatting them.

## Persistence and failures

`SaveCalendarViewPreferenceAction` and `SaveCalendarListDisplayModePreferenceAction` persist mode choices. The ViewModel owns pending writes even if navigation is cancelled. A jump within the same view need not wait for a preference write. A failed view save keeps the selection and shows an error.

Only modes that display list names depend on category reads. A local read failure offers retry. A remote sync failure retains cached items and the refresh action. Local only has no network status. For navigation across account changes, see [Android widget taps](widgets.md#data-and-navigation).
