package com.udnahc.opentasks.viewmodel

import com.udnahc.opentasks.data.extensions.localMillisToLocalDate
import com.udnahc.opentasks.data.model.*
import kotlinx.datetime.LocalDate
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.minus

enum class NoteLibraryView { ACTIVE, PINNED, ARCHIVE, RECENT, UNTAGGED, UNFINISHED_TASKS }
data class NoteLibraryFilter(val view: NoteLibraryView = NoteLibraryView.ACTIVE, val tagId: String? = null)
internal data class NoteLibrarySource(
    val items: List<NoteListItem> = emptyList(),
    val unfinishedNoteIds: Set<String> = emptySet(),
    val activeTagIds: Set<String> = emptySet(),
)

private val libraryOrder = compareByDescending<NoteListItem> { it.note.isPinned }
    .thenByDescending { it.note.updatedAt }
    .thenBy { it.note.id }

internal fun noteLibrarySource(items: List<NoteListItem>, links: List<NoteTaskLink>, tags: List<Tag>): NoteLibrarySource {
    val tagsById = tags.filterNot { it.isDeleted }.associateBy { it.id }
    val linksById = links.associateBy { it.sourceNoteId }
    return NoteLibrarySource(
        items.filterNot { it.note.isDeleted }.sortedWith(libraryOrder).map { item ->
            item.copy(
                linkedTaskCount = linksById[item.note.id]?.taskCount ?: 0,
                tagNames = item.note.tagIds.mapNotNull { tagsById[it]?.name }.joinToString(", "),
            )
        },
        links.filter { it.hasUnfinished }.mapTo(mutableSetOf()) { it.sourceNoteId },
        tagsById.keys,
    )
}

internal fun filterNoteLibrary(
    source: NoteLibrarySource,
    query: String,
    filter: NoteLibraryFilter,
    today: LocalDate,
    checkActive: () -> Unit = {},
): List<NoteListItem> {
    val needle = query.trim()
    val recentStart = today.minus(6, DateTimeUnit.DAY)
    return source.items.mapNotNull { item ->
        checkActive()
        val note = item.note
        val inView = when (filter.view) {
            NoteLibraryView.ARCHIVE -> note.isArchived
            NoteLibraryView.ACTIVE -> !note.isArchived
            NoteLibraryView.PINNED -> !note.isArchived && note.isPinned
            NoteLibraryView.RECENT -> !note.isArchived && note.updatedAt != 0L &&
                localMillisToLocalDate(note.updatedAt) in recentStart..today
            NoteLibraryView.UNTAGGED -> !note.isArchived && note.tagIds.none { it in source.activeTagIds }
            NoteLibraryView.UNFINISHED_TASKS -> !note.isArchived && note.id in source.unfinishedNoteIds
        }
        if (!inView || filter.tagId != null && (filter.tagId !in note.tagIds || filter.tagId !in source.activeTagIds)) {
            return@mapNotNull null
        }
        if (needle.isEmpty()) return@mapNotNull item
        val match = item.searchText.indexOf(needle, ignoreCase = true)
        if (match < 0) return@mapNotNull item.takeIf { note.title.contains(needle, ignoreCase = true) }
        val start = (match - 40).coerceAtLeast(0)
        val length = minOf(item.searchText.length - start, maxOf(160, needle.length + 40))
        val excerpt = item.searchText.substring(start, start + length)
        item.copy(previewText = if (start > 0) "…$excerpt" else excerpt)
    }
}

private val scriptOrStyle = Regex("<(script|style)\\b[^>]*>.*?</\\1>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
private val blockBoundary = Regex("<br\\s*/?>|</(?:p|div|li|h[1-6])\\s*>", RegexOption.IGNORE_CASE)
private val htmlTag = Regex("<[^>]*>")
private val htmlEntity = Regex("&(#x[0-9a-fA-F]+|#[0-9]+|amp|lt|gt|quot|apos|nbsp);")
private val whitespace = Regex("\\s+")

/** Readable search text is independent of the abbreviated, Markdown-style card preview. */
internal fun noteSearchText(html: String): String = html
    .replace(scriptOrStyle, "")
    .replace(blockBoundary, " ")
    .replace(htmlTag, "")
    .replace(htmlEntity) { match ->
        when (val entity = match.groupValues[1]) {
            "amp" -> "&"; "lt" -> "<"; "gt" -> ">"; "quot" -> "\""; "apos" -> "'"; "nbsp" -> " "
            else -> {
                val point = if (entity.startsWith("#x")) entity.drop(2).toIntOrNull(16) else entity.drop(1).toIntOrNull()
                when {
                    point == null || point !in 0..0x10ffff || point in 0xd800..0xdfff -> match.value
                    point <= 0xffff -> point.toChar().toString()
                    else -> { val n = point - 0x10000; "${(0xd800 + (n shr 10)).toChar()}${(0xdc00 + (n and 0x3ff)).toChar()}" }
                }
            }
        }
    }.replace(whitespace, " ").trim()

data class NoteEditorContext(val noteId: String? = null, val organization: NoteOrganization = NoteOrganization())
data class NoteReference(val id: String, val title: String, val note: Note?)
data class NoteRelations(
    val context: NoteEditorContext? = null,
    val linked: List<NoteReference> = emptyList(),
    val available: List<NoteReference> = emptyList(),
    val backlinks: List<NoteReference> = emptyList(),
)
internal fun projectNoteRelations(items: List<NoteListItem>, context: NoteEditorContext): NoteRelations {
    val notes = items.map { it.note }.filterNot { it.isDeleted }.associateBy { it.id }
    fun Note.reference() = NoteReference(id, title, this)
    return NoteRelations(
        context = context,
        linked = context.organization.linkedNoteIds.map { id -> notes[id]?.reference() ?: NoteReference(id, "", null) },
        available = notes.values.filter { it.id != context.noteId && it.id !in context.organization.linkedNoteIds }.sortedBy { it.title.lowercase() }.map { it.reference() },
        backlinks = notes.values.filter { context.noteId != null && context.noteId in it.linkedNoteIds }.sortedBy { it.title.lowercase() }.map { it.reference() },
    )
}
