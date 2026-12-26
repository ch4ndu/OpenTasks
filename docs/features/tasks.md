[Engineering Guide](../engineering/README.md) / Task workflows

# Tasks

The [task walkthrough](../user-guide/tasks.md) covers everyday actions. Matrix, Tasks, Calendar and Android widgets read the same Room records. Lists correspond to categories in code. Sections belong to a list. Tags cross lists through separate `task_tags` records.

## Views and counts

`TaskOverviewViewModel` combines **Your lists**, **New list**, Shortlist and the six smart views. `ObserveTaskOverviewCountsUseCase` counts unfinished tasks only. `ObserveTasksForFilterUseCase` uses the same `TaskListFilter` predicates for each destination. Day boundaries are local.

| View | Membership |
| --- | --- |
| Today | Unfinished tasks due before tomorrow, including overdue tasks. The completed section uses today’s completion date. |
| Overdue | Unfinished tasks due before today. |
| Starred | Starred tasks, including completed ones in the destination. |
| No date | Unfinished tasks without a deadline. |
| High priority | Unfinished tasks with `HIGH` priority. |
| Due this week | Unfinished tasks due today or in the following six days. |

Each list also includes its completed tasks. **All views** or Back returns to the overview. Returning from an editor restores the open view. `TaskListViewModel` projects one filter in **List** or **Board** mode. Board groups by **To Do**, **In Progress** and **Done**. Sort options cover recent updates, deadline, priority and title. The Sort control announces the current order. List-only reads such as image summaries must leave mode switching available on failure.

### Matrix

`MatrixViewModel` groups all lists, including completed tasks, by priority. `HIGH` is urgent and important, `MEDIUM` is important only, `LOW` is urgent only and `NONE` is neither. Classic previews six rows per quadrant and Reimagined seven. Each opens the full quadrant. Only Classic quadrant detail offers Board. Reimagined has no Matrix list filter or completed toggle.

Prepare due labels for the full detail list. Only Classic list detail depends on category names. A task read failure offers local retry and keeps Back available. Reload full task data before editing a projected row.

## Quick add

Matrix, task lists, Calendar and quadrant detail share a choice of **Quick add** or **Full task**. Both routes receive the same creation context. A list supplies its category. The overview and smart views use Inbox without applying the selected filter. Calendar supplies the selected date. A quadrant supplies its priority. The default creation route uses priority ordinal zero (`HIGH`).

`QuickAddTaskViewModel` captures one reference time and account boundary per navigation entry. `ParseQuickTaskInputUseCase` recognizes only trailing, token-bounded English clauses, offline.

| Field | Supported forms |
| --- | --- |
| Date | `today`, `tomorrow`, `in N days` (1–365), `in N weeks` (1–52) and full weekday names |
| Time | `at 3pm`, `at 3:15 pm` and equivalent AM forms, or 24-hour `at HH:MM` |
| Recurrence | `daily`, `weekly`, `monthly`, `yearly`, their `every day` through `every year` equivalents, `every weekday` and `every Monday` or another weekday |

The rightmost clause of each kind wins. Invalid, displaced and dismissed phrases remain literal. Changing a dismissed phrase can make it eligible again. A title must remain after parsing. The parser does not infer lists, tags, priorities, reminder offsets or arbitrary repeat intervals.

Date precedence is explicit date, recurrence start, Calendar date, then the next strictly future occurrence of a time alone. A date without a time uses the all-day 08:00 local anchor. An explicit past time today stays overdue. **Add** and keyboard submission share a duplicate-save guard and call `AddTaskAction`. A stale account cannot accept the save.

Reimagined **Open full editor** transfers the parsed title, exact deadline, all-day flag, recurrence, list and priority once without saving. A failed list-name lookup keeps the destination ID and shows the known name or an unavailable label.

## Editor and persistence

Each create or edit entry owns a `TaskFormViewModel` and a saveable draft. `TaskWriteCoordinator` applies changes to the current stored task through `TaskRepositoryImpl`, which converts timestamps to UTC and requests sync after commit. `TaskSyncAdapter` exchanges `TaskRecord` with either provider.

