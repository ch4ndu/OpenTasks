package com.udnahc.opentasks.domain.action.countdown

import com.udnahc.opentasks.data.model.RecurrenceType
import com.udnahc.opentasks.data.notification.NotificationScheduler
import com.udnahc.opentasks.testutil.FakeCountdownRepository
import com.udnahc.opentasks.testutil.testCountdown
import kotlinx.coroutines.test.runTest
import java.time.Instant
import java.util.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class CountdownActionsTest {
    @Test
    fun monthlyReminderKeepsTokyoMidnightAnchorAfterJanuary() = runTest {
        val previous = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
            val target = Instant.parse("2027-01-14T15:00:00Z").toEpochMilli()
            val countdown = testCountdown(targetDate = target, reminders = "30")
                .copy(recurrenceType = RecurrenceType.MONTHLY)
            val action = ScheduleCountdownRemindersAction(NotificationScheduler(), FakeCountdownRepository()) { target }
            val request = action.buildFutureRequests(countdown, 2).last()
            val occurrence = Instant.parse("2027-02-14T15:00:00Z").toEpochMilli()
            assertEquals(Instant.parse("2027-02-14T23:30:00Z").toEpochMilli(), request.triggerAtUtcMillis)
            assertEquals(occurrence, request.identity.occurrenceUtcMillis)
            assertTrue(action.isValidOccurrence(countdown, request.identity.occurrenceUtcMillis))
            assertFalse(action.isValidOccurrence(countdown, Instant.parse("2027-02-13T15:00:00Z").toEpochMilli()))
        } finally {
            TimeZone.setDefault(previous)
        }
    }

    @Test
    fun addAndUpdateCountdownFillTimestampsAndScheduleById() = runTest {
        val repository = FakeCountdownRepository()
        val scheduler = ScheduleCountdownRemindersAction(NotificationScheduler(), repository)
        val countdown = testCountdown(id = "countdown", title = "Launch", createdAt = 0L, updatedAt = 0L)

        AddCountdownAction(repository, scheduler)(countdown)
        val inserted = repository.inserted.single()
        assertEquals("Launch", inserted.title)
        assertNotEquals(0L, inserted.createdAt)
        assertNotEquals(0L, inserted.updatedAt)

        UpdateCountdownAction(repository, scheduler)(inserted.copy(title = "Updated"))
        val updated = repository.updated.single()
        assertEquals("Updated", updated.title)
        assertNotEquals(inserted.updatedAt, updated.updatedAt)
    }

    @Test
    fun deleteCountdownSoftDeletesWithFreshTimestamp() = runTest {
        val countdown = testCountdown(id = "countdown")
        val repository = FakeCountdownRepository(listOf(countdown))

        DeleteCountdownAction(
            repository,
            ScheduleCountdownRemindersAction(NotificationScheduler(), repository),
        )(countdown)

        val deleted = repository.deleted.single()
        assertEquals(countdown.id, deleted.id)
        assertTrue(deleted.isDeleted)
        assertNotEquals(countdown.updatedAt, deleted.updatedAt)
        assertTrue(repository.updated.isEmpty())
    }
}
