# OpenTasks

Organize tasks, decide what to do next, and see your plans on a calendar. Keep notes, track habits and count down to important dates.

**You can use OpenTasks on one device without an account.** Sync is optional. To use it, you need your own Firebase project or a PocketBase server prepared for OpenTasks, and an account created there.

**[User Guide](docs/user-guide/README.md)** · **[Engineering Guide](docs/engineering/README.md)**

## Start here

These guides describe the development build with **Get started** and **Connect a backend** on Welcome. The [v1.2.0 tag](https://github.com/ch4ndu/OpenTasks/tree/v1.2.0) has a different PocketBase connection process, even though both builds can show 1.2.0. **Once a newer build has upgraded your library, never open it with an older build.**

> **Already using an older PocketBase installation?** Keep it and its data intact. Read [Before you install](docs/user-guide/getting-started.md#before-you-install) first. If you see **Replace server data?**, stop. Confirming can delete the existing account's server data.

| Where are your tasks now? | Your next step |
| --- | --- |
| I'm new here | [Get the app and create a first task](docs/user-guide/getting-started.md) |
| They're on my other device and already sync | On Welcome, select **Connect a backend**. [Connect another device](docs/user-guide/sync/devices-and-accounts.md) |
| They're only on this device | [Choose a sync option](docs/user-guide/sync/README.md). The current app can upload to an empty account. |
| I see **Previous data on this device** or **Sign in again** | [Keep your data safe and recover access](docs/user-guide/sync/recovery.md) |

## Optional sync

| Service | I need to set it up | I already have an account |
| --- | --- | --- |
| Firebase | [Create a Firebase project](docs/user-guide/sync/firebase-setup.md) | [Enter Firebase settings](docs/user-guide/sync/firebase-connect.md) |
| PocketBase | [Set up a PocketBase server](docs/user-guide/sync/pocketbase-setup.md) | [Connect to a server](docs/user-guide/sync/pocketbase-connect.md) |

Both options support offline work after setup. [Learn what sync and exports include](docs/user-guide/managing-data.md) or [fix a sync problem](docs/user-guide/sync/recovery.md).

## Explore OpenTasks

- [Tasks and priorities](docs/user-guide/tasks.md) · Capture a task with Quick add, organize lists and subtasks, use the Eisenhower Matrix or a board, plan a Shortlist and review your week.
- [Calendar](docs/user-guide/calendar.md) · Switch between six views, open tasks and see upcoming events.
- [Notes](docs/user-guide/notes.md) · Write, organize and connect notes to tasks.
- [Habits and countdowns](docs/user-guide/track.md) · Record daily progress or keep a date in sight.
- [Settings and widgets](docs/user-guide/settings.md) · Choose Classic or Reimagined, adjust text size and configure Android home screen widgets.
- [Troubleshooting and common questions](docs/user-guide/troubleshooting.md)

### Platforms

OpenTasks targets Android 8.0 or later, iOS 18.2 or later, and desktop computers running macOS, Windows or Linux. See [installation and availability](docs/user-guide/getting-started.md) for how to get a build.

<details>
<summary>Selected screenshots from earlier builds</summary>

Screen layouts and labels can differ from the current guides.

<p>
  <img src="screenshots/matrix_dark.png" alt="Tasks arranged in the four priority quadrants" width="220">
  <img src="screenshots/tasklist_light.png" alt="Task list in the light theme" width="220">
  <img src="screenshots/calendar_month_dark.png" alt="Month calendar in the dark theme" width="220">
</p>

</details>

## Development

Explore the [engineering guide](docs/engineering/README.md), [build OpenTasks from source](docs/engineering/development.md) or check the [roadmap](ROADMAP.md). The [documentation directory](docs/README.md) links both guides.

OpenTasks uses Kotlin Multiplatform and Compose Multiplatform. Inspired by [TickTick](https://ticktick.com).

<details>
<summary>How this project is developed</summary>

This project is built collaboratively with AI assistance (Claude Code). The code is reviewed, iterated on, and guided by me at every step — not auto-generated and dumped. Architecture decisions, feature design, and quality standards are human-driven; AI accelerates the implementation.

</details>

## License

[GNU General Public License v3.0](LICENSE)
