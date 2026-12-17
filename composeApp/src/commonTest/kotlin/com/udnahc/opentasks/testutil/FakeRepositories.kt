package com.udnahc.opentasks.testutil

import com.udnahc.opentasks.data.extensions.localToUtc
import com.udnahc.opentasks.data.model.TaskEditorSnapshot
import com.udnahc.opentasks.data.model.StoredTaskRange
import com.udnahc.opentasks.data.model.AppSettings
import com.udnahc.opentasks.data.model.ATTACHMENT_OWNER_TASK
import com.udnahc.opentasks.data.model.ATTACHMENT_KIND_IMAGE
import com.udnahc.opentasks.data.model.Attachment
import com.udnahc.opentasks.data.model.AttachmentSummary
import com.udnahc.opentasks.data.model.AttachmentSyncState
import com.udnahc.opentasks.data.model.Category
import com.udnahc.opentasks.data.model.Countdown
import com.udnahc.opentasks.data.model.Note
import com.udnahc.opentasks.data.model.Tag
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.CalendarTaskRecord
import com.udnahc.opentasks.data.model.CalendarTaskSpan
import com.udnahc.opentasks.data.model.LinkedTaskRow
import com.udnahc.opentasks.data.model.NoteTaskLink
import com.udnahc.opentasks.data.model.ShortlistTaskRow
import com.udnahc.opentasks.data.model.TaskListFilter
import com.udnahc.opentasks.data.model.TaskListRow
import com.udnahc.opentasks.data.model.TaskOverviewRow
import com.udnahc.opentasks.data.model.TaskPriority
import com.udnahc.opentasks.data.model.TaskStatus
import com.udnahc.opentasks.data.model.TaskTag
import com.udnahc.opentasks.data.repository.AppSettingsRepository
import com.udnahc.opentasks.data.repository.AttachmentRepository
import com.udnahc.opentasks.data.repository.CategoryRepository
import com.udnahc.opentasks.data.repository.CountdownRepository
import com.udnahc.opentasks.data.repository.NoteRepository
import com.udnahc.opentasks.data.repository.TagRepository
import com.udnahc.opentasks.data.repository.ImportedTaskTimes
import com.udnahc.opentasks.data.repository.TaskRepository
import com.udnahc.opentasks.data.repository.TaskAttachmentFilePaths
import com.udnahc.opentasks.data.repository.CommittedMutation
import com.udnahc.opentasks.data.repository.PostCommitWarningPhase
import com.udnahc.opentasks.data.repository.TaskGraphDeletionResult
import com.udnahc.opentasks.data.extensions.localNow
import com.udnahc.opentasks.domain.usecase.task.TaskFilterDay
import com.udnahc.opentasks.domain.usecase.task.includes
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.LocalDate

class FakeTaskRepository(initialTasks: List<Task> = emptyList()) : TaskRepository {
    private val tasksFlow = MutableStateFlow(initialTasks)
    private val writerMutex = Mutex()
    val inserted = mutableListOf<Task>()
    val importedTagLinks = mutableListOf<TaskTag>()
    val updated = mutableListOf<Task>()
    var graphDeletionFiles: List<TaskAttachmentFilePaths> = emptyList()
    var graphDeletionError: Throwable? = null
    var insertError: Throwable? = null
    var insertPostCommitWarning: Throwable? = null
    var mutationError: Throwable? = null
    var mutationPostCommitWarning: Throwable? = null
    var deleteGraphPostCommitWarning: Throwable? = null
    var allTasksSubscriptionCount = 0
    var fullTaskSubscriptionCount = 0
    var shortlistSubscriptionCount = 0
    var filterSubscriptionCount = 0
    var quadrantSubscriptionCount = 0
    var getTaskByIdCalls = 0
    var getTaskByIdUtcError: Throwable? = null
    var getTaskByIdUtcCalls = 0
    var getTaskByExternalIdCalls = 0
    var mutateExistingCalls = 0
    var deleteGraphCalls = 0

    val tasks: List<Task>
        get() = tasksFlow.value

