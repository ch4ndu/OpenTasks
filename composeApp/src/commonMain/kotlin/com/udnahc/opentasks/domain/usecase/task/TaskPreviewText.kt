package com.udnahc.opentasks.domain.usecase.task

import com.udnahc.opentasks.data.model.Task
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow

private val HTML_TAG_REGEX = Regex("<[^>]*>")
private val WHITESPACE_REGEX = Regex("\\s+")

fun taskPreviewText(html: String): String =
    html
        .replace(HTML_TAG_REGEX, " ")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace(WHITESPACE_REGEX, " ")
        .trim()

fun taskPreviewTextById(tasks: List<Task>): Map<String, String> =
    tasks.associate { task -> task.id to taskPreviewText(task.content) }

internal class TaskPreviewCache(private val parse: (String) -> String) {
    private data class Preview(val html: String, val text: String)

    private var previous = emptyMap<String, Preview>()

    fun project(tasks: List<Task>): Map<String, String> {
        val next = mutableMapOf<String, Preview>()
        val texts = tasks.associate { task ->
            val preview = previous[task.id]?.takeIf { it.html == task.content }
                ?: Preview(task.content, parse(task.content))
            next[task.id] = preview
            task.id to preview.text
        }
        previous = next
        return texts
    }
}

fun Flow<List<Task>>.taskPreviewTexts(): Flow<Map<String, String>> = flow {
    val cache = TaskPreviewCache(::taskPreviewText)
    collect { tasks -> emit(cache.project(tasks)) }
}.distinctUntilChanged()
