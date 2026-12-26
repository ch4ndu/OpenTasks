[Engineering Guide](../../engineering/README.md) / [Settings](../settings.md)

# Task imports, exports and sharing

[Manage your data](../../user-guide/managing-data.md) explains the file controls. CSV and ICS exchange task fields. Neither format backs up a library. Both omit images, note links, the completion logbook, habit history, countdowns, account state and pending conflict drafts. Keep the original installation and backups.

## Calendar and ICS import

**Settings → Import → Import from Calendar** reads events on Android, iOS and macOS. The app never writes edits back to the device calendar. Android and iOS use platform permission flows. On macOS, passive checks must avoid activating Calendar. Only an explicit import runs JavaScript for Automation (JXA), which can prompt for consent. Validate the bounded JSON response before use. Windows and Linux have no device calendar provider.

`FetchCalendarEventsUseCase` reads at most 10,000 eligible events in deterministic order. A 10,001st event produces a localized overflow error. Narrow the range before retrying. **Import from .ics file** uses `ParseIcsUseCase`. A nested alarm’s summary, description, recipients and UID cannot replace the event’s own fields.

Both paths use `ImportCalendarEventsAction` to create tasks in **Calendar Imports** with the **Imported** tag. The action retains available time ranges, all-day state, location, URL, organizer, status and attendees.

Android translates all-day UTC dates into local civil dates. New calendar and ICS imports normalize the end to the last included millisecond after duplicate detection. A three-day event spans three dates in Reimagined [Calendar](../calendar.md). Classic groups it on the start date. Older midnight ends can be inclusive or exclusive without a reliable source marker. Leave these records intact.

## Duplicate detection

`ImportedIdentityBatch` uses the first 16 bytes of a SHA-256 digest. A source UID pairs with an occurrence token. Without a UID, the normalized record and an ordinal distinguish identical events. CSV uses normalized rows and repeated-row ordinals. Each historical external ID can match once per batch. A canonical match leaves the historical alias available for previously colliding rows.

Imports commit one task at a time. If a batch stops partway through, retrying the same input skips existing matches and preserves user edits. ICS keeps historical identities and source order for previously importable events. CSV preserves historical interpretations of reminder and recurrence fields for identity even when a fresh import now parses them differently.

## CSV and ICS output

`SettingsViewModel` prepares files with `GenerateCsvExportUseCase` or `GenerateIcsExportUseCase` and a platform `FileExportLauncher`. Both read tasks in UTC.

- **ICS** emits `VEVENT` records. An undated task uses its creation time. All-day events export an exclusive end on the following civil date. Status maps to confirmed or tentative. Recurrence rules and alarms are omitted.
- **CSV** uses TickTick-style headers. `ImportCsvTasksAction` resolves lists and creates completed or open tasks. A completed row without a completion timestamp receives the import time, which also appears in the logbook. Export represents To Do and In Progress with the same status.
- **Reminder** in CSV stores whole minutes before the start, including zero. Date, duration and legacy reminders with fixed representable offsets can round-trip. A successful save reports the task count and warns once about omitted end-relative, varying recurring calendar or otherwise unrepresentable offsets. In older files `-PT-1M` restores an at-end reminder. `-PT1M` means one minute before the start.
- **Repeat** preserves the weekday rule `FREQ=DAILY;BYDAY=MO,TU,WE,TH,FR` and the Friday-to-Monday transition. Lowercase or spaced keys can parse without changing historical duplicate matching.

Incoming shares wait during export preparation and the native save. Leaving Settings retires the request and clears progress without reporting success. On Android, document requests and camera capture retain their identity through configuration changes. Payloads stay in retained memory and reach the current started screen once. Leaving the screen or account retires the request. Process death is outside this guarantee.

## Share intake and limits

Text and URLs prefill a task draft. A shared ICS payload requires confirmation before parsing or persistence. Image and document sharing into a task is unsupported. Add [task images](attachments.md) from the editor.

| Input | Limit and behavior |
| --- | --- |
| Imported CSV or ICS file | 5 MiB on all targets. Enforce the bounded read even if Android provider metadata reports a smaller size. |
| Android share | Up to eight providers or URIs. A ninth returns `too_many_items`. |
| Shared payload | 32 KiB total UTF-8 across description, URL, ICS text and filename. The filename alone cannot exceed 255 UTF-8 bytes. |
| iOS App Group | 64 KiB per envelope, up to 64 envelopes and 4 MiB total. Reject timestamps more than 60 seconds ahead. Entries expire after 24 hours. |

Android `MainActivity` accepts `ACTION_SEND` and `ACTION_SEND_MULTIPLE`. It extracts the first URL, avoids repeating a standalone URL in the description and routes calendar streams or raw ICS text to import. A newer intent cancels the previous read and invalidates late results.

`ExternalInputPolicy` and platform readers distinguish `too_large`, `too_many_items`, `invalid_file_type`, `invalid_utf8` and `unreadable` where supported. Show localized errors without platform exception text. Cancellation stops bounded reads and shared ICS import without publishing an ordinary error.

## iOS share recovery

1. The Share Extension’s **Save** publishes one owner-only envelope to `group.com.udnahc.opentasks` for later review. The app can be closed. **Cancel** before Save publishes nothing. A full queue or write failure leaves **Retry** and **Cancel** available. New submissions cannot evict fresh records.
2. `SharedTaskURLHandler` serializes scans on launch, activation and renewed readiness. Only an exact legacy `opentasks://share?nonce=<64-lowercase-hex>` URL can also signal a scan. Content-bearing URLs or extra parameters are ignored.
3. The app must be active with a mounted library and an idle review surface. `ShareHandoffStore` selects the oldest pending file by modification time, then nonce. Under a file lock it binds the claim to the account and epoch before reading the payload. Publication checks that ownership and the readiness generation again.
4. One review stays active through task editor exit or ICS dismissal, cancellation or result consumption. Backgrounding can interrupt intake without releasing an established review. Never redirect a bound item to a different account.

After interruption, restore a claim only with durable evidence that it can be retried. An uncertain publication must not replay. Preserve unreadable ownership evidence. If a partial journal entry could refer to multiple shares, hold the entire set and reject new publications until all candidates expire under the 24-hour policy.

For user-facing steps, see [sharing and file troubleshooting](../../user-guide/troubleshooting.md).
