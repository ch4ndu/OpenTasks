package com.udnahc.opentasks.ui.preview

import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.tooling.preview.Preview
import com.udnahc.opentasks.data.model.SyncOwner
import com.udnahc.opentasks.data.model.Task
import com.udnahc.opentasks.data.model.TaskReview
import com.udnahc.opentasks.data.model.ThemeMode
import com.udnahc.opentasks.data.model.UiExperience
import com.udnahc.opentasks.domain.action.task.ConflictField
import com.udnahc.opentasks.domain.action.task.TaskConflict
import com.udnahc.opentasks.ui.screens.ConflictReviewContent
import com.udnahc.opentasks.ui.theme.OpenTasksTheme
import com.udnahc.opentasks.viewmodel.ConflictReviewState
import com.udnahc.opentasks.viewmodel.ReviewField
import com.udnahc.opentasks.viewmodel.ReviewItem
import com.udnahc.opentasks.viewmodel.ReviewValue

@Preview(name = "Classic · due date", widthDp = 360, heightDp = 720)
@Composable
private fun ClassicReviewPreview() = ReviewPreview(UiExperience.CLASSIC, deleted = false)

@Preview(name = "Reimagined · wide comparison", widthDp = 840, heightDp = 640)
@Composable
private fun WideReviewPreview() = ReviewPreview(UiExperience.REIMAGINED, deleted = false)

@Preview(name = "Reimagined · deleted task", widthDp = 360, heightDp = 640)
@Composable
private fun DeletedReviewPreview() = ReviewPreview(UiExperience.REIMAGINED, deleted = true)

@Composable
private fun ReviewPreview(experience: UiExperience, deleted: Boolean) {
    val state = remember(deleted) { previewReview(deleted) }
    OpenTasksTheme(uiExperience = experience, themeMode = if (deleted) ThemeMode.DARK else ThemeMode.LIGHT) {
        Surface {
            ConflictReviewContent(
                state, onClose = {}, onRetry = {}, onBack = {}, onSelect = {},
                onChoose = { _, _, _ -> }, onLater = { _, _ -> }, onSaveAsNew = {}, onRequestDiscard = {},
            )
        }
    }
}

private fun previewReview(deleted: Boolean): ConflictReviewState {
    val original = Task(
        id = "sample", title = "Book the studio", content = "Ask about lighting",
        deadline = 1_797_066_000_000L,
    )
    val conflict = TaskConflict(
        ownerId = "preview/user", generation = 1, revision = 2, original = original,
        mine = original.copy(deadline = 1_797_411_600_000L, dateReminders = "30"),
        synced = original.copy(deadline = 1_797_325_200_000L, isDeleted = deleted),
        fields = setOf(ConflictField.SCHEDULE), deleted = deleted,
    )
    val item = ReviewItem(TaskReview(SyncOwner("preview", "user", 1), conflict))
    val date = ReviewField(
        ConflictField.SCHEDULE, listOf(ReviewValue("Fri, Dec 11")), listOf(ReviewValue("Mon, Dec 14")),
        listOf(ReviewValue("Tue, Dec 15"), ReviewValue("30 min before")),
    )
    return ConflictReviewState(items = listOf(item), selected = item, visibleFields = listOf(date), open = true)
}
