package com.udnahc.opentasks.domain.usecase.task

import com.udnahc.opentasks.data.extensions.MILLIS_PER_MINUTE
import com.udnahc.opentasks.data.extensions.computeLocalMillis
import com.udnahc.opentasks.data.extensions.localToUtc
import com.udnahc.opentasks.data.model.NotifyBeforeUnit
import com.udnahc.opentasks.data.model.RecurrenceType
import com.udnahc.opentasks.data.model.TaskStatus
import com.udnahc.opentasks.domain.action.task.FakeReminderScheduler
import com.udnahc.opentasks.domain.action.task.ScheduleTaskRemindersAction
import com.udnahc.opentasks.testutil.FakeTaskRepository
import com.udnahc.opentasks.testutil.testTask
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

class TaskReminderEligibilityUseCaseTest {
    private val repository = FakeTaskRepository()
    private var nowUtc = 0L
    private val eligible = TaskReminderEligibilityUseCase(
        repository,
        ScheduleTaskRemindersAction(FakeReminderScheduler(), repository, nowUtcMillisProvider = { nowUtc }),
    )

    @Test
    fun legacyTriggersUseCivilTimeAndExcludeCompletedTasks() = runTest {
        val task = testTask(deadline = localToUtc(computeLocalMillis(2026, 3, 31, 9))).copy(notifyBeforeValue = 1)
        val triggers = mapOf(
            NotifyBeforeUnit.DAYS to computeLocalMillis(2026, 3, 30, 9),
            NotifyBeforeUnit.WEEKS to computeLocalMillis(2026, 3, 24, 9),
            NotifyBeforeUnit.MONTHS to computeLocalMillis(2026, 2, 28, 9),
        )
        for ((unit, trigger) in triggers) {
            val stored = task.copy(notifyBeforeUnit = unit)
            repository.replaceTasks(listOf(stored))
            nowUtc = localToUtc(trigger) - 1
            assertTrue(eligible(task.id))
            nowUtc++
            assertFalse(eligible(task.id))
            nowUtc--
            repository.replaceTasks(listOf(stored.copy(status = TaskStatus.DONE)))
            assertFalse(eligible(task.id))
        }
    }

    @Test
    fun repeatedHourUsesTheStoredStartAndEndAtTheActualUtcNow() = runTest {
        nowUtc = Instant.parse("2026-11-01T06:45:00Z").toEpochMilliseconds()
        val end = Instant.parse("2026-11-01T07:15:00Z").toEpochMilliseconds()
        val task = testTask(deadline = end, dateReminders = "0")
        repository.replaceTasks(listOf(task))
        assertTrue(eligible(task.id))
        repository.replaceTasks(listOf(task.copy(
            deadline = nowUtc - MILLIS_PER_MINUTE, endDeadline = end, dateReminders = "", durationReminders = "-1",
        )))
        assertTrue(eligible(task.id))
        nowUtc = end
        assertFalse(eligible(task.id))
    }

    @Test
    fun yesterdayAnchorUsesTodaysOccurrenceAndOnlyConfiguredTriggersPrompt() = runTest {
        nowUtc = localToUtc(computeLocalMillis(2026, 11, 2, 8))
        val task = testTask(
            deadline = localToUtc(computeLocalMillis(2026, 11, 1, 9)),
            recurrenceType = RecurrenceType.DAILY, dateReminders = "0",
        )
        repository.replaceTasks(listOf(task))
        assertTrue(eligible(task.id))
        repository.replaceTasks(listOf(task.copy(dateReminders = "")))
        assertFalse(eligible(task.id))
        repository.replaceTasks(listOf(task.copy(dateReminders = "invalid", notifyBeforeValue = 1, notifyBeforeUnit = NotifyBeforeUnit.DAYS)))
        assertFalse(eligible(task.id))
    }

    @Test
    fun missingOrFailedReadSkipsThePromptAndCancellationPropagates() = runTest {
        assertFalse(eligible("missing"))
        repository.getTaskByIdUtcError = IllegalStateException("read failed")
        assertFalse(eligible("missing"))
        repository.getTaskByIdUtcError = CancellationException("closed")
        assertFailsWith<CancellationException> { eligible("missing") }
    }
}
