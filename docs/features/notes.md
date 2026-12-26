[Engineering Guide](../engineering/README.md) / Writing

# Notes

[Write and organize notes](../user-guide/notes.md) covers the controls. Classic uses an edit sheet. Reimagined adds **Capture**, on-demand search and a writing workspace. Wide windows can show the library beside the editor. **Focus** hides the library, linked tasks and app navigation.

## Search and relationships

`NoteViewModel` combines saved notes, active tags and linked-task counts. Search uses the entire readable title and body, independent of the shortened card preview. A body match shows nearby text. Pinned notes sort first, then recent edits. A tag selection combines with the query and current view.

- **Archive** is the only view that includes archived notes. **Pinned**, **Untagged** and **With unfinished tasks** filter active notes. **Edited in last 7 days** includes today and six preceding local dates.
- **Organize** edits the draft. **Done** closes the dialog and the note’s **Save** commits the changes. **Add tag** creates or reuses a catalog entry immediately. Discarding the draft leaves that entry available. Deleted tags no longer count toward filtering.
- **Note links** stores outgoing IDs with the draft. Renaming or archiving a target preserves the link. A missing target displays **Note unavailable** and can be unlinked. **Referenced by** derives backlinks from saved, non-deleted notes, including archived notes.
- **Save and open linked tasks** navigates only after the matching save succeeds. Reimagined can use the new ID from a first save. The task owns the relationship through `sourceNoteId`. Archiving or deleting a note leaves its tasks intact. See [tasks linked to notes](tasks.md#tasks-linked-to-notes).

## Draft ownership and recovery

Each editor request owns its draft, organization and last successful save baseline. A restored draft belongs to that request alone. A failed save keeps the error visible and the draft editable across host recreation. In Reimagined, Save keeps the workspace open. Back closes active library search before leaving. Hidden panels stop collecting data while the library retains its search and scroll position.

Switching notes, following links or leaving a changed editor requires **Keep editing** or **Discard**. The same guard covers tabs and Settings. Pending writes block switching. Following a source note from a task preserves the original task editor entry and draft. Rich-text Undo and Redo apply to writing only.

Both layouts distinguish loading, read failure and confirmed absence. Never initialize an empty editor over a restored draft while waiting for the first lookup. If the original disappears during sync, retain the content, links and tags. **Save as new** creates a fresh note ID. **Discard** abandons the draft. Leaving a missing or still-loading restored draft requires an explicit discard decision.

## Storage and sync

`NoteRepositoryImpl` rereads the current row under the account mutation gate. Updates and soft deletes preserve the original UTC creation time and sync identity, and advance the UTC update time. A stale save cannot revive a deleted row.

Room 16 → 17 added `isPinned`, `isArchived`, `tagIds` and `linkedNoteIds`. The two ID lists are JSON arrays. `NoteSyncAdapter` sends organization and content together in `NoteRecord` on both providers. Concurrent writes resolve as a [whole record](common/sync-and-storage.md#concurrent-task-changes). References may arrive before their targets. Notes do not have attachments, reminders, lists or calendar dates.
