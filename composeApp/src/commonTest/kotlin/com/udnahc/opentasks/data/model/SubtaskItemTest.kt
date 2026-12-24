package com.udnahc.opentasks.data.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SubtaskItemTest {
    @Test
    fun deletingEitherDuplicatePreservesTheOtherIdentityAndCheck() {
        val first = SubtaskItem("A", "Repeat", true)
        val middle = SubtaskItem("B", "Keep", false)
        val last = SubtaskItem("C", "Repeat", false)
        val rows = listOf(first, middle, last)

        assertEquals(listOf(middle, last), rows.reconcileChecklist("Keep\nRepeat"))
        assertEquals(listOf(first, middle), rows.reconcileChecklist("Repeat\nKeep"))

        for (blank in listOf("", " \t ")) {
            for (index in 0..rows.size) {
                val draft = rows.toMutableList().apply { add(index, SubtaskItem("D", blank)) }
                assertEquals(rows.checklistText(), draft.checklistText())
                assertEquals(listOf(middle, last), draft.reconcileChecklist("Keep\nRepeat"))
                assertEquals(listOf(first, middle), draft.reconcileChecklist("Repeat\nKeep"))
            }
        }
    }

    @Test
    fun editingTheFirstDuplicateAndAppendingKeepsTheUncheckedThirdRow() {
        val rows = listOf(
            SubtaskItem("A", "Repeat", true),
            SubtaskItem("B", "Keep", false),
            SubtaskItem("C", "Repeat", false),
        )

        val changed = rows.reconcileChecklist("Edited\nKeep\nRepeat\nNew")

        assertEquals("C", changed[2].id)
        assertFalse(changed[2].isChecked)
    }

    @Test
    fun prependingRowsAndEditingTheEndPreservesDuplicateOrderAndChecks() {
        val rows = listOf(
            SubtaskItem("A", "Repeat", true),
            SubtaskItem("B", "Keep", false),
            SubtaskItem("C", "Repeat", false),
            SubtaskItem("D", "End", false),
        )

        val changed = rows.reconcileChecklist("First\nSecond\nRepeat\nKeep\nRepeat\nEdited")
        val surviving = changed.subList(2, 5)

        assertEquals(listOf("A", "B", "C"), surviving.map { it.id })
        assertEquals(listOf(true, false, false), surviving.map { it.isChecked })
    }

    @Test
    fun switchingModesPreservesDuplicateRowsAndDropsOnlyRemovedOrReplacedLines() {
        val first = SubtaskItem("first", "Repeat", true)
        val second = SubtaskItem("second", "Repeat")
        val keep = SubtaskItem("keep", "Keep", true)
        val original = listOf(first, SubtaskItem("remove", "Old", true), second, keep)
        assertEquals(original, original.reconcileChecklist(original.checklistText()))

        val changed = original.reconcileChecklist("Keep\nRepeat\nNew\nRepeat")
        assertEquals(listOf(keep, first, second), changed.filter { it.text != "New" })
        assertEquals(second, listOf(first, second).reconcileChecklist("Edited\nRepeat").last())
        assertFalse(changed[2].isChecked)
        assertTrue(changed[2].id !in original.map { it.id })
        assertEquals("", changed.reconcileChecklist("").toSubtasksJson())
    }

    @Test
    fun codecUsesStableSchemaOrderAndDefaults() {
        val item = SubtaskItem(id = "subtask-id", text = "Keep")

        assertEquals(
            """[{"id":"subtask-id","text":"Keep","isChecked":false}]""",
            listOf(item).toSubtasksJson(),
        )
        assertTrue(SubtaskItem().id.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")))

        val decodedWithDefaults = """[{"text":"From defaults"}]""".toSubtaskItems().single()
        assertEquals("From defaults", decodedWithDefaults.text)
        assertFalse(decodedWithDefaults.isChecked)
        assertTrue(decodedWithDefaults.id.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")))
    }

    @Test
    fun encodingTrimsSavedTextAndDropsBlankRows() {
        val encoded = listOf(
            SubtaskItem(id = "blank", text = " \t "),
            SubtaskItem(id = "keep", text = "  Keep me  "),
            SubtaskItem(id = "done", text = " Done ", isChecked = true),
        ).toSubtasksJson()

        assertEquals(
            """[{"id":"keep","text":"Keep me","isChecked":false},{"id":"done","text":"Done","isChecked":true}]""",
            encoded,
        )
        assertEquals("", emptyList<SubtaskItem>().toSubtasksJson())
        assertEquals("", listOf(SubtaskItem(id = "blank", text = " ")).toSubtasksJson())
    }

    @Test
    fun decodingPreservesValidFieldsAndFiltersBlankRowsWithoutNormalizingText() {
        val decoded =
            """[{"id":"blank","text":"  ","isChecked":false},{"id":"keep","text":"  Preserve spacing  ","isChecked":true,"unknown":"ignored"}]"""
                .toSubtaskItems()

        assertEquals(
            listOf(SubtaskItem(id = "keep", text = "  Preserve spacing  ", isChecked = true)),
            decoded,
        )
    }

    @Test
    fun decodingBlankAndMalformedValuesFallsBackToAnEmptyList() {
        assertEquals(emptyList(), "".toSubtaskItems())
        assertEquals(emptyList(), "   ".toSubtaskItems())
        assertEquals(emptyList(), "not json".toSubtaskItems())
        assertEquals(emptyList(), """{"id":"not-an-array"}""".toSubtaskItems())
        assertEquals(SubtaskDecodeResult.Valid(emptyList()), "".decodeSubtaskItems())
        assertEquals(SubtaskDecodeResult.Valid(emptyList()), "   ".decodeSubtaskItems())
        assertEquals(SubtaskDecodeResult.Malformed("not json"), "not json".decodeSubtaskItems())
        assertEquals(
            SubtaskDecodeResult.Malformed("""{"id":"not-an-array"}"""),
            """{"id":"not-an-array"}""".decodeSubtaskItems(),
        )
        val withUnknownField = """[{"id":"x","text":"Buy","isChecked":true,"future":7}]"""
        assertEquals(SubtaskDecodeResult.Malformed(withUnknownField), withUnknownField.decodeSubtaskItems())
        val withMissingField = """[{"id":"x","text":"Buy"}]"""
        assertEquals(SubtaskDecodeResult.Malformed(withMissingField), withMissingField.decodeSubtaskItems())
        val withDuplicateIds = """[{"id":"dup","text":"A","isChecked":false},{"id":"dup","text":"B","isChecked":true}]"""
        assertEquals(SubtaskDecodeResult.Malformed(withDuplicateIds), withDuplicateIds.decodeSubtaskItems())
    }
}