    fun replaceTasks(tasks: List<Task>) {
        tasksFlow.value = tasks
    }

    private fun countedTasks() = tasksFlow.onStart { allTasksSubscriptionCount += 1 }

    override fun getAllTasks(): Flow<List<Task>> = countedTasks().onStart { fullTaskSubscriptionCount += 1 }

    private fun activeRows() = countedTasks().map { tasks -> tasks.filterNot { it.isDeleted } }

    override fun observeTaskOverviewRows() = activeRows().map { tasks ->
        tasks.map { TaskOverviewRow(it.categoryId, it.status, it.deadline, it.priority, it.isStarred, it.isShortlisted) }
    }.distinctUntilChanged()

    override fun observeTaskListRows(includeContent: Boolean, includeSyncState: Boolean) = activeRows().map { tasks ->
        tasks.listRows(includeContent, includeSyncState)
    }.distinctUntilChanged()

    private fun List<Task>.listRows(includeContent: Boolean, includeSyncState: Boolean) =
        sortedByDescending { it.updatedAt }.map {
            TaskListRow(
                it.id, it.title, if (includeContent) it.content else "", it.priority, it.deadline,
                it.recurrenceType, it.status, it.completedAt, it.isStarred, it.isShortlisted,
                it.categoryId, it.createdAt, it.updatedAt, if (includeSyncState) it.pbId else null,
                includeSyncState && it.isSynced,
            )
        }

    override fun observeShortlistRows() = tasksFlow.onStart { shortlistSubscriptionCount += 1 }
        .map { tasks ->
            tasks.filter { !it.isDeleted && it.status != TaskStatus.DONE }.sortedByDescending { it.updatedAt }.map {
                ShortlistTaskRow(
                    it.id, it.title, it.categoryId, it.status, it.deadline, it.recurrenceType,
                    it.priority, it.isShortlisted, it.createdAt, it.updatedAt,
                )
            }
        }.distinctUntilChanged()

    override fun observeFilterCandidates(filter: TaskListFilter, today: LocalDate, includeContent: Boolean) =
        tasksFlow.onStart { filterSubscriptionCount += 1 }.map { tasks ->
            val day = TaskFilterDay(today)
            tasks.filter { !it.isDeleted && filter.includes(it, day) }.listRows(includeContent, includeSyncState = false)
        }.distinctUntilChanged()

    override fun observeQuadrantRows(priority: TaskPriority, includeContent: Boolean) =
        tasksFlow.onStart { quadrantSubscriptionCount += 1 }.map { tasks ->
            tasks.filter { !it.isDeleted && it.priority == priority }.listRows(includeContent, includeSyncState = true)
        }.distinctUntilChanged()

    override fun observeCalendarTasks() = activeRows().map { tasks ->
        tasks.sortedByDescending { it.updatedAt }.mapNotNull { task ->
            val deadline = task.deadline ?: return@mapNotNull null
            CalendarTaskRecord(
                task.id, task.title, task.priority, deadline, task.endDeadline, task.isAllDay,
                task.notifyBeforeValue, task.recurrenceType, task.status, task.categoryId,
                task.updatedAt, task.pbId, task.isSynced,
            )
        }
    }.distinctUntilChanged()

    override fun observeCalendarSpans() = activeRows().map { tasks ->
        tasks.mapNotNull { task -> task.deadline?.let { CalendarTaskSpan(it, task.endDeadline) } }
    }.distinctUntilChanged()

    override fun observeActiveTaskIds() = activeRows().map { tasks ->
        tasks.map { it.id }.toSet()
    }.distinctUntilChanged()

    override fun observeNoteTaskLinks() = activeRows().map { tasks ->
        tasks.groupBy { it.sourceNoteId }.mapNotNull { (id, linked) ->
            id?.let { NoteTaskLink(it, linked.size, linked.any { task -> task.status != TaskStatus.DONE }) }
        }.sortedBy { it.sourceNoteId }
    }.distinctUntilChanged()

