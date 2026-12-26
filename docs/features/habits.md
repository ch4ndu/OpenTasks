[Engineering Guide](../engineering/README.md) / Track

# Habits

[Track habits and countdowns](../user-guide/track.md) covers both sections of **Track**. `TrackScreen` shares the toolbar and tabs. The app starts on **Habits** within Track and remembers the selected section across tab changes for the active account epoch. Both add controls follow that selection.

## Weekly grid and daily counts

`HabitsViewModel` combines `ObserveHabitWeekUseCase` with `LocalDaySignal`. The current Sunday-to-Saturday week advances at rollover. A selected past week stays fixed. Each action carries the rendered habit ID and day, so navigating to another week cannot redirect a tap. The day actions reject future dates.

A habit has a name, optional emoji, time-of-day label and a daily target of 1–99. **When** offers **Any time**, **Morning**, **Daytime** and **Evening**. Progress for past days uses the current target.

- At a target of one, checking an empty day adds a completion. Clearing it removes every known completion for that day.
- Above one, tapping the ring adds one up to the target. Long-press or right-click removes the newest check. `HabitRepositoryImpl` rereads the day’s checks and current target in the write transaction.

## Storage and rollout

Room 18 → 19 adds `habits` for definitions and `habit_checks` for individual completions. A check stores a civil day key that never shifts with the time zone. Each check has its own ID. Independent offline checks survive sync, so a shared day can show `4/3` even though local additions stop at the target.

A check is immutable except for deletion. Both adapters give deletion precedence. Servers reject writes to deleted records in either collection. Checks have no sync parent because a late check for a deleted habit must stay hidden without blocking the rest of the pass.

Before installing clients with habits, publish the [Firebase rules](../runbooks/firebase-verification.md) or update the [PocketBase hooks](../runbooks/pocketbase-setup.md#backups-and-habit-rollout). Older servers can reject sync and first sign-in. Check [upload compatibility](common/sync-and-storage.md#upload-from-local-only) for libraries frozen before Room 19.
