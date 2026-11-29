package com.example.data.websocket

import org.json.JSONObject
import java.util.UUID

enum class WsConnectionState(val label: String) {
    CONNECTED("Live"),
    CONNECTING("Connecting"),
    RECONNECTING("Reconnecting"),
    OFFLINE("Offline"),
    LOCAL_SYNC("Real-Time Local")
}

object WsEventType {
    const val AUTH_RESUME = "auth_resume"
    const val SYNC_REQUEST = "sync_request"
    const val SYNC_SNAPSHOT = "sync_snapshot"

    const val MESSAGE_SEND = "message_send"
    const val MESSAGE_DELIVERED = "message_delivered"
    const val MESSAGE_DELETE = "message_delete"
    const val MESSAGE_RECEIPT = "message_receipt"

    const val TYPING_STATUS = "typing_status"
    const val USER_PRESENCE = "user_presence"

    const val PROFILE_UPDATE = "profile_update"
    const val PRIVACY_UPDATE = "privacy_update"
    const val SETTINGS_SYNC = "settings_sync"
    const val PASSWORD_CHANGE = "password_change"

    const val CONTACT_ADD = "contact_add"
    const val CHAT_STATE_UPDATE = "chat_state_update"
    const val CHAT_CLEAR = "chat_clear"
    const val CHAT_DELETE = "chat_delete"

    const val STORY_POST = "story_post"
    const val STORY_VIEW = "story_view"
    const val STORY_REACT = "story_react"
    const val STORY_DELETE = "story_delete"

    const val MODERATION_REPORT = "moderation_report"
    const val MODERATION_APPEAL = "moderation_appeal"
    const val MODERATION_ACTION = "moderation_action"
    const val MODERATION_ALERT = "moderation_alert"

    const val FEATURE_EVENT = "feature_event"
}

