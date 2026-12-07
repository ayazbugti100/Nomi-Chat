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
    const val AUTH_REGISTER = "auth_register"
    const val AUTH_LOGIN = "auth_login"
    const val AUTH_GOOGLE = "auth_google"
    const val AUTH_RESULT = "auth_result"
    const val ACCOUNT_BACKUP = "account_backup"
    const val SYNC_REQUEST = "sync_request"
    const val SYNC_SNAPSHOT = "sync_snapshot"

    const val MESSAGE_SEND = "message_send"
    const val MESSAGE_DELIVERED = "message_delivered"
    const val MESSAGE_DELETE = "message_delete"
    const val MESSAGE_RECEIPT = "message_receipt"
    const val MESSAGE_OPENED = "msg_opened"

    const val TYPING_STATUS = "typing_status"
    const val USER_PRESENCE = "user_presence"

    const val PROFILE_UPDATE = "profile_update"
    const val PRIVACY_UPDATE = "privacy_update"
    const val SETTINGS_SYNC = "settings_sync"
    const val PASSWORD_CHANGE = "password_change"
    const val PROFILE_CHAT_VIEW = "profile_chat_view"
    const val PROFILE_CHAT_VIEW_SEEN = "profile_chat_view_seen"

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

    const val CALL_INVITE = "call_invite"
    const val CALL_OFFER = "call_offer"
    const val CALL_ANSWER = "call_answer"
    const val CALL_ICE_CANDIDATE = "call_ice_candidate"
    const val CALL_REJECT = "call_reject"
    const val CALL_BUSY = "call_busy"
    const val CALL_END = "call_end"
    const val CALL_MEDIA_STATE = "call_media_state"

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
        val senderUser = payload.optCleanString("senderUserId").ifBlank { userId.trim() }
        val senderHandle = payload.optCleanString("senderUsername")
            .trim()
            .removePrefix("@")
            .lowercase()
        val recipientUser = payload.optCleanString("recipientUserId")
            .ifBlank { payload.optCleanString("ownerAuthUid") }
            .ifBlank { payload.optCleanString("ownerUid") }
        val recipientHandle = payload.optCleanString("recipientUsername")
            .ifBlank { payload.optCleanString("ownerUsername") }
            .trim()
            .removePrefix("@")
            .lowercase()
        val text = payload.optCleanString("text")
        val roomId = payload.optCleanString("roomId").ifBlank {
            val sKey = senderHandle.ifBlank { senderUser.trim().lowercase() }
            val rKey = recipientHandle.ifBlank { recipientUser.trim().lowercase() }
            if (sKey.isNotBlank() && rKey.isNotBlank()) {
                val minH = if (sKey < rKey) sKey else rKey
                val maxH = if (sKey < rKey) rKey else sKey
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
        val callId = payload.optCleanString("callId")
        val callMode = payload.optCleanString("callMode")
        if (callId.isNotBlank()) root.put("callId", callId)
        if (callMode.isNotBlank()) root.put("callMode", callMode)
        if (roomId.isNotBlank()) {
            root.put("roomId", roomId)
            root.put("room", roomId)
        }
        return root.toString()
    }

    companion object {
        private fun JSONObject.optCleanString(key: String, fallback: String = ""): String {
            if (isNull(key)) return fallback
            val raw = optString(key, fallback)
            return if (raw.equals("null", ignoreCase = true)) fallback else raw
        }

        fun fromJsonString(raw: String): WsEnvelope? {
            if (raw.isBlank()) return null
            return runCatching {
                val root = JSONObject(raw)
                val nested = root.optJSONObject("payload")
                    ?: root.optJSONObject("data")
                    ?: root.optJSONObject("message")

                val explicitType = root.optCleanString("type")
                    .ifBlank { root.optCleanString("action") }
                    .ifBlank { root.optCleanString("event") }
                    .ifBlank { nested?.optCleanString("type").orEmpty() }
                    .ifBlank { nested?.optCleanString("action").orEmpty() }
                    .ifBlank { nested?.optCleanString("event").orEmpty() }
                    .trim()
                val msgTypeFallback = root.optCleanString("messageType")
                    .ifBlank { nested?.optCleanString("messageType").orEmpty() }
                    .trim()

                val rawType = when {
                    explicitType.isNotBlank() -> explicitType
                    msgTypeFallback.isNotBlank() -> msgTypeFallback
                    root.optCleanString("text").isNotBlank() ||
                        nested?.optCleanString("text").orEmpty().isNotBlank() -> WsEventType.MESSAGE_SEND
                    else -> ""
                }
                if (rawType.isBlank()) return null

                val normalizedType = when (rawType.lowercase()) {
                    "message", "chat", "chat_message", "send_message", "new_message", "message_send",
                    "dm", "direct_message", "msg", "text", "voice", "image", "file", "call" -> WsEventType.MESSAGE_SEND
                    "delivered", "message_delivered" -> WsEventType.MESSAGE_DELIVERED
                    "delete_message", "message_delete", "msg_delete", "message_deleted", "unsend" -> WsEventType.MESSAGE_DELETE
                    "read", "receipt", "message_receipt" -> WsEventType.MESSAGE_RECEIPT
                    "typing", "typing_status" -> WsEventType.TYPING_STATUS
                    "presence", "user_presence", "status" -> WsEventType.USER_PRESENCE
                    "contact_add", "add_contact", "friend_add" -> WsEventType.CONTACT_ADD
                    "profile_chat_view", "profile_view", "view_profile" -> WsEventType.PROFILE_CHAT_VIEW
                    "profile_chat_view_seen", "profile_view_seen", "views_seen" -> WsEventType.PROFILE_CHAT_VIEW_SEEN
                    "story", "story_post" -> WsEventType.STORY_POST
                    "story_view", "view_story" -> WsEventType.STORY_VIEW
                    "story_react", "react_story" -> WsEventType.STORY_REACT
                    "story_delete", "delete_story", "remove_story" -> WsEventType.STORY_DELETE
                    "auth", "auth_resume", "authenticated" -> WsEventType.AUTH_RESUME
                    "auth_register", "register", "signup" -> WsEventType.AUTH_REGISTER
                    "auth_login", "login", "authenticate" -> WsEventType.AUTH_LOGIN
                    "auth_google", "google_auth" -> WsEventType.AUTH_GOOGLE
                    "auth_result", "login_result", "register_result", "auth_response" -> WsEventType.AUTH_RESULT
                    "account_backup", "account_sync", "full_backup" -> WsEventType.ACCOUNT_BACKUP
                    "sync", "sync_request" -> WsEventType.SYNC_REQUEST
                    "snapshot", "sync_snapshot" -> WsEventType.SYNC_SNAPSHOT
                    "call_invite", "webrtc_invite", "incoming_call", "start_call" -> WsEventType.CALL_INVITE
                    "call_offer", "webrtc_offer", "offer" -> WsEventType.CALL_OFFER
                    "call_answer", "webrtc_answer", "answer" -> WsEventType.CALL_ANSWER
                    "call_ice_candidate", "call_ice", "ice_candidate", "webrtc_ice", "candidate" -> WsEventType.CALL_ICE_CANDIDATE
                    "call_reject", "call_decline", "decline_call" -> WsEventType.CALL_REJECT
                    "call_busy", "busy" -> WsEventType.CALL_BUSY
                    "call_end", "call_hangup", "hangup", "end_call" -> WsEventType.CALL_END
                    "call_media_state", "call_media_toggle" -> WsEventType.CALL_MEDIA_STATE
                    else -> rawType
                }

                val combinedPayload = JSONObject()
                val rootKeys = root.keys()
                while (rootKeys.hasNext()) {
                    val k = rootKeys.next()
                    if (k != "payload" && k != "data" && k != "message") {
                        combinedPayload.put(k, root.opt(k))
                    }
                }
                if (nested != null) {
                    val nKeys = nested.keys()
                    while (nKeys.hasNext()) {
                        val k = nKeys.next()
                        if (!nested.isNull(k) || !combinedPayload.has(k)) {
                            combinedPayload.put(k, nested.opt(k))
                        }
                    }
                }

                val extractedUserId = root.optCleanString("userId")
                    .ifBlank { root.optCleanString("senderUserId") }
                    .ifBlank { root.optCleanString("from") }
                    .ifBlank { root.optCleanString("sender") }
                    .ifBlank { combinedPayload.optCleanString("senderUserId") }
                    .ifBlank { combinedPayload.optCleanString("userId") }

                WsEnvelope(
                    type = normalizedType,
                    userId = extractedUserId,
                    payload = combinedPayload,
                    id = root.optCleanString("id", UUID.randomUUID().toString()).ifBlank { UUID.randomUUID().toString() },
                    timestampMs = root.optLong("timestampMs", System.currentTimeMillis()),
                    featureKey = root.optCleanString("featureKey")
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