    override fun observeLinkedTasks(noteId: String) = activeRows().map { tasks ->
        tasks.filter { it.sourceNoteId == noteId }.sortedByDescending { it.updatedAt }.map {
            LinkedTaskRow(it.id, noteId, it.title, it.categoryId, it.status, it.recurrenceType, it.deadline, it.updatedAt)
        }
    }.distinctUntilChanged()

    override suspend fun getTaskById(id: String): Task? {
        getTaskByIdCalls++
        return tasksFlow.value.firstOrNull { it.id == id && !it.isDeleted }
    }

    override fun observeTaskById(id: String): Flow<Task?> =
        tasksFlow.map { tasks -> tasks.firstOrNull { it.id == id && !it.isDeleted } }

    override fun observeTaskForEditor(id: String) = observeTaskById(id).map { observed ->
        observed?.let { task ->
            val range = task.deadline?.let { start ->
                StoredTaskRange(localToUtc(start), task.endDeadline?.let(::localToUtc))
            }
            TaskEditorSnapshot(task, range)
        }
    }

    override suspend fun getTaskByExternalId(externalId: String): Task? {
        getTaskByExternalIdCalls++
        return tasksFlow.value.firstOrNull { it.sourceExternalId == externalId && !it.isDeleted }
    }

    override suspend fun insert(task: Task): CommittedMutation<Long> {
        insertError?.let { throw it }
        inserted.add(task)
        tasksFlow.update { tasks -> tasks.filterNot { it.id == task.id } + task }
        return CommittedMutation<Long>(inserted.size.toLong()).withPostCommitWarning(
            insertPostCommitWarning,
            PostCommitWarningPhase.SYNC,
        )
    }

    override suspend fun insertImported(task: Task, times: ImportedTaskTimes, tagId: String?): CommittedMutation<Long> {
        val result = insert(task)
        if (tagId != null) importedTagLinks.add(TaskTag(taskId = task.id, tagId = tagId))
        return result
    }

    override suspend fun mutateExisting(
        id: String,
        completion: ((Task, Task) -> com.udnahc.opentasks.data.model.TaskCompletion?)?,
        transform: (Task) -> Task?,
    ): CommittedMutation<com.udnahc.opentasks.data.repository.TaskMutationResult> = writerMutex.withLock {
        mutateExistingCalls++
        mutationError?.let { throw it }
        val previous = tasksFlow.value.firstOrNull { it.id == id && !it.isDeleted }
            ?: return@withLock CommittedMutation(com.udnahc.opentasks.data.repository.TaskMutationResult.Missing)
        val next = transform(previous)
        if (next != null) {
            updated.add(next)
            tasksFlow.update { tasks -> tasks.filterNot { it.id == id } + next }
        }
        CommittedMutation<com.udnahc.opentasks.data.repository.TaskMutationResult>(
            com.udnahc.opentasks.data.repository.TaskMutationResult.Existing(previous, next),
        ).withPostCommitWarning(mutationPostCommitWarning, PostCommitWarningPhase.SYNC)
    }

    override suspend fun deleteGraph(id: String): CommittedMutation<TaskGraphDeletionResult> = writerMutex.withLock {
        deleteGraphCalls++
        val previous = tasksFlow.value.firstOrNull { it.id == id && !it.isDeleted }
            ?: return@withLock CommittedMutation(TaskGraphDeletionResult.Missing)
        graphDeletionError?.let { throw it }
        val deletedTask = previous.copy(isDeleted = true)
        updated.add(deletedTask)
        tasksFlow.update { tasks -> tasks.filterNot { it.id == id } + deletedTask }
        CommittedMutation<TaskGraphDeletionResult>(
            TaskGraphDeletionResult.Deleted(deletedTask, graphDeletionFiles),
        ).withPostCommitWarning(deleteGraphPostCommitWarning, PostCommitWarningPhase.SYNC)
    }

    override suspend fun getTasksWithDeadlines(): List<Task> =
        tasksFlow.value.filter { !it.isDeleted && it.deadline != null }

