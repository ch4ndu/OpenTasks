# Habits

The Track tab has a tab bar with Habits and Countdowns. Habits opens first, and the last choice is kept while the app runs. The add button creates whichever is selected. Habits shows a weekly grid, Sunday to Saturday. Use the arrows to view earlier weeks. Future days cannot be marked.

## Tracking

Each habit has a name, an optional emoji, an optional time of day (Morning, Daytime or Evening) and a times-per-day target from 1 to 99.

- A once-a-day habit shows a checkbox for each day.
- A habit with a higher target shows a counter ring. Each tap adds one, up to the target. Long-press or right-click removes one.
- A progress dot fills when that day meets the target. Past days are compared with the current target.

Tap a habit's name to edit or delete it. Deleting hides the habit and its history.

## Storage and sync

`habits` stores the definitions. `habit_checks` stores one row per completion with a civil day key, which is never converted between time zones. Room migration 18 → 19 creates both tables.

Completions are added or tombstoned, never edited, so completions recorded offline on two devices are both kept. A day can then exceed its target, for example `4/3`. Unticking a once-a-day habit removes every completion for that day.

Deletion wins for both collections. Checks have no sync parent: a completion for a habit deleted elsewhere is accepted and stays hidden. Update the active server's Firestore rules or PocketBase hooks before installing an app version with habits. An older server rejects the new collections, which fails sync and first sign-in.
