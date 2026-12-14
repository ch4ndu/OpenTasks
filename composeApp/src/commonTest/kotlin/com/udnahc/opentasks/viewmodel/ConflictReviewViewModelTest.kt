package com.udnahc.opentasks.viewmodel

import com.udnahc.opentasks.data.auth.AccountBoundaryExecutor
import com.udnahc.opentasks.data.auth.AccountBoundaryGuard
import com.udnahc.opentasks.data.auth.AccountSessionFreshness
import com.udnahc.opentasks.data.auth.AccountSessionState
import com.udnahc.opentasks.data.auth.AuthenticatedAccount
import com.udnahc.opentasks.data.auth.BackendConfig
import com.udnahc.opentasks.data.auth.FakeAccountRepository
import com.udnahc.opentasks.data.auth.FirebaseException
import com.udnahc.opentasks.data.auth.FirebaseFailure
import com.udnahc.opentasks.data.auth.MutexAccountMutationGate
import com.udnahc.opentasks.data.auth.WidgetFakeAccountStateStore
import com.udnahc.opentasks.data.auth.syncOwner
import com.udnahc.opentasks.data.extensions.computeLocalMillis
import com.udnahc.opentasks.data.model.AppConstants
import com.udnahc.opentasks.data.model.Note
import com.udnahc.opentasks.data.model.RecurrenceType
import com.udnahc.opentasks.data.model.SubtaskItem
import com.udnahc.opentasks.data.model.SyncOwner
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.TaskFormData
import com.udnahc.opentasks.data.model.TaskReview
import com.udnahc.opentasks.data.model.TaskStatus
import com.udnahc.opentasks.data.model.toSubtasksJson
import com.udnahc.opentasks.data.repository.ConflictRepository
import com.udnahc.opentasks.data.repository.withUtcTimestamps
import com.udnahc.opentasks.domain.action.account.RecoverTaskAction
import com.udnahc.opentasks.domain.action.account.ResolveSyncConflictAction
import com.udnahc.opentasks.domain.action.countdown.ScheduleCountdownRemindersAction
import com.udnahc.opentasks.domain.action.reminder.RebuildReminderQueueAction
import com.udnahc.opentasks.domain.action.task.*
import com.udnahc.opentasks.domain.time.DateTimeTextFormatter
import com.udnahc.opentasks.domain.time.EnglishDateTimeFormatter
import com.udnahc.opentasks.domain.time.LocalDaySignal
import com.udnahc.opentasks.domain.usecase.account.ObserveSyncConflictsUseCase
import com.udnahc.opentasks.domain.usecase.category.ObserveAllCategoriesUseCase
import com.udnahc.opentasks.domain.usecase.note.ObserveNoteByIdUseCase
import com.udnahc.opentasks.testutil.FakeCategoryRepository
import com.udnahc.opentasks.testutil.FakeCountdownRepository
import com.udnahc.opentasks.testutil.FakeNoteRepository
import com.udnahc.opentasks.testutil.FakeTaskRepository
import com.udnahc.opentasks.testutil.testAttachment
import com.udnahc.opentasks.testutil.testCategory
import com.udnahc.opentasks.testutil.testTask
import com.udnahc.opentasks.ui.screens.toTaskFormData
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import opentasks.composeapp.generated.resources.Res
import opentasks.composeapp.generated.resources.conflict_complete_occurrence
import opentasks.composeapp.generated.resources.daily
import opentasks.composeapp.generated.resources.status_done
import opentasks.composeapp.generated.resources.status_todo
import kotlin.test.*

internal val reviewOwner = SyncOwner("project", "owner", 7)

internal class ReviewStore(vararg conflicts: TaskConflict, private val owner: SyncOwner = reviewOwner) : ConflictRepository {
    val rows = MutableStateFlow(conflicts.map { TaskReview(owner, it) })
    val decisions = mutableListOf<ConflictDecision>()
    val discarded = mutableListOf<TaskConflict>()
    var saveGate: CompletableDeferred<Unit>? = null
    var saveAttempts = 0
    var rejectSave = false
    var rejectOversizedMine = false
    var savedForm: TaskFormData? = null

    val tasks = FakeTaskRepository()
    private val countdowns = FakeCountdownRepository()
    private val scheduler = FakeReminderScheduler()
    private val schedule = ScheduleTaskRemindersAction(scheduler, tasks)
    private val rebuild = RebuildReminderQueueAction(
        tasks, countdowns, schedule, ScheduleCountdownRemindersAction(scheduler, countdowns), scheduler,
        pendingQueueLimit = { null },
    )

