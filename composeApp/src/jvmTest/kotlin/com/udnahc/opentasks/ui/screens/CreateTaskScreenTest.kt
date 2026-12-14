package com.udnahc.opentasks.ui.screens

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.use
import com.udnahc.opentasks.ui.theme.OpenTasksTheme
import opentasks.composeapp.generated.resources.Res
import kotlinx.datetime.LocalDate
import com.udnahc.opentasks.data.model.UiExperience
import opentasks.composeapp.generated.resources.close
import opentasks.composeapp.generated.resources.confirm
import opentasks.composeapp.generated.resources.date
import opentasks.composeapp.generated.resources.duration
import opentasks.composeapp.generated.resources.done
import opentasks.composeapp.generated.resources.clear_reminder
import opentasks.composeapp.generated.resources.clear_date
import opentasks.composeapp.generated.resources.task_mark_complete
import opentasks.composeapp.generated.resources.task_mark_incomplete
import org.jetbrains.compose.resources.stringResource
import com.udnahc.opentasks.data.extensions.MILLIS_PER_HOUR
import com.udnahc.opentasks.data.extensions.MILLIS_PER_MINUTE
import com.udnahc.opentasks.data.extensions.startOfDayLocalMillis
import com.udnahc.opentasks.data.model.RecurrenceType
import com.udnahc.opentasks.data.model.TaskFormData
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.StoredTaskRange
import com.udnahc.opentasks.data.model.TaskPriority
import com.udnahc.opentasks.data.model.TaskStatus
import com.mohamedrejeb.richeditor.model.RichTextState
import com.udnahc.opentasks.NotificationDeepLinkEvent
import com.udnahc.opentasks.TaskImageNavigationGuard
import com.udnahc.opentasks.deliverNotificationEvent
import com.udnahc.opentasks.data.model.SubtaskItem
import com.udnahc.opentasks.data.model.toSubtasksJson
import com.udnahc.opentasks.ui.util.TaskImagePickerActions
import com.udnahc.opentasks.testutil.testTask
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CreateTaskScreenTest {
    @Test
    fun modeRoundTripsKeepChecksAndOriginalHtmlAcrossRestoration() {
        val rows = listOf(SubtaskItem("a", "<work>", true), SubtaskItem("b", "<work>"))
        val rich = testTask(content = "<p><strong>Keep</strong> &amp; repeat</p><p>Keep</p>")
        val checklist = rich.copy(subtasks = rows.toSubtasksJson(), content = "Original checklist content")
        for (experience in UiExperience.entries) {
            val done = if (experience == UiExperience.CLASSIC) "Done" else "Save"
            val description = if (experience == UiExperience.CLASSIC) "Subtasks" else "Description"
            for (task in listOf(checklist, rich)) {
                var registry = SaveableStateRegistry(null) { true }
                var submission: TaskFormData? = null
                fun editor() = ImageComposeScene(width = 960, height = 950) {
                    CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                        OpenTasksTheme(uiExperience = experience) {
                            CreateTaskScreen(
                                onBack = {}, editTask = task, currentDate = LocalDate(2026, 3, 10),
                                onSave = { submission = it },
                            )
                        }
                    }
                }
                editor().use { scene ->
                    scene.render().close()
                    scene.clickLabel(if (task == checklist) description else "Subtasks")
                    registry = SaveableStateRegistry(registry.performSave()) { true }
                }
                editor().use { scene ->
                    scene.render().close()
                    scene.clickLabel(if (task == checklist) "Subtasks" else description)
                    scene.clickLabel(done)
                }
                val saved = requireNotNull(submission)
                assertEquals(task.subtasks, saved.subtasks)
                assertEquals(task.content, saved.content)
            }
        }
    }

    @Test
    fun doneSavesSharedMarkupAsLiteralMultilineText() {
        val share = "<b>literal</b> &amp;\r\nnext"
        for (experience in UiExperience.entries) {
            var submission: TaskFormData? = null
            ImageComposeScene(width = 960, height = 950) {
                OpenTasksTheme(uiExperience = experience) {
                    CreateTaskScreen(
                        onBack = {}, currentDate = LocalDate(2026, 3, 10),
                        initialTitle = "Shared", initialDescription = share, onSave = { submission = it },
                    )
                }
            }.use { scene ->
                scene.render().close()
                scene.clickLabel(if (experience == UiExperience.CLASSIC) "Done" else "Save")
                val saved = requireNotNull(submission)
                assertEquals(share.replace("\r\n", "\n"), RichTextState().setHtml(saved.content).toText())
            }
        }
    }

    @Test
    fun pendingReadDisablesWritesAndRequiresExplicitDiscardOnBothBackPaths() = runTest {
        for (experience in UiExperience.entries) {
            val guard = TaskImageNavigationGuard()
            val busy = mutableStateOf(false)
            val actions = mutableListOf<String>()
            var platformBack: (() -> Unit)? = null
            val picker = TaskImagePickerActions(
                pickFromGallery = { busy.value = true }, captureFromCamera = {},
                busy = { busy.value },
                cancel = {
                    busy.value = false
                    actions += "cancel"
                },
            )
            ImageComposeScene(width = 960, height = 950) {
                OpenTasksTheme(uiExperience = experience) {
                    CreateTaskContent(
                        onBack = { actions += "exit" }, currentDate = LocalDate(2026, 3, 10),
                        editTask = testTask(), picker = picker, confirmDiscardPendingImagesOnBack = true,
                        onBackRequestChanged = { _, back -> platformBack = back },
                        onImageGuardChanged = guard::register,
                        onDiscardPendingImages = { actions += "clear" },
                        onSave = { actions += "save" }, onDelete = { actions += "delete" },
                    )
                }
            }.use { scene ->
                scene.render().close()
                scene.clickLabel("Add from gallery")
                val event = NotificationDeepLinkEvent(eventId = "task", accountId = "account", boundaryEpoch = 1L)
                fun deliver() = launch(start = CoroutineStart.UNDISPATCHED) {
                    deliverNotificationEvent(
                        event,
                        handle = {
                            guard.awaitIdle()
                            assertEquals(event, it)
                            actions += "navigate"
                        },
                        consume = {
                            assertEquals(event, it)
                            actions += "consume"
                        },
                    )
                }
                val firstDelivery = deliver()
                assertTrue(firstDelivery.isActive)
                firstDelivery.cancelAndJoin()
                assertTrue(actions.isEmpty())

                val navigation = deliver()
                assertTrue(navigation.isActive)
                val done = if (experience == UiExperience.CLASSIC) "Done" else "Save"
                for (label in listOf(done, "Delete")) {
                    val button = scene.semanticsOwners.flatMap { it.rootSemanticsNode.descendants() }.single {
                        label in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() ||
                            it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { text -> text.text == label }
                    }
                    assertTrue(button.config.contains(SemanticsProperties.Disabled), label)
                }
                scene.clickLabel("Back")
                scene.clickLabel("Cancel")
                testScheduler.runCurrent()
                assertTrue(busy.value)
                assertTrue(navigation.isActive)
                assertTrue(actions.isEmpty())
                requireNotNull(platformBack).invoke()
                scene.render().close()
                scene.clickLabel("Discard")
                assertEquals(listOf("cancel", "clear", "exit"), actions)
                assertFalse(busy.value)
                Snapshot.sendApplyNotifications()
                testScheduler.runCurrent()
                assertTrue(navigation.isCompleted)
                assertEquals(listOf("cancel", "clear", "exit", "navigate", "consume"), actions)
            }
        }
    }

    @Test
    fun dateSheetCloseAndConfirmApplyOnlyTheSelectedTabInBothExperiences() {
        for (experience in UiExperience.entries) {
            val today = LocalDate(2026, 3, 10)
            val original = initialTaskEditorDateState(null, 11, 3, 2026)
            var committed = original
            var reminderEdited = false
            var durationOffsets = "5"
            var duration = false
            var allDay = false
            var confirmations = 0
            val open = mutableStateOf(true)
            var closeLabel = ""
            var clearReminderLabel = ""
            var confirmLabel = ""
            var durationLabel = ""
            var dateLabel = ""
            ImageComposeScene(width = 480, height = 850) {
                OpenTasksTheme(uiExperience = experience) {
                    clearReminderLabel = stringResource(Res.string.clear_reminder)
                    closeLabel = stringResource(Res.string.close)
                    confirmLabel = stringResource(Res.string.confirm)
                    durationLabel = stringResource(Res.string.duration)
                    dateLabel = stringResource(Res.string.date)
                    if (open.value) DateReminderEditor(
                        currentDate = today,
                        initialDate = committed,
                        initialIsAllDay = allDay,
                        initialRecurrence = RecurrenceType.NONE,
                        dateReminders = "",
                        durationReminders = durationOffsets,
                        initialDuration = duration,
                        onDismiss = { open.value = false },
                        onConfirm = { selection, isDuration ->
                            confirmations++
                            reminderEdited = selection.remindersEdited
                            if (isDuration && reminderEdited) durationOffsets = selection.reminders.toRemindersString()
                            committed = selection.date
                            allDay = selection.isAllDay
                            duration = isDuration
                            open.value = false
                        },
                    )
                }
            }.use { scene ->
                scene.render().close()
                fun nodes() = scene.semanticsOwners.flatMap { it.rootSemanticsNode.descendants() }
                fun tapText(label: String) = scene.tap(nodes().first { node ->
                    node.boundsInRoot.width > 0 && node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
                })
                fun tapIcon(label: String) = scene.tap(nodes().single {
                    label in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                })
                fun toggleAllDay() = scene.tap(nodes().single {
                    it.config.getOrNull(SemanticsProperties.ToggleableState) != null
                })
                fun reopen() {
                    open.value = true
                    scene.render().close()
                }

                tapText("12")
                tapText(durationLabel)
                toggleAllDay()
                tapIcon(clearReminderLabel)
                tapIcon(closeLabel)
                assertEquals(0, confirmations)
                assertEquals(original, committed)
                reopen()

                tapIcon(confirmLabel)
                assertEquals(original, committed)
                assertFalse(reminderEdited)
                reopen()

                tapText("13")
                tapText(durationLabel)
                toggleAllDay()
                tapIcon(clearReminderLabel)
                tapIcon(confirmLabel)
                assertEquals(2, confirmations)
                assertTrue(reminderEdited)
                assertEquals("", durationOffsets)
                assertTrue(allDay)
                assertTrue(duration)
                assertEquals(10, committed.selectedDay)
                assertEquals(0, committed.selectedHour)
                assertEquals(17, committed.endHour)

                reopen()
                toggleAllDay()
                tapText(dateLabel)
                tapText("14")
                tapIcon(confirmLabel)
                assertEquals(3, confirmations)
                assertFalse(reminderEdited)
                assertFalse(duration)
                assertFalse(allDay)
                assertEquals(14, committed.selectedDay)
                assertNull(committed.endDeadline)
            }
        }
    }

    @Test
    fun restoredFormRetainsReminderIntentAndNewTaskUsesOnTimeDefault() {
        val task = testTask(id = "restore", title = "Old", deadline = startOfDayLocalMillis(2026, 3, 10))
        val untouched = task.toTaskFormData()
        val edited = untouched.copy(dateReminders = "5", remindersEdited = true)
        var savedValues: Map<String, List<Any?>> = emptyMap()
        fun submit(
            existing: Boolean,
            seed: TaskFormData?,
            registry: SaveableStateRegistry,
        ): TaskFormData {
            return requireNotNull(tapTaskFormDone(task.takeIf { existing }, seed, registry = registry) {
                savedValues = registry.performSave()
            })
        }

        val fresh = submit(false, null, SaveableStateRegistry(null) { true })
        assertEquals("0", fresh.dateReminders)
        for (draft in listOf(untouched, edited)) {
            submit(true, draft, SaveableStateRegistry(null) { true })
            val opposite = if (draft.remindersEdited) untouched else edited
            val restored = submit(true, opposite, SaveableStateRegistry(savedValues) { true })
            assertEquals(draft.remindersEdited, restored.remindersEdited)
            assertEquals(draft.dateReminders, restored.dateReminders)
        }
    }

    @Test
    fun datedRowDispatchesCompletionDateSheetAndClearIndependently() {
        val completed = mutableStateOf(false)
        val actions = mutableListOf<String>()
        var completeLabel = ""
        var incompleteLabel = ""
        var clearLabel = ""
        ImageComposeScene(width = 400, height = 200) {
            OpenTasksTheme {
                completeLabel = stringResource(Res.string.task_mark_complete)
                incompleteLabel = stringResource(Res.string.task_mark_incomplete)
                clearLabel = stringResource(Res.string.clear_date)
                DateReminderRow(
                    selectedDay = 16, selectedMonth = 3, selectedYear = 2026,
                    selectedHour = -1, selectedMinute = 0,
                    selectedReminders = emptySet(), selectedRecurrence = RecurrenceType.NONE,
                    isCompleted = completed.value,
                    onToggleComplete = {
                        completed.value = !completed.value
                        actions += "toggle"
                    },
                    onClearDate = { actions += "clear" },
                    onClick = { actions += "open" },
                )
            }
        }.use { scene ->
            scene.render().close()
            fun nodes() = scene.semanticsOwners.flatMap { it.rootSemanticsNode.descendants() }
            fun labeled(label: String) = nodes().single {
                label in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
            }
            scene.tap(labeled(completeLabel))
            scene.tap(labeled(incompleteLabel))
            scene.tap(nodes().single { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { "16" in it.text }
            })
            scene.tap(labeled(clearLabel))
            assertEquals(listOf("toggle", "toggle", "open", "clear"), actions)
        }
    }


    @Test
    fun reopeningAnEditorSeedsEveryPersistedFormField() {
        val deadline = startOfDayLocalMillis(2026, 8, 12) + (9 * 60 * 60 * 1_000L)
        val endDeadline = deadline + (90 * 60 * 1_000L)
        val task = testTask(
            id = "restore-form",
            title = "Duration task",
            content = "Description",
            deadline = deadline,
            endDeadline = endDeadline,
            recurrenceType = RecurrenceType.MONTHLY,
            categoryId = "work",
            section = "This week",
            status = TaskStatus.DONE,
            priority = TaskPriority.HIGH,
        ).copy(
            subtasks = "subtasks",
            isAllDay = true,
            notifyBeforeValue = 3,
            location = "Room 4",
            url = "https://example.com",
            organizer = "owner@example.com",
            eventStatus = "CONFIRMED",
            attendees = "a@example.com",
            durationReminders = "0,-1",
            dateReminders = "60,0",
        )

        val restored = task.toTaskFormData()

        assertEquals(task.title, restored.title)
        assertEquals(task.content, restored.content)
        assertEquals(task.subtasks, restored.subtasks)
        assertEquals(TaskPriority.HIGH, restored.priority)
        assertEquals(deadline, restored.deadline)
        assertEquals(endDeadline, restored.endDeadline)
        assertTrue(restored.isAllDay)
        assertEquals(3, restored.reminderDays)
        assertEquals(RecurrenceType.MONTHLY, restored.recurrence)
        assertEquals("work", restored.categoryId)
        assertEquals("This week", restored.section)
        assertEquals(TaskStatus.DONE, restored.status)
        assertEquals("Room 4", restored.location)
        assertEquals("https://example.com", restored.url)
        assertEquals("owner@example.com", restored.organizer)
        assertEquals("CONFIRMED", restored.eventStatus)
        assertEquals("a@example.com", restored.attendees)
        assertEquals("0,-1", restored.durationReminders)
        assertEquals("60,0", restored.dateReminders)
        assertFalse(restored.pendingImages.isNotEmpty())
    }

    @Test
    fun titleOnlySavePreservesExactRangeAndInProgressStatus() {
        val deadline = startOfDayLocalMillis(2026, 8, 12) + 9 * MILLIS_PER_HOUR + 12_345L
        val endDeadline = startOfDayLocalMillis(2026, 8, 13) + MILLIS_PER_HOUR + 45 * MILLIS_PER_MINUTE + 987L
        val form = TaskFormData(
            title = "Original",
            content = "Body",
            deadline = deadline,
            endDeadline = endDeadline,
            status = TaskStatus.IN_PROGRESS,
        )
        val dateState = initialTaskEditorDateState(form, 0, 0, 0)

        val saved = assertIs<TaskFormBuildResult.Ready>(
            buildTaskFormDataForSave(
                draft = form.copy(title = "Renamed"),
                dateState = dateState,
                status = TaskStatus.IN_PROGRESS,
            ),
        ).formData

        assertEquals("Renamed", saved.title)
        assertEquals(deadline, saved.deadline)
        assertEquals(endDeadline, saved.endDeadline)
        assertEquals(TaskStatus.IN_PROGRESS, saved.status)
    }

    @Test
    fun movingAnOvernightRangePreservesCivilSpanAndExactWallClockTimes() {
        val deadline = startOfDayLocalMillis(2026, 5, 4) + 22 * MILLIS_PER_HOUR + 15 * MILLIS_PER_MINUTE + 543L
        val endDeadline = startOfDayLocalMillis(2026, 5, 5) + MILLIS_PER_HOUR + 45 * MILLIS_PER_MINUTE + 987L
        val state = initialTaskEditorDateState(
            TaskFormData(title = "Overnight", content = "", deadline = deadline, endDeadline = endDeadline),
            0,
            0,
            0,
        )

        val moved = state.selectDate(day = 31, month = 12, year = 2026)

        assertEquals(
            startOfDayLocalMillis(2026, 12, 31) + 22 * MILLIS_PER_HOUR + 15 * MILLIS_PER_MINUTE + 543L,
            moved.deadline,
        )
        assertEquals(
            startOfDayLocalMillis(2027, 1, 1) + MILLIS_PER_HOUR + 45 * MILLIS_PER_MINUTE + 987L,
            moved.endDeadline,
        )
        assertTrue(moved.isValidRange())

        val confirmedWithoutTimeChanges = moved
            .selectStartTime(moved.selectedHour, moved.selectedMinute)
            .selectEndTime(moved.endHour, moved.endMinute)

        assertEquals(moved, confirmedWithoutTimeChanges)
        assertEquals(1, moved.civilDaySpan)
        assertEquals(
            210,
            durationMinutesForCivilSpan(
                daySpan = moved.civilDaySpan,
                startHour = moved.selectedHour,
                startMinute = moved.selectedMinute,
                endHour = moved.endHour,
                endMinute = moved.endMinute,
            ),
        )
    }

    @Test
    fun movingAMultiDayAllDayRangeUsesCivilDaysAcrossLeapMonth() {
        val state = initialTaskEditorDateState(
            TaskFormData(
                title = "Conference",
                content = "",
                deadline = startOfDayLocalMillis(2025, 12, 30),
                endDeadline = startOfDayLocalMillis(2026, 1, 2),
                isAllDay = true,
            ),
            0,
            0,
            0,
        )

        val moved = state.selectDate(day = 27, month = 2, year = 2024)

        assertEquals(startOfDayLocalMillis(2024, 2, 27), moved.deadline)
        assertEquals(startOfDayLocalMillis(2024, 3, 1), moved.endDeadline)
        assertEquals(3, moved.civilDaySpan)
    }

    @Test
    fun timeEditsKeepTheEstablishedDaySpanAndNewDurationsStaySameDay() {
        val overnight = initialTaskEditorDateState(
            TaskFormData(
                title = "Overnight",
                content = "",
                deadline = startOfDayLocalMillis(2026, 5, 4) + 22 * MILLIS_PER_HOUR,
                endDeadline = startOfDayLocalMillis(2026, 5, 5) + MILLIS_PER_HOUR,
            ),
            0,
            0,
            0,
        )
            .selectStartTime(hour = 23, minute = 30)
            .selectEndTime(hour = 2, minute = 15)

        assertEquals(
            startOfDayLocalMillis(2026, 5, 4) + 23 * MILLIS_PER_HOUR + 30 * MILLIS_PER_MINUTE,
            overnight.deadline,
        )
        assertEquals(
            startOfDayLocalMillis(2026, 5, 5) + 2 * MILLIS_PER_HOUR + 15 * MILLIS_PER_MINUTE,
            overnight.endDeadline,
        )

        val sameDay = initialTaskEditorDateState(null, 4, 5, 2026)
            .selectStartTime(hour = 16, minute = 0)
            .selectEndTime(hour = 17, minute = 0)
        assertTrue(sameDay.isValidRange())
        assertEquals(startOfDayLocalMillis(2026, 5, 4) + 17 * MILLIS_PER_HOUR, sameDay.endDeadline)

        val invalid = sameDay.selectEndTime(hour = 15, minute = 0)
        assertFalse(invalid.isValidRange())
        assertIs<TaskFormBuildResult.InvalidDateRange>(
            buildTaskFormDataForSave(TaskFormData(title = "Invalid", content = ""), invalid, TaskStatus.TODO),
        )
    }

    @Test
    fun clearingADateClearsTheCompleteRange() {
        val state = initialTaskEditorDateState(
            TaskFormData(
                title = "Clear me",
                content = "",
                deadline = startOfDayLocalMillis(2026, 5, 4),
                endDeadline = startOfDayLocalMillis(2026, 5, 6),
            ),
            0,
            0,
            0,
        ).clearDate()

        val saved = assertIs<TaskFormBuildResult.Ready>(
            buildTaskFormDataForSave(TaskFormData(title = "Clear me", content = ""), state, TaskStatus.TODO),
        ).formData

        assertNull(saved.deadline)
        assertNull(saved.endDeadline)
    }

    @Test
    fun completionToggleRestoresTheInitialIncompleteStatus() {
        assertEquals(
            TaskStatus.TODO,
            toggleTaskEditorCompletionStatus(TaskStatus.DONE, TaskStatus.TODO),
        )
        assertEquals(
            TaskStatus.IN_PROGRESS,
            toggleTaskEditorCompletionStatus(TaskStatus.DONE, TaskStatus.IN_PROGRESS),
        )
        assertEquals(
            TaskStatus.TODO,
            toggleTaskEditorCompletionStatus(TaskStatus.DONE, TaskStatus.DONE),
        )
        assertEquals(
            TaskStatus.DONE,
            toggleTaskEditorCompletionStatus(TaskStatus.IN_PROGRESS, TaskStatus.IN_PROGRESS),
        )
    }

    @Test
    fun recurringCompletionRestoresTheEntryStatusAfterTheRetainedDraftBecomesDone() {
        val entryRestoreStatus = taskEditorCompletionRestoreStatus(TaskStatus.IN_PROGRESS)
        val retainedDraftStatus = TaskStatus.DONE

        assertEquals(TaskStatus.DONE, retainedDraftStatus)
        assertEquals(
            TaskStatus.IN_PROGRESS,
            toggleTaskEditorCompletionStatus(TaskStatus.DONE, entryRestoreStatus),
        )
    }

    @Test
    fun dateStateSurvivesSaveableRecreationWithoutLosingPrecision() {
        val original = TaskEditorDateState(
            deadline = startOfDayLocalMillis(2026, 5, 4) + 12_345L,
            endDeadline = startOfDayLocalMillis(2026, 5, 7) + 67_890L,
            pendingStartHour = 8,
            pendingStartMinute = 12,
            pendingEndHour = 17,
            pendingEndMinute = 45,
        )

        val restored = taskEditorDateStateFromSaveableValues(original.toSaveableValues())

        assertEquals(original, restored)
    }
}

