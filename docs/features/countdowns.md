[Engineering Guide](../engineering/README.md) / Track

# Countdowns

**Track → Countdowns** shares its add controls with [Habits](habits.md). See [track dates and daily goals](../user-guide/track.md) for the walkthrough. In Reimagined, the list adapts between compact rows and a grid. Detail distinguishes the stored date from the occurrence currently on display.

## Occurrences and visibility

`CountdownViewModel` combines the saved countdowns, type filter and local day. `projectCountdownOccurrence` derives the effective date from the original target.

- **Countdown** chooses the next occurrence on or after today. **Count Up** chooses the latest occurrence reached, or the original date if it is still ahead. A nonrecurring item keeps its original date.
- Recurrence uses an estimated index and a bounded search of neighboring occurrences. Intervals below one use one. Monthly and yearly anchors clamp to the last valid day of each month without shifting the original anchor. A January 31 monthly event can return to March 31 after February.
- **Show in Smart List** filters the Track list by the next upcoming occurrence. The window includes the day itself and optionally the preceding three or seven days. **Always show** and **Do not show** bypass the window. A filtered list can be empty even when records exist.

[Calendar](calendar.md) and [Android widgets](widgets.md) use the effective occurrence independently of the Track filter. Calendar maps each countdown to one all-day row with a `countdown_` ID prefix. Its priority color represents the type. Selecting it opens countdown detail. Task status, tags, sections and images do not apply.

## Edits and persistence

`CountdownFormViewModel` observes the selected ID and routes create, update and delete through domain actions. Both layouts guard input and Back during writes. Deletion requires confirmation and exits after success. There is no undo. A read failure permits retry and Back while retaining an already loaded draft. Only a successful empty lookup means the record is missing.

`CountdownRepositoryImpl` rereads the stored row before mutation. It preserves identity and creation time, advances the UTC update time and soft-deletes on removal. `CountdownSyncAdapter` exchanges a whole `CountdownRecord` through either provider. Follow [reminder scheduling](common/reminders.md) for recurring alerts and [sync and storage](common/sync-and-storage.md) for competing edits.
