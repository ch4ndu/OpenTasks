[OpenTasks](../../README.md) / Engineering Guide

# Develop and maintain OpenTasks

This guide describes the development tree. For a tagged build, use its matching source and [release history](history.md). In particular, the older PocketBase replacement workflow is incompatible with the current server package.

| I need to | Start here |
| --- | --- |
| Build Android, iOS or Desktop, or prepare a contribution | [Development setup and project layout](development.md) |
| Trace a change from a screen to storage | [Architecture and data flow](../ARCHI.md) |
| Run Firebase or PocketBase and recover an upload | [Provider operations](operations.md) |
| Decide which checks to run | [Verification and CI](verification.md) · [Test commands](../4-unit-tests/TESTING.md) · [Coverage debt](../4-unit-tests/COVERAGE-DEBT.md) |
| Sign or package a build | [Release guide](release.md) |
| Understand an older decision or migration | [History](history.md) · [Roadmap](../../ROADMAP.md) |

## Feature references

Follow a feature across the shared and platform code. The [User Guide](../user-guide/README.md) has the corresponding walkthroughs.

| Area | Implementation references |
| --- | --- |
| Task workflows | [Tasks, priority, Quick add and history](../features/tasks.md) · [Task images](../features/common/attachments.md) |
| Planning and tracking | [Calendar](../features/calendar.md) · [Habits](../features/habits.md) · [Countdowns](../features/countdowns.md) |
| Writing | [Notes](../features/notes.md) · [Tasks linked to notes](../features/tasks.md#tasks-linked-to-notes) |
| Device integration | [Reminders](../features/common/reminders.md) · [Widgets](../features/widgets.md) · [Imports, exports and sharing](../features/common/import-export.md) |
| Accounts and data | [Settings](../features/settings.md) · [Sync and storage](../features/common/sync-and-storage.md) |

## Engineering conventions

Use the focused guides for the area you change. [AGENTS.md](../../AGENTS.md) routes development tools to the same rules.

- [Layering and ownership](../ai/architecture.md) · [Implementing a change](../ai/feature-implementation.md)
- [Compose and screen state](../ai/ui.md) · [Android widgets](../ai/widgets.md)
- [Persistence, sync and date handling](../ai/data-sync-time.md)
- [Audit checklist](../ai/audit.md) · [Maintaining these guides](../ARCHI-rules.md)

[Known issues](../known-issues.md) · [Documentation home](../README.md)
