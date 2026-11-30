package com.ridehailing.backend

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlin.math.floor

/**
 * JSON Schema `type: integer` accepts 1.0 - a number with zero fractional part IS an
 * integer instance - but kotlinx.serialization refuses a float-encoded Long out of the
 * box, so a schema-valid request died 400 invalid_body before validation ever ran
 * (ST202, api-contract run 46431861092 on e35b133, Test Case B54GPm:
 * PATCH /v1/admin/users/{id} {"banDurationMinutes": 1.0, "status": "ACTIVE"}).
 *
 * Contract rule (pinned r48e): schema-valid requests must never 400. This serializer
 * accepts float-encoded integers (1.0 -> 1) for the wire-level Long fields it decorates
 * and keeps rejecting true fractions (1.5 -> SerializationException -> 400 invalid_body,
 * which is fine: a fractional value violates `type: integer` so it is schema-invalid).
 * Doubles outside the exact-integer range (+-2^53) are refused rather than lossily
 * truncated - the openapi bounds every decorated field well inside that window.
 *
 * Adopt it on wire DTO Long fields that the contract fuzz can reach; internal services
 * keep plain Long.
 */
object FloatCoercingLongSerializer : KSerializer<Long> {
    override val descriptor = PrimitiveSerialDescriptor("float-coercing-long", PrimitiveKind.LONG)

    override fun deserialize(decoder: Decoder): Long {
        val jsonDecoder = decoder as? JsonDecoder ?: return decoder.decodeLong()
        val primitive = jsonDecoder.decodeJsonElement() as? JsonPrimitive
            ?: throw SerializationException("Expected a JSON number")
        primitive.longOrNull?.let { return it }
        val asDouble = primitive.doubleOrNull
            ?: throw SerializationException("Expected a JSON number")
        val exact = asDouble == floor(asDouble) && asDouble.isFinite() &&
            asDouble >= -9.007199254740992E15 && asDouble <= 9.007199254740992E15
        if (!exact) throw SerializationException("Expected an integer, got $asDouble")
        return asDouble.toLong()
    }

    override fun serialize(encoder: Encoder, value: Long) = encoder.encodeLong(value)
}
