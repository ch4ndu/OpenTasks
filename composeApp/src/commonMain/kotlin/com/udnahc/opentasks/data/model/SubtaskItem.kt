package com.udnahc.opentasks.data.model

import com.udnahc.opentasks.data.extensions.uuid4
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.lighthousegames.logging.logging

private val log = logging("SubtaskItem")

@Serializable
data class SubtaskItem(
    val id: String = uuid4(),
    val text: String = "",
    val isChecked: Boolean = false,
)

private val subtaskJson = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
}

internal fun String.toSubtaskItems(): List<SubtaskItem> {
    if (isBlank()) return emptyList()
    return runCatching { subtaskJson.decodeFromString<List<SubtaskItem>>(this) }
        .getOrElse {
            log.w { "Failed to parse stored subtask data" }
            emptyList()
        }
        .filter { it.text.isNotBlank() }
}

internal fun List<SubtaskItem>.toSubtasksJson(): String {
    val cleaned = filter { it.text.isNotBlank() }
        .map { it.copy(text = it.text.trim()) }
    return if (cleaned.isEmpty()) "" else subtaskJson.encodeToString(cleaned)
}

private fun List<SubtaskItem>.nonBlankRows(): List<SubtaskItem> =
    filter { it.text.isNotBlank() }

internal fun List<SubtaskItem>.checklistText(): String =
    nonBlankRows().joinToString("\n") { it.text }

internal fun List<SubtaskItem>.reconcileChecklist(text: String): List<SubtaskItem> {
    val rows = nonBlankRows()
    val lines = text.lines().filter { it.isNotBlank() }
    // Reserve both unchanged ends before a deleted duplicate can claim a surviving row.
    val shared = minOf(rows.size, lines.size)
    var prefix = 0
    while (prefix < shared && rows[prefix].text == lines[prefix]) prefix++
    var suffix = 0
    while (suffix < shared - prefix && rows[rows.lastIndex - suffix].text == lines[lines.lastIndex - suffix]) suffix++

    val oldByText = (prefix until rows.size - suffix).groupBy { rows[it].text }
    val newByText = (prefix until lines.size - suffix).groupBy { lines[it] }
    val matches = arrayOfNulls<SubtaskItem>(lines.size)
    for ((line, oldPositions) in oldByText) {
        val newPositions = newByText[line] ?: continue
        val sources = oldPositions.alignOccurrences(newPositions)
        val targets = newPositions.alignOccurrences(oldPositions)
        for (i in sources.indices) matches[targets[i]] = rows[sources[i]]
    }
    return lines.mapIndexed { index, line ->
        when {
            index < prefix -> rows[index]
            index >= lines.size - suffix -> rows[rows.size - (lines.size - index)]
            else -> matches[index] ?: SubtaskItem(text = line)
        }
    }.ifEmpty { listOf(SubtaskItem()) }
}

private fun List<Int>.alignOccurrences(other: List<Int>): List<Int> {
    if (size <= other.size) return this
    val rankByPosition = withIndex().associate { (rank, position) -> position to rank }
    var next = 0
    return other.mapIndexed { rank, position ->
        // Skip surplus occurrences for an exact position only if all later rows still fit in order.
        val last = size - other.size + rank
        val samePosition = rankByPosition[position]
        if (samePosition != null && samePosition in next..last) next = samePosition
        this[next++]
    }
}
