package com.udnahc.opentasks.ui.screens

import com.udnahc.opentasks.viewmodel.ConflictReviewIntent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.use
import com.udnahc.opentasks.data.extensions.computeLocalMillis
import com.udnahc.opentasks.data.model.ThemeMode
import com.udnahc.opentasks.data.model.UiExperience
import com.udnahc.opentasks.domain.action.task.ConflictChoice
import com.udnahc.opentasks.domain.action.task.ConflictField
import com.udnahc.opentasks.domain.action.task.TaskConflict
import com.udnahc.opentasks.testutil.testTask
import com.udnahc.opentasks.ui.theme.OpenTasksTheme
import com.udnahc.opentasks.viewmodel.MainDispatcherRule
import com.udnahc.opentasks.viewmodel.ReviewStore
import kotlinx.datetime.LocalDate
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import com.udnahc.opentasks.viewmodel.SyncStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ConflictReviewSheetTest : MainDispatcherRule(UnconfinedTestDispatcher()) {
    private val task = testTask(title = "Book studio", deadline = computeLocalMillis(2026, 12, 11))
    private val dates = TaskConflict(
        ownerId = "project/owner", generation = 1, revision = 2, original = task,
        mine = task.copy(deadline = computeLocalMillis(2026, 12, 15)),
        synced = task.copy(deadline = computeLocalMillis(2026, 12, 14)),
        fields = setOf(ConflictField.SCHEDULE), deleted = false,
    )

    @Test
    fun bannerOpensSingleComparisonAndLaterPreservesBothChoices() {
        for (experience in UiExperience.entries) {
            val store = ReviewStore(dates)
            val model = store.model()
            ImageComposeScene(width = 380, height = 820) {
                OpenTasksTheme(themeMode = ThemeMode.LIGHT, uiExperience = experience) {
                    LaunchedEffect(model) { model.observe() }
                    val state by model.state.collectAsState()
                    if (state.open) ConflictReviewPanel(state, model) else ConflictReviewBanner(model)
                }
            }.use { scene ->
                scene.render().close()
                scene.render().close()
                scene.clickLabel("Review changes")
                for (label in listOf("Original", "Synced", "Mine", "Due date", "Dec 15 2026 · 9:00 AM")) {
                    assertTrue(scene.showsLabel(label), label)
                }
                scene.clickLabel("Later")
                assertTrue(store.decisions.isEmpty())
                scene.clickLabel("Review changes")
                if (experience == UiExperience.CLASSIC) {
                    scene.clickLabel("Use synced")
                    assertEquals(ConflictChoice.SYNCED, store.decisions.single().choice)
                    assertTrue(scene.showsLabel("Synced selected · Waiting for sync"))
                } else {
                    scene.clickLabel("Use mine")
                    assertEquals(ConflictChoice.MINE, store.decisions.single().choice)
                    assertTrue(scene.showsLabel("Mine selected · Waiting for sync"))
                }
                assertEquals(1, model.state.value.items.size)
            }
        }
    }

    @Test
    fun oversizedProposalStaysUnqueuedAndUseSyncedRemainsAvailableFromTheEditor() {
        val content = dates.copy(
            mine = task.copy(content = "Large proposal"),
            synced = task.copy(content = "Short version"),
            fields = setOf(ConflictField.CONTENT),
        )
        val store = ReviewStore(content).apply { rejectOversizedMine = true }
        val model = store.model()
        ImageComposeScene(width = 420, height = 900) {
            OpenTasksTheme {
                LaunchedEffect(model) { model.observe() }
                val state by model.state.collectAsState()
                if (state.open) ConflictReviewPanel(state, model)
            }
        }.use { scene ->
            scene.render().close()
            model.onIntent(ConflictReviewIntent.OpenTask(task.id))
            scene.render().close()
            scene.render().close()
            assertTrue(scene.showsLabel("Your edit is still open. Resolve the earlier changes here. After they sync, return to the editor and save again."))
            scene.clickLabel("Use mine")
            assertTrue(scene.showsLabel("This change is too large to sync. Choose Later to keep your proposal, or Use synced to discard it and edit a shorter version."))
            assertTrue(store.decisions.isEmpty())
            assertTrue(assertNotNull(model.state.value.selected).pending.isEmpty())
            scene.clickLabel("Use synced")
            assertEquals(ConflictChoice.SYNCED, store.decisions.single().choice)
            assertTrue(scene.showsLabel("Synced selected · Waiting for sync"))
            assertEquals(null, model.state.value.oversizedField)
        }
    }

    @Test
    fun sameTextWithDifferentLinksAndFormattingCanBeInspectedBeforeChoosing() {
        val original = """<a href="https://example.org/second">Details</a>"""
        val synced = """<a href="https://example.org/first">Details</a>"""
        val mine = """<a href="https://example.org/second"><b>Details</b></a>"""
        val content = dates.copy(
            original = task.copy(content = original),
            synced = task.copy(content = synced),
            mine = task.copy(content = mine),
            fields = setOf(ConflictField.CONTENT),
        )
        for (experience in UiExperience.entries) {
            val store = ReviewStore(content)
            val model = store.model()
            val width = if (experience == UiExperience.CLASSIC) 380 else 900
            ImageComposeScene(width = width, height = 900) {
                OpenTasksTheme(uiExperience = experience) {
                    LaunchedEffect(model) { model.observe() }
                    val state by model.state.collectAsState()
                    if (state.open) ConflictReviewPanel(state, model) else ConflictReviewBanner(model)
                }
            }.use { scene ->
                scene.render().close()
                scene.render().close()
                scene.clickLabel("Review changes")
                assertTrue(scene.showsLabel("Details"))
                assertFalse(scene.showsLabel("“$mine”"))
                scene.clickLabel("Inspect formatting and links")
                for (source in listOf(original, synced, mine)) assertTrue(scene.showsLabel("“$source”"))
                scene.clickLabel("Show text preview")
                assertTrue(store.decisions.isEmpty())
                scene.clickLabel("Use mine")
                assertEquals(mine, store.decisions.single().conflict.mine.content)
                assertEquals(ConflictChoice.MINE, store.decisions.single().choice)
            }
        }
    }

    @Test
    fun recoveredFormPrefillsTheCopyAndSubmitsThroughReview() {
        val draft = dates.copy(
            mine = task.copy(title = "Local edit", categoryId = "missing", dateReminders = ""),
            synced = task.copy(isDeleted = true), deleted = true, fields = emptySet(),
        )
        val store = ReviewStore(draft)
        val model = store.model()
        ImageComposeScene(width = 480, height = 900) {
            OpenTasksTheme(themeMode = ThemeMode.LIGHT, uiExperience = UiExperience.CLASSIC) {
                val state by model.state.collectAsState()
                LaunchedEffect(model) { model.observe() }
                val request = state.recovery
                if (state.open) ConflictReviewPanel(state, model)
                else if (request == null) ConflictReviewBanner(model)
                else CreateTaskContent(
                    currentDate = LocalDate(2026, 12, 11),
                    recovery = request.copy,
                    isSaving = state.busy,
                    onBack = { model.onIntent(ConflictReviewIntent.CancelRecovery(request)) },
                    onSave = { model.onIntent(ConflictReviewIntent.SaveRecovery(request, it)) },
                )
            }
        }.use { scene ->
            scene.render().close()
            scene.render().close()
            scene.clickLabel("Review changes")
            scene.clickLabel("Save as new task")
            assertTrue(scene.showsLabel("Inbox"))
            assertTrue(scene.showsLabel("The original list is unavailable. Choose another list or keep Inbox."))
            scene.clickLabel("Done")
            val saved = assertNotNull(store.savedForm)
            assertEquals("Local edit", saved.title)
            assertEquals("", saved.dateReminders)
            assertEquals(task.deadline, saved.deadline)
            assertEquals(1, store.saveAttempts)
            assertTrue(store.rows.value.isEmpty())
        }
    }

    @Test
    fun dismissedBannerLeavesSettingsEntryAndDraftUntilConfirmedDiscard() {
        val titles = dates.copy(
            mine = task.copy(title = "Reserve studio"),
            synced = task.copy(title = "Book recording room"),
            fields = setOf(ConflictField.TITLE),
        )
        val original = testTask(id = "draft", title = "Prepare slides")
        val draft = dates.copy(
            original = original, mine = original.copy(content = "Show the new design"),
            synced = original.copy(isDeleted = true), deleted = true, fields = emptySet(),
        )
        val store = ReviewStore(titles, draft)
        val model = store.model()
        ImageComposeScene(width = 900, height = 1400) {
            OpenTasksTheme(themeMode = ThemeMode.LIGHT, uiExperience = UiExperience.REIMAGINED) {
                val state by model.state.collectAsState()
                if (state.bannerDismissed) {
                    SettingsContent(currentEndpoint = null, syncStatus = SyncStatus.IDLE, onBack = {}, conflictReview = model)
                } else {
                    ConflictReviewBanner(model)
                }
                ConflictReviewSheet(model)
            }
        }.use { scene ->
            scene.render().close()
            scene.render().close()
            scene.clickLabel("Close")
            assertTrue(scene.showsLabel("Sync"))
            assertTrue(scene.showsLabel("2 pending"))
            scene.clickLabel("Review changes")
            scene.clickLabel("Prepare slides")
            assertTrue(scene.showsLabel("Show the new design"))
            scene.clickLabel("Save as new task")
            val recovery = assertNotNull(model.state.value.recovery)
            assertSame(draft, recovery.copy.draft)
            model.onIntent(ConflictReviewIntent.CancelRecovery(recovery))
            scene.render().close()
            scene.clickLabel("Close")
            scene.clickLabel("Review changes")
            scene.clickLabel("Prepare slides")
            scene.clickLabel("Later")
            scene.clickLabel("Prepare slides")
            scene.clickLabel("Discard edit")
            scene.clickLabel("Cancel")
            assertTrue(store.discarded.isEmpty())
            scene.clickLabel("Discard edit")
            scene.clickLabel("Discard")
            assertSame(draft, store.discarded.single())
            assertTrue(scene.showsLabel("1 pending"))
            scene.clickLabel("Book recording room")
            assertTrue(scene.showsLabel("Book studio"))
            assertTrue(scene.showsLabel("Book recording room"))
            assertTrue(scene.showsLabel("Reserve studio"))
            scene.clickLabel("Use synced")
            assertTrue(scene.showsLabel("Synced selected · Waiting for sync"))
            store.rows.value = emptyList()
            scene.render().close()
            scene.render().close()
            assertFalse(scene.showsLabel("Review changes"))
            assertTrue(model.state.value.items.isEmpty())
        }
    }
}

internal fun ImageComposeScene.clickLabel(label: String) {
    val node = nodes().single { it.config.contains(SemanticsActions.OnClick) && it.hasLabel(label) }
    assertTrue(node.config[SemanticsActions.OnClick].action?.invoke() == true, label)
    render().close()
    render().close()
}

internal fun ImageComposeScene.showsLabel(label: String) = nodes().any { it.hasLabel(label) }

private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { it.rootSemanticsNode.descendants() }

private fun SemanticsNode.descendants(): List<SemanticsNode> = listOf(this) + children.flatMap { it.descendants() }

private fun SemanticsNode.hasLabel(label: String): Boolean =
    config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } ||
        config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains(label)
