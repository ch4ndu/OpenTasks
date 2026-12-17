package com.udnahc.opentasks.domain.usecase.task

import app.cash.turbine.test
import com.udnahc.opentasks.data.model.TaskPriority
import com.udnahc.opentasks.data.model.TaskStatus
import com.udnahc.opentasks.testutil.FakeTaskRepository
import com.udnahc.opentasks.testutil.testTask
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class TaskSortingTest {
    @Test
    fun matrixReusesOnlyUnchangedOrderedGroupsAndKeepsCurrentMetadata() = runTest {
        val first = testTask(id = "first", priority = TaskPriority.HIGH, deadline = 10L, content = "")
        val second = first.copy(id = "second")
        val low = first.copy(id = "low", priority = TaskPriority.LOW)
        val repository = FakeTaskRepository(listOf(first, second, low))
        ObserveTasksByPriorityUseCase(repository).displayRows(includeContent = false).test {
            val initial = awaitItem()
            assertEquals(listOf(first, second), initial[TaskPriority.HIGH])
            val synced = low.copy(pbId = "remote", isSynced = true)
            repository.replaceTasks(listOf(first, second, synced))
            val acknowledged = awaitItem()
            assertSame(initial.getValue(TaskPriority.HIGH), acknowledged.getValue(TaskPriority.HIGH))
            assertEquals(listOf(synced), acknowledged[TaskPriority.LOW])

            repository.replaceTasks(listOf(second, first, synced))
            val reordered = awaitItem()
            assertEquals(listOf(second, first), reordered[TaskPriority.HIGH])
            assertSame(acknowledged.getValue(TaskPriority.LOW), reordered.getValue(TaskPriority.LOW))

            val moved = first.copy(priority = TaskPriority.LOW, deadline = 5L)
            repository.replaceTasks(listOf(second, synced, moved))
            val changed = awaitItem()
            assertEquals(listOf(second), changed[TaskPriority.HIGH])
            assertEquals(listOf(moved, synced), changed[TaskPriority.LOW])
            repository.replaceTasks(listOf(second))
            assertEquals(mapOf(TaskPriority.HIGH to listOf(second)), awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun sortedByStatusAndDeadlinePutsActiveDatedTasksBeforeNoDateAndDoneTasks() {
        val tasks = listOf(
            testTask(id = "done-early", status = TaskStatus.DONE, deadline = 1L),
            testTask(id = "no-date", status = TaskStatus.TODO, deadline = null),
            testTask(id = "later", status = TaskStatus.IN_PROGRESS, deadline = 30L),
            testTask(id = "soon", status = TaskStatus.TODO, deadline = 10L),
            testTask(id = "done-late", status = TaskStatus.DONE, deadline = 40L),
        )

        assertEquals(
            listOf("soon", "later", "no-date", "done-early", "done-late"),
            tasks.sortedByStatusAndDeadline().map { it.id },
        )
    }
}
