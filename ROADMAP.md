# OpenTasks Roadmap

Feature ideas inspired by Todoist and Google Tasks, organized by implementation effort. Checked items describe the development tree. For tagged builds see [release history](docs/engineering/history.md).

---

## Available in the development build

- [x] **Recover offline edits to deleted tasks** — [Review changes](docs/user-guide/sync/recovery.md) offers to save a new task, discard the edit or decide later. The original stays deleted.
- [x] **Track habits and countdowns** — [Record daily progress](docs/user-guide/track.md) alongside upcoming events.

## Low Effort

- [x] **Starred/pinned tasks** — Star flag on tasks with "Starred" virtual filter in the category picker (cross-category)
- [x] **Sort options in task list** — Sort-by dropdown (date, priority, name, recently updated) with persisted preference
- [x] **Today view** — "Today" virtual filter in the category picker showing overdue + today's tasks across all categories

## Medium Effort

- [x] **Weekly review** — Guided Inbox, overdue, important undated, and Shortlist review.
- [x] **Bulk task actions** — Move unfinished tasks, change priority, and update Shortlist membership with partial-result reporting.
- [x] **Notes linked to tasks** — Save a note, create linked tasks, and navigate between them.

- [x] **Optional local-only startup** — Keep tasks on one device or [connect to Firebase or PocketBase](docs/user-guide/sync/README.md). Upload requires an empty account. Existing libraries stay separate.
- [x] **Sections within categories** — Simple `section: String?` field on Task, grouped display with section headers in TaskList
- [x] **Rich text for task descriptions** — Reuses `richeditor-compose` (same as Notes) with shared formatting toolbar, HTML storage
- ~~**Drag-to-reorder tasks**~~ — Won't do
- [x] **Smart filters** — Overdue, No Date, High Priority, Due This Week + Filters/Lists section dividers in category picker
- [x] **Export to CSV/ICS** — TickTick-compatible CSV + RFC 5545 ICS export, file save on all platforms
- [x] **System share-to-task** — Android share targets + iOS Share Extension for text, URLs, and calendar payloads. Text/URLs open Create Task with description prefilled and URLs copied into the URL field; shared calendar data is routed through the ICS importer. The iOS extension hands off pending shares through an App Group.

## Higher Effort

- [x] **Kanban/board view** — List/Board toggle in TaskList. 3 columns (To Do / In Progress / Done) with drag-and-drop. `isCompleted` replaced with `TaskStatus` enum across entire codebase.
- [x] **Bounded natural-language Quick Add** — Offline English date/time/recurrence parsing (for example, "tomorrow at 3pm" or "every Monday") with removable inference chips and contextual task defaults.
- [x] **Completion logbook** — Retained completion snapshots, including recurring occurrences, with date/list filters and optional sync. A general edit activity log is not included.
- [ ] **Productivity stats** — Daily/weekly completion counts, streaks, simple graphs for motivation
- [ ] **Nested categories (sub-projects)** — Support category hierarchies / sub-categories

## Deferred / Low Priority

- [ ] **Collaboration/sharing** — Shared projects, task assignment, comments
- [ ] **Share-to-task images/files** — Accept shared images and documents after task attachment/storage behavior is defined
- [ ] **Location-based reminders** — Trigger reminders based on GPS location
- [ ] **Email-to-task** — Create tasks from forwarded emails
- [ ] **AI features** — Task assist, filter assist, natural language filter generation
- [ ] **Rich text editor replacement** — Evaluate alternatives if editing or saved-format compatibility issues remain.
