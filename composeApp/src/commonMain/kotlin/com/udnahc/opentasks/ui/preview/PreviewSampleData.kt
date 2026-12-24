package com.udnahc.opentasks.ui.preview

import com.udnahc.opentasks.data.extensions.dayKey
import com.udnahc.opentasks.data.model.Note
import com.udnahc.opentasks.data.model.NotifyBeforeUnit
import com.udnahc.opentasks.data.model.RecurrenceType
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.TaskPriority
import com.udnahc.opentasks.data.model.TaskStatus
import com.udnahc.opentasks.viewmodel.NoteListItem
import kotlinx.datetime.LocalDate

object PreviewSampleData {
    const val SAMPLE_YEAR = 2026
    const val SAMPLE_MONTH = 3
    const val SAMPLE_DAY = 16
    const val SAMPLE_TODAY_DAY_KEY = 20528L

    // Hardcoded UTC epoch millis to avoid kotlinx-datetime calls that crash Android Studio previews.
    // 2026-03-16T00:00Z, 2026-03-15T00:00Z (Sunday), deadlines at given UTC times.
    val sampleTodayMillis: Long = 1773619200000L
    val sampleWeekSundayMillis: Long = 1773532800000L
    private const val DEADLINE_MAR_20 = 1774000800000L  // 2026-03-20T10:00Z
    private const val DEADLINE_MAR_25 = 1774449000000L  // 2026-03-25T14:30Z
    private const val DEADLINE_APR_1 = 1775034000000L   // 2026-04-01T09:00Z

    val sampleTasks = listOf(
        Task(
            id = "preview-1",
            title = "Fix critical production bug",
            content = "The login flow is broken on Android 14 devices",
            priority = TaskPriority.HIGH,
            isUrgent = true,
            isImportant = true,
            deadline = DEADLINE_MAR_20,
            notifyBeforeValue = 1,
            notifyBeforeUnit = NotifyBeforeUnit.DAYS,
        ),
        Task(
            id = "preview-2",
            title = "Prepare quarterly report",
            content = "Compile metrics from Q1 and create presentation slides",
            priority = TaskPriority.HIGH,
            isUrgent = true,
            isImportant = true,
            deadline = DEADLINE_MAR_25,
            recurrenceType = RecurrenceType.MONTHLY,
        ),
        Task(
            id = "preview-3",
            title = "Review PR #428",
            content = "Database migration changes need review",
            priority = TaskPriority.MEDIUM,
            isUrgent = false,
            isImportant = true,
            deadline = DEADLINE_APR_1,
        ),
        Task(
            id = "preview-4",
            title = "Update documentation",
            content = "API docs are outdated after the refactor",
            priority = TaskPriority.MEDIUM,
            isUrgent = false,
            isImportant = true,
        ),
        Task(
            id = "preview-5",
            title = "Reply to vendor email",
            content = "They need confirmation on the contract terms",
            priority = TaskPriority.LOW,
            isUrgent = true,
            isImportant = false,
            deadline = DEADLINE_MAR_20,
        ),
        Task(
            id = "preview-6",
            title = "Book team lunch",
            content = "",
            priority = TaskPriority.LOW,
            isUrgent = true,
            isImportant = false,
        ),
        Task(
            id = "preview-7",
            title = "Organize desktop files",
            content = "Clean up downloads folder",
            priority = TaskPriority.NONE,
            isUrgent = false,
            isImportant = false,
        ),
        Task(
            id = "preview-8",
            title = "Learn Kotlin Multiplatform",
            content = "Watch the KotlinConf talks",
            priority = TaskPriority.NONE,
            isUrgent = false,
            isImportant = false,
            status = TaskStatus.DONE,
        ),
    )

    val sampleTasksByDay: Map<Long, List<Task>> by lazy {
        sampleTasks.mapNotNull { task -> task.deadline?.let { dl -> dayKey(dl) to task } }
            .groupBy({ it.first }, { it.second })
    }

    val sampleCountdownDate = LocalDate(2026, 7, 17)

    val sampleNotes = listOf(
        NoteListItem(
            note = Note(
                id = "preview-note-1",
                title = "Meeting Notes",
                content = "Discussed roadmap priorities for Q2 and assigned owners",
                createdAt = 1773619200000L,
                updatedAt = 1773619200000L,
            ),
            previewText = "Discussed roadmap priorities for Q2 and assigned owners",
            updatedAtText = "Mar 15 2026",
        ),
        NoteListItem(
            note = Note(
                id = "preview-note-2",
                title = "Shopping List",
                content = "Milk, eggs, bread, coffee beans",
                createdAt = 1773532800000L,
                updatedAt = 1773532800000L,
            ),
            previewText = "Milk, eggs, bread, coffee beans",
            updatedAtText = "Mar 14 2026",
        ),
        NoteListItem(
            note = Note(
                id = "preview-note-3",
                title = "",
                content = "Quick thought: look into Kotlin Notebooks for data exploration",
                createdAt = 1773446400000L,
                updatedAt = 1773446400000L,
            ),
            previewText = "Quick thought: look into Kotlin Notebooks for data exploration",
            updatedAtText = "Mar 13 2026",
        ),
    )
}
