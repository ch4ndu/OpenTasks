# OpenTasks Documentation

This folder contains durable project documentation for app functionality and implementation architecture.

## Feature Docs

- [Tasks](features/tasks.md) - full-editor and Quick Add creation, bounded date/time/recurrence parsing, organization, matrix/list/board views, subtasks, and task images.
- [Calendar](features/calendar.md) - calendar views, task/countdown display, and calendar interactions.
- [Notes](features/notes.md) - rich note creation, editing, storage, and sync.
- [Countdowns](features/countdowns.md) - countdown types, visibility, recurrence, and reminders.
- [Habits](features/habits.md) - weekly habit grid, daily targets, and sync behavior.
- [Settings](features/settings.md) - Local only, Firebase and PocketBase account controls, empty-account uploads, preferences, import/export entry points, and local data reset.
- [Widgets](features/widgets.md) - Android task, calendar, and week widgets.

## Shared Capability Docs

- [Attachments](features/common/attachments.md) - owner-based attachment design, current task image behavior, local storage, and Cloud Storage transfers.
- [Reminders](features/common/reminders.md) - task and countdown notification behavior.
- [Sync and Storage](features/common/sync-and-storage.md) - active-cache modes, Room, timestamps, soft deletes, provider sync, conflict recovery, and migrations.
- [Import and Export](features/common/import-export.md) - calendar import, ICS, CSV, and system share intake.

## Project Docs

- [README](../README.md) - project overview, screenshots, build steps, and sync setup.
- [Known issues](known-issues.md) - recurring task prompts, iOS share recovery and pending verification.
- [PocketBase setup](runbooks/pocketbase-setup.md) - fresh server, HTTPS and operations.
- [Provider verification](runbooks/sync-provider-verification.md) - release and isolation checks.
- [Firebase verification](runbooks/firebase-verification.md) - configuration and end-to-end test cases.
- [Import recovery](runbooks/firebase-import-recovery.md) - safely resume an interrupted upload.
- [Roadmap](../ROADMAP.md) - planned and completed feature ideas.

## Development Guidance

The `docs/ai/` files are implementation and review rules for AI-assisted development. They are not feature manuals, but they remain the canonical source for architecture conventions:

- [Architecture](ai/architecture.md)
- [Feature Implementation](ai/feature-implementation.md)
- [Data, Sync, and Date/Time](ai/data-sync-time.md)
- [UI and Compose](ai/ui.md)
- [Android Widgets](ai/widgets.md)
- [Audit Checklist](ai/audit.md)
