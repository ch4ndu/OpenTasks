package com.udnahc.opentasks.domain.action.task

import com.udnahc.opentasks.data.auth.CacheMode
import com.udnahc.opentasks.data.calendar.IcsParser
import com.udnahc.opentasks.data.extensions.computeDeadlineUtcMillis
import com.udnahc.opentasks.data.extensions.utcToLocal
import com.udnahc.opentasks.data.model.CalendarEventSourceKind
import com.udnahc.opentasks.data.notification.NotificationScheduler
import com.udnahc.opentasks.domain.action.countdown.ScheduleCountdownRemindersAction
import com.udnahc.opentasks.domain.action.reminder.RebuildReminderQueueAction
import com.udnahc.opentasks.testutil.FakeCountdownRepository
import com.udnahc.opentasks.domain.action.tag.AddTagAction
import com.udnahc.opentasks.testutil.FakeCategoryRepository
import com.udnahc.opentasks.testutil.FakeTagRepository
import com.udnahc.opentasks.testutil.FakeTaskRepository
import com.udnahc.opentasks.testutil.testCalendarEvent
import com.udnahc.opentasks.testutil.testTask
import kotlinx.coroutines.test.runTest
import com.udnahc.opentasks.data.repository.TaskRepository
import com.udnahc.opentasks.data.auth.AccountBoundaryExecutor
import com.udnahc.opentasks.data.auth.AccountBoundaryGuard
import com.udnahc.opentasks.data.auth.CacheBinding
import com.udnahc.opentasks.data.auth.FakeAccountRepository
import com.udnahc.opentasks.data.auth.AccountSessionFreshness
import com.udnahc.opentasks.data.auth.AccountSessionState
import com.udnahc.opentasks.data.auth.AuthenticatedAccount
import com.udnahc.opentasks.data.auth.MutexAccountMutationGate
import com.udnahc.opentasks.data.auth.WidgetFakeAccountStateStore
import com.udnahc.opentasks.data.model.Task
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertFailsWith
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertNull

class ImportCalendarEventsActionTest {
    @Test
    fun failedSecondRecordMaintainsOnlyTheCommittedPrefixAndRetryImportsTheRemainder() = runTest {
        val stored = FakeTaskRepository()
        val reads = mutableListOf<String>()
        val failure = IllegalStateException("second lookup")
        var fail = true
        val repository = object : TaskRepository by stored {
            override suspend fun getTaskByExternalId(externalId: String): Task? {
                if (externalId == "second" && fail) throw failure
                return stored.getTaskByExternalId(externalId)
            }

            override suspend fun getTaskByIdUtc(id: String): Task? {
                reads.add(id)
                return stored.getTaskByIdUtc(id)
            }
        }
        val import = actionFor(repository)
        val events = listOf("first", "second").map { testCalendarEvent(externalId = it, calendarName = "") }
        assertEquals(failure, assertFailsWith<IllegalStateException> { import(events) })
        assertEquals(listOf(stored.inserted.single().id), reads)
        fail = false
        assertEquals(1, import(events))
        assertEquals(0, import(events))
        assertEquals(stored.inserted.map { it.id }, reads)
        assertEquals(reads, stored.importedTagLinks.map { it.taskId })
    }

    private enum class SecondRowFailure { SAME_OWNER, CANCELLED, PERSISTED_EPOCH_CHANGED, LIVE_OWNER_CHANGED }

