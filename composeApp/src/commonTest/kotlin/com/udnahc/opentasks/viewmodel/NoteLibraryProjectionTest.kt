package com.udnahc.opentasks.viewmodel

import com.udnahc.opentasks.data.extensions.computeLocalMillis
import com.udnahc.opentasks.data.model.*
import com.udnahc.opentasks.domain.time.EnglishDateTimeFormatter
import com.udnahc.opentasks.testutil.*
import app.cash.turbine.test
import com.udnahc.opentasks.domain.usecase.task.ObserveNoteTaskLinksUseCase
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlin.test.*

class NoteLibraryProjectionTest {
    private val today = LocalDate(2026, 11, 6)
    private fun items(vararg notes: Note) = NoteListProjectionCache(EnglishDateTimeFormatter).project(notes.toList(), "test")

    @Test
    fun searchFindsTextBeyondPreviewAndAcrossFormattingWithoutMatchingHtmlAttributes() {
        val body = "<p>${"intro ".repeat(60)}Meet <strong>Alex</strong> &amp; Jo &#x1F600;</p><a href='secret'>Reference</a>"
        val rows = items(testNote(id = "long", content = body))
        assertFalse(rows.single().previewText.contains("Alex"))
        val source = noteLibrarySource(rows, emptyList(), emptyList())
        val matches = filterNoteLibrary(source, "meet alex & jo 😀", NoteLibraryFilter(), today)
        assertEquals("long", matches.single().note.id)
        assertContains(matches.single().previewText, "Meet Alex & Jo 😀")
        assertTrue(filterNoteLibrary(source, "secret", NoteLibraryFilter(), today).isEmpty())
        assertEquals("one two three", noteSearchText("<p>one</p><div>two<br>three</div>"))
    }

    @Test
    fun searchPreservesPinnedAndTieOrderAndBoundsTheFirstMatchingExcerpt() {
        val body = "a".repeat(250) + "Target" + "b".repeat(250) + "target"
        val source = noteLibrarySource(items(
            testNote(id = "z", content = body),
            testNote(id = "a", title = "Target", content = "Title only"),
            testNote(id = "p", content = body, updatedAt = 1).copy(isPinned = true),
        ), emptyList(), emptyList())
        val matches = filterNoteLibrary(source, " TARGET ", NoteLibraryFilter(), today)
        assertEquals(listOf("p", "a", "z"), matches.map { it.note.id })
        assertEquals("…" + "a".repeat(40) + "Target" + "b".repeat(114), matches.first().previewText)
        assertEquals("Title only", matches[1].previewText)
    }

    @Test
    fun archiveIsExcludedFromActiveViewsAndPinsSortBeforeRecentNotes() {
        val source = noteLibrarySource(items(
            testNote(id = "recent", updatedAt = 300),
            testNote(id = "pinned", updatedAt = 100).copy(isPinned = true),
            testNote(id = "archived", updatedAt = 400).copy(isPinned = true, isArchived = true),
        ), emptyList(), emptyList())
        assertEquals(listOf("pinned", "recent"), filterNoteLibrary(source, "", NoteLibraryFilter(), today).map { it.note.id })
        assertEquals("archived", filterNoteLibrary(source, "", NoteLibraryFilter(NoteLibraryView.ARCHIVE), today).single().note.id)
        assertEquals("pinned", filterNoteLibrary(source, "", NoteLibraryFilter(NoteLibraryView.PINNED), today).single().note.id)
    }

    @Test
    fun libraryLinksIgnoreTaskTextAndMetadataButEmitCompletionRelinkAndDeletion() = runTest {
        val original = testTask().copy(sourceNoteId = "a")
        val edited = original.copy(title = "Updated", isSynced = true)
        val completed = edited.copy(status = TaskStatus.DONE)
        val moved = completed.copy(sourceNoteId = "b")
        val unlinked = testTask(id = "unlinked")
        val repository = FakeTaskRepository(listOf(original, unlinked))
        ObserveNoteTaskLinksUseCase(repository)().test {
            assertEquals(listOf(NoteTaskLink("a", 1, true)), awaitItem())
            repository.replaceTasks(listOf(edited, unlinked))
            expectNoEvents()
            repository.replaceTasks(listOf(completed, unlinked))
            assertEquals(listOf(NoteTaskLink("a", 1, false)), awaitItem())
            repository.replaceTasks(listOf(moved, unlinked))
            assertEquals(listOf(NoteTaskLink("b", 1, false)), awaitItem())
            repository.replaceTasks(listOf(moved.copy(isDeleted = true), unlinked))
            assertEquals(emptyList(), awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun filtersCombineTagMembershipWithUnfinishedTasksAndIgnoreDeletedTags() {
        val source = noteLibrarySource(items(
            testNote(id = "a").copy(tagIds = listOf("work")),
            testNote(id = "b").copy(tagIds = listOf("deleted")),
            testNote(id = "c"),
        ), listOf(NoteTaskLink("a", 1, true), NoteTaskLink("b", 1, false)),
            listOf(testTag(id = "work", name = "Work")))
        assertEquals("Work", source.items.first().tagNames)
        assertEquals("a", filterNoteLibrary(source, "", NoteLibraryFilter(NoteLibraryView.UNFINISHED_TASKS, "work"), today).single().note.id)
        assertEquals(setOf("b", "c"), filterNoteLibrary(source, "", NoteLibraryFilter(NoteLibraryView.UNTAGGED), today).map { it.note.id }.toSet())
        assertTrue(filterNoteLibrary(source, "", NoteLibraryFilter(tagId = "deleted"), today).isEmpty())
    }

    @Test
    fun recentUsesSevenCivilDaysAndExcludesFutureDates() {
        val source = noteLibrarySource(items(
            testNote(id = "boundary", updatedAt = computeLocalMillis(2026, 10, 31)),
            testNote(id = "old", updatedAt = computeLocalMillis(2026, 10, 30)),
            testNote(id = "future", updatedAt = computeLocalMillis(2026, 11, 7)),
        ), emptyList(), emptyList())
        assertEquals("boundary", filterNoteLibrary(source, "", NoteLibraryFilter(NoteLibraryView.RECENT), today).single().note.id)
        assertTrue(filterNoteLibrary(source, "boundary", NoteLibraryFilter(NoteLibraryView.RECENT), LocalDate(2026, 11, 7)).isEmpty())
    }

    @Test
    fun stableLinksFollowRenamesShowBacklinksAndRetainUnavailableTargets() {
        val origin = testNote(id = "origin").copy(linkedNoteIds = listOf("target", "gone"))
        val target = testNote(id = "target", title = "Renamed").copy(isArchived = true)
        val rows = items(origin, target, testNote(id = "gone").copy(isDeleted = true))
        val links = projectNoteRelations(rows, NoteEditorContext(origin.id, origin.organization()))
        assertEquals("Renamed", links.linked.first().title)
        assertNull(links.linked.last().note)
        assertTrue(links.available.isEmpty())
        val backlinks = projectNoteRelations(rows, NoteEditorContext(target.id, target.organization()))
        assertEquals(origin.id, backlinks.backlinks.single().id)
        assertEquals(emptyList(), origin.withOrganization(NoteOrganization(linkedNoteIds = listOf("origin"))).linkedNoteIds)
    }
}
