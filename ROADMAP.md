# OpenTasks Roadmap

Feature ideas inspired by Todoist and Google Tasks, organized by implementation effort.

---

## Approved design

- [ ] **Firebase sync — review offline edits to deleted tasks.** Keep the original task deleted and save the offline edit as a local, account-specific draft in Room. Show a dismissible **Review changes** banner and a **Settings → Sync → Review changes** entry while drafts are pending. The review sheet offers **Save as new task**, **Discard edit** with confirmation, and **Later**. Reuse the task editor with the draft prefilled. Keep the draft across restarts and cancelled saves until the user saves a new task or confirms discard.

## Low Effort

- [x] **Starred/pinned tasks** — Star flag on tasks with "Starred" virtual filter in the category picker (cross-category)
- [x] **Sort options in task list** — Sort-by dropdown (date, priority, name, recently updated) with persisted preference
- [x] **Today view** — "Today" virtual filter in the category picker showing overdue + today's tasks across all categories

## Medium Effort

- [x] **Weekly review** — Guided Inbox, overdue, important undated, and Shortlist review.
- [x] **Bulk task actions** — Move unfinished tasks, change priority, and update Shortlist membership with partial-result reporting.
- [x] **Notes linked to tasks** — Save a note, create linked tasks, and navigate between them.

- [x] **Optional local-only startup** — Run the complete local feature set without PocketBase, with durable active-cache boundaries and an explicitly destructive local-authoritative connect flow.
- [x] **Sections within categories** — Simple `section: String?` field on Task, grouped display with section headers in TaskList
- [x] **Rich text for task descriptions** — Reuses `richeditor-compose` (same as Notes) with shared formatting toolbar, HTML storage
- ~~**Drag-to-reorder tasks**~~ — Won't do
- [x] **Smart filters** — Overdue, No Date, High Priority, Due This Week + Filters/Lists section dividers in category picker
- [x] **Export to CSV/ICS** — TickTick-compatible CSV + RFC 5545 ICS export, file save on all platforms
- [x] **System share-to-task** — Android share targets + iOS Share Extension for text, URLs, and calendar payloads. Text/URLs open Create Task with description prefilled and URLs copied into the URL field; shared calendar data is routed through the ICS importer.

## Higher Effort

- [x] **Kanban/board view** — List/Board toggle in TaskList. 3 columns (To Do / In Progress / Done) with drag-and-drop. `isCompleted` replaced with `TaskStatus` enum across entire codebase.
- [x] **Bounded natural-language Quick Add** — Offline English date/time/recurrence parsing (for example, "tomorrow at 3pm" or "every Monday") with removable inference chips and contextual task defaults.
- [x] **Completion logbook** — Retained completion snapshots, including recurring occurrences, with date/list filters and optional sync. A general edit activity log is not included.
- [ ] **Productivity stats** — Daily/weekly completion counts, streaks, simple graphs for motivation
- [ ] **Nested categories (sub-projects)** — Support category hierarchies / sub-categories

## Deferred / Low Priority

- [ ] **Collaboration/sharing** — Shared projects, task assignment, comments
- [ ] **Share extension App Group handoff** — Replace the iOS custom-URL payload bridge with an App Group container for large ICS payloads and future file/image support
- [ ] **Share-to-task images/files** — Accept shared images and documents after task attachment/storage behavior is defined
- [ ] **Location-based reminders** — Trigger reminders based on GPS location
- [ ] **Email-to-task** — Create tasks from forwarded emails
- [ ] **AI features** — Task assist, filter assist, natural language filter generation
- [ ] **Rich text editor replacement** — `richeditor-compose` has rendering issues. Options: (1) `multiplatform-markdown-renderer` for display + plain markdown editing, (2) platform-native via expect/actual (MarkdownTwain on Android, RichTextKit on iOS), (3) wait for `richeditor-compose` 1.0 stable. No mature KMP WYSIWYG alternative exists yet