- Rich descriptions use HTML. Checklist rows store `id`, `text` and `isChecked` in the synced `subtasks` JSON array. Drop blank rows and preserve identity, checkmarks and rich text across unchanged mode switches. Deleted-task recovery rejects malformed rows without consuming the draft.
- A text-only edit preserves precise start and end instants, including overnight and multi-day ranges and older imported exclusive ends. Moving the start day shifts the end by the same civil-day distance. Time edits preserve the span. A new duration starts on the same day. Clearing the date clears the end. A reversed range blocks Save.
- Ordinary saves preserve To Do or In Progress. Turning completion off restores the original incomplete status, or To Do for an entry opened on a completed task. An untouched reminder selection keeps the latest [stored reminder fields](common/reminders.md).
- Location, URL, organizer, event status and attendees survive [calendar import](common/import-export.md), editing and sync. A location enables **Open in Maps**. [Task images](common/attachments.md) save after the task. Deletion commits the task, tag links and image tombstones together before file cleanup.

## Shortlist

`tasks.isShortlisted` is a synced selection of unfinished tasks. `SetTaskShortlistedAction` commits the change immediately, even from the editor. Removing a task from Shortlist leaves the task, dates, list, star and priority intact. Membership survives day changes. Completing a task or advancing an occurrence clears it. Reopening does not restore it.

`ObserveShortlistUseCase` supplies the dedicated Shortlist screen and Reimagined overview actions. **Choose tasks → Suggestions** assigns each unfinished candidate to its first match, in order of medium priority, due today and no date. **All tasks** includes every unfinished candidate outside Shortlist. Only an explicit add changes membership. Rows follow the saved task sort with task ID breaking ties. **Due & overdue** counts outside tasks and links to **Today**.

## Weekly review

`WeeklyReviewViewModel` projects unfinished work in four steps. It shows Inbox, overdue tasks, important undated tasks (`HIGH` or `MEDIUM`), then Shortlist. Editing, completing and changing membership use existing task actions. **Done** requests completion explicitly so a repeated request cannot reopen a task. Pending writes disable row actions. A read failure offers retry. **Finish review** returns to the overview without rescheduling or clearing Shortlist.

## Completion logbook

`LogbookViewModel` filters by list and **Last 7 days**, **Last 30 days** or **All time**. Both windows include today. Events retain their title and list name through renames, moves, reopening and deletion. A row opens an existing task or reports it unavailable.

- Editor, list, Board, Matrix and notification completions share the same write boundary. The task and its `task_completions` snapshot commit in one Room transaction. Pulls never synthesize history. Two devices completing the same open task converge on one event. Reopening and completing an ordinary task again creates another.
- **Complete this occurrence** uses the task ID and original UTC occurrence as the event identity and checks for a stale schedule. A simultaneous date edit advances from the edited deadline, skipping already credited occurrences. **Complete series** finishes the task and clears recurrence.
- Room 15 → 16 seeded history for non-deleted Done tasks with positive completion timestamps. Unknown times and earlier occurrences cannot be reconstructed. Completed CSV imports default to import time when the timestamp is missing. History participates in account clearing, pending checks and [verified uploads](common/sync-and-storage.md#upload-from-local-only).

## Bulk task actions

The overview offers all unfinished tasks. A list or Shortlist limits selection to that view. Only visible selected IDs are applied. `BulkUpdateTasksAction` holds one foreground account boundary and rereads each task. Moving clears the previous section. Priority and Shortlist changes touch only the requested field. Bulk completion, deletion and rescheduling are unavailable.

Each write commits independently. Back and incoming navigation wait during the batch. The result reports successes and failures, removes successful selections and keeps visible failures selected for explicit retry. Cancellation stops further work and leaves committed rows intact.

## Tasks linked to notes

**Save and open linked tasks** saves the [note draft](notes.md) before navigation. **Create task from note** opens the full editor with the note title. Saving validates the source note in the creation transaction and records its ID in `tasks.sourceNoteId`. Cancelling creates nothing.

The linked list includes open and completed tasks. **Source note** returns to that list, where **Open note** opens the original. Edits and bulk actions preserve the link independently of the external URL. Deleting a task hides it from the list. Deleting the note leaves the tasks with an unavailable source.

For conflicts and recovery drafts, see [concurrent task changes](common/sync-and-storage.md#concurrent-task-changes) and the [two-device scenarios](../runbooks/firebase-verification.md#exercise-two-devices).