    override suspend fun getAllTasksForReminderReconciliationUtc(): List<Task> =
        tasksFlow.value

    override suspend fun getTaskByIdUtc(id: String): Task? {
        getTaskByIdUtcCalls++
        getTaskByIdUtcError?.let { throw it }
        return tasksFlow.value.firstOrNull { it.id == id && !it.isDeleted }
    }

    override suspend fun getAllTasksOnce(): List<Task> =
        tasksFlow.value.filterNot { it.isDeleted }

    override suspend fun getAllTasksOnceUtc(): List<Task> =
        tasksFlow.value.filterNot { it.isDeleted }
}

class FakeAttachmentRepository(initialAttachments: List<Attachment> = emptyList()) : AttachmentRepository {
    private val attachmentsFlow = MutableStateFlow(initialAttachments)
    val inserted = mutableListOf<Attachment>()
    val updated = mutableListOf<Attachment>()
    var insertError: Throwable? = null

    override fun observeForOwner(ownerType: String, ownerId: String, kind: String): Flow<List<Attachment>> =
        attachmentsFlow.map { attachments ->
            attachments.filter {
                it.ownerType == ownerType && it.ownerId == ownerId && it.kind == kind && !it.isDeleted
            }
        }

    override fun observeTaskImageSummaries(): Flow<List<AttachmentSummary>> =
        attachmentsFlow.map { attachments ->
            attachments.filter { !it.isDeleted && it.ownerType == ATTACHMENT_OWNER_TASK && it.kind == ATTACHMENT_KIND_IMAGE }
                .sortedBy { it.ownerId }
                .groupBy { it.ownerType to it.ownerId }
                .map { (key, values) ->
                    val ordered = values.sortedWith(compareBy<Attachment> { it.sortOrder }.thenBy { it.createdAt })
                    AttachmentSummary(
                        ownerType = key.first,
                        ownerId = key.second,
                        imageCount = values.size,
                        firstThumbnailPath = ordered.firstOrNull()?.thumbnailPath,
                        worstSyncState = values.worstSyncState(),
                    )
                }
        }.distinctUntilChanged()

    override suspend fun getByIdAnyState(id: String): Attachment? =
        attachmentsFlow.value.firstOrNull { it.id == id }

    override suspend fun nextSortOrder(ownerType: String, ownerId: String, kind: String): Int =
        attachmentsFlow.value.count { it.ownerType == ownerType && it.ownerId == ownerId && it.kind == kind }

    override suspend fun insert(attachment: Attachment): Long {
        insertError?.let { throw it }
        inserted.add(attachment)
        attachmentsFlow.update { attachments -> attachments.filterNot { it.id == attachment.id } + attachment }
        return inserted.size.toLong()
    }

    override suspend fun update(attachment: Attachment) {
        updated.add(attachment)
        attachmentsFlow.update { attachments -> attachments.filterNot { it.id == attachment.id } + attachment }
    }

    override suspend fun tombstone(id: String): Attachment? {
        val stored = getByIdAnyState(id) ?: return null
        if (stored.isDeleted) return stored
        val deleted = stored.copy(
            isDeleted = true,
            isSynced = false,
            syncState = AttachmentSyncState.LOCAL_ONLY,
            updatedAt = maxOf(localNow(), stored.updatedAt + 1),
        )
        update(deleted)
        return deleted
    }

    private fun List<Attachment>.worstSyncState(): AttachmentSyncState? {
        val states = map { it.syncState }.toSet()
        return when {
            AttachmentSyncState.BLOCKED in states -> AttachmentSyncState.BLOCKED
            AttachmentSyncState.FAILED in states -> AttachmentSyncState.FAILED
            AttachmentSyncState.NEEDS_DOWNLOAD in states -> AttachmentSyncState.NEEDS_DOWNLOAD
            AttachmentSyncState.LOCAL_ONLY in states -> AttachmentSyncState.LOCAL_ONLY
            AttachmentSyncState.SYNCED in states -> AttachmentSyncState.SYNCED
            else -> null
        }
    }
}