    @Test
    fun cancellationAndChangedAccountRejectPartialBatchMaintenance() = runTest {
        val binding = CacheBinding(
            canonicalEndpoint = "test-project", serverInstanceId = "test-project",
            accountId = "owner", capabilityVersion = 1,
            mode = CacheMode.FIREBASE, boundaryEpoch = 1L,
        )
        val initial = AccountSessionState.Authenticated(AuthenticatedAccount("owner"), binding, AccountSessionFreshness.ONLINE)
        val events = listOf("first", "second").map { testCalendarEvent(externalId = it, calendarName = "") }
        for (scenario in SecondRowFailure.entries) {
            val gate = MutexAccountMutationGate()
            val account = FakeAccountRepository(initial, gate)
            val stateStore = WidgetFakeAccountStateStore(binding)
            val executor = AccountBoundaryExecutor(account, AccountBoundaryGuard(stateStore), gate)
            val stored = FakeTaskRepository()
            val reminderReads = mutableListOf<String>()
            val repository = object : TaskRepository by stored {
                override suspend fun getTaskByExternalId(externalId: String): Task? {
                    if (externalId != "second") return stored.getTaskByExternalId(externalId)
                    when (scenario) {
                        SecondRowFailure.SAME_OWNER -> Unit
                        SecondRowFailure.CANCELLED -> throw CancellationException("cancel import")
                        SecondRowFailure.PERSISTED_EPOCH_CHANGED -> stateStore.setBinding(binding.copy(boundaryEpoch = 2L))
                        SecondRowFailure.LIVE_OWNER_CHANGED -> account.publishState(initial.copy(
                            account = AuthenticatedAccount("replacement"),
                            binding = binding.copy(accountId = "replacement", boundaryEpoch = 2L),
                        ))
                    }
                    error("second lookup")
                }

                override suspend fun getTaskByIdUtc(id: String): Task? {
                    reminderReads.add(id)
                    return stored.getTaskByIdUtc(id)
                }
            }
            val scheduler = NotificationScheduler()
            val schedule = ScheduleTaskRemindersAction(scheduler, repository)
            val countdowns = FakeCountdownRepository()
            var maintenanceCalls = 0
            val rebuild = RebuildReminderQueueAction(
                repository, countdowns, schedule, ScheduleCountdownRemindersAction(scheduler, countdowns), scheduler,
                pendingQueueLimit = {
                    maintenanceCalls++
                    null
                },
            )
            val tags = FakeTagRepository()
            val import = ImportCalendarEventsAction(
                repository, FakeCategoryRepository(), tags, AddTagAction(tags), schedule, rebuild, executor,
            )
            if (scenario == SecondRowFailure.CANCELLED) {
                assertEquals("cancel import", assertFailsWith<CancellationException> { import(events) }.message)
            } else {
                assertEquals("second lookup", assertFailsWith<IllegalStateException> { import(events) }.message)
            }

            val committed = stored.inserted.single()
            assertEquals("first", committed.sourceExternalId)
            val expectedReads = if (scenario == SecondRowFailure.SAME_OWNER) listOf(committed.id) else emptyList()
            assertEquals(expectedReads.size, maintenanceCalls, scenario.name)
            assertEquals(expectedReads, reminderReads, scenario.name)
        }
    }

    @Test
    fun committedImportReturnsCountWhenReminderReadFails() = runTest {
        val repository = FakeTaskRepository().apply { getTaskByIdUtcError = IllegalStateException("reminder read failed") }
        val tags = FakeTagRepository()
        val scheduler = NotificationScheduler()
        val scheduleTask = ScheduleTaskRemindersAction(scheduler, repository)
        val countdowns = FakeCountdownRepository()
        val rebuild = RebuildReminderQueueAction(
            repository, countdowns, scheduleTask, ScheduleCountdownRemindersAction(scheduler, countdowns), scheduler,
            pendingQueueLimit = { null },
        )
        val action = ImportCalendarEventsAction(
            repository, FakeCategoryRepository(), tags, AddTagAction(tags), scheduleTask, rebuild,
        )
        val events = listOf("first", "second").map { testCalendarEvent(externalId = it, calendarName = "") }
        val count = action(events)
        assertEquals(2, repository.getTaskByIdUtcCalls)
        assertEquals(2, repository.inserted.size)
        assertEquals(2, count)
    }

    @Test
    fun allDayImportNormalizesTaskEndWithoutChangingNoUidReimportIdentity() = runTest {
        val event = IcsParser.parse(
            """
            BEGIN:VCALENDAR
            BEGIN:VEVENT
            SUMMARY:No UID all-day span
            DTSTART;VALUE=DATE:20260504
            DTEND;VALUE=DATE:20260507
            END:VEVENT
            END:VCALENDAR
            """.trimIndent(),
        ).single()
        assertNull(event.rawUid)
        val historicalInclusiveEnd = computeDeadlineUtcMillis(2026, 5, 6, 0, 0)
        val exclusiveEnd = computeDeadlineUtcMillis(2026, 5, 7, 0, 0)
        val priorIdentity = ImportedIdentityBatch().nextCalendar(event.copy(endTimeUtcMillis = historicalInclusiveEnd)).canonicalId
        assertEquals(historicalInclusiveEnd, event.endTimeUtcMillis)

        val newRepository = FakeTaskRepository()
        val importNew = actionFor(newRepository)
        assertEquals(1, importNew(listOf(event)))
        val imported = newRepository.inserted.single()
        assertEquals(utcToLocal(exclusiveEnd - 1L), imported.endDeadline)
        assertEquals(priorIdentity, imported.sourceExternalId)
        assertEquals(0, importNew(listOf(event)))

        val historicalTask = imported.copy(id = "historical", endDeadline = utcToLocal(historicalInclusiveEnd))
        val existingRepository = FakeTaskRepository(listOf(historicalTask))
        assertEquals(0, actionFor(existingRepository)(listOf(event)))
        assertTrue(existingRepository.inserted.isEmpty())
        assertEquals(historicalTask, existingRepository.tasks.single())
    }

