# Known issues

## Recurring tasks during a repeated hour

The **Complete this occurrence** and **Complete series** choices identify the occurrence by local date and time. When clocks move back, two different instants can both appear as 1:30 AM. If the schedule changes between those instants while the prompt is open, the prompt may treat the replacement as the original occurrence.

Dismiss the prompt and reopen the task if its schedule changes before confirmation. Notification actions separately check the UTC occurrence against the stored schedule.

## iOS share recovery

- **Ambiguous ownership after an interrupted write.** If a partial journal entry could refer to several pending shares, OpenTasks pauses delivery and rejects new shares to prevent content from reaching the wrong account. Recovery keeps the matching entries together until all have expired under the 24-hour retention policy. Reopen OpenTasks after that window and share the original content again.
- **Corrupt ownership journal.** Recovery can handle an interrupted final entry that matches the expected record format. Other corruption can block sharing indefinitely. The 24-hour expiry does not repair a malformed journal. Keep the original content until delivery succeeds.

## Verification still needed

The December 24, 2026 host checks left these items open.

- **Devices and UI.** Verify actual iOS share delivery across account changes, Android widget and notification taps during bulk work, and widget save retries after rotation. Check the visible results in both Classic and Reimagined layouts where applicable.
- **Live sync.** Verify activation with a remotely deleted note and conflict recovery on [both sync providers](runbooks/sync-provider-verification.md). The opt-in [Firebase checkpoint](runbooks/firebase-verification.md) was skipped.
- **Android lint.** The debug build reported 29 warnings and no errors. Run `./gradlew :androidApp:lintDebug` to refresh the report.
