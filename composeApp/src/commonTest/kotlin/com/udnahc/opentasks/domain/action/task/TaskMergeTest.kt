package com.udnahc.opentasks.domain.action.task

import com.udnahc.opentasks.data.extensions.computeLocalMillis
import com.udnahc.opentasks.data.model.RecurrenceType
import com.udnahc.opentasks.data.model.SubtaskItem
import com.udnahc.opentasks.data.model.TaskFormData
import com.udnahc.opentasks.data.model.TaskPriority
import com.udnahc.opentasks.data.model.TaskStatus
import com.udnahc.opentasks.data.model.toSubtasksJson
import com.udnahc.opentasks.testutil.testTask
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TaskMergeTest {
    private val friday = computeLocalMillis(2026, 12, 11)
    private val monday = computeLocalMillis(2026, 12, 14)
    private val tuesday = computeLocalMillis(2026, 12, 15)
    private val task = testTask(deadline = friday)
    private val base = TaskVersion("project/user", 1, task, "open")

    @Test
    fun titleAndPrioritySurviveEitherOrderDespiteClockSkew() {
        val title = task.copy(title = "new", updatedAt = 1L)
        val priority = task.copy(priority = TaskPriority.HIGH, updatedAt = 999L)
        for ((mine, other) in listOf(title to priority, priority to title)) {
            val result = TaskEdit(base, 1, mine).merge(base.copy(revision = 2, task = other))
            assertEquals("new", result.task.title)
            assertEquals(TaskPriority.HIGH, result.task.priority)
            assertNull(result.conflict)
        }
    }

    @Test
    fun staleFormAndSuccessiveEditsKeepLatestUntouchedFieldsAndFirstBaseline() {
        val form = TaskFormData("first", task.content, deadline = friday, remindersEdited = false)
        val first = base.formEdit(form, generation = 5, now = 1000)
        val synced = task.copy(deadline = monday, dateReminders = "new", priority = TaskPriority.LOW)
        val head = base.copy(revision = 2, task = synced)
        val displayed = first.merge(head).task
        assertEquals(synced.copy(title = "first"), displayed)
        val second = assertNotNull(first.coalesce(first, head, displayed.copy(title = "second")))
        assertEquals(task.title, second.base.task.title)
        assertEquals(synced.copy(title = "second"), second.mine.copy(updatedAt = synced.updatedAt))
        assertEquals(setOf(ConflictField.TITLE), second.fields)
        assertEquals(6L, second.generation)
        assertNull(second.coalesce(first, head, displayed))
        val receipt = head.copy(revision = 3, task = displayed)
        assertNull(second.acknowledge(first.merge(head), receipt))
        assertNotNull(first.acknowledge(first.merge(head), receipt))
    }

    @Test
    fun datesConvergeOrConflictWithAllRemindersWhileIndependentPriorityApplies() {
        val mine = task.copy(deadline = tuesday, dateReminders = "local", priority = TaskPriority.HIGH)
        val edit = TaskEdit(base, 1, mine)
        assertNull(edit.merge(base.copy(revision = 2, task = mine.copy(updatedAt = 2))).conflict)
        val remote = task.copy(deadline = monday, durationReminders = "cloud")
        val result = edit.merge(base.copy(revision = 2, task = remote))
        val review = assertNotNull(result.conflict)
        assertEquals(setOf(ConflictField.SCHEDULE), review.fields)
        assertEquals(friday, review.original.deadline)
        assertEquals(tuesday, review.mine.deadline)
        assertEquals(monday, review.synced.deadline)
        assertEquals(remote.copy(priority = TaskPriority.HIGH), result.task)
        assertEquals(CompletionDisposition.NONE, result.completion)
    }

    @Test
    fun orderedSubtasksAndListSectionEachStayTogether() {
        val one = SubtaskItem("1", "one")
        val two = SubtaskItem("2", "two")
        val original = task.copy(subtasks = listOf(one, two).toSubtasksJson(), section = "a")
        val mine = original.copy(subtasks = listOf(two, one).toSubtasksJson(), section = "b")
        val remote = original.copy(
            subtasks = listOf(one.copy(isChecked = true), two).toSubtasksJson(),
            categoryId = "new", section = null,
        )
        val result = TaskEdit(base.copy(task = original), 1, mine).merge(base.copy(revision = 2, task = remote))
        assertEquals(setOf(ConflictField.SUBTASKS, ConflictField.CATEGORY), result.conflict?.fields)
        assertEquals(remote, result.task)
        assertEquals(mine.subtasks, result.conflict?.mine?.subtasks)
    }

    @Test
    fun sameOpenLifecycleCompletesOnceAndReopeningAllowsADistinctEvent() {
        val done = task.copy(status = TaskStatus.DONE, completedAt = 20)
        val event = assertNotNull(completionForWrite(task, done, TaskWriteIntent.SetStatus(TaskStatus.DONE), 20))
        val edit = TaskEdit(base, 1, done, completion = event)
        val remote = done.copy(completedAt = 10)
        val duplicate = edit.merge(base.copy(revision = 2, task = remote))
        assertEquals(remote, duplicate.task)
        assertNull(duplicate.conflict)
        assertEquals(CompletionDisposition.SUPERSEDED, duplicate.completion)
        val reopened = base.copy(revision = 3, lifecycleId = "reopened")
        assertEquals(task, edit.merge(reopened).task)
        assertEquals(CompletionDisposition.SUPERSEDED, edit.merge(reopened).completion)
        val next = edit.copy(base = reopened, generation = 2, completion = event.copy(id = "second"))
        assertEquals(CompletionDisposition.COMMIT_WITH_TASK, next.merge(reopened).completion)
    }

    @Test
    fun reviewingCompletionKeepsMembershipUntilTheLinkedChoiceIsAccepted() {
        val open = task.copy(isShortlisted = true)
        val done = open.copy(status = TaskStatus.DONE, completedAt = 20, isShortlisted = false)
        val event = assertNotNull(completionForWrite(open, done, TaskWriteIntent.SetStatus(TaskStatus.DONE), 20))
        val edit = TaskEdit(base.copy(task = open), 1, done, completion = event)
        val head = base.copy(revision = 2, task = open.copy(deadline = monday))
        val result = edit.merge(head)
        assertEquals(head.task, result.task)
        assertEquals(CompletionDisposition.HOLD_FOR_REVIEW, result.completion)
        val review = assertNotNull(result.conflict)
        val choice = ConflictDecision(review, ConflictField.SCHEDULE, ConflictChoice.MINE)
        val kept = assertNotNull(edit.resolve(review, choice, head))
        assertEquals(done, kept.task)
        assertEquals(CompletionDisposition.COMMIT_WITH_TASK, kept.completion)
        val dropped = assertNotNull(edit.resolve(review, choice.copy(choice = ConflictChoice.SYNCED), head))
        assertEquals(head.task, dropped.task)
        assertEquals(CompletionDisposition.SUPERSEDED, dropped.completion)
    }

    @Test
    fun simultaneousOccurrenceCompletionNeverAdvancesTwiceOrUploadsAnotherEvent() {
        val series = task.copy(recurrenceType = RecurrenceType.EVERY_WEEKDAY, isShortlisted = true)
        val next = series.copy(deadline = monday, isShortlisted = false)
        val intent = TaskWriteIntent.CompleteOccurrence(friday)
        val event = assertNotNull(completionForWrite(series, next, intent, 42))
        val opening = base.copy(task = series, lifecycleId = "friday")
        val edit = TaskEdit(opening, 1, next.copy(title = "kept"), completion = event)
        assertEquals(CompletionDisposition.COMMIT_WITH_TASK, edit.merge(opening).completion)
        val result = edit.merge(opening.copy(revision = 2, task = next, lifecycleId = "monday"))
        assertEquals(next.copy(title = "kept"), result.task)
        assertEquals(CompletionDisposition.SUPERSEDED, result.completion)
        assertFalse(result.task.isShortlisted)
        assertNull(result.conflict)
        val later = opening.copy(revision = 3, task = next.copy(isShortlisted = true), lifecycleId = "monday")
        assertEquals(later.task.copy(title = "kept"), edit.merge(later).task)
        val shortlist = TaskEdit(later.copy(task = next), 2, later.task)
        assertTrue(shortlist.merge(shortlist.base).task.isShortlisted)
        val moved = shortlist.base.copy(revision = 4, task = next.copy(deadline = tuesday))
        assertFalse(shortlist.merge(moved).task.isShortlisted)
        assertFalse(shortlist.merge(shortlist.base.copy(lifecycleId = "reopened")).task.isShortlisted)
    }
}