internal fun tapTaskFormDone(
    task: Task?,
    seed: TaskFormData?,
    storedRange: StoredTaskRange? = null,
    registry: SaveableStateRegistry = SaveableStateRegistry(null) { true },
    afterTap: () -> Unit = {},
): TaskFormData? {
    var done = ""
    var submitted: TaskFormData? = null
    ImageComposeScene(width = 480, height = 850) {
        CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
            OpenTasksTheme {
                done = stringResource(Res.string.done)
                CreateTaskScreen(
                    onBack = {}, currentDate = LocalDate(2026, 3, 10),
                    initialTitle = "New", editTask = task, storedRange = storedRange,
                    retainedFormData = seed, onSave = { submitted = it },
                )
            }
        }
    }.use { scene ->
        scene.render().close()
        scene.tap(scene.semanticsOwners.flatMap { it.rootSemanticsNode.descendants() }.single {
            done in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        })
        afterTap()
    }
    return submitted
}

private fun ImageComposeScene.tap(node: SemanticsNode) {
    val center = node.boundsInRoot.center
    sendPointerEvent(PointerEventType.Press, center, type = PointerType.Touch)
    sendPointerEvent(PointerEventType.Release, center, type = PointerType.Touch)
    render().close()
}

private fun SemanticsNode.descendants(): List<SemanticsNode> = listOf(this) + children.flatMap { it.descendants() }