class FakeCategoryRepository(initialCategories: List<Category> = emptyList()) : CategoryRepository {
    private val categoriesFlow = MutableStateFlow(initialCategories)
    val inserted = mutableListOf<Category>()

    val categories: List<Category>
        get() = categoriesFlow.value

    override fun getAllCategories(): Flow<List<Category>> = categoriesFlow

    override suspend fun getCategoryById(id: String): Category? =
        categoriesFlow.value.firstOrNull { it.id == id && !it.isDeleted }

    override suspend fun getCategoryByName(name: String): Category? =
        categoriesFlow.value.firstOrNull { it.name == name && !it.isDeleted }

    override suspend fun insert(category: Category): Long {
        inserted.add(category)
        categoriesFlow.update { categories -> categories.filterNot { it.id == category.id } + category }
        return inserted.size.toLong()
    }
}

class FakeNoteRepository(initialNotes: List<Note> = emptyList()) : NoteRepository {
    private val notesFlow = MutableStateFlow(initialNotes)
    val inserted = mutableListOf<Note>()
    val updated = mutableListOf<Note>()
    val deleted = mutableListOf<Note>()

    val notes: List<Note>
        get() = notesFlow.value

    override fun getAllNotes(): Flow<List<Note>> = notesFlow

    override suspend fun getNoteById(id: String): Note? =
        notesFlow.value.firstOrNull { it.id == id && !it.isDeleted }

    override fun observeNoteById(id: String): Flow<Note?> =
        notesFlow.map { notes -> notes.firstOrNull { it.id == id && !it.isDeleted } }

    override suspend fun insert(note: Note) {
        inserted.add(note)
        notesFlow.update { notes -> notes.filterNot { it.id == note.id } + note }
    }

    override suspend fun update(note: Note) {
        updated.add(note)
        notesFlow.update { notes -> notes.filterNot { it.id == note.id } + note }
    }

    override suspend fun delete(note: Note) {
        val committed = note.copy(
            isDeleted = true,
            isSynced = false,
            updatedAt = maxOf(localNow(), note.updatedAt),
        )
        deleted.add(committed)
        notesFlow.update { notes -> notes.filterNot { it.id == note.id } + committed }
    }
}

class FakeTagRepository(initialTags: List<Tag> = emptyList()) : TagRepository {
    private val tagsFlow = MutableStateFlow(initialTags)
    private val taskTagsFlow = MutableStateFlow<List<TaskTag>>(emptyList())
    val insertedTags = mutableListOf<Tag>()
    val insertedTaskTags = mutableListOf<TaskTag>()
    val deletedTaskTags = mutableListOf<TaskTag>()

    val taskTags: List<TaskTag>
        get() = taskTagsFlow.value

    override fun getAllTags(): Flow<List<Tag>> = tagsFlow

    override suspend fun getTagById(id: String): Tag? =
        tagsFlow.value.firstOrNull { it.id == id && !it.isDeleted }

    override suspend fun getTagByName(name: String): Tag? =
        tagsFlow.value.firstOrNull { it.name == name && !it.isDeleted }

    override fun getTagsForTask(taskId: String): Flow<List<Tag>> =
        taskTagsFlow.map { taskTags ->
            val tagIds = taskTags.filter { it.taskId == taskId && !it.isDeleted }.map { it.tagId }.toSet()
            tagsFlow.value.filter { it.id in tagIds && !it.isDeleted }
        }

    override suspend fun insertTag(tag: Tag): Long {
        insertedTags.add(tag)
        tagsFlow.update { tags -> tags.filterNot { it.id == tag.id } + tag }
        return insertedTags.size.toLong()
    }

    override suspend fun insertTaskTag(taskTag: TaskTag) {
        insertedTaskTags.add(taskTag)
        taskTagsFlow.update { taskTags ->
            taskTags.filterNot { it.taskId == taskTag.taskId && it.tagId == taskTag.tagId } + taskTag
        }
    }

