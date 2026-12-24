package com.udnahc.opentasks.data.model

import com.udnahc.opentasks.data.extensions.uuid4
import com.udnahc.opentasks.data.sync.hasDuplicateJsonObjectKeys
import com.udnahc.opentasks.data.sync.isSyncBlank
import com.udnahc.opentasks.data.sync.isSyncWhitespace
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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

internal sealed interface SubtaskDecodeResult {
    data class Valid(val items: List<SubtaskItem>) : SubtaskDecodeResult
    data class Malformed(val raw: String) : SubtaskDecodeResult
}

private val exactSubtaskKeys = setOf("id", "text", "isChecked")

/**
 * Strict editor-mutation decoder: validates the exact synced checklist schema
 * (`id`, `text`, `isChecked` with exact scalar types, non-blank unique IDs, and
 * non-blank row text) so structurally malformed, forward-compatible, or duplicate-ID
 * checklists are preserved untouched instead of normalized destructively.
 */
internal fun String.decodeSubtaskItems(): SubtaskDecodeResult {
    if (isBlank()) return SubtaskDecodeResult.Valid(emptyList())
    if (hasDuplicateJsonObjectKeys(this)) return SubtaskDecodeResult.Malformed(this)
    return try {
        val array = Json.parseToJsonElement(this).jsonArray
        val seenIds = mutableSetOf<String>()
        val items = array.map { element ->
            val obj = element.jsonObject
            if (obj.keys != exactSubtaskKeys) return SubtaskDecodeResult.Malformed(this)
            val idPrimitive = obj.getValue("id").jsonPrimitive
            val textPrimitive = obj.getValue("text").jsonPrimitive
            val checkedPrimitive = obj.getValue("isChecked").jsonPrimitive
            if (!idPrimitive.isString || !textPrimitive.isString || checkedPrimitive.isString) {
                return SubtaskDecodeResult.Malformed(this)
            }
            val id = idPrimitive.content
            val text = textPrimitive.content
            val isChecked = checkedPrimitive.booleanOrNull ?: return SubtaskDecodeResult.Malformed(this)
            if (id.isSyncBlank() || !seenIds.add(id) || text.isSyncBlank()) {
                return SubtaskDecodeResult.Malformed(this)
            }
            SubtaskItem(id = id, text = text, isChecked = isChecked)
        }
        SubtaskDecodeResult.Valid(items)
    } catch (_: Exception) {
        log.w { "Failed to parse stored subtask data" }
        SubtaskDecodeResult.Malformed(this)
    }
}

/** Tolerant display-only decoder retained for read-only previews and legacy display paths. */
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
    val cleaned = filter { !it.text.isSyncBlank() }
        .map { it.copy(text = it.text.trim { ch -> ch.isSyncWhitespace() }) }
    return if (cleaned.isEmpty()) "" else subtaskJson.encodeToString(cleaned)
}

private fun List<SubtaskItem>.nonBlankRows(): List<SubtaskItem> =
    filter { !it.text.isSyncBlank() }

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
