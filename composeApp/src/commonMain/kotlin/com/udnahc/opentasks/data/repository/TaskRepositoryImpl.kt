package com.udnahc.opentasks.data.repository

import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import com.udnahc.opentasks.data.database.AppDatabase
import com.udnahc.opentasks.data.dao.TaskDao
import com.udnahc.opentasks.data.dao.TaskMutationStorageResult
import com.udnahc.opentasks.data.extensions.computeNextDeadlineLocal
import com.udnahc.opentasks.data.extensions.localNow
import com.udnahc.opentasks.data.extensions.localToUtc
import com.udnahc.opentasks.data.extensions.taskEndpointUtc
import com.udnahc.opentasks.data.extensions.utcNow
import com.udnahc.opentasks.data.extensions.utcToLocal
import com.udnahc.opentasks.data.extensions.uuid4
import com.udnahc.opentasks.data.model.CalendarTaskRecord
import com.udnahc.opentasks.data.model.CalendarTaskSpan
import com.udnahc.opentasks.data.model.LinkedTaskRow
import com.udnahc.opentasks.data.model.NoteTaskLink
import com.udnahc.opentasks.data.model.ShortlistTaskRow
import com.udnahc.opentasks.data.model.TaskListFilter
import com.udnahc.opentasks.data.model.TaskListRow
import com.udnahc.opentasks.data.model.TaskOverviewRow
import com.udnahc.opentasks.data.model.TaskPriority
import com.udnahc.opentasks.data.model.RecurrenceType
import com.udnahc.opentasks.data.model.TaskEditorSnapshot
import com.udnahc.opentasks.data.model.TaskFormData
import com.udnahc.opentasks.data.model.StoredTaskRange
import com.udnahc.opentasks.data.model.TaskTag
import com.udnahc.opentasks.data.model.TaskStatus
import com.udnahc.opentasks.data.model.TaskCompletion
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.ATTACHMENT_OWNER_TASK
import com.udnahc.opentasks.data.auth.AccountMutationGate
import com.udnahc.opentasks.data.settings.AccountStateStore
import com.udnahc.opentasks.data.settings.RoomAccountStateStore
import com.udnahc.opentasks.data.sync.TaskEditorHold
import com.udnahc.opentasks.data.sync.TaskSyncJournal
import com.udnahc.opentasks.data.sync.changed
import com.udnahc.opentasks.data.sync.recordOwner
import com.udnahc.opentasks.data.sync.recordTransaction
import com.udnahc.opentasks.data.sync.records.taskTagLocalId
import com.udnahc.opentasks.data.sync.SyncTrigger
import com.udnahc.opentasks.domain.action.task.ConflictField
import com.udnahc.opentasks.domain.action.task.TaskWriteNormalizer
import com.udnahc.opentasks.domain.action.task.isTaskOccurrence
import com.udnahc.opentasks.domain.action.task.sameField
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.plus
import org.lighthousegames.logging.logging

private val log = logging("TaskRepository")

