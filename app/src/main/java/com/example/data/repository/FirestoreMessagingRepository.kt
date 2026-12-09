package com.example.data.repository

import android.content.Context
import android.util.Log
import com.example.data.local.LocalAuthStore
import com.example.data.model.ChatThread
import com.example.data.model.MessageReceiptStatus
import com.example.data.model.ProfileVisibilityMode
import com.example.data.model.STORY_DURATION_MS
import com.example.data.model.StoryItem
import com.example.data.model.UserProfile
import com.example.data.repository.FirestoreProvider.asSafeLong
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "FirestoreMessagingRepo"
private const val FIRESTORE_OP_TIMEOUT_MS = 10_000L

data class CloudUserProfileSnapshot(
    val uid: String,
    val displayName: String,
    val username: String,
    val email: String,
    val bio: String,
    val dob: String,
    val photoData: String?,
    val bannerData: String?,
    val profileVisibility: String,
    val allowedViewerUids: List<String>,
    val maxProfileViewers: Long,
    val online: Boolean,
    val showOnlineStatus: Boolean,
    val verified: Boolean,
    val accountStatus: String,
    val themeMode: String,
    val notificationsEnabled: Boolean?,
    val smartAiEnabled: Boolean?,
    val appLockPinHash: String
)

class FirestoreMessagingRepository(
    private val context: Context
) {
    private val firestore: FirebaseFirestore?
        get() = FirestoreProvider.get(context)

    val currentAuthUid: String?
        get() = FirestoreProvider.currentAuthUidOrNull()

    private val _isCloudListenerActive = MutableStateFlow(false)
    val isCloudListenerActive: StateFlow<Boolean> = _isCloudListenerActive.asStateFlow()

    suspend fun fetchUserProfile(uid: String): CloudUserProfileSnapshot? {
        val authUid = currentAuthUid ?: return null
        if (uid.isBlank() || uid != authUid) return null
        val fs = firestore ?: return null
        val path = "users/$uid"
        return try {
            val snap = withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                fs.collection("users").document(uid).get().await()
            } ?: return null
            if (!snap.exists()) return null
            val viewerList = (snap.get("allowedViewerUids") as? List<*>)
                ?.mapNotNull { it as? String }
                .orEmpty()
            CloudUserProfileSnapshot(
                uid = snap.getString("userId").orEmpty().ifBlank { uid },
                displayName = snap.getString("displayName").orEmpty(),
                username = snap.getString("username").orEmpty(),
                email = snap.getString("email").orEmpty(),
                bio = snap.getString("bio").orEmpty(),
                dob = snap.getString("dob").orEmpty().ifBlank { "2000-01-01" },
                photoData = snap.getString("photoData")?.takeIf { it.isNotBlank() },
                bannerData = snap.getString("bannerData")?.takeIf { it.isNotBlank() },
                profileVisibility = snap.getString("profileVisibility").orEmpty()
                    .ifBlank { ProfileVisibilityMode.EVERYONE.key },
                allowedViewerUids = viewerList,
                maxProfileViewers = snap.get("maxProfileViewers").asSafeLong(0L),
                online = snap.getBoolean("online") ?: true,
                showOnlineStatus = snap.getBoolean("showOnlineStatus") ?: true,
                verified = snap.getBoolean("verified") ?: false,
                accountStatus = snap.getString("accountStatus").orEmpty().ifBlank { "active" },
                themeMode = snap.getString("themeMode").orEmpty(),
                notificationsEnabled = snap.get("notificationsEnabled") as? Boolean,
                smartAiEnabled = snap.get("smartAiEnabled") as? Boolean,
                appLockPinHash = snap.getString("appLockPinHash").orEmpty()
            )
        } catch (t: Throwable) {
            FirestoreProvider.handleFirestoreError(t, "fetchUserProfile", path)
            null
        }
    }

    suspend fun saveUserProfile(
        uid: String,
        profile: UserProfile,
        themeModeOverride: String? = null,
        notificationsOverride: Boolean? = null,
        smartAiOverride: Boolean? = null,
        appLockPinHashOverride: String? = null
    ) {
        val authUid = currentAuthUid ?: return
        if (uid.isBlank() || uid != authUid) return
        val fs = firestore ?: return
        val path = "users/$uid"
        runCatching {
            val docRef = fs.collection("users").document(uid)
            val data = buildMap<String, Any> {
                put("userId", uid)
                put("displayName", profile.displayName.take(80))
                put("username", profile.username.take(60))
                put("email", profile.email.take(120))
                put("bio", profile.bio.take(250))
                put("dob", profile.dob.take(24))
                put("provider", profile.provider.ifBlank { "google" })
                put("photoData", (profile.photoData ?: "").take(350_000))
                put("bannerData", (profile.bannerData ?: "").take(350_000))
                put("profileVisibility", ProfileVisibilityMode.fromKey(profile.profileVisibility).key)
                put("allowedViewerUids", profile.allowedViewerUids.take(200))
                put("maxProfileViewers", profile.maxProfileViewers.coerceAtLeast(0L))
                put("online", profile.online && profile.showOnlineStatus)
                put("showOnlineStatus", profile.showOnlineStatus)
                put("verified", profile.verified)
                put("accountStatus", if (profile.accountStatus == "banned") "banned" else "active")
                val resolvedTheme = themeModeOverride ?: profile.themeMode
                if (resolvedTheme.isNotBlank()) put("themeMode", resolvedTheme)
                (notificationsOverride ?: profile.notificationsEnabled)?.let { put("notificationsEnabled", it) }
                (smartAiOverride ?: profile.smartAiEnabled)?.let { put("smartAiEnabled", it) }
                val pinHash = appLockPinHashOverride ?: profile.appLockPinHash
                put("appLockPinHash", pinHash.take(128))
                put("updatedAt", FieldValue.serverTimestamp())
            }
            docRef.set(data, SetOptions.merge()).await()
        }.onFailure { err ->
            FirestoreProvider.handleFirestoreError(err, "saveUserProfile", path)
        }
    }

    suspend fun upsertContact(ownerUid: String, thread: ChatThread) {
        val authUid = currentAuthUid ?: return
        if (ownerUid.isBlank() || ownerUid != authUid || thread.id.isBlank()) return
        val fs = firestore ?: return
        val safeContactId = FirestoreProvider.sanitizeId(thread.id)
        if (safeContactId.isBlank()) return
        val path = "users/$ownerUid/contacts/$safeContactId"
        runCatching {
            val data = mapOf(
                "contactId" to thread.id,
                "userId" to ownerUid,
                "peerUid" to thread.peerUid.take(128),
                "username" to thread.username.take(60),
                "name" to thread.name.take(80),
                "phone" to thread.phone.take(60),
                "threadType" to thread.threadType.ifBlank { "chat" },
                "bio" to thread.bio.take(250),
                "photoData" to (thread.photoData ?: "").take(350_000),
                "pinned" to thread.pinned,
                "locked" to thread.locked,
                "blocked" to thread.blocked,
                "archived" to thread.archived,
                "muted" to thread.muted,
                "disappearingSeconds" to thread.disappearingSeconds.coerceAtLeast(0L),
                "chatTheme" to thread.chatTheme.ifBlank { "classic" },
                "customRenamed" to thread.customRenamed,
                "isRegisteredPeer" to thread.isRegisteredPeer,
                "unreadCount" to thread.unreadCount.coerceAtLeast(0L),
                "lastMessageText" to thread.lastMessageText.take(1000),
                "lastMessageFromMe" to thread.lastMessageFromMe,
                "lastMessageTimeLabel" to thread.lastMessageTimeLabel.take(32),
                "lastMessageReceiptStatus" to MessageReceiptStatus.fromKey(thread.lastMessageReceiptStatus).key,
                "lastMessageId" to thread.lastMessageId.take(128),
                "updatedAtMs" to System.currentTimeMillis(),
                "updatedAt" to FieldValue.serverTimestamp()
            )
            fs.collection("users").document(ownerUid)
                .collection("contacts").document(safeContactId)
                .set(data, SetOptions.merge())
                .await()
        }.onFailure { err ->
            FirestoreProvider.handleFirestoreError(err, "upsertContact", path)
        }
    }

    suspend fun deleteContact(ownerUid: String, contactId: String) {
        val authUid = currentAuthUid ?: return
        if (ownerUid.isBlank() || ownerUid != authUid || contactId.isBlank()) return
        val fs = firestore ?: return
        val safeContactId = FirestoreProvider.sanitizeId(contactId)
        val path = "users/$ownerUid/contacts/$safeContactId"
        runCatching {
            fs.collection("users").document(ownerUid)
                .collection("contacts").document(safeContactId)
                .delete()
                .await()
        }.onFailure { err ->
            FirestoreProvider.handleFirestoreError(err, "deleteContact", path)
        }
    }

    suspend fun sendMessage(
        senderUid: String,
        peerUid: String,
        messageId: String,
        senderUsername: String,
        senderDisplayName: String,
        senderPhotoData: String?,
        senderContactId: String,
        text: String,
        messageType: String,
        mediaData: String?,
        durationSec: Long,
        timeLabel: String,
        isOneSeen: Boolean,
        aiGenerated: Boolean,
        replyToText: String?,
        replyToSender: String?,
        replyToMessageId: String?
    ): Boolean {
        val authUid = currentAuthUid ?: return false
        if (senderUid != authUid || peerUid.isBlank() || messageId.isBlank()) return false
        if (peerUid == authUid) return false
        val fs = firestore ?: return false
        val chatId = FirestoreProvider.canonicalDmChatId(senderUid, peerUid)
        val participants = listOf(senderUid, peerUid).sorted()
        val nowMs = System.currentTimeMillis()
        val boundedMedia = (mediaData ?: "").take(750_000)
        val path = "chats/$chatId/messages/$messageId"
        return try {
            val chatSummary = mapOf(
                "chatId" to chatId,
                "participantUids" to participants,
                "lastMessageText" to text.take(1000),
                "lastSenderUid" to senderUid,
                "lastSenderHandle" to senderUsername.take(60),
                "lastSenderName" to senderDisplayName.take(80),
                "lastMessageId" to messageId,
                "lastMessageTimeLabel" to timeLabel.take(32),
                "lastActivityMs" to nowMs,
                "updatedAt" to FieldValue.serverTimestamp()
            )
            fs.collection("chats").document(chatId)
                .set(chatSummary, SetOptions.merge())
                .await()

            val messageDoc = mapOf(
                "senderUid" to senderUid,
                "recipientUid" to peerUid,
                "participantUids" to participants,
                "senderUsername" to senderUsername.take(60),
                "senderDisplayName" to senderDisplayName.take(80),
                "senderPhotoData" to (senderPhotoData ?: "").take(150_000),
                "senderContactId" to senderContactId.take(128),
                "text" to text.take(4000),
                "messageType" to messageType.ifBlank { "text" },
                "mediaData" to boundedMedia,
                "durationSec" to durationSec.coerceAtLeast(0L),
                "timeLabel" to timeLabel.take(32),
                "receiptStatus" to MessageReceiptStatus.SENT.key,
                "isOneSeen" to isOneSeen,
                "isOpened" to false,
                "aiGenerated" to aiGenerated,
                "replyToText" to (replyToText ?: "").take(500),
                "replyToSender" to (replyToSender ?: "").take(80),
                "replyToMessageId" to (replyToMessageId ?: "").take(128),
                "createdAtMs" to nowMs,
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            )
            fs.collection("chats").document(chatId)
                .collection("messages").document(messageId)
                .set(messageDoc)
                .await()
            true
        } catch (t: Throwable) {
            FirestoreProvider.handleFirestoreError(t, "sendMessage", path)
            false
        }
    }

    suspend fun updateReceiptStatus(chatId: String, messageId: String, receiptStatus: String) {
        if (currentAuthUid == null || chatId.isBlank() || messageId.isBlank()) return
        val fs = firestore ?: return
        val path = "chats/$chatId/messages/$messageId"
        runCatching {
            fs.collection("chats").document(chatId)
                .collection("messages").document(messageId)
                .update(
                    mapOf(
                        "receiptStatus" to MessageReceiptStatus.fromKey(receiptStatus).key,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                )
                .await()
        }.onFailure { err ->
            FirestoreProvider.handleFirestoreError(err, "updateReceiptStatus", path)
        }
    }

    suspend fun markMessageOpened(selfUid: String, peerUid: String, messageId: String) {
        val authUid = currentAuthUid ?: return
        if (selfUid != authUid || peerUid.isBlank() || messageId.isBlank()) return
        val fs = firestore ?: return
        val chatId = FirestoreProvider.canonicalDmChatId(selfUid, peerUid)
        val path = "chats/$chatId/messages/$messageId"
        runCatching {
            fs.collection("chats").document(chatId)
                .collection("messages").document(messageId)
                .update(
                    mapOf(
                        "isOpened" to true,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                )
                .await()
        }.onFailure { err ->
            FirestoreProvider.handleFirestoreError(err, "markMessageOpened", path)
        }
    }

    suspend fun markChatRead(selfUid: String, peerUid: String) {
        val authUid = currentAuthUid ?: return
        if (selfUid != authUid || peerUid.isBlank()) return
        val fs = firestore ?: return
        val chatId = FirestoreProvider.canonicalDmChatId(selfUid, peerUid)
        val path = "chats/$chatId/messages"
        runCatching {
            val snap = fs.collection("chats").document(chatId)
                .collection("messages")
                .whereArrayContains("participantUids", authUid)
                .limit(200)
                .get()
                .await()
            val batch = fs.batch()
            var hasUpdates = false
            for (doc in snap.documents) {
                val senderUid = doc.getString("senderUid").orEmpty()
                val status = doc.getString("receiptStatus").orEmpty()
                if (senderUid != authUid && status != MessageReceiptStatus.READ.key) {
                    batch.update(
                        doc.reference,
                        mapOf(
                            "receiptStatus" to MessageReceiptStatus.READ.key,
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                    )
                    hasUpdates = true
                }
            }
            if (hasUpdates) {
                batch.commit().await()
            }
        }.onFailure { err ->
            FirestoreProvider.handleFirestoreError(err, "markChatRead", path)
        }
    }

    suspend fun deleteMessagePermanently(selfUid: String, peerUid: String, messageIds: List<String>) {
        val authUid = currentAuthUid ?: return
        if (selfUid != authUid || peerUid.isBlank() || messageIds.isEmpty()) return
        val fs = firestore ?: return
        val chatId = FirestoreProvider.canonicalDmChatId(selfUid, peerUid)
        for (msgId in messageIds.distinct().filter { it.isNotBlank() }) {
            val path = "chats/$chatId/messages/$msgId"
            runCatching {
                fs.collection("chats").document(chatId)
                    .collection("messages").document(msgId)
                    .delete()
                    .await()
            }.onFailure { err ->
                FirestoreProvider.handleFirestoreError(err, "deleteMessagePermanently", path)
            }
        }
    }

    suspend fun clearChatMessages(selfUid: String, peerUid: String) {
        val authUid = currentAuthUid ?: return
        if (selfUid != authUid || peerUid.isBlank()) return
        val fs = firestore ?: return
        val chatId = FirestoreProvider.canonicalDmChatId(selfUid, peerUid)
        val path = "chats/$chatId/messages"
        runCatching {
            val snap = fs.collection("chats").document(chatId)
                .collection("messages")
                .whereArrayContains("participantUids", authUid)
                .limit(200)
                .get()
                .await()
            if (snap.isEmpty) return@runCatching
            val batch = fs.batch()
            snap.documents.forEach { batch.delete(it.reference) }
            batch.commit().await()
        }.onFailure { err ->
            FirestoreProvider.handleFirestoreError(err, "clearChatMessages", path)
        }
    }

    suspend fun postStory(story: StoryItem) {
        val authUid = currentAuthUid ?: return
        if (story.id.isBlank()) return
        val fs = firestore ?: return
        val path = "stories/${story.id}"
        runCatching {
            val data = mapOf(
                "authorUid" to authUid,
                "userId" to story.userId.ifBlank { authUid },
                "authorName" to story.authorName.take(80),
                "authorUsername" to story.authorUsername.take(60),
                "authorPhotoData" to (story.authorPhotoData ?: "").take(150_000),
                "mediaData" to if (story.mediaData.length <= 950_000) story.mediaData else "",
                "mediaType" to story.mediaType.ifBlank { "image" },
                "caption" to story.caption.take(200),
                "storyFont" to story.storyFont,
                "musicTag" to story.musicTag.take(120),
                "overlayText" to story.overlayText.take(200),
                "overlayColorHex" to story.overlayColorHex,
                "overlayYFraction" to story.overlayYFraction,
                "overlayXFraction" to story.overlayXFraction,
                "stickersJson" to story.stickersJson.take(15_000),
                "drawingJson" to story.drawingJson.take(30_000),
                "cropMode" to story.cropMode.ifBlank { "crop" },
                "rotationDegrees" to story.rotationDegrees,
                "viewedByUids" to story.viewedByUids.distinct().take(200),
                "likedByUids" to story.likedByUids.distinct().take(200),
                "createdAtMs" to story.createdAtMs.coerceAtLeast(1L),
                "expiresAtMs" to story.expiresAtMs.coerceAtLeast(System.currentTimeMillis() + STORY_DURATION_MS),
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            )
            fs.collection("stories").document(story.id).set(data).await()
        }.onFailure { err ->
            FirestoreProvider.handleFirestoreError(err, "postStory", path)
        }
    }

    suspend fun recordStoryView(storyId: String) {
        val authUid = currentAuthUid ?: return
        if (storyId.isBlank()) return
        val fs = firestore ?: return
        runCatching {
            fs.collection("stories").document(storyId)
                .update(
                    mapOf(
                        "viewedByUids" to FieldValue.arrayUnion(authUid),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
        }.onFailure { err ->
            FirestoreProvider.handleFirestoreError(err, "recordStoryView", "stories/$storyId")
        }
    }

    suspend fun reactToStory(storyId: String, liked: Boolean?) {
        val authUid = currentAuthUid ?: return
        if (storyId.isBlank() || liked == null) return
        val fs = firestore ?: return
        runCatching {
            val op = if (liked) FieldValue.arrayUnion(authUid) else FieldValue.arrayRemove(authUid)
            fs.collection("stories").document(storyId)
                .update(
                    mapOf(
                        "likedByUids" to op,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
        }.onFailure { err ->
            FirestoreProvider.handleFirestoreError(err, "reactToStory", "stories/$storyId")
        }
    }

    suspend fun deleteStory(storyId: String) {
        val authUid = currentAuthUid ?: return
        if (storyId.isBlank()) return
        val fs = firestore ?: return
        runCatching {
            fs.collection("stories").document(storyId).delete().await()
        }.onFailure { err ->
            FirestoreProvider.handleFirestoreError(err, "deleteStory", "stories/$storyId")
        }
    }

    suspend fun startRealtimeSync(
        sessionUserId: String,
        store: LocalAuthStore,
        activeContactIdProvider: () -> String?
    ) {
        val authUid = currentAuthUid ?: return
        val fs = firestore ?: return
        val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val registrations = mutableListOf<ListenerRegistration>()
        val chatMessageListeners = ConcurrentHashMap<String, ListenerRegistration>()
        val peerHandleCache = ConcurrentHashMap<String, Map<String, Any>>()

        suspend fun resolvePeerMeta(peerUid: String, fallbackHandle: String): Triple<String, String, String?> {
            val cleanHandle = fallbackHandle.trim().removePrefix("@").lowercase()
            if (cleanHandle.isNotBlank()) {
                val cached = peerHandleCache[cleanHandle]
                val data = cached ?: runCatching {
                    fs.collection("public_handles").document(cleanHandle).get().await().data
                }.getOrNull()?.also { peerHandleCache[cleanHandle] = it }
                if (data != null) {
                    val h = (data["handle"] as? String).orEmpty().ifBlank { cleanHandle }
                    val n = (data["displayName"] as? String).orEmpty().ifBlank { h }
                    val p = (data["photoData"] as? String)?.takeIf { it.isNotBlank() }
                    return Triple(h, n, p)
                }
            }
            return Triple(cleanHandle, cleanHandle.ifBlank { peerUid }, null)
        }

        fun attachChatMessagesListener(chatId: String, participants: List<String>) {
            if (chatMessageListeners.containsKey(chatId)) return
            val otherUid = participants.firstOrNull { it != authUid }.orEmpty()
            val reg = fs.collection("chats").document(chatId)
                .collection("messages")
                .whereArrayContains("participantUids", authUid)
                .limit(500)
                .addSnapshotListener { snap, err ->
                    if (err != null) {
                        FirestoreProvider.handleFirestoreError(err, "listenMessages", "chats/$chatId/messages")
                        return@addSnapshotListener
                    }
                    if (snap == null) return@addSnapshotListener
                    _isCloudListenerActive.value = true
                    for (change in snap.documentChanges) {
                        val doc = change.document
                        when (change.type) {
                            DocumentChange.Type.ADDED, DocumentChange.Type.MODIFIED -> {
                                syncScope.launch {
                                    applyMessageDocToStore(
                                        doc = doc,
                                        authUid = authUid,
                                        sessionUserId = sessionUserId,
                                        otherUid = otherUid,
                                        chatId = chatId,
                                        store = store,
                                        activeContactIdProvider = activeContactIdProvider,
                                        resolvePeerMeta = ::resolvePeerMeta
                                    )
                                }
                            }
                            DocumentChange.Type.REMOVED -> {
                                syncScope.launch {
                                    store.applyRemoteMessageDelete(
                                        JSONObject().apply {
                                            put("userId", sessionUserId)
                                            put("messageId", doc.id)
                                            put("senderMessageId", doc.id)
                                            put("id", doc.id)
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            chatMessageListeners[chatId] = reg
        }

        try {
            // 1. Contacts sync listener
            val contactsReg = fs.collection("users").document(authUid)
                .collection("contacts")
                .limit(200)
                .addSnapshotListener { snap, err ->
                    if (err != null) {
                        FirestoreProvider.handleFirestoreError(err, "listenContacts", "users/$authUid/contacts")
                        return@addSnapshotListener
                    }
                    if (snap == null) return@addSnapshotListener
                    _isCloudListenerActive.value = true
                    for (change in snap.documentChanges) {
                        val doc = change.document
                        if (change.type == DocumentChange.Type.ADDED || change.type == DocumentChange.Type.MODIFIED) {
                            val thread = ChatThread(
                                id = doc.getString("contactId").orEmpty().ifBlank { doc.id },
                                userId = sessionUserId,
                                name = doc.getString("name").orEmpty(),
                                username = doc.getString("username").orEmpty(),
                                phone = doc.getString("phone").orEmpty(),
                                threadType = doc.getString("threadType").orEmpty().ifBlank { "chat" },
                                bio = doc.getString("bio").orEmpty(),
                                photoData = doc.getString("photoData")?.takeIf { it.isNotBlank() },
                                pinned = doc.getBoolean("pinned") ?: false,
                                locked = doc.getBoolean("locked") ?: false,
                                blocked = doc.getBoolean("blocked") ?: false,
                                archived = doc.getBoolean("archived") ?: false,
                                muted = doc.getBoolean("muted") ?: false,
                                disappearingSeconds = doc.get("disappearingSeconds").asSafeLong(0L),
                                chatTheme = doc.getString("chatTheme").orEmpty().ifBlank { "classic" },
                                customRenamed = doc.getBoolean("customRenamed") ?: false,
                                peerUid = doc.getString("peerUid").orEmpty(),
                                isRegisteredPeer = doc.getBoolean("isRegisteredPeer") ?: true,
                                unreadCount = doc.get("unreadCount").asSafeLong(0L),
                                lastMessageText = doc.getString("lastMessageText").orEmpty(),
                                lastMessageFromMe = doc.getBoolean("lastMessageFromMe") ?: false,
                                lastMessageTimeLabel = doc.getString("lastMessageTimeLabel").orEmpty(),
                                lastMessageReceiptStatus = doc.getString("lastMessageReceiptStatus").orEmpty().ifBlank { "sent" },
                                lastMessageId = doc.getString("lastMessageId").orEmpty()
                            )
                            syncScope.launch {
                                store.upsertCloudContactThread(sessionUserId, thread)
                            }
                        }
                    }
                }
            registrations.add(contactsReg)

            // 2. Chats listener -> attaches real-time message listeners per conversation
            val chatsReg = fs.collection("chats")
                .whereArrayContains("participantUids", authUid)
                .limit(100)
                .addSnapshotListener { snap, err ->
                    if (err != null) {
                        FirestoreProvider.handleFirestoreError(err, "listenChats", "chats")
                        return@addSnapshotListener
                    }
                    if (snap == null) return@addSnapshotListener
                    _isCloudListenerActive.value = true
                    for (doc in snap.documents) {
                        val participants = (doc.get("participantUids") as? List<*>)
                            ?.mapNotNull { it as? String }
                            .orEmpty()
                        if (participants.contains(authUid)) {
                            attachChatMessagesListener(doc.id, participants)
                        }
                    }
                }
            registrations.add(chatsReg)

            // 3. Global stories listener
            val nowMs = System.currentTimeMillis()
            val storiesReg = fs.collection("stories")
                .whereGreaterThan("expiresAtMs", nowMs)
                .orderBy("expiresAtMs", Query.Direction.DESCENDING)
                .limit(100)
                .addSnapshotListener { snap, err ->
                    if (err != null) {
                        FirestoreProvider.handleFirestoreError(err, "listenStories", "stories")
                        return@addSnapshotListener
                    }
                    if (snap == null) return@addSnapshotListener
                    for (change in snap.documentChanges) {
                        val doc = change.document
                        when (change.type) {
                            DocumentChange.Type.ADDED, DocumentChange.Type.MODIFIED -> {
                                val payload = JSONObject().apply {
                                    put("storyId", doc.id)
                                    put("id", doc.id)
                                    put("userId", doc.getString("userId").orEmpty().ifBlank { doc.getString("authorUid").orEmpty() })
                                    put("authorUid", doc.getString("authorUid").orEmpty())
                                    put("authorUsername", doc.getString("authorUsername").orEmpty())
                                    put("authorName", doc.getString("authorName").orEmpty())
                                    val photo = doc.getString("authorPhotoData")
                                    if (!photo.isNullOrBlank()) put("authorPhotoData", photo) else put("authorPhotoData", JSONObject.NULL)
                                    put("mediaData", doc.getString("mediaData").orEmpty())
                                    put("mediaType", doc.getString("mediaType").orEmpty().ifBlank { "image" })
                                    put("caption", doc.getString("caption").orEmpty())
                                    put("storyFont", doc.getString("storyFont").orEmpty())
                                    put("musicTag", doc.getString("musicTag").orEmpty())
                                    put("overlayText", doc.getString("overlayText").orEmpty())
                                    put("overlayColorHex", doc.get("overlayColorHex").asSafeLong(0xFFFFFFFFL))
                                    put("overlayYFraction", (doc.get("overlayYFraction") as? Number)?.toDouble() ?: 0.5)
                                    put("overlayXFraction", (doc.get("overlayXFraction") as? Number)?.toDouble() ?: 0.5)
                                    put("stickersJson", doc.getString("stickersJson").orEmpty())
                                    put("drawingJson", doc.getString("drawingJson").orEmpty())
                                    put("cropMode", doc.getString("cropMode").orEmpty().ifBlank { "crop" })
                                    put("rotationDegrees", doc.get("rotationDegrees").asSafeLong(0L))
                                    put("createdAtMs", doc.get("createdAtMs").asSafeLong(System.currentTimeMillis()))
                                    put("expiresAtMs", doc.get("expiresAtMs").asSafeLong(System.currentTimeMillis() + STORY_DURATION_MS))
                                }
                                syncScope.launch {
                                    store.applyRemoteStoryPost(payload)
                                    val viewedBy = (doc.get("viewedByUids") as? List<*>).orEmpty().mapNotNull { it as? String }
                                    viewedBy.forEach { vUid ->
                                        store.applyRemoteStoryView(
                                            JSONObject().apply {
                                                put("storyId", doc.id)
                                                put("viewerUid", vUid)
                                                put("viewerUsername", vUid)
                                            }
                                        )
                                    }
                                    val likedBy = (doc.get("likedByUids") as? List<*>).orEmpty().mapNotNull { it as? String }
                                    likedBy.forEach { vUid ->
                                        store.applyRemoteStoryReaction(
                                            JSONObject().apply {
                                                put("storyId", doc.id)
                                                put("viewerUid", vUid)
                                                put("liked", true)
                                            }
                                        )
                                    }
                                }
                            }
                            DocumentChange.Type.REMOVED -> {
                                syncScope.launch {
                                    store.applyRemoteStoryDelete(
                                        JSONObject().apply {
                                            put("storyId", doc.id)
                                            put("id", doc.id)
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            registrations.add(storiesReg)

            _isCloudListenerActive.value = true
            awaitCancellation()
        } finally {
            _isCloudListenerActive.value = false
            registrations.forEach { runCatching { it.remove() } }
            chatMessageListeners.values.forEach { runCatching { it.remove() } }
            chatMessageListeners.clear()
        }
    }

    private suspend fun applyMessageDocToStore(
        doc: DocumentSnapshot,
        authUid: String,
        sessionUserId: String,
        otherUid: String,
        chatId: String,
        store: LocalAuthStore,
        activeContactIdProvider: () -> String?,
        resolvePeerMeta: suspend (String, String) -> Triple<String, String, String?>
    ) {
        val senderUid = doc.getString("senderUid").orEmpty()
        val recipientUid = doc.getString("recipientUid").orEmpty()
        val isFromMe = senderUid == authUid
        val peerUid = if (isFromMe) {
            recipientUid.ifBlank { otherUid }
        } else {
            senderUid.ifBlank { otherUid }
        }
        val senderHandle = doc.getString("senderUsername").orEmpty()
        val senderName = doc.getString("senderDisplayName").orEmpty()
        val senderPhoto = doc.getString("senderPhotoData")?.takeIf { it.isNotBlank() }

        val (peerHandle, peerDisplayName, peerPhoto) = if (!isFromMe) {
            Triple(
                senderHandle.ifBlank { peerUid },
                senderName.ifBlank { senderHandle.ifBlank { peerUid } },
                senderPhoto
            )
        } else {
            resolvePeerMeta(peerUid, "")
        }

        val createdAtMs = doc.get("createdAtMs").asSafeLong(0L).takeIf { it > 0L }
            ?: doc.getTimestamp("createdAt", DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                ?.let { it.seconds * 1000L + it.nanoseconds / 1_000_000L }
            ?: System.currentTimeMillis()

        val activeCid = activeContactIdProvider()?.takeIf { it.isNotBlank() }
        val receipt = doc.getString("receiptStatus").orEmpty().ifBlank { MessageReceiptStatus.SENT.key }
        val deliveredCid = store.applySyncedCloudMessage(
            ownerKey = sessionUserId,
            cloudDocId = doc.id,
            isFromMe = isFromMe,
            peerUid = peerUid,
            peerUsername = peerHandle,
            peerDisplayName = peerDisplayName,
            peerPhotoData = peerPhoto,
            text = doc.getString("text").orEmpty(),
            messageType = doc.getString("messageType").orEmpty().ifBlank { "text" },
            mediaData = doc.getString("mediaData")?.takeIf { it.isNotBlank() },
            durationSec = doc.get("durationSec").asSafeLong(0L),
            timeLabel = doc.getString("timeLabel").orEmpty(),
            createdAtMs = createdAtMs,
            receiptStatus = receipt,
            isOneSeen = doc.getBoolean("isOneSeen") ?: false,
            isOpened = doc.getBoolean("isOpened") ?: false,
            aiGenerated = doc.getBoolean("aiGenerated") ?: false,
            replyToText = doc.getString("replyToText")?.takeIf { it.isNotBlank() },
            replyToSender = doc.getString("replyToSender")?.takeIf { it.isNotBlank() },
            replyToMessageId = doc.getString("replyToMessageId")?.takeIf { it.isNotBlank() },
            markReadIfContactId = activeCid
        )

        if (!isFromMe && deliveredCid != null) {
            val isOpenNow = activeCid != null && activeCid == deliveredCid
            val desiredStatus = if (isOpenNow) MessageReceiptStatus.READ.key else MessageReceiptStatus.DELIVERED.key
            if (MessageReceiptStatus.rank(desiredStatus) > MessageReceiptStatus.rank(receipt)) {
                updateReceiptStatus(chatId, doc.id, desiredStatus)
            }
        }
    }
}