    @Test
    fun importsTimedEventWithEndDeadlineAndMetadata() = runTest {
        val taskRepository = FakeTaskRepository()
        val categoryRepository = FakeCategoryRepository()
        val tagRepository = FakeTagRepository()
        val action = ImportCalendarEventsAction(
            taskRepository = taskRepository,
            categoryRepository = categoryRepository,
            tagRepository = tagRepository,
            addTagAction = AddTagAction(tagRepository),
            scheduleTaskRemindersAction = ScheduleTaskRemindersAction(
                NotificationScheduler(),
                taskRepository,
            ),
        )
        val event = testCalendarEvent(
            externalId = "calendar-event",
            title = "Planning",
            description = "Agenda",
            startTimeUtcMillis = 1_778_000_000_000L,
            endTimeUtcMillis = 1_778_003_600_000L,
            calendarName = "",
            isAllDay = false,
        )

        val count = action(listOf(event))

        assertEquals(1, count)
        val inserted = taskRepository.inserted.single()
        assertEquals("Planning", inserted.title)
        assertEquals(utcToLocal(event.startTimeUtcMillis), inserted.deadline)
        assertEquals(utcToLocal(event.endTimeUtcMillis ?: 0L), inserted.endDeadline)
        assertEquals(event.externalId, inserted.sourceExternalId)
        assertTrue("Agenda" in inserted.content)
        assertEquals(1, categoryRepository.inserted.size)
        assertEquals(1, taskRepository.importedTagLinks.size)
    }

    @Test
    fun skipsCalendarEventWhenExternalIdAlreadyExists() = runTest {
        val existing = testTask(id = "existing", sourceExternalId = "calendar-event")
        val taskRepository = FakeTaskRepository(listOf(existing))
        val categoryRepository = FakeCategoryRepository()
        val tagRepository = FakeTagRepository()
        val action = ImportCalendarEventsAction(
            taskRepository = taskRepository,
            categoryRepository = categoryRepository,
            tagRepository = tagRepository,
            addTagAction = AddTagAction(tagRepository),
            scheduleTaskRemindersAction = ScheduleTaskRemindersAction(
                NotificationScheduler(),
                taskRepository,
            ),
        )

        val count = action(listOf(testCalendarEvent(externalId = "calendar-event", calendarName = "")))

        assertEquals(0, count)
        assertTrue(taskRepository.inserted.isEmpty())
        assertTrue(taskRepository.importedTagLinks.isEmpty())
    }

    @Test
    fun historicalAlarmIdentitiesSurviveFreshPartialAndRepeatedImports() = runTest {
        val events = IcsParser.parse(
            event("Alpha", true) + event("Beta", true) + event("Shared", false) + event("Alpha", true)
        )
        val ids = listOf(
            "calendar_v2_6c9474ef6c5620e7f3706f0727fcb307",
            "calendar_v2_f7753c0c0d318ee283bdd1b7f584a99f",
            "calendar_v2_1ac14865b377833f4d07e881bd0e41d3",
            "calendar_v2_4311c95ea1f1e2c6ec0c039445e53e89",
        )
        val fresh = FakeTaskRepository()
        val import = actionFor(fresh)
        assertEquals(4, import(events))
        assertEquals(ids, fresh.inserted.map { it.sourceExternalId })
        assertEquals(listOf("Alpha", "Beta", "Shared", "Alpha"), fresh.inserted.map { it.title })
        assertTrue("Description Alpha" in fresh.inserted.first().content)
        assertEquals("parent@example.invalid", fresh.inserted.first().attendees)
        assertEquals(0, import(events))

        val edited = testTask(id = "existing", title = "User edit", sourceExternalId = ids.first())
        val partial = FakeTaskRepository(listOf(edited))
        val resume = actionFor(partial)
        assertEquals(3, resume(events))
        assertEquals(ids.drop(1), partial.inserted.map { it.sourceExternalId })
        assertEquals(0, resume(events))
        assertEquals(edited, partial.tasks.single { it.id == edited.id })
    }