class TaskRepositoryImpl(
    private val taskDao: TaskDao,
    private val syncTrigger: SyncTrigger,
    private val database: AppDatabase,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** Test-only failure point proving the cross-DAO writer transaction rolls back as one unit. */
    internal val beforeTaskGraphParentTombstone: (() -> Unit)? = null,
    private val mutationGate: AccountMutationGate,
    private val stateStore: AccountStateStore = RoomAccountStateStore(database),
) : TaskRepository {
    private val journal = TaskSyncJournal(database)

    override fun getAllTasks(): Flow<List<Task>> =
        taskDao.getAllTasks()
            .map { tasks -> tasks.map { it.withLocalTimestamps() } }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    override fun observeTaskOverviewRows(): Flow<List<TaskOverviewRow>> =
        taskDao.observeTaskOverviewRows().localRows { copy(deadline = deadline?.let(::utcToLocal)) }

    override fun observeTaskListRows(includeContent: Boolean, includeSyncState: Boolean): Flow<List<TaskListRow>> =
        taskDao.observeTaskListRows(includeContent, includeSyncState).localListRows()

    override fun observeShortlistRows(): Flow<List<ShortlistTaskRow>> =
        taskDao.observeShortlistRows().localRows {
            copy(
                deadline = deadline?.let(::utcToLocal),
                createdAt = utcToLocal(createdAt),
                updatedAt = utcToLocal(updatedAt),
            )
        }

    override fun observeFilterCandidates(
        filter: TaskListFilter,
        today: LocalDate,
        includeContent: Boolean,
    ): Flow<List<TaskListRow>> {
        // Room can re-emit after a zone change. Allow one day for the UTC offset and one for padding.
        val paddingDays = 2
        fun midnightUtc(offset: Int) = today.plus(offset, DateTimeUnit.DAY)
            .atStartOfDayIn(TimeZone.UTC).toEpochMilliseconds()

        return when (filter) {
            is TaskListFilter.Category -> taskDao.observeCategoryRows(filter.id, includeContent)
            TaskListFilter.Starred -> taskDao.observeStarredRows(includeContent)
            TaskListFilter.Shortlist -> taskDao.observeShortlistedListRows(includeContent)
            TaskListFilter.NoDate -> taskDao.observeUndatedRows(includeContent)
            TaskListFilter.HighPriority -> taskDao.observeHighPriorityRows(includeContent)
            TaskListFilter.Today -> taskDao.observeTodayRows(
                midnightUtc(-paddingDays), midnightUtc(1 + paddingDays), includeContent,
            )
            TaskListFilter.Overdue -> taskDao.observeOverdueRows(midnightUtc(paddingDays), includeContent)
            TaskListFilter.DueThisWeek -> taskDao.observeWeekRows(
                midnightUtc(-paddingDays), midnightUtc(7 + paddingDays), includeContent,
            )
        }.localListRows()
    }

    override fun observeQuadrantRows(priority: TaskPriority, includeContent: Boolean): Flow<List<TaskListRow>> =
        taskDao.observeQuadrantRows(priority, includeContent).localListRows()

    private fun Flow<List<TaskListRow>>.localListRows() =
        localRows {
            copy(
                deadline = deadline?.let(::utcToLocal),
                completedAt = completedAt?.let(::utcToLocal),
                createdAt = utcToLocal(createdAt),
                updatedAt = utcToLocal(updatedAt),
            )
        }

    override fun observeCalendarTasks(): Flow<List<CalendarTaskRecord>> =
        taskDao.observeCalendarTasks().localRows {
            copy(
                deadline = utcToLocal(deadline),
                endDeadline = endDeadline?.let(::utcToLocal),
                updatedAt = utcToLocal(updatedAt),
            )
        }

    override fun observeCalendarSpans(): Flow<List<CalendarTaskSpan>> =
        taskDao.observeCalendarSpans().localRows {
            copy(deadline = utcToLocal(deadline), endDeadline = endDeadline?.let(::utcToLocal))
        }

    override fun observeActiveTaskIds(): Flow<Set<String>> =
        taskDao.observeActiveTaskIds().map { it.toSet() }.distinctUntilChanged().flowOn(Dispatchers.Default)

    override fun observeNoteTaskLinks(): Flow<List<NoteTaskLink>> =
        taskDao.observeNoteTaskLinks().distinctUntilChanged().flowOn(Dispatchers.Default)

    override fun observeLinkedTasks(noteId: String): Flow<List<LinkedTaskRow>> =
        taskDao.observeLinkedTasks(noteId).localRows {
            copy(deadline = deadline?.let(::utcToLocal), updatedAt = utcToLocal(updatedAt))
        }

    private fun <T> Flow<List<T>>.localRows(convert: T.() -> T): Flow<List<T>> =
        map { rows -> rows.map(convert) }.distinctUntilChanged().flowOn(Dispatchers.Default)

    override suspend fun getTaskById(id: String): Task? =
        withContext(ioDispatcher) { taskDao.getTaskById(id)?.withLocalTimestamps() }

    override fun observeTaskById(id: String): Flow<Task?> =
        taskDao.observeTaskById(id)
            .map { it?.withLocalTimestamps() }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    override fun observeTaskForEditor(id: String): Flow<TaskEditorSnapshot?> = flow {
        var hold: TaskEditorHold? = null
        var opened = false
        try {
            taskDao.observeTaskById(id).collect { stored ->
                val snapshot = if (stored == null || opened) stored?.editorSnapshot() else {
                    // Re-read the graph before emitting the opening projection so deletion cannot slip between reads.
                    database.recordTransaction {
                        val current = taskDao.getTaskById(id)?.editorSnapshot() ?: return@recordTransaction null
                        stateStore.recordOwner()?.let { owner ->
                            hold = journal.editorHold(owner, current)
                            hold?.acquire()
                        }
                        opened = true
                        current
                    }
                }
                emit(snapshot)
            }
        } finally {
            hold?.release()
        }
    }.distinctUntilChanged().flowOn(ioDispatcher)

    private fun Task.editorSnapshot() = TaskEditorSnapshot(
        task = withLocalTimestamps(),
        storedRange = deadline?.let { StoredTaskRange(it, endDeadline) },
        completedAtUtc = completedAt,
    )

    override suspend fun getTaskByExternalId(externalId: String): Task? =
        withContext(ioDispatcher) { taskDao.getTaskByExternalId(externalId)?.withLocalTimestamps() }

    override suspend fun insert(task: Task): CommittedMutation<Long> = insertTask(task, null, null)

    override suspend fun insertImported(task: Task, times: ImportedTaskTimes, tagId: String?): CommittedMutation<Long> =
        insertTask(task, times, tagId)

    private suspend fun insertTask(task: Task, times: ImportedTaskTimes?, tagId: String?): CommittedMutation<Long> =
        mutationGate.withExclusive {
            val result = withContext(ioDispatcher) {
                database.useWriterConnection { connection ->
                    connection.immediateTransaction {
                        val owner = stateStore.recordOwner()
                        val prepared = task.withDefaultTimestamps().copy(isSynced = false)
                        if (prepared.sourceNoteId != null) {
                            require(database.noteDao().getNoteById(prepared.sourceNoteId) != null)
                        }
                        val utc = prepared.withUtcTimestamps()
                        val stored = if (times == null && prepared.status == TaskStatus.DONE &&
                            prepared.completedAt == prepared.updatedAt
                        ) {
                            val now = utcNow()
                            utc.copy(completedAt = now, updatedAt = now)
                        } else if (times == null) utc else utc.copy(
                            deadline = times.deadlineUtc ?: utc.deadline,
                            endDeadline = times.endDeadlineUtc ?: utc.endDeadline,
                            completedAt = times.completedAtUtc ?: utc.completedAt,
                            createdAt = times.createdAtUtc ?: utc.createdAt,
                        )
                        require(stored.endDeadline == null || stored.deadline != null && stored.endDeadline >= stored.deadline)
                        val rowId = taskDao.insert(stored)
                        if (tagId != null) {
                            val now = utcNow()
                            database.tagDao().restoreTaskTagPreservingCreatedAt(
                                TaskTag(taskId = stored.id, tagId = tagId, createdAt = now, updatedAt = now)
                            )
                            if (owner != null) database.changed(owner, "task_tags", taskTagLocalId(stored.id, tagId))
                        }
                        val event = if (stored.status == TaskStatus.DONE) {
                            val time = stored.completedAt ?: stored.updatedAt
                            insertCompletionUtc(TaskCompletion(
                                id = uuid4(), taskId = prepared.id,
                                title = prepared.title, categoryId = prepared.categoryId,
                                completedAt = time, createdAt = time, updatedAt = time,
                            ))
                        } else null
                        if (owner != null) journal.edit(owner, null, stored, event)
                        rowId
                    }
                }
            }
            CommittedMutation(result).withPostCommitWarning(
                triggerSyncAfterCommit(),
                PostCommitWarningPhase.SYNC,
            )
        }

    override suspend fun mutateExisting(
        id: String,
        completion: ((Task, Task) -> TaskCompletion?)?,
        transform: (Task) -> Task?,
    ): CommittedMutation<TaskMutationResult> = mutateTask(id, null, null, completion, transform)

    override suspend fun mutateNotificationOccurrence(
        id: String,
        expectedOccurrenceUtc: Long?,
        completion: ((Task, Task) -> TaskCompletion?)?,
        transform: (Task) -> Task?,
    ): CommittedMutation<TaskMutationResult> =
        mutateTask(id, null, expectedOccurrenceUtc, completion, transform)

    override suspend fun mutateFromEditor(
        id: String,
        form: TaskFormData?,
        completion: ((Task, Task) -> TaskCompletion?)?,
        transform: (Task) -> Task?,
    ): CommittedMutation<TaskMutationResult> = mutateTask(id, form, null, completion, transform)

    private suspend fun mutateTask(
        id: String,
        form: TaskFormData?,
        expectedNotificationOccurrenceUtc: Long?,
        completion: ((Task, Task) -> TaskCompletion?)?,
        transform: (Task) -> Task?,
    ): CommittedMutation<TaskMutationResult> = mutationGate.withExclusive {
        val result = withContext(ioDispatcher) {
            database.useWriterConnection { connection ->
                connection.immediateTransaction {
                    val owner = stateStore.recordOwner()
                    val stored = taskDao.findTaskByIdAnyState(id)
                        ?: return@immediateTransaction TaskMutationStorageResult.Missing
                    val openingTask = form?.openingTask
                    if (stored.isDeleted) {
                        if (owner != null && form != null && openingTask != null && openingTask.id == id &&
                            journal.deletedEditor(owner, stored, openingTask, form)) {
                            return@immediateTransaction TaskMutationStorageResult.DraftRetained
                        }
                        return@immediateTransaction TaskMutationStorageResult.Missing
                    }
                    if (expectedNotificationOccurrenceUtc != null &&
                        stored.status != TaskStatus.DONE &&
                        !isTaskOccurrence(stored, expectedNotificationOccurrenceUtc)
                    ) {
                        return@immediateTransaction TaskMutationStorageResult.Existing(stored, null)
                    }
                    val previous = stored.withLocalTimestamps()
                    val proposed = transform(previous)
                        ?: return@immediateTransaction TaskMutationStorageResult.Existing(stored, null)
                    require(proposed.id == id && !proposed.isDeleted)
                    val holdSnapshot = openingTask?.let { opening ->
                        owner?.let { TaskEditorHold.find(database.attachmentDao(), it, opening)?.snapshot }
                    }
                    val effectiveOpeningRange = form?.openingRange ?: holdSnapshot?.storedRange
                    val effectiveOpeningCompletedAtUtc = form?.openingCompletedAtUtc ?: holdSnapshot?.completedAtUtc
                    val openingScheduleEdited = form != null && openingTask != null &&
                        !openingTask.sameField(TaskWriteNormalizer().overlayForm(openingTask, form), ConflictField.SCHEDULE)

                    fun startUtc(local: Long): Long = if (openingScheduleEdited && effectiveOpeningRange != null) {
                        taskEndpointUtc(local, openingTask?.deadline, effectiveOpeningRange.startUtc)
                    } else taskEndpointUtc(local, previous.deadline, stored.deadline)

                    fun endUtc(local: Long): Long = if (openingScheduleEdited && effectiveOpeningRange != null) {
                        taskEndpointUtc(local, openingTask?.endDeadline, effectiveOpeningRange.endUtc)
                    } else taskEndpointUtc(local, previous.endDeadline, stored.endDeadline)

                    val requested = completion?.invoke(previous, proposed)
                    if (requested?.occurrenceAt != null && effectiveOpeningRange != null &&
                        effectiveOpeningRange.startUtc != stored.deadline
                    ) {
                        return@immediateTransaction TaskMutationStorageResult.Existing(stored, null)
                    }
                    val advancing = requested?.occurrenceAt != null && proposed.status != TaskStatus.DONE &&
                        proposed.recurrenceType != RecurrenceType.NONE
                    val event = requested?.let { credit ->
                        val occurrenceUtc = credit.occurrenceAt?.let { local ->
                            expectedNotificationOccurrenceUtc ?: taskEndpointUtc(local, previous.deadline, stored.deadline)
                        }
                        val identified = if (occurrenceUtc != null) {
                            credit.copy(id = "${stored.id}:$occurrenceUtc")
                        } else credit
                        val existing = database.taskCompletionDao().findTaskCompletionByIdAnyState(identified.id)
                        when {
                            existing == null -> {
                                val now = utcNow()
                                insertCompletionUtc(identified.copy(
                                    occurrenceAt = occurrenceUtc, completedAt = now, createdAt = now, updatedAt = now,
                                ))
                            }
                            // Repair a previously credited current occurrence as a schedule-only advance.
                            advancing && occurrenceUtc == stored.deadline && existing.taskId == id &&
                                existing.occurrenceAt == occurrenceUtc -> null
                            else -> return@immediateTransaction TaskMutationStorageResult.Existing(stored, null)
                        }
                    }
                    fun advancedUtc(local: Long) = taskEndpointUtc(local, previous.deadline, stored.deadline)
                    val next = if (advancing) skipCreditedOccurrences(proposed, ::advancedUtc) else proposed
                    val nextDeadlineUtc = next.deadline?.let { if (advancing) advancedUtc(it) else startUtc(it) }
                    val nextEndDeadlineUtc = when {
                        next.endDeadline == null -> null
                        !advancing -> endUtc(next.endDeadline)
                        next.isAllDay -> localToUtc(next.endDeadline)
                        else -> {
                            // Advance on civil dates, retaining elapsed time even across skipped credits.
                            val start = if (openingScheduleEdited) form?.deadline?.let(::startUtc) else stored.deadline
                            val end = if (openingScheduleEdited) form?.endDeadline?.let(::endUtc) else stored.endDeadline
                            val elapsed = checkNotNull(end) - checkNotNull(start)
                            require(elapsed >= 0L)
                            checkNotNull(nextDeadlineUtc) + elapsed
                        }
                    }
                    val nextCompletedAtUtc = when {
                        next.completedAt == null -> null
                        event != null -> event.completedAt
                        openingScheduleEdited && openingTask != null &&
                            next.completedAt == openingTask.completedAt && effectiveOpeningCompletedAtUtc != null ->
                            effectiveOpeningCompletedAtUtc
                        next.completedAt == previous.completedAt -> stored.completedAt
                        else -> localToUtc(next.completedAt)
                    }
                    var nextStored = next.copy(
                        deadline = nextDeadlineUtc,
                        endDeadline = nextEndDeadlineUtc,
                        completedAt = nextCompletedAtUtc,
                        createdAt = stored.createdAt,
                        pbId = stored.pbId,
                        updatedAt = maxOf(localToUtc(next.updatedAt), utcNow(), stored.updatedAt + 1),
                        isSynced = false,
                    )
                    require(
                        nextStored.endDeadline == null ||
                            nextStored.deadline != null && nextStored.endDeadline >= nextStored.deadline,
                    )
                    if (owner != null) {
                        val advanceFrom = if (advancing && event != null) {
                            form?.deadline?.let(::startUtc) ?: event.occurrenceAt
                        } else null
                        nextStored = journal.edit(
                            owner, stored, nextStored, event, openingTask, advanceFrom,
                            openingRange = effectiveOpeningRange,
                            openingCompletedAtUtc = effectiveOpeningCompletedAtUtc,
                        )
                    }
                    taskDao.update(nextStored)
                    TaskMutationStorageResult.Existing(stored, nextStored)
                }
            }
        }
        val mapped = when (result) {
            TaskMutationStorageResult.Missing -> TaskMutationResult.Missing
            TaskMutationStorageResult.DraftRetained -> TaskMutationResult.DraftRetained
            is TaskMutationStorageResult.Existing -> {
                val committed = result.next?.editorSnapshot()
                TaskMutationResult.Existing(result.previous.withLocalTimestamps(), committed?.task, committed)
            }
        }
        val warning = if (mapped is TaskMutationResult.Existing && mapped.next != null) {
            triggerSyncAfterCommit()
        } else {
            null
        }
        CommittedMutation(mapped).withPostCommitWarning(warning, PostCommitWarningPhase.SYNC)
    }

    override suspend fun deleteGraph(id: String): CommittedMutation<TaskGraphDeletionResult> = mutationGate.withExclusive {
        val nowUtc = utcNow()
        val result = withContext(ioDispatcher) {
            database.useWriterConnection { connection ->
                connection.immediateTransaction {
                    val previous = taskDao.getTaskById(id) ?: return@immediateTransaction TaskGraphDeletionResult.Missing
                    val owner = stateStore.recordOwner()
                    val tagDao = database.tagDao()
                    val attachmentDao = database.attachmentDao()
                    val taskTags = tagDao.getTaskTagsForTaskAnyState(id)
                    val attachments = attachmentDao.getForOwnerAnyState(ATTACHMENT_OWNER_TASK, id)
                    val neverUploadedFiles = attachments.asSequence()
                        .filter { !it.isDeleted && owner == null && !it.isSynced }
                        .map { TaskAttachmentFilePaths(it.localPath, it.thumbnailPath) }
                        .toList()
                    val updatedAtUtc = maxOf(
                        nowUtc,
                        previous.updatedAt + 1,
                        taskTags.filterNot { it.isDeleted }.maxOfOrNull { it.updatedAt + 1 } ?: Long.MIN_VALUE,
                        attachments.filterNot { it.isDeleted }.maxOfOrNull { it.updatedAt + 1 } ?: Long.MIN_VALUE,
                    )

                    val deleted = previous.copy(isDeleted = true, isSynced = false, updatedAt = updatedAtUtc)
                    if (owner != null) journal.edit(owner, previous, deleted, null)
                    journal.tombstoneChildren(owner, id, updatedAtUtc)
                    beforeTaskGraphParentTombstone?.invoke()
                    taskDao.update(deleted)
                    TaskGraphDeletionResult.Deleted(
                        task = previous.withLocalTimestamps(),
                        neverUploadedFilePaths = neverUploadedFiles,
                    )
                }
            }
        }
        val warning = if (result is TaskGraphDeletionResult.Deleted) {
            triggerSyncAfterCommit()
        } else {
            null
        }
        CommittedMutation(result).withPostCommitWarning(warning, PostCommitWarningPhase.SYNC)
    }

    /** Returns tasks with raw UTC timestamps (no local conversion) for notification scheduling.
     *  ScheduleTaskRemindersAction and AlarmManager require UTC millis. */
    override suspend fun getTasksWithDeadlines(): List<Task> =
        withContext(ioDispatcher) { taskDao.getTasksWithDeadlines() }

    override suspend fun getAllTasksForReminderReconciliationUtc(): List<Task> =
        withContext(ioDispatcher) { taskDao.getAllTasksOnce() }

    /** Returns a single task with raw UTC timestamps for notification scheduling. */
    override suspend fun getTaskByIdUtc(id: String): Task? =
        withContext(ioDispatcher) { taskDao.getTaskById(id) }

    override suspend fun getAllTasksOnce(): List<Task> =
        withContext(ioDispatcher) {
            taskDao.getActiveTasksOnce()
                .map { it.withLocalTimestamps() }
        }

    override suspend fun getAllTasksOnceUtc(): List<Task> =
        withContext(ioDispatcher) {
            taskDao.getActiveTasksOnce()
        }

    // Look up exact UTC identities after inserting the new credit, but step the schedule in civil time.
    private suspend fun skipCreditedOccurrences(task: Task, deadlineUtc: (Long) -> Long): Task {
        val first = task.deadline ?: return task
        var candidate = first
        val history = database.taskCompletionDao()
        while (history.findTaskCompletionByIdAnyState("${task.id}:${deadlineUtc(candidate)}") != null) {
            val next = computeNextDeadlineLocal(
                candidate, task.recurrenceType.name, task.recurrenceInterval, task.recurrenceAnchorDay,
            )
            check(next > candidate)
            candidate = next
        }
        if (candidate == first) return task
        return task.copy(deadline = candidate, endDeadline = task.endDeadline?.let { candidate + (it - first) })
    }

    /** Called only inside the task writer transaction. */
    private suspend fun insertCompletionUtc(event: TaskCompletion): TaskCompletion {
        val snapshot = event.copy(categoryName = database.categoryDao().getCategoryById(event.categoryId)?.name.orEmpty())
        database.taskCompletionDao().insert(snapshot)
        return snapshot
    }

    /** Fills in 0L timestamps with current local time before insert. */
    private fun Task.withDefaultTimestamps(): Task {
        val now = localNow()
        return copy(
            createdAt = if (createdAt == 0L) now else createdAt,
            updatedAt = if (updatedAt == 0L) now else updatedAt,
        )
    }

    private suspend fun triggerSyncAfterCommit(): Throwable? = try {
        syncTrigger.triggerSync()
        null
    } catch (error: kotlinx.coroutines.CancellationException) {
        throw error
    } catch (error: Exception) {
        log.w { "Task write committed, but sync scheduling failed" }
        error
    }
}

internal fun Task.withLocalTimestamps() = copy(
    deadline = deadline?.let(::utcToLocal),
    endDeadline = endDeadline?.let(::utcToLocal),
    completedAt = completedAt?.let(::utcToLocal),
    createdAt = utcToLocal(createdAt),
    updatedAt = utcToLocal(updatedAt),
)

internal fun Task.withUtcTimestamps() = copy(
    deadline = deadline?.let(::localToUtc),
    endDeadline = endDeadline?.let(::localToUtc),
    completedAt = completedAt?.let(::localToUtc),
    createdAt = localToUtc(createdAt),
    updatedAt = localToUtc(updatedAt),
)
