package com.homycdev.baton.data.net

import com.homycdev.baton.data.protocol.ApprovalRequestedEvent
import com.homycdev.baton.data.protocol.ApprovalResolvedEvent
import com.homycdev.baton.data.protocol.BatonJson
import com.homycdev.baton.data.protocol.Events
import com.homycdev.baton.data.protocol.ItemDeltaEvent
import com.homycdev.baton.data.protocol.ItemEvent
import com.homycdev.baton.data.protocol.MachineUpdatedEvent
import com.homycdev.baton.data.protocol.Notice
import com.homycdev.baton.data.protocol.RequestFrame
import com.homycdev.baton.data.protocol.SessionRemovedEvent
import com.homycdev.baton.data.protocol.SessionUpdatedEvent
import com.homycdev.baton.data.protocol.SettingsUpdatedEvent
import com.homycdev.baton.data.repo.BatonException
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** Client-side error code: the computer isn't connected (not a bridge error code). */
internal const val ERROR_OFFLINE = "offline"

internal val EmptyParams: JsonElement = JsonObject(emptyMap())

/** A frame from the bridge, decoded on the socket's reader thread. */
internal sealed interface Inbound {
    /** `res`: [value] is already decoded with the pending request's deserializer. */
    class Response(val id: String, val value: Any?, val error: BatonException?) : Inbound

    /** `evt`: [payload] is the typed event data, or null for unknown/undecodable events. */
    class Event(val name: String, val seq: Long?, val payload: Any?) : Inbound

    class Closed(val code: Int, val reason: String) : Inbound

    class Failure(val cause: Throwable, val httpCode: Int?) : Inbound
}

internal fun encodeRequest(id: String, method: String, params: JsonElement): String =
    BatonJson.encodeToString(RequestFrame.serializer(), RequestFrame(id = id, method = method, params = params))

internal fun <T> decodeResult(deserializer: DeserializationStrategy<T>, element: JsonElement?): T =
    BatonJson.decodeFromJsonElement(deserializer, element ?: EmptyParams)

/** Typed event payload, or null if the event is unknown or malformed (ignored, never fatal). */
internal fun decodeEventPayload(name: String, data: JsonElement?): Any? {
    if (data == null) return null
    return try {
        when (name) {
            Events.SESSION_UPDATED -> BatonJson.decodeFromJsonElement(SessionUpdatedEvent.serializer(), data)
            Events.SESSION_REMOVED -> BatonJson.decodeFromJsonElement(SessionRemovedEvent.serializer(), data)
            Events.ITEM_ADDED, Events.ITEM_UPDATED -> BatonJson.decodeFromJsonElement(ItemEvent.serializer(), data)
            Events.ITEM_DELTA -> BatonJson.decodeFromJsonElement(ItemDeltaEvent.serializer(), data)
            Events.APPROVAL_REQUESTED -> BatonJson.decodeFromJsonElement(ApprovalRequestedEvent.serializer(), data)
            Events.APPROVAL_RESOLVED -> BatonJson.decodeFromJsonElement(ApprovalResolvedEvent.serializer(), data)
            Events.NOTICE -> BatonJson.decodeFromJsonElement(Notice.serializer(), data)
            Events.SETTINGS_UPDATED -> BatonJson.decodeFromJsonElement(SettingsUpdatedEvent.serializer(), data)
            Events.MACHINE_UPDATED -> BatonJson.decodeFromJsonElement(MachineUpdatedEvent.serializer(), data)
            else -> null
        }
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
}
