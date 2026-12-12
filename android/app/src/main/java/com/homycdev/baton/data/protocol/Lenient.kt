package com.homycdev.baton.data.protocol

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/*
 * Tolerant decoding for values that come from a bridge. A computer must never become unreachable
 * because one field of one session is slightly off: bridges up to 0.1.0 could send a file's
 * fractional mtime (1796963111794.561) as a timestamp, which strict Long decoding rejects, and that
 * failed the whole hello. Numbers are now truncated, and list elements that still fail are dropped.
 */

/** A whole number on the wire (milliseconds, counts, sizes). Fractional values are truncated. */
typealias WireLong = @Serializable(with = LenientLongSerializer::class) Long

/** A small whole number on the wire. Fractional values are truncated; out-of-range values saturate. */
typealias WireInt = @Serializable(with = LenientIntSerializer::class) Int

private fun JsonDecoder.decodeNumber(kind: String): Double? {
    val primitive = decodeJsonElement().jsonPrimitive
    primitive.longOrNull?.let { return it.toDouble() }
    val value = primitive.doubleOrNull ?: throw SerializationException("Expected $kind, got '${primitive.content.take(24)}'")
    if (value.isNaN()) throw SerializationException("Expected $kind, got NaN")
    return value
}

object LenientLongSerializer : KSerializer<Long> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("baton.WireLong", PrimitiveKind.LONG)

    override fun serialize(encoder: Encoder, value: Long) = encoder.encodeLong(value)

    override fun deserialize(decoder: Decoder): Long {
        if (decoder !is JsonDecoder) return decoder.decodeLong()
        // Exact integers keep full 64-bit precision; only fractional input goes through Double.
        val element = decoder.decodeJsonElement().jsonPrimitive
        element.longOrNull?.let { return it }
        val value = element.doubleOrNull ?: throw SerializationException("Expected a number, got '${element.content.take(24)}'")
        if (value.isNaN()) throw SerializationException("Expected a number, got NaN")
        return value.toLong()
    }
}

object LenientIntSerializer : KSerializer<Int> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("baton.WireInt", PrimitiveKind.INT)

    override fun serialize(encoder: Encoder, value: Int) = encoder.encodeInt(value)

    override fun deserialize(decoder: Decoder): Int {
        if (decoder !is JsonDecoder) return decoder.decodeInt()
        return decoder.decodeNumber("a number")!!.toInt()
    }
}

/**
 * A list that decodes element by element and drops elements that fail, so one malformed session,
 * item or approval costs only itself. Encoding is unchanged. Any runtime failure counts: the tree
 * decoder can also fail with other exceptions (a primitive read from an object throws
 * IndexOutOfBoundsException), and none of them may take the whole hello down.
 */
open class SkippingListSerializer<T>(private val element: KSerializer<T>) : KSerializer<List<T>> {
    private val delegate = ListSerializer(element)
    override val descriptor: SerialDescriptor = delegate.descriptor

    override fun serialize(encoder: Encoder, value: List<T>) = delegate.serialize(encoder, value)

    override fun deserialize(decoder: Decoder): List<T> {
        if (decoder !is JsonDecoder) return delegate.deserialize(decoder)
        val array = decoder.decodeJsonElement() as? JsonArray ?: return emptyList()
        return array.mapNotNull { node ->
            try {
                decoder.json.decodeFromJsonElement(element, node)
            } catch (_: RuntimeException) {
                null
            }
        }
    }
}

object SessionListSerializer : SkippingListSerializer<Session>(Session.serializer())
object ApprovalListSerializer : SkippingListSerializer<Approval>(Approval.serializer())
object TranscriptItemListSerializer : SkippingListSerializer<TranscriptItem>(TranscriptItem.serializer())
object ProjectListSerializer : SkippingListSerializer<Project>(Project.serializer())

/** Addresses (MachineInfo.hosts): JSON strings only; anything else in the list is dropped. */
object HostListSerializer : KSerializer<List<String>> {
    private val delegate = ListSerializer(String.serializer())
    override val descriptor: SerialDescriptor = delegate.descriptor

    override fun serialize(encoder: Encoder, value: List<String>) = delegate.serialize(encoder, value)

    override fun deserialize(decoder: Decoder): List<String> {
        if (decoder !is JsonDecoder) return delegate.deserialize(decoder)
        val array = decoder.decodeJsonElement() as? JsonArray ?: return emptyList()
        return array.mapNotNull { node -> (node as? JsonPrimitive)?.takeIf { it.isString }?.content }
    }
}