    fun model(
        formatter: DateTimeTextFormatter = EnglishDateTimeFormatter, daySignal: LocalDaySignal = LocalDaySignal(),
        executor: AccountBoundaryExecutor? = null,
    ) = ConflictReviewViewModel(
        owner, formatter,
        ObserveSyncConflictsUseCase(
            this,
            ObserveAllCategoriesUseCase(FakeCategoryRepository(listOf(testCategory("work", "Office")))),
            ObserveNoteByIdUseCase(FakeNoteRepository(listOf(Note("note", "Brief")))),
        ),
        ResolveSyncConflictAction(this), RecoverTaskAction(this, schedule, rebuild, executor),
        daySignal, Dispatchers.Unconfined, projectionDispatcher = Dispatchers.Unconfined,
    )

    override fun observe() = rows

    override suspend fun decide(expected: TaskReview, decision: ConflictDecision): Boolean {
        if (expected !in rows.value) return false
        if (rejectOversizedMine && decision.choice == ConflictChoice.MINE) {
            throw FirebaseException(FirebaseFailure.TOO_LARGE)
        }
        decisions += decision
        rows.value = rows.value.map {
            if (it == expected) it.copy(choices = it.choices + (decision.field to decision.choice)) else it
        }
        return true
    }

    override suspend fun discard(expected: TaskReview): Boolean {
        if (expected !in rows.value) return false
        discarded += expected.conflict
        rows.value -= expected
        return true
    }

    override suspend fun prepareCopy(expected: TaskReview): RecoveredTask? =
        expected.takeIf { it in rows.value }?.conflict?.prepareCopy(
            owner.ownerId, setOf("work", AppConstants.DEFAULT_INBOX_ID), setOf("active"), setOf("note"),
        )

