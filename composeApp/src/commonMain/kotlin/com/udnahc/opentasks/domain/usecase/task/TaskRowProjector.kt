package com.udnahc.opentasks.domain.usecase.task

import com.udnahc.opentasks.data.model.Task

enum class TaskDueStyle { LIST, MATRIX }

data class TaskRowTexts(
    val previews: Map<String, String>,
    val dueTexts: Map<String, String>,
)

/** One per serial projection stream. Retain only the previous snapshot's display inputs. */
class TaskRowProjector(
    private val provider: TaskDueTextProvider,
    previewText: (String) -> String = ::taskPreviewText,
) {
    private data class DueText(val deadline: Long?, val text: String)

    private val previews = TaskPreviewCache(previewText)
    private var previous = emptyMap<String, DueText>()
    private var previousStyle: TaskDueStyle? = null
    private var previousContext: String? = null

    suspend fun project(
        tasks: List<Task>,
        style: TaskDueStyle,
        formattingContextKey: String,
        includePreviews: Boolean,
    ): TaskRowTexts {
        val reuse = previousStyle == style && previousContext == formattingContextKey
        val next = mutableMapOf<String, DueText>()
        val labels = tasks.associate { task ->
            val cached = if (reuse) previous[task.id] else null
            val label = if (cached != null && cached.deadline == task.deadline) cached else {
                val text = when (style) {
                    TaskDueStyle.LIST -> provider.listDueText(task)
                    TaskDueStyle.MATRIX -> provider.matrixDueText(task)
                }
                DueText(task.deadline, text)
            }
            next[task.id] = label
            task.id to label.text
        }
        previous = next
        previousStyle = style
        previousContext = formattingContextKey
        return TaskRowTexts(previews.project(if (includePreviews) tasks else emptyList()), labels)
    }
}