    @Test
    fun skippedSeriesOccurrenceConsumesLegacyAliasOnlyWhenItsCanonicalRowIsAbsent() = runTest {
        val events = IcsParser.parse(
            """
            BEGIN:VEVENT
            UID:series
            DTSTART:20261101T064500Z
            BEGIN:VALARM
            SUMMARY:Old alarm title
            END:VALARM
            END:VEVENT
            BEGIN:VEVENT
            UID:series
            DTSTART:20261101T074500Z
            SUMMARY:Second occurrence
            END:VEVENT
            """.trimIndent()
        )
        assertEquals("Second occurrence", events.single().title)
        val legacy = testTask(id = "legacy", title = "User edit", sourceExternalId = "ics_series")
        val firstCanonical = testTask(id = "first", sourceExternalId = "calendar_v2_33b7e76e5b0ced4b4e167fa25e67824f")
        val secondId = "calendar_v2_789a7bbbf21c036ca7d4fc5a959a0b30"

        val prefix = FakeTaskRepository(listOf(legacy))
        val resume = actionFor(prefix)
        assertEquals(1, resume(events))
        val second = prefix.inserted.single()
        assertEquals("Second occurrence", second.title)
        assertEquals(secondId, second.sourceExternalId)
        assertEquals(0, resume(events))
        assertEquals(legacy, prefix.tasks.single { it.id == legacy.id })

        // A canonical match for the skipped first occurrence leaves the alias for the second.
        val both = FakeTaskRepository(listOf(firstCanonical, legacy))
        assertEquals(0, actionFor(both)(events))
        assertEquals(listOf(firstCanonical, legacy), both.tasks)
        assertTrue(both.inserted.isEmpty())
    }

    @Test
    fun skippedAndNewlyAcceptedEventsKeepHistoricalOrdinalPositions() {
        val ordinary = event("Shared", false)
        val skipped = event("Alpha", true).replace("SUMMARY:Alpha", "SUMMARY:")
        val newlyAccepted = ordinary.replace("END:VEVENT", "BEGIN:VALARM\nSUMMARY:\nEND:VALARM\nEND:VEVENT")
        val parsed = IcsParser.parse(skipped + newlyAccepted + ordinary)
        assertEquals(2, parsed.size)
        val batch = ImportedIdentityBatch()
        val ids = parsed.map { batch.nextCalendar(it).canonicalId }
        assertEquals("calendar_v2_f7753c0c0d318ee283bdd1b7f584a99f", ids.last())
        assertEquals(2, ids.distinct().size)
    }

    @Test
    fun alarmUidUsesHistoricalIcsAliasWhileProviderIdentityUsesProviderFields() = runTest {
        val input = event("Alpha", true)
            .replace("SUMMARY:Alpha", "UID:parent-id\nSUMMARY:Alpha")
            .replace("SUMMARY:Shared", "UID:alarm-id\nSUMMARY:Shared")
        val corrected = IcsParser.parse(input).single()
        val ordinary = IcsParser.parse(event("Alpha", false).replace("SUMMARY:Alpha", "UID:alarm-id\nSUMMARY:Alpha")).single()
        val historical = ImportedIdentityBatch().nextCalendar(ordinary)
        assertEquals("ics_alarm-id", historical.legacyAlias)
        assertEquals(historical, ImportedIdentityBatch().nextCalendar(corrected))
        val edited = testTask(id = "existing", title = "User edit", sourceExternalId = historical.legacyAlias)
        val repository = FakeTaskRepository(listOf(edited))
        assertEquals(0, actionFor(repository)(listOf(corrected)))
        assertEquals(edited, repository.tasks.single())

        val provider = corrected.copy(sourceKind = CalendarEventSourceKind.IOS)
        assertEquals(
            ImportedIdentityBatch().nextCalendar(provider.copy(icsIdentity = null)),
            ImportedIdentityBatch().nextCalendar(provider),
        )
    }

    private fun event(parent: String, alarm: Boolean): String = buildString {
        appendLine("BEGIN:VEVENT")
        appendLine("DTSTART:20261101T064500Z")
        appendLine("DTEND:20261101T071500Z")
        appendLine("SUMMARY:$parent")
        appendLine("DESCRIPTION:" + if (alarm) "Description $parent" else "Shared body")
        appendLine("ATTENDEE:mailto:parent@example.invalid")
        if (alarm) {
            appendLine("BEGIN:VALARM")
            appendLine("ACTION:EMAIL")
            appendLine("TRIGGER:-PT5M")
            appendLine("SUMMARY:Shared")
            appendLine("DESCRIPTION:Shared body")
            appendLine("ATTENDEE:mailto:alarm@example.invalid")
            appendLine("END:VALARM")
        } else {
            appendLine("ATTENDEE:mailto:alarm@example.invalid")
        }
        appendLine("END:VEVENT")
    }

    private fun actionFor(repository: TaskRepository, executor: AccountBoundaryExecutor? = null): ImportCalendarEventsAction {
        val tags = FakeTagRepository()
        return ImportCalendarEventsAction(
            taskRepository = repository,
            categoryRepository = FakeCategoryRepository(),
            tagRepository = tags,
            addTagAction = AddTagAction(tags),
            scheduleTaskRemindersAction = ScheduleTaskRemindersAction(NotificationScheduler(), repository),
            accountBoundaryExecutor = executor,
        )
    }
}
