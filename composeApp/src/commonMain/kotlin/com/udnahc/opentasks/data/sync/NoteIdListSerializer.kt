package com.udnahc.opentasks.data.sync

import com.udnahc.opentasks.data.auth.firebaseSegment
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json

internal object NoteIdListSerializer : KSerializer<List<String>> {
    override val descriptor = PrimitiveSerialDescriptor("NoteIdList", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: List<String>) {
        encoder.encodeString(Json.encodeToString(validate(value)))
    }

    override fun deserialize(decoder: Decoder): List<String> =
        validate(Json.decodeFromString<List<String>>(decoder.decodeString()))

    private fun validate(ids: List<String>): List<String> {
        require(ids.distinct().size == ids.size)
        ids.forEach { firebaseSegment(it) }
        return ids
    }
}
