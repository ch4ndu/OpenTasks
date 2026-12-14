package com.udnahc.opentasks.data.sync

import com.udnahc.opentasks.data.auth.FirebaseException
import com.udnahc.opentasks.data.sync.records.*
import com.udnahc.opentasks.testutil.testNote
import kotlinx.serialization.json.*
import kotlin.test.*

class NoteOrganizationPayloadTest {
    @Test
    fun organizationRoundTripsAndClearedValuesAreExplicit() {
        val note = testNote().copy(isPinned = true, isArchived = true,
            tagIds = listOf("work", "personal"), linkedNoteIds = listOf("other"))
        val fields = note.toNoteRecord().fields(NoteRecord.serializer())
        assertEquals(JsonPrimitive("""["work","personal"]"""), fields["tagIds"])
        val restored = FirebaseRecord(note.id, "time", 1, "op", "time", fields).decode(NoteRecord.serializer())
        assertEquals(note.copy(isSynced = true), restored.toNote())
        val cleared = testNote().toNoteRecord().fields(NoteRecord.serializer())
        assertEquals(JsonPrimitive(false), cleared["isArchived"])
        assertEquals(JsonPrimitive("[]"), cleared["tagIds"])
    }

    @Test
    fun incompleteOrMalformedRemoteOrganizationFailsClosed() {
        val note = testNote()
        val raw = note.toNoteRecord().fields(NoteRecord.serializer())
        fun decode(body: Map<String, JsonPrimitive>) =
            FirebaseRecord(note.id, "time", 1, "op", "time", body).decode(NoteRecord.serializer())
        assertFailsWith<FirebaseException> { decode(raw - "isArchived") }
        listOf(JsonNull, JsonPrimitive("[1]"), JsonPrimitive("""["a","a"]"""), JsonPrimitive("""[""]"""),
            JsonPrimitive("""["a/b"]"""), JsonPrimitive("{}"), JsonPrimitive(false)).forEach { invalid ->
            assertFailsWith<FirebaseException> { decode(raw + ("tagIds" to invalid)) }
        }
    }
}