    override suspend fun saveCopy(expected: TaskReview, copy: RecoveredTask, form: TaskFormData): Task? {
        saveAttempts++
        saveGate?.await()
        if (rejectSave || expected !in rows.value || !expected.conflict.canConsume(copy, copy.task.id, true)) return null
        savedForm = form
        rows.value -= expected
        return copy.task.copy(title = form.title).also { tasks.replaceTasks(listOf(it)) }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class ConflictReviewViewModelTest {
    private val original = testTask(title = "Plan", deadline = computeLocalMillis(2026, 12, 11))
    private val conflict = TaskConflict(
        ownerId = reviewOwner.ownerId, generation = 1, revision = 4, original = original,
        mine = original.copy(title = "My plan", deadline = computeLocalMillis(2026, 12, 15)),
        synced = original.copy(title = "Team plan", deadline = computeLocalMillis(2026, 12, 14)),
        fields = setOf(ConflictField.SCHEDULE, ConflictField.TITLE), deleted = false,
    )

    @BeforeTest
    fun setMain() = Dispatchers.setMain(Dispatchers.Unconfined)

    @AfterTest
    fun resetMain() = Dispatchers.resetMain()

    @Test
    fun laterDefersOneFieldAndRestartRetainsQueuedDecisionsUntilObservedRemoval() = runTest {
        val store = ReviewStore(conflict)
        val model = store.model()
        val job = backgroundScope.launch { model.observe() }
        runCurrent()
        model.onIntent(ConflictReviewIntent.Open)
        runCurrent()
        val state = model.state
        val selected = assertNotNull(state.value.selected)
        val title = state.value.visibleFields.first()
        assertEquals(ConflictField.TITLE, title.field)
        model.onIntent(ConflictReviewIntent.Later(selected, title))
        val date = state.value.visibleFields.single()
        assertEquals("Dec 11 2026 · 9:00 AM", date.original.first().text)
        assertEquals("Dec 14 2026 · 9:00 AM", date.synced.first().text)
        assertEquals("Dec 15 2026 · 9:00 AM", date.mine.first().text)
        model.onIntent(ConflictReviewIntent.Choose(selected, date, ConflictChoice.MINE))
        runCurrent()
        assertTrue(state.value.open)
        assertEquals(1, state.value.items.size)
        job.cancel()
        val restarted = store.model()
        backgroundScope.launch { restarted.observe() }
        runCurrent()
        restarted.onIntent(ConflictReviewIntent.Open)
        runCurrent()
        val restored = restarted.state.value
        val item = assertNotNull(restored.selected)
        assertEquals(ConflictChoice.MINE, item.review.choices[ConflictField.SCHEDULE])
        restarted.onIntent(ConflictReviewIntent.Choose(item, restored.visibleFields.last(), ConflictChoice.SYNCED))
        restarted.onIntent(ConflictReviewIntent.Choose(item, restored.visibleFields.first(), ConflictChoice.SYNCED))
        runCurrent()
        assertEquals(listOf(ConflictChoice.MINE, ConflictChoice.SYNCED), store.decisions.map { it.choice })
        store.rows.value = emptyList()
        runCurrent()
        assertTrue(restarted.state.value.items.isEmpty())
        assertFalse(restarted.state.value.open)
    }

    @Test
    fun settingsAndEditorShowTheFinalScheduleForAMovedOccurrence() = runTest {
        val series = original.copy(recurrenceType = RecurrenceType.DAILY, recurrenceInterval = 1)
        val base = TaskVersion(reviewOwner.ownerId, 1, series, "open")
        val monday = computeLocalMillis(2026, 12, 14)
        val anchor = series.copy(deadline = monday)
        val head = base.copy(revision = 2, task = series.copy(deadline = computeLocalMillis(2026, 12, 15)))
        fun proposal(endSeries: Boolean): TaskConflict {
            val next = if (endSeries) anchor.copy(
                status = TaskStatus.DONE, completedAt = monday, recurrenceType = RecurrenceType.NONE, recurrenceInterval = 0,
            ) else anchor.copy(deadline = computeLocalMillis(2026, 12, 15))
            val intent = if (endSeries) TaskWriteIntent.CompleteSeries(monday) else TaskWriteIntent.CompleteOccurrence(monday)
            val event = assertNotNull(completionForWrite(anchor, next, intent, monday))
            val credit = TaskEdit(
                base.copy(task = anchor), 2, next, completion = event, nextLifecycle = event.id,
                storedBase = anchor.withUtcTimestamps(), storedMine = next.withUtcTimestamps(),
            )
            val move = TaskEdit(
                base, 2, anchor, storedBase = series.withUtcTimestamps(), storedMine = anchor.withUtcTimestamps(),
                following = listOf(credit),
            )
            return assertNotNull(move.merge(head).conflict)
        }
        val end = proposal(true)
        val store = ReviewStore(end)
        val signal = LocalDaySignal()
        val formatter = object : DateTimeTextFormatter by EnglishDateTimeFormatter {
            override var formattingContextKey = "12h"
            override fun formatTime(localMillis: Long) =
                if (formattingContextKey == "24h") "09:00" else EnglishDateTimeFormatter.formatTime(localMillis)
        }
        val model = store.model(formatter, signal)
        backgroundScope.launch { model.observe() }
        runCurrent()
        model.onIntent(ConflictReviewIntent.Open)
        runCurrent()
        val done = model.state.value.visibleFields.single().mine
        assertEquals("Dec 14 2026 · 9:00 AM", done.first().text)
        assertTrue(done.any { it.resource == Res.string.status_done })
        assertFalse(done.any { it.resource == Res.string.daily })
        model.onIntent(ConflictReviewIntent.Close)
        model.onIntent(ConflictReviewIntent.OpenTask(original.id))
        runCurrent()
        assertEquals(done, model.state.value.visibleFields.single().mine)
        val advance = proposal(false)
        store.rows.value = listOf(TaskReview(reviewOwner, advance))
        runCurrent()
        val field = model.state.value.visibleFields.single()
        assertEquals("Dec 15 2026 · 9:00 AM", field.mine.first().text)
        assertTrue(field.mine.any { it.resource == Res.string.status_todo })
        assertTrue(field.mine.any { it.resource == Res.string.daily })
        val effect = ReviewValue("Dec 14 2026 · 9:00 AM", Res.string.conflict_complete_occurrence)
        assertEquals(field.synced + effect, field.mine)
        assertFalse(field.original.any { it.resource == effect.resource })
        model.onIntent(ConflictReviewIntent.Later(assertNotNull(model.state.value.selected), field))
        model.onIntent(ConflictReviewIntent.Open)
        runCurrent()
        assertEquals(field, model.state.value.visibleFields.single())
        formatter.formattingContextKey = "24h"
        signal.refresh()
        runCurrent()
        val updated = model.state.value.visibleFields.single()
        assertEquals("Dec 15 2026 · 09:00", updated.synced.first().text)
        assertEquals(updated.synced + effect.copy(text = "Dec 14 2026 · 09:00"), updated.mine)
        model.onIntent(ConflictReviewIntent.Choose(assertNotNull(model.state.value.selected), updated, ConflictChoice.MINE))
        runCurrent()
        assertEquals(advance, store.decisions.single().conflict)
    }

    @Test
    fun editorRequestWaitsForItsOwnComparisonAndReturnsToEditorWhenResolved() = runTest {
        val other = conflict.copy(
            original = original.copy(id = "other"),
            mine = conflict.mine.copy(id = "other"),
            synced = conflict.synced.copy(id = "other"),
        )
        val store = ReviewStore(other)
        val oldEpoch = TaskReview(reviewOwner.copy(epoch = 6), conflict)
        store.rows.value += oldEpoch
        val model = store.model()
        model.onIntent(ConflictReviewIntent.OpenTask(original.id))
        runCurrent()
        backgroundScope.launch { model.observe() }
        runCurrent()
        assertTrue(model.state.value.open)
        assertNull(model.state.value.selected)
        val matching = TaskReview(reviewOwner, conflict)
        store.rows.value += matching
        runCurrent()
        assertEquals(matching, model.state.value.selected?.review)
        assertTrue(model.state.value.visibleFields.isNotEmpty())
        model.onIntent(ConflictReviewIntent.Close)
        model.onIntent(ConflictReviewIntent.OpenTask(original.id))
        runCurrent()
        assertEquals(matching, model.state.value.selected?.review)
        store.rows.value -= matching
        runCurrent()
        assertFalse(model.state.value.modalBusy)
        assertNull(model.state.value.editorTaskId)
        assertEquals(other, model.state.value.items.single().conflict)
    }

    @Test
    fun ignoresOtherEpochsAndRejectsOldClicksAfterRefresh() = runTest {
        val lists = conflict.copy(
            mine = conflict.mine.copy(categoryId = "work"),
            fields = conflict.fields + ConflictField.CATEGORY,
        )
        val store = ReviewStore(lists)
        store.rows.value += TaskReview(reviewOwner.copy(epoch = 8), lists)
        val model = store.model()
        backgroundScope.launch { model.observe() }
        runCurrent()
        model.onIntent(ConflictReviewIntent.Open)
        runCurrent()
        val stale = model.state.value
        assertEquals("Office", stale.visibleFields.single { it.field == ConflictField.CATEGORY }.mine.single().text)
        val next = conflict.copy(revision = 5, synced = conflict.synced.copy(title = "Revised plan"))
        store.rows.value = listOf(TaskReview(reviewOwner, next))
        runCurrent()
        model.onIntent(ConflictReviewIntent.Choose(assertNotNull(stale.selected), stale.visibleFields.first(), ConflictChoice.MINE))
        assertTrue(store.decisions.isEmpty())
        assertEquals("Revised plan", model.state.value.selected?.title)
        store.rows.value = listOf(TaskReview(reviewOwner.copy(epoch = 8), next))
        runCurrent()
        assertTrue(model.state.value.items.isEmpty())
    }

    @Test
    fun pocketBaseRecoveryRequiresTheSameServerEvenForTheSameUserAndEpoch() = runTest {
        val binding = BackendConfig.PocketBase("https://sync.example:8443", "instance-a").binding("owner", 7)
        val owner = binding.syncOwner()
        val draft = conflict.copy(ownerId = owner.ownerId, synced = original.copy(isDeleted = true), deleted = true)
        val store = ReviewStore(draft, owner = owner)
        store.rows.value += TaskReview(reviewOwner, conflict)
        val gate = MutexAccountMutationGate()
        val session = AccountSessionState.Authenticated(
            AuthenticatedAccount(binding.accountId), binding, AccountSessionFreshness.ONLINE,
        )
        val account = FakeAccountRepository(session, gate)
        val state = WidgetFakeAccountStateStore(binding)
        val model = store.model(executor = AccountBoundaryExecutor(account, AccountBoundaryGuard(state), gate))
        backgroundScope.launch { model.observe() }
        runCurrent()
        model.onIntent(ConflictReviewIntent.Open)
        runCurrent()
        val selected = assertNotNull(model.state.value.selected)
        assertEquals(owner, selected.review.owner)
        model.onIntent(ConflictReviewIntent.SaveAsNew(selected))
        runCurrent()
        val request = assertNotNull(model.state.value.recovery)
        val form = request.copy.task.toTaskFormData()
        val other = binding.copy(serverInstanceId = "instance-b")
        account.publishState(session.copy(binding = other))
        state.setBinding(other)
        model.onIntent(ConflictReviewIntent.SaveRecovery(request, form))
        runCurrent()
        assertEquals(0, store.saveAttempts)
        assertSame(request, model.state.value.recovery)
        account.publishState(session)
        state.setBinding(binding)
        model.onIntent(ConflictReviewIntent.SaveRecovery(request, form))
        runCurrent()
        assertEquals(1, store.saveAttempts)
        assertEquals(request.copy.task.id, model.state.value.savedTaskId)
        assertEquals(listOf(TaskReview(reviewOwner, conflict)), store.rows.value)
    }

    @Test
    fun recoveryUsesValidLinksAndRetainsDraftThroughCancelFailureAndDuplicateSave() = runTest {
        val base = TaskVersion(conflict.ownerId, 1, original, "open")
        val phone = TaskEdit(
            base, generation = 1,
            mine = conflict.mine.copy(content = "<p>Agenda &amp; notes</p>", categoryId = "gone", sourceNoteId = "note",
                subtasks = listOf(SubtaskItem(id = "one", text = "Print")).toSubtasksJson()),
            tagIds = setOf("active", "gone"), attachments = listOf(testAttachment(ownerId = original.id)),
        )
        val merged = phone.merge(base.copy(revision = 2, task = original.copy(isDeleted = true)))
        assertTrue(merged.task.isDeleted)
        val store = ReviewStore(assertNotNull(merged.conflict))
        val model = store.model()
        backgroundScope.launch { model.observe() }
        runCurrent()
        model.onIntent(ConflictReviewIntent.Open)
        runCurrent()
        val state = model.state
        val fields = state.value.visibleFields.associateBy { it.field }
        assertEquals("Agenda & notes", fields.getValue(ConflictField.CONTENT).mine.single().text)
        assertEquals("Print", fields.getValue(ConflictField.SUBTASKS).mine.single().text)
        assertEquals("Brief", fields.getValue(ConflictField.SOURCE).mine.single().text)
        model.onIntent(ConflictReviewIntent.SaveAsNew(assertNotNull(state.value.selected)))
        runCurrent()
        val first = assertNotNull(state.value.recovery)
        model.onIntent(ConflictReviewIntent.CancelRecovery(first))
        assertEquals(1, store.rows.value.size)
        model.onIntent(ConflictReviewIntent.Open)
        runCurrent()
        model.onIntent(ConflictReviewIntent.SaveAsNew(assertNotNull(state.value.selected)))
        runCurrent()
        val request = assertNotNull(state.value.recovery)
        assertEquals(AppConstants.DEFAULT_INBOX_ID, request.copy.task.categoryId)
        assertEquals(setOf("active"), request.copy.tagIds)
        assertNotEquals(original.id, request.copy.task.id)
        assertEquals(request.copy.task.id, request.copy.attachments.single().ownerId)
        val form = request.copy.task.toTaskFormData().copy(title = "Revised", openingTask = null)
        model.onIntent(ConflictReviewIntent.SaveRecovery(first, form))
        assertEquals(0, store.saveAttempts)
        store.rejectSave = true
        model.onIntent(ConflictReviewIntent.SaveRecovery(request, form))
        runCurrent()
        assertTrue(state.value.actionFailed)
        assertSame(request, state.value.recovery)
        assertEquals(1, store.rows.value.size)
        store.rejectSave = false
        store.tasks.getTaskByIdUtcError = IllegalStateException("Reminder read failed")
        val gate = CompletableDeferred<Unit>()
        store.saveGate = gate
        model.onIntent(ConflictReviewIntent.SaveRecovery(request, form))
        model.onIntent(ConflictReviewIntent.CancelRecovery(request))
        model.onIntent(ConflictReviewIntent.SaveRecovery(request, form))
        runCurrent()
        assertEquals(2, store.saveAttempts)
        assertTrue(state.value.busy)
        assertSame(request, state.value.recovery)
        gate.complete(Unit)
        runCurrent()
        assertEquals("Revised", store.savedForm?.title)
        assertNull(state.value.recovery)
        assertTrue(state.value.items.isEmpty())
        assertTrue(state.value.reminderWarning)
        assertTrue(model.onIntent(ConflictReviewIntent.ConsumeSavedTask(request.copy.task.id)))
        assertFalse(model.onIntent(ConflictReviewIntent.ConsumeSavedTask(request.copy.task.id)))
    }
}