data class WsEnvelope(
    val type: String,
    val userId: String = "",
    val payload: JSONObject = JSONObject(),
    val id: String = UUID.randomUUID().toString(),
    val timestampMs: Long = System.currentTimeMillis(),
    val featureKey: String = ""
) {
    fun toJsonString(): String {
        val root = JSONObject().apply {
            put("id", id)
            put("type", type)
            put("action", type)
            put("event", type)
            put("userId", userId)
            put("timestampMs", timestampMs)
            if (featureKey.isNotBlank()) put("featureKey", featureKey)
            put("payload", payload)
        }
        // Promote primary routing keys to the root level for servers expecting flat envelopes
        val senderUser = payload.optString("senderUserId").ifBlank { userId }
        val senderHandle = payload.optString("senderUsername", "")
        val recipientUser = payload.optString("recipientUserId", "")
        val recipientHandle = payload.optString("recipientUsername", "")
        val text = payload.optString("text", "")
        val roomId = payload.optString("roomId").ifBlank {
            if (senderHandle.isNotBlank() && recipientHandle.isNotBlank()) {
                val minH = if (senderHandle < recipientHandle) senderHandle else recipientHandle
                val maxH = if (senderHandle < recipientHandle) recipientHandle else senderHandle
                "room_${minH}_${maxH}"
            } else ""
        }
        if (senderUser.isNotBlank()) root.put("senderUserId", senderUser)
        if (senderHandle.isNotBlank()) {
            root.put("senderUsername", senderHandle)
            root.put("from", senderHandle)
            root.put("sender", senderHandle)
        }
        if (recipientUser.isNotBlank()) {
            root.put("recipientUserId", recipientUser)
            root.put("to", recipientUser)
        }
        if (recipientHandle.isNotBlank()) {
            root.put("recipientUsername", recipientHandle)
            root.put("target", recipientHandle)
            root.put("recipient", recipientHandle)
        }
        if (text.isNotBlank()) root.put("text", text)
        if (roomId.isNotBlank()) {
            root.put("roomId", roomId)
            root.put("room", roomId)
        }
        return root.toString()
    }

    companion object {
        fun fromJsonString(raw: String): WsEnvelope? {
            if (raw.isBlank()) return null
            return runCatching {
                val root = JSONObject(raw)
                val rawType = root.optString("type", "")
                    .ifBlank { root.optString("action", "") }
                    .ifBlank { root.optString("event", "") }
                    .ifBlank { root.optString("messageType", "") }
                    .trim()
                if (rawType.isBlank()) return null

                val normalizedType = when (rawType.lowercase()) {
                    "message", "chat", "chat_message", "send_message", "new_message", "message_send" -> WsEventType.MESSAGE_SEND
                    "delivered", "message_delivered" -> WsEventType.MESSAGE_DELIVERED
                    "read", "receipt", "message_receipt" -> WsEventType.MESSAGE_RECEIPT
                    "typing", "typing_status" -> WsEventType.TYPING_STATUS
                    "presence", "user_presence", "status" -> WsEventType.USER_PRESENCE
                    "story", "story_post" -> WsEventType.STORY_POST
                    "story_view", "view_story" -> WsEventType.STORY_VIEW
                    "story_react", "react_story" -> WsEventType.STORY_REACT
                    "auth", "auth_resume", "authenticated" -> WsEventType.AUTH_RESUME
                    "sync", "sync_request" -> WsEventType.SYNC_REQUEST
                    "snapshot", "sync_snapshot" -> WsEventType.SYNC_SNAPSHOT
                    else -> rawType
                }

                val nested = root.optJSONObject("payload")
                    ?: root.optJSONObject("data")
                    ?: root.optJSONObject("message")
                val combinedPayload = JSONObject()
                val rootKeys = root.keys()
                while (rootKeys.hasNext()) {
                    val k = rootKeys.next()
                    if (k != "payload" && k != "data") {
                        combinedPayload.put(k, root.opt(k))
                    }
                }
                if (nested != null) {
                    val nKeys = nested.keys()
                    while (nKeys.hasNext()) {
                        val k = nKeys.next()
                        combinedPayload.put(k, nested.opt(k))
                    }
                }

                val extractedUserId = root.optString("userId", "")
                    .ifBlank { root.optString("from", "") }
                    .ifBlank { combinedPayload.optString("senderUserId", "") }
                    .ifBlank { combinedPayload.optString("userId", "") }

                WsEnvelope(
                    type = normalizedType,
                    userId = extractedUserId,
                    payload = combinedPayload,
                    id = root.optString("id", UUID.randomUUID().toString()),
                    timestampMs = root.optLong("timestampMs", System.currentTimeMillis()),
                    featureKey = root.optString("featureKey", "")
                )
            }.getOrNull()
        }
    }
}

data class QueuedWsOperation(
    val id: String = UUID.randomUUID().toString(),
    val eventType: String,
    val userId: String,
    val payloadJson: String,
    val dedupeKey: String = "",
    val createdAtMs: Long = System.currentTimeMillis(),
    val retryCount: Int = 0,
    val featureKey: String = ""
) {
    fun toEnvelope(): WsEnvelope {
        val payload = runCatching { JSONObject(payloadJson) }.getOrElse { JSONObject() }
        return WsEnvelope(
            type = eventType,
            userId = userId,
            payload = payload,
            id = id,
            timestampMs = createdAtMs,
            featureKey = featureKey
        )
    }

    fun toJson(): JSONObject {
        return JSONObject().apply {
            put("id", id)
            put("eventType", eventType)
            put("userId", userId)
            put("payloadJson", payloadJson)
            put("dedupeKey", dedupeKey)
            put("createdAtMs", createdAtMs)
            put("retryCount", retryCount)
            put("featureKey", featureKey)
        }
    }

    companion object {
        fun fromJson(obj: JSONObject): QueuedWsOperation? {
            val id = obj.optString("id", "").trim()
            val eventType = obj.optString("eventType", "").trim()
            if (id.isBlank() || eventType.isBlank()) return null
            return QueuedWsOperation(
                id = id,
                eventType = eventType,
                userId = obj.optString("userId", ""),
                payloadJson = obj.optString("payloadJson", "{}"),
                dedupeKey = obj.optString("dedupeKey", ""),
                createdAtMs = obj.optLong("createdAtMs", System.currentTimeMillis()),
                retryCount = obj.optInt("retryCount", 0),
                featureKey = obj.optString("featureKey", "")
            )
        }
    }
}