    override suspend fun deleteTaskTag(taskTag: TaskTag) {
        deletedTaskTags.add(taskTag)
        taskTagsFlow.update { taskTags ->
            taskTags.filterNot { it.taskId == taskTag.taskId && it.tagId == taskTag.tagId }
        }
    }
}

class FakeCountdownRepository(initialCountdowns: List<Countdown> = emptyList()) : CountdownRepository {
    private val countdownsFlow = MutableStateFlow(initialCountdowns)
    val inserted = mutableListOf<Countdown>()
    val updated = mutableListOf<Countdown>()
    val deleted = mutableListOf<Countdown>()
    var insertError: Throwable? = null
    var updateError: Throwable? = null
    var deleteError: Throwable? = null
    var insertPostCommitWarning: Throwable? = null
    var updatePostCommitWarning: Throwable? = null
    var deletePostCommitWarning: Throwable? = null
    var getCountdownByIdCalls = 0
    var getCountdownByIdUtcCalls = 0

    val countdowns: List<Countdown>
        get() = countdownsFlow.value

    override fun getAllCountdowns(): Flow<List<Countdown>> = countdownsFlow

    override fun observeCountdownById(id: String): Flow<Countdown?> =
        countdownsFlow.map { countdowns -> countdowns.firstOrNull { it.id == id && !it.isDeleted } }

    override suspend fun getCountdownById(id: String): Countdown? {
        getCountdownByIdCalls++
        return countdownsFlow.value.firstOrNull { it.id == id && !it.isDeleted }
    }

    override suspend fun getCountdownByIdUtc(id: String): Countdown? {
        getCountdownByIdUtcCalls++
        return countdownsFlow.value.firstOrNull { it.id == id }
    }

    override suspend fun getAllCountdownsForReminderReconciliationUtc(): List<Countdown> =
        countdownsFlow.value

    override suspend fun insert(countdown: Countdown): CommittedMutation<Countdown> {
        insertError?.let { throw it }
        inserted.add(countdown)
        countdownsFlow.update { countdowns -> countdowns.filterNot { it.id == countdown.id } + countdown }
        return CommittedMutation(countdown).withPostCommitWarning(
            insertPostCommitWarning,
            PostCommitWarningPhase.SYNC,
        )
    }

    override suspend fun update(countdown: Countdown): CommittedMutation<Countdown> {
        updateError?.let { throw it }
        updated.add(countdown)
        countdownsFlow.update { countdowns -> countdowns.filterNot { it.id == countdown.id } + countdown }
        return CommittedMutation(countdown).withPostCommitWarning(
            updatePostCommitWarning,
            PostCommitWarningPhase.SYNC,
        )
    }

    override suspend fun delete(countdown: Countdown): CommittedMutation<Countdown> {
        deleteError?.let { throw it }
        val committed = countdown.copy(
            isDeleted = true,
            isSynced = false,
            updatedAt = maxOf(localNow(), countdown.updatedAt),
        )
        deleted.add(committed)
        countdownsFlow.update { countdowns -> countdowns.filterNot { it.id == countdown.id } + committed }
        return CommittedMutation(committed).withPostCommitWarning(
            deletePostCommitWarning,
            PostCommitWarningPhase.SYNC,
        )
    }
}

class FakeAppSettingsRepository(initialSettings: Map<String, String> = emptyMap()) : AppSettingsRepository {
    private val settingsFlow = MutableStateFlow(initialSettings)
    val saved = mutableListOf<AppSettings>()
    val removed = mutableListOf<String>()
    var deleteAllCount = 0

    override suspend fun getValue(key: String): String? = settingsFlow.value[key]

    override fun observeValue(key: String): Flow<String?> =
        settingsFlow.map { settings -> settings[key] }

    override suspend fun setValue(key: String, value: String) {
        saved.add(AppSettings(key, value))
        settingsFlow.update { settings -> settings + (key to value) }
    }

    override suspend fun removeValue(key: String) {
        removed.add(key)
        settingsFlow.update { settings -> settings - key }
    }

    override suspend fun deleteAll() {
        deleteAllCount += 1
        settingsFlow.value = emptyMap()
    }
}
