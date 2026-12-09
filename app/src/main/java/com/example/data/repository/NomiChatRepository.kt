package com.example.data.repository

import android.content.Context
import com.example.data.local.LocalAuthOutcome
import com.example.data.local.LocalAuthStore
import com.example.data.model.ADMIN_GMAIL
import com.example.data.model.isAdminEmail
import com.example.data.model.AdminUserRecord
import com.example.data.model.AuthFlowMode
import com.example.data.model.ChatMessage
import com.example.data.model.ChatThread
import com.example.data.model.DirectoryLookupResult
import com.example.data.model.IncomingMessageAlert
import com.example.data.model.MessageReceiptStatus
import com.example.data.model.ModerationAlert
import com.example.data.model.ProfileVisibilityMode
import com.example.data.model.ReportOutcome
import com.example.data.model.ProfileChatViewRecord
import com.example.data.model.StoryItem
import com.example.data.model.StoryViewRecord
import com.example.data.model.ThemeMode
import com.example.data.model.UserDirectoryEntry
import com.example.data.model.UserProfile
import com.example.data.model.UserSetupOutcome
import com.example.data.security.PasswordHasher
import com.example.data.websocket.NeonWebSocketManager
import com.example.data.websocket.WsConnectionState
import com.example.data.websocket.WsEnvelope
import com.example.data.websocket.WsEventType
import com.example.webrtc.CallSignalEvent
import com.example.webrtc.WebRtcSignalCodec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

class NomiChatRepository(
    private val context: Context,
    private val store: LocalAuthStore,
    private val wsManager: NeonWebSocketManager,
    private val sessionUserId: String? = null,
    private val sessionUsername: String? = null
) : NomiDataSource {

    private val viewTrackerRepo = FirestoreViewTrackerRepository(context.applicationContext)
    private val messagingRepo = FirestoreMessagingRepository(context.applicationContext)

    constructor(
        context: Context,
        sessionUserId: String? = null,
        sessionUsername: String? = null
    ) : this(
        context = context.applicationContext,
        store = LocalAuthStore(context.applicationContext),
        wsManager = NeonWebSocketManager.getInstance(context.applicationContext),
        sessionUserId = sessionUserId,
        sessionUsername = sessionUsername
    )

    constructor(
        store: LocalAuthStore,
        wsManager: NeonWebSocketManager,
        sessionUserId: String? = null,
        sessionUsername: String? = null
    ) : this(
        context = store.context.applicationContext,
        store = store,
        wsManager = wsManager,
        sessionUserId = sessionUserId,
        sessionUsername = sessionUsername
    )

    override val currentAuthUid: String? get() = viewTrackerRepo.currentAuthUid

    override fun observeViewers(authUid: String): Flow<List<ProfileChatViewRecord>> {
        val localKey = authUid.trim().ifBlank { activeUserIdOrNull().orEmpty() }
        val remoteAuthUid = viewTrackerRepo.currentAuthUid.orEmpty()
        return combine(
            store.observeProfileViews(localKey),
            viewTrackerRepo.observeViewers(remoteAuthUid).onStart { emit(emptyList()) }
        ) { localList, remoteList ->
            if (remoteList.isEmpty()) return@combine localList
            if (localList.isEmpty()) return@combine remoteList
            val merged = linkedMapOf<String, ProfileChatViewRecord>()
            fun keyFor(rec: ProfileChatViewRecord): String =
                rec.viewerUsername.trim().removePrefix("@").lowercase()
                    .ifBlank { rec.viewerUid.trim().lowercase() }
                    .ifBlank { rec.id }
            (localList + remoteList).forEach { rec ->
                val k = keyFor(rec)
                val existing = merged[k]
                if (existing == null) {
                    merged[k] = rec
                } else {
                    val pic = existing.viewedProfilePicture || rec.viewedProfilePicture
                    val chat = existing.openedChat || rec.openedChat
                    val type = when {
                        pic && chat -> "both"
                        chat -> "chat_open"
                        else -> "profile_picture"
                    }
                    val newer = if (rec.viewedAtMs >= existing.viewedAtMs) rec else existing
                    merged[k] = newer.copy(
                        viewerPhotoData = newer.viewerPhotoData ?: existing.viewerPhotoData ?: rec.viewerPhotoData,
                        viewedProfilePicture = pic,
                        openedChat = chat,
                        viewType = type,
                        viewCount = maxOf(existing.viewCount, rec.viewCount),
                        seenByOwner = if (rec.viewedAtMs == existing.viewedAtMs) {
                            existing.seenByOwner || rec.seenByOwner
                        } else {
                            newer.seenByOwner
                        }
                    )
                }
            }
            merged.values.sortedByDescending { it.viewedAtMs }
        }
    }

    override suspend fun recordViewEvent(
        ownerAuthUid: String,
        viewerUserId: String,
        viewerName: String,
        viewerUsername: String,
        viewerPhotoData: String?,
        viewType: String,
        ownerUsername: String
    ) {
        val viewerSnap = store.getAccountSnapshot(viewerUserId)
        val resolvedViewerName = viewerName.trim().ifBlank { viewerSnap?.displayName.orEmpty() }
        val resolvedViewerHandle = normalizeUsername(
            viewerUsername.ifBlank { viewerSnap?.username ?: resolveHandle(viewerUserId) }
        )
        val resolvedViewerPhoto = viewerPhotoData ?: viewerSnap?.photoData
        val cleanOwnerHandle = normalizeUsername(ownerUsername)
        val cleanOwnerUid = ownerAuthUid.trim()

        store.recordProfileViewEvent(
            ownerCandidates = listOf(cleanOwnerUid, cleanOwnerHandle),
            viewerUserId = viewerUserId,
            viewerName = resolvedViewerName,
            viewerUsername = resolvedViewerHandle,
            viewerPhotoData = resolvedViewerPhoto,
            viewType = viewType
        )

        if (cleanOwnerUid.isNotBlank() && viewTrackerRepo.currentAuthUid != null) {
            viewTrackerRepo.recordViewEvent(
                ownerAuthUid = cleanOwnerUid,
                viewerUserId = viewerUserId,
                viewerName = resolvedViewerName,
                viewerUsername = resolvedViewerHandle,
                viewerPhotoData = resolvedViewerPhoto,
                viewType = viewType
            )
        }

        val primaryTarget = cleanOwnerUid.ifBlank { cleanOwnerHandle }
        if (primaryTarget.isNotBlank()) {
            wsManager.sendOrQueue(
                eventType = WsEventType.PROFILE_CHAT_VIEW,
                userId = viewerUserId,
                payload = JSONObject().apply {
                    put("ownerAuthUid", cleanOwnerUid)
                    put("ownerUid", cleanOwnerUid)
                    if (cleanOwnerHandle.isNotBlank()) put("ownerUsername", cleanOwnerHandle)
                    put("recipientUserId", cleanOwnerUid)
                    if (cleanOwnerHandle.isNotBlank()) put("recipientUsername", cleanOwnerHandle)
                    put("to", primaryTarget)
                    put("target", cleanOwnerHandle.ifBlank { primaryTarget })
                    put("recipient", cleanOwnerHandle.ifBlank { primaryTarget })
                    put("senderUserId", viewerUserId)
                    put("senderUsername", resolvedViewerHandle)
                    put("viewerUid", viewerUserId)
                    put("viewerUserId", viewerUserId)
                    put("viewerAppUserId", viewerUserId)
                    put("viewerName", resolvedViewerName)
                    put("viewerUsername", resolvedViewerHandle)
                    if (resolvedViewerPhoto != null) put("viewerPhotoData", resolvedViewerPhoto) else put("viewerPhotoData", JSONObject.NULL)
                    put("viewType", viewType)
                    put("viewedAtMs", System.currentTimeMillis())
                }
            )
        }
    }

    override suspend fun markAllViewsSeen(ownerAuthUid: String, viewerUids: List<String>) {
        val cleanOwner = ownerAuthUid.trim().ifBlank { activeUserIdOrNull().orEmpty() }
        if (cleanOwner.isBlank()) return
        store.markProfileViewsSeen(cleanOwner, viewerUids)
        val fbUid = viewTrackerRepo.currentAuthUid
        if (!fbUid.isNullOrBlank() && viewerUids.isNotEmpty()) {
            viewTrackerRepo.markAllViewsSeen(fbUid, viewerUids)
        }
        if (viewerUids.isNotEmpty()) {
            wsManager.sendOrQueue(
                eventType = WsEventType.PROFILE_CHAT_VIEW_SEEN,
                userId = cleanOwner,
                payload = JSONObject().apply {
                    put("ownerAuthUid", cleanOwner)
                    put("ownerUid", cleanOwner)
                    put("viewerUids", JSONArray(viewerUids))
                }
            )
        }
    }

    override suspend fun publishPublicHandle(userId: String, username: String, displayName: String, photoData: String?) {
        val snap = store.getAccountSnapshot(userId)
        viewTrackerRepo.publishPublicHandle(
            userId = userId,
            username = username,
            displayName = displayName,
            photoData = photoData,
            bio = snap?.bio.orEmpty(),
            bannerData = snap?.bannerData,
            online = snap?.online ?: true,
            showOnlineStatus = snap?.showOnlineStatus ?: true,
            verified = snap?.verified ?: false,
            accountStatus = snap?.accountStatus ?: "active"
        )
    }

    override suspend fun resolveUserByQrPayload(payload: String): DirectoryLookupResult? {
        val parsed = parseProfileLookupInput(payload) ?: return null
        val username = parsed.username
        val uid = parsed.uid
        if (username.isNotBlank()) {
            lookupUserByUsername(username, viewerUserId = activeUserIdOrNull().orEmpty())
                .getOrNull()
                ?.let { return it }
        }
        if (uid.isNotBlank()) {
            store.getAccountSnapshot(uid)?.let { snap ->
                return DirectoryLookupResult(
                    username = snap.username,
                    displayName = snap.displayName,
                    ownerUid = snap.userId.ifBlank { uid },
                    bio = snap.bio,
                    photoData = snap.photoData,
                    bannerData = snap.bannerData,
                    verified = snap.verified,
                    accountStatus = snap.accountStatus
                )
            }
        }
        if (username.isNotBlank() && uid.isNotBlank()) {
            return DirectoryLookupResult(
                username = username,
                displayName = username,
                ownerUid = uid,
                bio = "",
                photoData = null,
                verified = true,
                accountStatus = "active"
            )
        }
        return null
    }

    override val requiresInitialCloudSetup: Boolean = true

    override val incomingAlerts: Flow<IncomingMessageAlert> = store.incomingAlerts

    override fun observeConnectionState(): Flow<WsConnectionState> = combine(
        wsManager.connectionState,
        messagingRepo.isCloudListenerActive
    ) { wsState, cloudLive ->
        if (cloudLive && messagingRepo.currentAuthUid != null && wsState == WsConnectionState.LOCAL_SYNC) {
            WsConnectionState.CONNECTED
        } else {
            wsState
        }
    }

    override fun observePendingOutboxCount(): Flow<Int> = wsManager.pendingCount

    override fun updateWebSocketEndpoint(url: String) {
        wsManager.updateEndpoint(url)
    }

    private fun activeUserIdOrNull(): String? {
        return sessionUserId?.takeIf { it.isNotBlank() }
            ?: sessionUsername?.takeIf { it.isNotBlank() }
    }

    private suspend fun activeCloudUidFor(userId: String): String? {
        val authUid = messagingRepo.currentAuthUid?.takeIf { it.isNotBlank() } ?: return null
        if (authUid == userId) return authUid
        val account = store.getAccountSnapshot(userId)
        val activeUid = activeUserIdOrNull()
        val sessionMatches = activeUid == userId ||
            account?.provider == "google" ||
            account?.email?.isNotBlank() == true ||
            (account != null && com.google.firebase.auth.FirebaseAuth.getInstance().currentUser?.uid == authUid)
        return if (sessionMatches) authUid else null
    }

    private suspend fun resolveHandle(userId: String): String {
        val snap = store.getAccountSnapshot(userId)
        return snap?.username?.takeIf { it.isNotBlank() }
            ?: sessionUsername?.takeIf { it.isNotBlank() }
            ?: normalizeUsername(userId)
    }

    override suspend fun onNetworkReconnected() {
        wsManager.onNetworkAvailable()
        wsManager.flushOutboxNow()
        val uid = activeUserIdOrNull().orEmpty()
        if (uid.isNotBlank()) {
            wsManager.requestBackendSync(uid)
        }
    }

    override suspend fun verifyActiveBackendConnection(): Boolean {
        return wsManager.verifyConnectionHealth()
    }

    override fun observeIncomingCallSignals(userId: String): Flow<CallSignalEvent> = flow {
        val handle = resolveHandle(userId)
        emitAll(
            wsManager.incomingEvents.mapNotNull { envelope ->
                WebRtcSignalCodec.parseIncomingForUser(
                    envelope = envelope,
                    selfUserId = userId,
                    selfUsername = handle
                )
            }
        )
    }

    override suspend fun sendCallSignal(
        eventType: String,
        userId: String,
        payload: JSONObject
    ): Boolean {
        return wsManager.sendOrQueue(
            eventType = eventType,
            userId = userId,
            payload = payload
        )
    }

    override fun observeUserProfile(userId: String): Flow<UserProfile?> =
        store.observeProfile(userId)

    override fun observeContacts(userId: String): Flow<List<ChatThread>> =
        store.observeContacts(userId)

    override fun observeMessages(userId: String, contactId: String): Flow<List<ChatMessage>> =
        store.observeMessages(userId, contactId)

    override fun observeStories(userId: String): Flow<List<StoryItem>> =
        store.observeStories(userId)

    override fun observeStoryViews(userId: String, storyId: String): Flow<List<StoryViewRecord>> =
        store.observeStoryViews(userId, storyId)

    override suspend fun postStory(
        userId: String,
        mediaData: String,
        caption: String,
        storyFont: String,
        mediaType: String,
        musicTag: String,
        overlayText: String,
        overlayColorHex: Long,
        overlayYFraction: Double,
        overlayXFraction: Double,
        stickersJson: String,
        drawingJson: String,
        cropMode: String,
        rotationDegrees: Long
    ): Result<String> {
        val res = store.postStory(
            usernameKey = userId,
            mediaData = mediaData,
            caption = caption,
            storyFont = storyFont,
            mediaType = mediaType,
            musicTag = musicTag,
            overlayText = overlayText,
            overlayColorHex = overlayColorHex,
            overlayYFraction = overlayYFraction,
            overlayXFraction = overlayXFraction,
            stickersJson = stickersJson,
            drawingJson = drawingJson,
            cropMode = cropMode,
            rotationDegrees = rotationDegrees
        )
        res.onSuccess { storyId ->
            val profile = store.getAccountSnapshot(userId)
            val handle = profile?.username?.ifBlank { resolveHandle(userId) } ?: resolveHandle(userId)
            val displayName = profile?.displayName?.ifBlank { handle } ?: handle
            val authorPhoto = profile?.photoData
            val createdStory = store.getStoryById(storyId)
            val createdAtMs = createdStory?.createdAtMs ?: System.currentTimeMillis()
            val expiresAtMs = createdStory?.expiresAtMs ?: (createdAtMs + com.example.data.model.STORY_DURATION_MS)
            if (createdStory != null && messagingRepo.currentAuthUid != null) {
                messagingRepo.postStory(createdStory)
            }

            wsManager.sendOrQueue(
                eventType = WsEventType.STORY_POST,
                userId = userId,
                payload = JSONObject().apply {
                    put("storyId", storyId)
                    put("userId", userId)
                    put("senderUserId", userId)
                    put("senderUsername", handle)
                    put("authorUid", userId)
                    put("authorUsername", handle)
                    put("authorName", displayName)
                    if (authorPhoto != null) put("authorPhotoData", authorPhoto) else put("authorPhotoData", JSONObject.NULL)
                    put("mediaType", mediaType)
                    put("caption", caption)
                    put("storyFont", storyFont)
                    put("musicTag", musicTag)
                    put("overlayText", overlayText)
                    put("overlayColorHex", overlayColorHex)
                    put("overlayYFraction", overlayYFraction)
                    put("overlayXFraction", overlayXFraction)
                    put("stickersJson", stickersJson)
                    put("drawingJson", drawingJson)
                    put("cropMode", cropMode)
                    put("rotationDegrees", rotationDegrees)
                    put("mediaData", mediaData)
                    put("createdAtMs", createdAtMs)
                    put("expiresAtMs", expiresAtMs)
                    put("broadcast", true)
                    put("room", "global")
                },
                dedupeKey = "story_$storyId"
            )
        }
        return res
    }

    override suspend fun recordStoryView(userId: String, storyId: String): Result<Unit> {
        val res = store.recordStoryView(userId, storyId)
        if (res.isSuccess && storyId.isNotBlank()) {
            if (messagingRepo.currentAuthUid != null) {
                messagingRepo.recordStoryView(storyId)
            }
            val profile = store.getAccountSnapshot(userId)
            val handle = profile?.username?.ifBlank { resolveHandle(userId) } ?: resolveHandle(userId)
            val displayName = profile?.displayName?.ifBlank { handle } ?: handle
            val photoData = profile?.photoData
            val story = store.getStoryById(storyId)
            val storyOwnerUid = story?.userId.orEmpty()
            val storyOwnerUsername = story?.authorUsername.orEmpty()

            wsManager.sendOrQueue(
                eventType = WsEventType.STORY_VIEW,
                userId = userId,
                payload = JSONObject().apply {
                    put("storyId", storyId)
                    put("viewerUid", userId)
                    put("senderUserId", userId)
                    put("senderUsername", handle)
                    put("viewerUsername", handle)
                    put("viewerName", displayName)
                    if (photoData != null) put("viewerPhotoData", photoData) else put("viewerPhotoData", JSONObject.NULL)
                    put("viewedAtMs", System.currentTimeMillis())
                    put("to", storyOwnerUid.ifBlank { storyOwnerUsername })
                    put("target", storyOwnerUid.ifBlank { storyOwnerUsername })
                    put("recipientUserId", storyOwnerUid)
                    put("recipientUsername", storyOwnerUsername)
                    put("broadcast", true)
                    put("room", "global")
                },
                dedupeKey = "story_view_${userId}_$storyId"
            )
        }
        return res
    }

    override suspend fun reactToStory(
        userId: String,
        storyId: String,
        liked: Boolean?,
        reactionEmoji: String?
    ): Result<Unit> {
        val res = store.reactToStory(userId, storyId, liked, reactionEmoji)
        if (res.isSuccess && storyId.isNotBlank()) {
            if (messagingRepo.currentAuthUid != null) {
                messagingRepo.reactToStory(storyId, liked)
            }
            val profile = store.getAccountSnapshot(userId)
            val handle = profile?.username?.ifBlank { resolveHandle(userId) } ?: resolveHandle(userId)
            val story = store.getStoryById(storyId)
            val storyOwnerUid = story?.userId.orEmpty()
            val storyOwnerUsername = story?.authorUsername.orEmpty()

            wsManager.sendOrQueue(
                eventType = WsEventType.STORY_REACT,
                userId = userId,
                payload = JSONObject().apply {
                    put("storyId", storyId)
                    put("viewerUid", userId)
                    put("viewerUsername", handle)
                    if (liked != null) put("liked", liked)
                    if (reactionEmoji != null) put("reactionEmoji", reactionEmoji)
                    put("to", storyOwnerUid.ifBlank { storyOwnerUsername })
                    put("target", storyOwnerUid.ifBlank { storyOwnerUsername })
                    put("recipientUserId", storyOwnerUid)
                    put("recipientUsername", storyOwnerUsername)
                },
                dedupeKey = "story_react_${userId}_$storyId"
            )
        }
        return res
    }

    override suspend fun replyToStory(
        userId: String,
        story: StoryItem,
        replyText: String
    ): Result<Unit> {
        val cleanReply = replyText.trim().take(2000)
        if (cleanReply.isBlank()) return Result.success(Unit)
        val res = store.replyToStory(userId, story, cleanReply)
        if (res.isSuccess) {
            val peerKey = story.userId.ifBlank { story.authorUsername }
            wsManager.sendOrQueue(
                eventType = WsEventType.MESSAGE_SEND,
                userId = userId,
                payload = JSONObject().apply {
                    put("senderUserId", userId)
                    put("senderUsername", resolveHandle(userId))
                    put("recipientUserId", peerKey)
                    put("recipientUsername", story.authorUsername)
                    put("text", cleanReply)
                    put("messageType", "text")
                    put("replyToMessageId", story.id)
                    put("replyToSender", story.authorName.ifBlank { story.authorUsername })
                }
            )
        }
        return res
    }

    override suspend fun deleteStory(userId: String, storyId: String): Result<Unit> {
        val res = store.deleteStory(userId, storyId)
        if (res.isSuccess && storyId.isNotBlank()) {
            if (messagingRepo.currentAuthUid != null) {
                messagingRepo.deleteStory(storyId)
            }
            val handle = resolveHandle(userId)
            wsManager.sendOrQueue(
                eventType = WsEventType.STORY_DELETE,
                userId = userId,
                payload = JSONObject().apply {
                    put("storyId", storyId)
                    put("userId", userId)
                    put("authorUid", userId)
                    put("authorUsername", handle)
                    put("broadcast", true)
                    put("room", "global")
                },
                dedupeKey = "story_del_$storyId"
            )
        }
        return res
    }

    override suspend fun purgeExpiredStories(userId: String) {
        store.purgeExpiredStories(userId)
    }

    override suspend fun ensureInitialUserSetup(
        userId: String,
        googleDisplayName: String?,
        googleEmail: String?,
        preferredDisplayName: String,
        preferredUsername: String,
        preferredDob: String,
        authFlowMode: AuthFlowMode,
        returningIdentifier: String,
        pendingPassword: String
    ): Result<UserSetupOutcome> = runCatching {
        val existing = store.getAccountSnapshot(userId)
        if (existing != null) {
            if (existing.accountStatus == "banned" || existing.bannedByAdmin) {
                return@runCatching UserSetupOutcome.Banned
            }
            val effectiveUid = existing.userId.ifBlank { userId }
            wsManager.attachSession(effectiveUid, existing.username)
            wsManager.requestBackendSync(effectiveUid)
            val cloudUid = activeCloudUidFor(effectiveUid)
            if (cloudUid != null) {
                messagingRepo.saveUserProfile(cloudUid, existing)
            }
            viewTrackerRepo.publishPublicHandle(
                userId = effectiveUid,
                username = existing.username,
                displayName = existing.displayName,
                photoData = existing.photoData,
                bio = existing.bio,
                bannerData = existing.bannerData,
                online = existing.online,
                showOnlineStatus = existing.showOnlineStatus,
                verified = existing.verified,
                accountStatus = existing.accountStatus
            )
            return@runCatching UserSetupOutcome.Allowed
        }

        val cleanEmail = googleEmail.orEmpty().trim()
        if (!googleDisplayName.isNullOrBlank() || cleanEmail.isNotBlank()) {
            val outcome = store.upsertGoogleAccount(
                uid = userId,
                displayName = googleDisplayName.orEmpty().ifBlank { preferredDisplayName },
                email = cleanEmail,
                emailVerified = isAdminEmail(cleanEmail),
                preferredUsername = preferredUsername,
                preferredDob = preferredDob.ifBlank { "2000-01-01" }
            )
            return@runCatching when (outcome) {
                is UsernameAuthResult.Success -> {
                    wsManager.attachSession(outcome.userId, outcome.username)
                    emitProfileSnapshotToWs(outcome.userId)
                    wsManager.requestBackendSync(outcome.userId)
                    UserSetupOutcome.Allowed
                }
                is UsernameAuthResult.Banned -> UserSetupOutcome.Banned
                is UsernameAuthResult.Error -> UserSetupOutcome.Rejected(outcome.message)
            }
        }

        if (authFlowMode == AuthFlowMode.SIGN_UP && preferredUsername.isNotBlank() && pendingPassword.length >= 6) {
            val handle = normalizeUsername(preferredUsername)
            val created = store.signUpUser(
                fullName = preferredDisplayName.ifBlank { handle },
                usernameInput = handle,
                dob = preferredDob.ifBlank { "2000-01-01" },
                password = pendingPassword,
                rePassword = pendingPassword,
                uid = userId
            )
            return@runCatching when (created) {
                is LocalAuthOutcome.Success -> {
                    wsManager.attachSession(userId, handle)
                    emitProfileSnapshotToWs(userId)
                    UserSetupOutcome.Allowed
                }
                is LocalAuthOutcome.Banned -> UserSetupOutcome.Banned
                is LocalAuthOutcome.Error -> UserSetupOutcome.Rejected(created.message)
            }
        }

        UserSetupOutcome.Rejected("Account Not Found")
    }

    override suspend fun updateProfile(
        userId: String,
        displayName: String?,
        username: String?,
        bio: String?,
        dob: String?,
        photoData: String?,
        bannerData: String?
    ): Result<String?> {
        val oldHandle = store.getAccountSnapshot(userId)?.username?.takeIf { it.isNotBlank() }
        val result = store.updateProfile(
            usernameKey = userId,
            displayName = displayName,
            newUsername = username,
            bio = bio,
            dob = dob,
            photoData = photoData,
            bannerData = bannerData
        )
        result.onSuccess { movedUsername ->
            if (oldHandle != null && movedUsername != null && oldHandle != movedUsername) {
                viewTrackerRepo.deletePublicHandle(oldHandle)
            }
            val lookupKey = movedUsername ?: userId
            emitProfileSnapshotToWs(lookupKey)
            if (!movedUsername.isNullOrBlank()) {
                wsManager.attachSession(userId, movedUsername)
            }
        }
        return result
    }

    private suspend fun emitProfileSnapshotToWs(userKey: String) {
        val profile = store.getAccountSnapshot(userKey) ?: return
        val uid = profile.userId.ifBlank { userKey }
        val cloudUid = activeCloudUidFor(uid)
        if (cloudUid != null) {
            messagingRepo.saveUserProfile(cloudUid, profile)
        }
        viewTrackerRepo.publishPublicHandle(
            userId = uid,
            username = profile.username,
            displayName = profile.displayName,
            photoData = profile.photoData,
            bio = profile.bio,
            bannerData = profile.bannerData,
            online = profile.online,
            showOnlineStatus = profile.showOnlineStatus,
            verified = profile.verified,
            accountStatus = profile.accountStatus
        )
        wsManager.sendOrQueue(
            eventType = WsEventType.PROFILE_UPDATE,
            userId = uid,
            payload = JSONObject().apply {
                put("userId", uid)
                put("username", profile.username)
                put("displayName", profile.displayName)
                put("bio", profile.bio)
                put("dob", profile.dob)
                put("photoData", profile.photoData ?: JSONObject.NULL)
                put("bannerData", profile.bannerData ?: JSONObject.NULL)
                put("profileVisibility", profile.profileVisibility)
                put("showOnlineStatus", profile.showOnlineStatus)
                put("online", profile.online)
                put("verified", profile.verified)
                put("accountStatus", profile.accountStatus)
                put("bannedByAdmin", profile.bannedByAdmin)
                put("updatedAtSec", System.currentTimeMillis() / 1000L)
            },
            dedupeKey = "profile_$uid"
        )
    }

    override suspend fun updatePrivacySettings(
        userId: String,
        profileVisibility: String,
        allowedViewerUids: List<String>,
        maxProfileViewers: Long,
        showOnlineStatus: Boolean
    ): Result<Unit> {
        val res = store.updatePrivacySettings(
            usernameKey = userId,
            profileVisibility = profileVisibility,
            allowedViewerUids = allowedViewerUids,
            maxProfileViewers = maxProfileViewers,
            showOnlineStatus = showOnlineStatus
        )
        if (res.isSuccess) {
            emitProfileSnapshotToWs(userId)
            val handle = resolveHandle(userId)
            wsManager.sendOrQueue(
                eventType = WsEventType.PRIVACY_UPDATE,
                userId = userId,
                payload = JSONObject().apply {
                    put("userId", userId)
                    put("username", handle)
                    put("profileVisibility", ProfileVisibilityMode.fromKey(profileVisibility).key)
                    put("allowedViewerUids", JSONArray(allowedViewerUids))
                    put("maxProfileViewers", maxProfileViewers)
                    put("showOnlineStatus", showOnlineStatus)
                    put("online", showOnlineStatus)
                    put("updatedAtSec", System.currentTimeMillis() / 1000L)
                },
                dedupeKey = "privacy_$userId"
            )
        }
        return res
    }

    override suspend fun changePassword(
        userId: String,
        currentPassword: String,
        newPassword: String
    ): Result<Unit> {
        val res = store.changePassword(userId, currentPassword, newPassword)
        if (res.isSuccess) {
            val snap = store.exportAccountSnapshot(userId)
            val handle = resolveHandle(userId)
            wsManager.sendOrQueue(
                eventType = WsEventType.PASSWORD_CHANGE,
                userId = userId,
                payload = JSONObject().apply {
                    put("userId", userId)
                    put("username", handle)
                    snap?.optString("passwordSalt", "")?.takeIf { it.isNotBlank() }?.let { put("passwordSalt", it) }
                    snap?.optString("passwordHash", "")?.takeIf { it.isNotBlank() }?.let { put("passwordHash", it) }
                    put("newPassword", newPassword)
                    put("updatedAtSec", System.currentTimeMillis() / 1000L)
                },
                dedupeKey = "pw_change_$userId"
            )
            if (snap != null) {
                wsManager.sendOrQueue(
                    eventType = WsEventType.ACCOUNT_BACKUP,
                    userId = userId,
                    payload = JSONObject().apply {
                        put("userId", userId)
                        put("username", handle)
                        put("account", snap)
                        put("updatedAtSec", System.currentTimeMillis() / 1000L)
                    },
                    dedupeKey = "backup_$userId"
                )
            }
        }
        return res
    }

    override suspend fun refreshUserData(userId: String): Result<Unit> {
        wsManager.flushOutboxNow()
        wsManager.requestBackendSync(userId)
        return store.refreshUserData(userId)
    }

    override suspend fun refreshPeerProfile(userId: String, contactId: String) {
        val thread = store.getThreadSnapshot(userId, contactId) ?: return
        if (thread.threadType != "chat") return
        wsManager.sendOrQueue(
            eventType = WsEventType.SYNC_REQUEST,
            userId = userId,
            payload = JSONObject().apply {
                put("userId", userId)
                put("targetPeerUid", thread.peerUid)
                put("targetUsername", thread.username)
            },
            dedupeKey = "peer_sync_$contactId"
        )
    }

    override suspend fun syncAccountSettings(
        userId: String,
        themeMode: ThemeMode?,
        notificationsEnabled: Boolean?,
        smartAiEnabled: Boolean?,
        appLockPinHash: String?
    ) {
        store.updateAccountSettings(
            usernameKey = userId,
            themeMode = themeMode,
            notificationsEnabled = notificationsEnabled,
            smartAiEnabled = smartAiEnabled,
            appLockPinHash = appLockPinHash
        )
        val cloudUid = activeCloudUidFor(userId)
        if (cloudUid != null) {
            store.getAccountSnapshot(userId)?.let { snap ->
                messagingRepo.saveUserProfile(
                    uid = cloudUid,
                    profile = snap,
                    themeModeOverride = themeMode?.name,
                    notificationsOverride = notificationsEnabled,
                    smartAiOverride = smartAiEnabled,
                    appLockPinHashOverride = appLockPinHash
                )
            }
        }
        wsManager.sendOrQueue(
            eventType = WsEventType.SETTINGS_SYNC,
            userId = userId,
            payload = JSONObject().apply {
                put("userId", userId)
                themeMode?.let { put("themeMode", it.name) }
                notificationsEnabled?.let { put("notificationsEnabled", it) }
                smartAiEnabled?.let { put("smartAiEnabled", it) }
                appLockPinHash?.let { put("appLockPinHash", it) }
            },
            dedupeKey = "settings_$userId"
        )
    }

    override suspend fun lookupUserByUsername(
        username: String,
        viewerUserId: String
    ): Result<DirectoryLookupResult?> {
        val cleanHandle = parseProfileLookupInput(username)?.username?.takeIf { it.isNotBlank() }
            ?: exactUsernameOrNull(username)
            ?: return Result.success(null)
        val localResult = store.lookupUserByUsername(cleanHandle, viewerUserId)
        val localMatch = localResult.getOrNull()
        if (localMatch != null) return localResult
        return when (val detailed = viewTrackerRepo.resolvePublicHandleDetailed(cleanHandle)) {
            is PublicHandleLookupResult.Found -> {
                val handleData = detailed.data
                val resolvedHandle = (handleData["handle"] as? String)?.takeIf { it.isNotBlank() } ?: cleanHandle
                val resolvedName = (handleData["displayName"] as? String)?.takeIf { it.isNotBlank() } ?: resolvedHandle
                val resolvedUid = (handleData["authUid"] as? String)?.takeIf { it.isNotBlank() }
                    ?: (handleData["userId"] as? String).orEmpty()
                val resolvedPhoto = (handleData["photoData"] as? String)?.takeIf { it.isNotBlank() }
                val resolvedBanner = (handleData["bannerData"] as? String)?.takeIf { it.isNotBlank() }
                val resolvedBio = (handleData["bio"] as? String).orEmpty()
                val resolvedVerified = (handleData["verified"] as? Boolean) ?: false
                val resolvedStatus = (handleData["accountStatus"] as? String).orEmpty().ifBlank { "active" }
                Result.success(
                    DirectoryLookupResult(
                        username = resolvedHandle,
                        displayName = resolvedName,
                        ownerUid = resolvedUid,
                        bio = resolvedBio,
                        photoData = resolvedPhoto,
                        bannerData = resolvedBanner,
                        verified = resolvedVerified,
                        accountStatus = resolvedStatus
                    )
                )
            }
            is PublicHandleLookupResult.NotFound -> localResult
            is PublicHandleLookupResult.Unauthenticated -> {
                Result.failure(IllegalStateException(detailed.message))
            }
            is PublicHandleLookupResult.Error -> {
                Result.failure(IllegalStateException(detailed.message))
            }
        }
    }

    override suspend fun addContact(
        userId: String,
        name: String,
        username: String,
        phone: String,
        threadType: String,
        peerUid: String,
        isRegisteredPeer: Boolean,
        peerPhotoData: String?,
        peerBio: String
    ): Result<String> {
        val res = store.addContact(
            usernameKey = userId,
            name = name,
            contactUsername = username,
            phone = phone,
            threadType = threadType,
            peerUid = peerUid,
            isRegisteredPeer = isRegisteredPeer,
            peerPhotoDataOverride = peerPhotoData,
            peerBioOverride = peerBio
        )
        res.onSuccess { contactId ->
            val cloudUid = activeCloudUidFor(userId)
            if (cloudUid != null) {
                store.getThreadSnapshot(userId, contactId)?.let { thread ->
                    messagingRepo.upsertContact(cloudUid, thread)
                }
            }
            val selfSnap = store.getAccountSnapshot(userId)
            val selfHandle = selfSnap?.username?.takeIf { it.isNotBlank() } ?: resolveHandle(userId)
            val cleanTargetHandle = normalizeUsername(username)
            val peerTarget = peerUid.trim().ifBlank { cleanTargetHandle }
            wsManager.sendOrQueue(
                eventType = WsEventType.CONTACT_ADD,
                userId = userId,
                payload = JSONObject().apply {
                    put("userId", userId)
                    put("senderUserId", userId)
                    put("senderUsername", selfHandle)
                    put("senderDisplayName", selfSnap?.displayName?.ifBlank { selfHandle } ?: selfHandle)
                    put("senderBio", selfSnap?.bio.orEmpty())
                    put("senderPhotoData", selfSnap?.photoData ?: JSONObject.NULL)
                    put("senderVerified", selfSnap?.verified == true)
                    put("recipientUserId", peerUid)
                    put("recipientUsername", cleanTargetHandle)
                    put("to", peerTarget)
                    put("target", peerTarget)
                    put("recipient", cleanTargetHandle.ifBlank { peerUid })
                    put("contactId", contactId)
                    put("username", cleanTargetHandle)
                    put("name", name)
                    put("threadType", threadType)
                    put("peerUid", peerUid)
                    put("isRegisteredPeer", isRegisteredPeer)
                    if (peerPhotoData != null) put("peerPhotoData", peerPhotoData)
                    if (peerBio.isNotBlank()) put("peerBio", peerBio)
                },
                dedupeKey = "contact_add_${userId}_${peerTarget.ifBlank { contactId }}"
            )
        }
        return res
    }

    override suspend fun setContactTyping(
        userId: String,
        contactId: String,
        isTyping: Boolean
    ): Result<Unit> {
        val res = store.setContactTyping(userId, contactId, isTyping)
        if (res.isSuccess) {
            val thread = store.getThreadSnapshot(userId, contactId)
            val senderHandle = resolveHandle(userId)
            val peerTarget = thread?.peerUid.orEmpty().ifBlank { thread?.username.orEmpty() }
            wsManager.sendOrQueue(
                eventType = WsEventType.TYPING_STATUS,
                userId = userId,
                payload = JSONObject().apply {
                    put("senderUserId", userId)
                    put("senderUsername", senderHandle)
                    put("contactId", contactId)
                    put("userId", peerTarget)
                    put("recipientUserId", thread?.peerUid.orEmpty())
                    put("recipientUsername", thread?.username.orEmpty())
                    put("to", peerTarget)
                    put("target", peerTarget)
                    put("recipient", thread?.username.orEmpty().ifBlank { thread?.peerUid.orEmpty() })
                    put("typing", isTyping)
                },
                dedupeKey = "typing_${userId}_$contactId"
            )
        }
        return res
    }

    override suspend fun sendMessage(
        userId: String,
        contactId: String,
        sender: String,
        text: String,
        aiGenerated: Boolean,
        incrementUnreadIfThem: Boolean,
        messageType: String,
        mediaData: String?,
        durationSec: Long,
        replyToText: String?,
        replyToSender: String?,
        replyToMessageId: String?,
        isOneSeen: Boolean,
        isOpened: Boolean
    ): Result<Unit> {
        val res = store.sendMessageWithDispatchSnapshot(
            usernameKey = userId,
            contactId = contactId,
            sender = sender,
            text = text,
            aiGenerated = aiGenerated,
            incrementUnreadIfThem = incrementUnreadIfThem,
            messageType = messageType,
            mediaData = mediaData,
            durationSec = durationSec,
            replyToText = replyToText,
            replyToSender = replyToSender,
            replyToMessageId = replyToMessageId,
            isOneSeen = isOneSeen,
            isOpened = isOpened
        )
        res.onSuccess { snapshot ->
            if (sender == "me") {
                val sentMsg = snapshot.sentMessage
                val senderProfile = snapshot.senderProfile
                val senderHandle = senderProfile.username.ifBlank { resolveHandle(userId) }
                val peerUsername = snapshot.peerUsername.trim().removePrefix("@").lowercase()
                var peerUid = snapshot.peerUid.trim()
                val cloudUid = activeCloudUidFor(userId)
                if ((peerUid.isBlank() || peerUid.startsWith("gusr_")) &&
                    peerUsername.isNotBlank() &&
                    cloudUid != null
                ) {
                    val resolvedCloudUid = (viewTrackerRepo.resolvePublicHandle(peerUsername)?.get("authUid") as? String)
                        ?.trim()
                        .orEmpty()
                    if (resolvedCloudUid.isNotBlank() && resolvedCloudUid != cloudUid) {
                        peerUid = resolvedCloudUid
                    }
                }
                val peerTarget = peerUid.ifBlank { peerUsername }
                val canonicalContactId = sentMsg.contactId.ifBlank { contactId }
                val threadSnap = store.getThreadSnapshot(userId, canonicalContactId)
                if (peerUid.isNotBlank() && cloudUid != null) {
                    messagingRepo.sendMessage(
                        senderUid = cloudUid,
                        peerUid = peerUid,
                        messageId = sentMsg.id,
                        senderUsername = senderHandle,
                        senderDisplayName = senderProfile.displayName.ifBlank { senderHandle },
                        senderPhotoData = senderProfile.photoData,
                        senderContactId = canonicalContactId,
                        text = sentMsg.text,
                        messageType = sentMsg.messageType,
                        mediaData = sentMsg.mediaData ?: mediaData,
                        durationSec = sentMsg.durationSec,
                        timeLabel = sentMsg.timeLabel,
                        isOneSeen = sentMsg.isOneSeen,
                        aiGenerated = sentMsg.aiGenerated,
                        replyToText = sentMsg.replyToText ?: replyToText,
                        replyToSender = sentMsg.replyToSender ?: replyToSender,
                        replyToMessageId = sentMsg.replyToMessageId ?: replyToMessageId
                    )
                    if (threadSnap != null) {
                        messagingRepo.upsertContact(
                            cloudUid,
                            if (threadSnap.peerUid.isBlank()) threadSnap.copy(peerUid = peerUid) else threadSnap
                        )
                    }
                }
                val payload = JSONObject().apply {
                    put("senderUserId", userId)
                    put("senderUsername", senderHandle)
                    put("senderDisplayName", senderProfile.displayName.ifBlank { senderHandle })
                    put("senderBio", senderProfile.bio)
                    put("senderPhotoData", senderProfile.photoData ?: JSONObject.NULL)
                    put("senderBannerData", senderProfile.bannerData ?: JSONObject.NULL)
                    put("recipientUserId", peerUid)
                    put("recipientUsername", peerUsername)
                    put("to", peerTarget)
                    put("target", peerTarget)
                    put("recipient", peerUsername.ifBlank { peerUid })
                    put("from", senderHandle.ifBlank { userId })
                    put("sender", senderHandle.ifBlank { userId })
                    put(
                        "roomId",
                        "chat_${listOf(userId, peerTarget).filter { it.isNotBlank() }.sorted().joinToString("_")}"
                    )
                    put("senderContactId", canonicalContactId)
                    put("contactId", canonicalContactId)
                    put("threadType", threadSnap?.threadType ?: "chat")
                    put("threadName", threadSnap?.name.orEmpty())
                    put("senderMessageId", sentMsg.id)
                    put("messageId", sentMsg.id)
                    put("text", sentMsg.text)
                    put("messageType", sentMsg.messageType)
                    put("mediaData", (sentMsg.mediaData ?: mediaData) ?: JSONObject.NULL)
                    put("durationSec", sentMsg.durationSec)
                    put("timeLabel", sentMsg.timeLabel)
                    put("createdAtSec", sentMsg.createdAt?.seconds ?: (System.currentTimeMillis() / 1000L))
                    put("replyToText", (sentMsg.replyToText ?: replyToText) ?: JSONObject.NULL)
                    put("replyToSender", (sentMsg.replyToSender ?: replyToSender) ?: JSONObject.NULL)
                    put("replyToMessageId", (sentMsg.replyToMessageId ?: replyToMessageId) ?: JSONObject.NULL)
                    put("isOneSeen", sentMsg.isOneSeen)
                    put("oneSeen", sentMsg.isOneSeen)
                    put("isOpened", sentMsg.isOpened)
                    put("opened", sentMsg.isOpened)
                }
                wsManager.sendOrQueue(
                    eventType = WsEventType.MESSAGE_SEND,
                    userId = userId,
                    payload = payload,
                    dedupeKey = sentMsg.id.takeIf { it.isNotBlank() }?.let { "msg_$it" } ?: ""
                )
            }
        }
        return res.map { }
    }

    override suspend fun markMessageOpened(
        userId: String,
        contactId: String,
        messageId: String
    ): Result<Unit> {
        val msgSnapshot = store.getMessageSnapshot(userId, contactId, messageId)
        val res = store.markMessageOpened(userId, contactId, messageId)
        val thread = store.getThreadSnapshot(userId, contactId)
        val peerTarget = thread?.peerUid?.ifBlank { thread.username }.orEmpty()
        val readerHandle = resolveHandle(userId)
        val senderMsgId = msgSnapshot?.senderMessageId?.takeIf { it.isNotBlank() }
        val cloudUid = activeCloudUidFor(userId)
        if (thread?.peerUid?.isNotBlank() == true && cloudUid != null) {
            messagingRepo.markMessageOpened(cloudUid, thread.peerUid, senderMsgId ?: messageId)
        }
        wsManager.sendOrQueue(
            eventType = WsEventType.MESSAGE_OPENED,
            userId = userId,
            payload = JSONObject().apply {
                put("id", senderMsgId ?: messageId)
                put("messageId", messageId)
                if (senderMsgId != null) {
                    put("senderMessageId", senderMsgId)
                }
                put("type", WsEventType.MESSAGE_OPENED)
                put("contactId", thread?.id ?: contactId)
                put("recipientUserId", peerTarget)
                put("recipientUsername", thread?.username.orEmpty())
                put("to", peerTarget)
                put("target", peerTarget)
                put("from", readerHandle)
                put("senderUserId", userId)
                put("senderUsername", readerHandle)
                put("opened", true)
                put("isOpened", true)
            },
            dedupeKey = "opened_${userId}_$messageId"
        )
        return res
    }

    override suspend fun deleteMessage(
        userId: String,
        contactId: String,
        messageId: String
    ): Result<Unit> {
        val thread = store.getThreadSnapshot(userId, contactId)
        val msgSnapshot = store.getMessageSnapshot(userId, contactId, messageId)
        val senderProfile = store.getAccountSnapshot(userId)
        val senderHandle = senderProfile?.username?.takeIf { it.isNotBlank() } ?: resolveHandle(userId)
        val res = store.deleteMessage(userId, contactId, messageId)
        if (res.isSuccess) {
            val peerTarget = thread?.peerUid.orEmpty().ifBlank { thread?.username.orEmpty() }
            val senderMessageId = msgSnapshot?.senderMessageId.orEmpty().trim()
            val senderContactId = msgSnapshot?.senderContactId.orEmpty().trim()
            val cloudUid = activeCloudUidFor(userId)
            if (thread?.peerUid?.isNotBlank() == true && cloudUid != null) {
                messagingRepo.deleteMessagePermanently(
                    selfUid = cloudUid,
                    peerUid = thread.peerUid,
                    messageIds = listOfNotNull(messageId, senderMessageId.takeIf { it.isNotBlank() })
                )
            }
            val idsArray = JSONArray().apply {
                put(messageId)
                if (senderMessageId.isNotBlank() && senderMessageId != messageId) {
                    put(senderMessageId)
                }
            }
            wsManager.sendOrQueue(
                eventType = WsEventType.MESSAGE_DELETE,
                userId = userId,
                payload = JSONObject().apply {
                    put("userId", userId)
                    put("contactId", contactId)
                    put("messageId", messageId)
                    put("id", messageId)
                    if (senderMessageId.isNotBlank()) put("senderMessageId", senderMessageId)
                    if (senderContactId.isNotBlank()) put("senderContactId", senderContactId)
                    put("messageIds", idsArray)
                    put("ids", idsArray)
                    put("senderUserId", userId)
                    put("senderUsername", senderHandle)
                    put("from", senderHandle)
                    put("permanent", true)
                    if (peerTarget.isNotBlank()) {
                        put("to", peerTarget)
                        put("target", peerTarget)
                        put("recipientUserId", thread?.peerUid.orEmpty())
                        put("recipientUsername", thread?.username.orEmpty())
                    }
                },
                dedupeKey = "del_msg_${userId}_$messageId"
            )
        }
        return res
    }

    override suspend fun startIncomingSync(userId: String, activeContactIdProvider: () -> String?) {
        val initialHandle = resolveHandle(userId)
        val syncMutex = Mutex()
        val seenEnvelopeQueue = ArrayDeque<String>()
        val seenEnvelopeSet = HashSet<String>(512)

        suspend fun handleEnvelope(envelope: WsEnvelope) {
            syncMutex.withLock {
                val envKey = envelope.id.trim().ifBlank {
                    "${envelope.type}:${envelope.timestampMs}:${envelope.payload.toString().hashCode()}"
                }
                if (!seenEnvelopeSet.add(envKey)) return@withLock
                while (seenEnvelopeQueue.size >= 512) {
                    seenEnvelopeQueue.removeFirstOrNull()?.let { seenEnvelopeSet.remove(it) }
                }
                seenEnvelopeQueue.addLast(envKey)

                when (envelope.type) {
                    WsEventType.MESSAGE_SEND -> {
                        val p = envelope.payload
                        val liveHandle = store.getAccountSnapshot(userId)?.username?.takeIf { it.isNotBlank() } ?: initialHandle
                        val roomTarget = p.optString("room").takeIf { !p.isNull("room") && !it.equals("null", true) }.orEmpty()
                            .removePrefix("user_")
                        val recipient = p.optString("recipientUserId").takeIf { !p.isNull("recipientUserId") && !it.equals("null", true) }.orEmpty()
                            .ifBlank { p.optString("to").takeIf { !p.isNull("to") && !it.equals("null", true) }.orEmpty() }
                            .ifBlank { p.optString("target").takeIf { !p.isNull("target") && !it.equals("null", true) }.orEmpty() }
                            .ifBlank { roomTarget }
                        val recipientHandle = p.optString("recipientUsername").takeIf { !p.isNull("recipientUsername") && !it.equals("null", true) }.orEmpty()
                            .ifBlank { p.optString("recipient").takeIf { !p.isNull("recipient") && !it.equals("null", true) }.orEmpty() }
                        val senderId = p.optString("senderUserId").takeIf { !p.isNull("senderUserId") && !it.equals("null", true) }.orEmpty()
                            .ifBlank { p.optString("from").takeIf { !p.isNull("from") && !it.equals("null", true) }.orEmpty() }
                            .ifBlank { p.optString("sender").takeIf { !p.isNull("sender") && !it.equals("null", true) }.orEmpty() }
                            .ifBlank { envelope.userId }
                        val senderHandle = p.optString("senderUsername").takeIf { !p.isNull("senderUsername") && !it.equals("null", true) }.orEmpty()
                            .ifBlank { p.optString("from").takeIf { !p.isNull("from") && !it.equals("null", true) }.orEmpty() }
                            .ifBlank { p.optString("sender").takeIf { !p.isNull("sender") && !it.equals("null", true) }.orEmpty() }

                        val normSelfHandle = normalizeUsername(liveHandle)
                        val normSelfId = normalizeUsername(userId)
                        val normSenderId = normalizeUsername(senderId)
                        val normSenderHandle = normalizeUsername(senderHandle)
                        val normRecipient = normalizeUsername(recipient)
                        val normRecipientHandle = normalizeUsername(recipientHandle)

                        val isFromMe = (senderId.isNotBlank() && senderId == userId) ||
                            (normSelfId.isNotBlank() && normSenderId == normSelfId) ||
                            (normSelfHandle.isNotBlank() && (normSenderHandle == normSelfHandle || normSenderId == normSelfHandle))

                        val matchesSelf = (recipient.isNotBlank() && recipient == userId) ||
                            (normSelfId.isNotBlank() && (normRecipient == normSelfId || normRecipient == "user_$normSelfId" || normRecipientHandle == normSelfId)) ||
                            (normSelfHandle.isNotBlank() && (normRecipientHandle == normSelfHandle || normRecipient == normSelfHandle || normRecipient == "user_$normSelfHandle"))

                        if (matchesSelf && !isFromMe) {
                            val activeCid = activeContactIdProvider()?.takeIf { it.isNotBlank() }
                            val deliveredCid = store.applyIncomingRemoteMessage(
                                payload = p,
                                fallbackRecipientUserId = userId,
                                markReadIfContactId = activeCid
                            )
                            val senderContactId = p.optString("senderContactId", p.optString("contactId"))
                            val senderMsgId = p.optString("senderMessageId", p.optString("messageId"))
                            val markedReadNow = activeCid != null && deliveredCid != null && deliveredCid == activeCid
                            val receiptStatus = if (markedReadNow) {
                                MessageReceiptStatus.READ.key
                            } else {
                                MessageReceiptStatus.DELIVERED.key
                            }
                            if (senderId.isNotBlank() && senderContactId.isNotBlank()) {
                                wsManager.sendOrQueue(
                                    eventType = WsEventType.MESSAGE_RECEIPT,
                                    userId = userId,
                                    payload = JSONObject().apply {
                                        put("userId", senderId)
                                        put("recipientUserId", senderId)
                                        if (senderHandle.isNotBlank()) put("recipientUsername", senderHandle)
                                        put("senderUserId", userId)
                                        put("senderUsername", liveHandle)
                                        put("from", liveHandle)
                                        put("readerUsername", liveHandle)
                                        put("contactId", senderContactId)
                                        put("messageId", senderMsgId)
                                        put("receiptStatus", receiptStatus)
                                        put("to", senderId)
                                        put("target", senderId)
                                    },
                                    dedupeKey = "${receiptStatus}_${senderId}_$senderMsgId"
                                )
                            }
                        }
                    }
                    WsEventType.STORY_VIEW -> {
                        store.applyRemoteStoryView(envelope.payload)
                    }
                    WsEventType.STORY_REACT -> {
                        store.applyRemoteStoryReaction(envelope.payload)
                    }
                    WsEventType.STORY_POST -> {
                        store.applyRemoteStoryPost(envelope.payload)
                    }
                    WsEventType.STORY_DELETE -> {
                        store.applyRemoteStoryDelete(envelope.payload)
                    }
                    WsEventType.MESSAGE_DELETE -> {
                        store.applyRemoteMessageDelete(envelope.payload)
                    }
                    WsEventType.CHAT_CLEAR -> {
                        store.applyRemoteChatClear(envelope.payload)
                    }
                    WsEventType.CHAT_DELETE -> {
                        store.applyRemoteChatDelete(envelope.payload)
                    }
                    WsEventType.MESSAGE_RECEIPT,
                    WsEventType.MESSAGE_DELIVERED -> {
                        store.applyRemoteReceiptUpdate(envelope.payload)
                    }
                    WsEventType.MESSAGE_OPENED,
                    "msg_opened" -> {
                        store.applyRemoteMessageOpened(envelope.payload)
                    }
                    WsEventType.PROFILE_UPDATE,
                    WsEventType.PRIVACY_UPDATE,
                    WsEventType.USER_PRESENCE -> {
                        store.applyRemoteProfileUpdate(envelope.payload)
                    }
                    WsEventType.TYPING_STATUS -> {
                        store.applyRemoteTypingStatus(envelope.payload)
                    }
                    WsEventType.CONTACT_ADD -> {
                        store.applyRemoteContactAdd(userId, envelope.payload)
                    }
                    WsEventType.PROFILE_CHAT_VIEW -> {
                        store.applyRemoteProfileChatView(userId, envelope.payload)
                    }
                    WsEventType.PROFILE_CHAT_VIEW_SEEN -> {
                        store.applyRemoteProfileViewsSeen(userId, envelope.payload)
                    }
                    WsEventType.MODERATION_ALERT -> {
                        val p = envelope.payload
                        store.appendModerationAlert(
                            alertType = p.optString("alertType", "report"),
                            reportedUid = p.optString("reportedUid", ""),
                            reportedUsername = p.optString("reportedUsername", ""),
                            reportedDisplayName = p.optString("reportedDisplayName", ""),
                            reporterUid = p.optString("reporterUid", ""),
                            reporterUsername = p.optString("reporterUsername", ""),
                            reason = p.optString("reason", "Other"),
                            appealMessage = p.optString("appealMessage", ""),
                            aiRecommendation = p.optString("aiRecommendation", "KEEP_BANNED"),
                            aiRiskLevel = p.optString("aiRiskLevel", "MEDIUM"),
                            aiAnalysis = p.optString("aiAnalysis", ""),
                            aiPrompt = p.optString("aiPrompt", ""),
                            alertId = p.optString("id", envelope.id)
                        )
                    }
                    WsEventType.MODERATION_ACTION -> {
                        val p = envelope.payload
                        val action = p.optString("action", "")
                        val targetUid = p.optString("uid", "")
                        val targetHandle = p.optString("username", "")
                        when (action) {
                            "ban" -> store.setAccountBanState(
                                uid = targetUid,
                                username = targetHandle,
                                banned = true,
                                alertIdToResolve = p.optString("alertId", ""),
                                resolvedStatus = "banned"
                            )
                            "unban", "recover" -> store.setAccountBanState(
                                uid = targetUid,
                                username = targetHandle,
                                banned = false,
                                alertIdToResolve = p.optString("alertId", ""),
                                resolvedStatus = "recovered"
                            )
                            "verify" -> store.setAccountVerifiedState(
                                uid = targetUid,
                                username = targetHandle,
                                verified = p.optBoolean("verified", false)
                            )
                            "ignore" -> store.ignoreModerationAlert(p.optString("alertId", ""))
                        }
                    }
                    WsEventType.SYNC_SNAPSHOT -> {
                        store.applyRemoteFullSyncSnapshot(userId, envelope.payload)
                    }
                    WsEventType.AUTH_RESULT -> {
                        val ok = envelope.payload.optBoolean("ok", true)
                        if (ok) {
                            store.restoreAccountFromRemoteSnapshot(envelope.payload)
                        }
                    }
                    WsEventType.SYNC_REQUEST -> {
                        wsManager.flushOutboxNow()
                    }
                }
            }
        }

        try {
            coroutineScope {
                val cloudSyncJob = launch(Dispatchers.IO) {
                    var currentListenerJob: Job? = null
                    var lastSyncedUid: String? = null
                    val auth = runCatching { com.google.firebase.auth.FirebaseAuth.getInstance() }.getOrNull()
                    if (auth != null) {
                        val authChannel = kotlinx.coroutines.channels.Channel<String?>(kotlinx.coroutines.channels.Channel.CONFLATED)
                        val listener = com.google.firebase.auth.FirebaseAuth.AuthStateListener { fbAuth ->
                            val uid = fbAuth.currentUser?.uid
                            authChannel.trySend(uid)
                        }
                        auth.addAuthStateListener(listener)
                        try {
                            for (activeUid in authChannel) {
                                if (activeUid != null && activeUid != lastSyncedUid) {
                                    lastSyncedUid = activeUid
                                    currentListenerJob?.cancel()
                                    runCatching {
                                        val contacts = store.getContactsSnapshot(userId)
                                        for (c in contacts) {
                                            messagingRepo.upsertContact(activeUid, c)
                                        }
                                    }
                                    currentListenerJob = launch(Dispatchers.IO) {
                                        messagingRepo.startRealtimeSync(userId, store, activeContactIdProvider)
                                    }
                                } else if (activeUid == null) {
                                    currentListenerJob?.cancel()
                                    currentListenerJob = null
                                    lastSyncedUid = null
                                }
                            }
                        } finally {
                            auth.removeAuthStateListener(listener)
                            currentListenerJob?.cancel()
                        }
                    } else if (messagingRepo.currentAuthUid != null) {
                        messagingRepo.startRealtimeSync(userId, store, activeContactIdProvider)
                    }
                }
                val collectorJob = launch(start = CoroutineStart.UNDISPATCHED) {
                    wsManager.incomingEvents.collect { envelope ->
                        handleEnvelope(envelope)
                    }
                }
                val buffered = wsManager.registerSyncCollector()
                for (bufferedEnvelope in buffered) {
                    handleEnvelope(bufferedEnvelope)
                }
                wsManager.attachSession(userId, initialHandle)
                collectorJob.join()
                cloudSyncJob?.cancel()
            }
        } catch (e: CancellationException) {
            throw e
        } finally {
            wsManager.unregisterSyncCollector()
        }
    }

    override suspend fun setUserPresence(userId: String, online: Boolean) {
        store.setUserPresence(userId, online)
        val profile = store.getAccountSnapshot(userId)
        val effectiveOnline = online && (profile?.showOnlineStatus ?: true)
        wsManager.sendOrQueue(
            eventType = WsEventType.USER_PRESENCE,
            userId = userId,
            payload = JSONObject().apply {
                put("userId", userId)
                put("username", profile?.username ?: resolveHandle(userId))
                put("online", effectiveOnline)
                put("showOnlineStatus", profile?.showOnlineStatus ?: true)
                put("updatedAtSec", System.currentTimeMillis() / 1000L)
            },
            dedupeKey = "presence_$userId"
        )
    }

    override fun queueOfflinePresence(userId: String) {
        wsManager.detachSession()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching { store.setUserPresence(userId, false) }
        }
    }

    override suspend fun markThreadRead(userId: String, contactId: String): Result<Unit> {
        val thread = store.getThreadSnapshot(userId, contactId)
        val res = store.markThreadRead(userId, contactId)
        if (res.isSuccess && thread != null && (thread.peerUid.isNotBlank() || thread.username.isNotBlank())) {
            val cloudUid = activeCloudUidFor(userId)
            if (thread.peerUid.isNotBlank() && cloudUid != null) {
                messagingRepo.markChatRead(cloudUid, thread.peerUid)
                messagingRepo.upsertContact(cloudUid, thread.copy(unreadCount = 0L))
            }
            val peerTarget = thread.peerUid.ifBlank { thread.username }
            val readerHandle = resolveHandle(userId)
            val lastIncomingMsg = store.getLastIncomingMessageSnapshot(userId, contactId)
            val targetMsgId = lastIncomingMsg?.id ?: thread.lastMessageId
            wsManager.sendOrQueue(
                eventType = WsEventType.MESSAGE_RECEIPT,
                userId = userId,
                payload = JSONObject().apply {
                    put("userId", peerTarget)
                    put("recipientUserId", thread.peerUid)
                    put("recipientUsername", thread.username)
                    put("senderUserId", userId)
                    put("senderUsername", readerHandle)
                    put("from", readerHandle)
                    put("readerUsername", readerHandle)
                    put("to", peerTarget)
                    put("target", peerTarget)
                    put("contactId", thread.id.ifBlank { contactId })
                    put("messageId", targetMsgId)
                    put("receiptStatus", MessageReceiptStatus.READ.key)
                    put("broadcast", true)
                    put("room", "global")
                },
                dedupeKey = "read_${userId}_${contactId}_$targetMsgId"
            )
        }
        return res
    }

    override suspend fun toggleLockChat(userId: String, contactId: String, locked: Boolean): Result<Unit> {
        val res = store.toggleLockChat(userId, contactId, locked)
        if (res.isSuccess) {
            emitChatStateUpdate(userId, contactId, "locked", locked)
        }
        return res
    }

    override suspend fun toggleBlockChat(userId: String, contactId: String, blocked: Boolean): Result<Unit> {
        val res = store.toggleBlockChat(userId, contactId, blocked)
        if (res.isSuccess) {
            emitChatStateUpdate(userId, contactId, "blocked", blocked)
        }
        return res
    }

    override suspend fun toggleArchiveChat(userId: String, contactId: String, archived: Boolean): Result<Unit> {
        val res = store.toggleArchiveChat(userId, contactId, archived)
        if (res.isSuccess) {
            emitChatStateUpdate(userId, contactId, "archived", archived)
        }
        return res
    }

    override suspend fun toggleMuteChat(userId: String, contactId: String, muted: Boolean): Result<Unit> {
        val res = store.toggleMuteChat(userId, contactId, muted)
        if (res.isSuccess) {
            emitChatStateUpdate(userId, contactId, "muted", muted)
        }
        return res
    }

    override suspend fun setDisappearingMessages(userId: String, contactId: String, seconds: Long): Result<Unit> {
        val res = store.setDisappearingMessages(userId, contactId, seconds)
        if (res.isSuccess) {
            emitChatStateUpdate(userId, contactId, "disappearingSeconds", seconds)
        }
        return res
    }

    override suspend fun setChatTheme(userId: String, contactId: String, themeKey: String): Result<Unit> {
        val res = store.setChatTheme(userId, contactId, themeKey)
        if (res.isSuccess) {
            emitChatStateUpdate(userId, contactId, "chatTheme", themeKey)
        }
        return res
    }

    private suspend fun emitChatStateUpdate(userId: String, contactId: String, field: String, value: Any) {
        val cloudUid = activeCloudUidFor(userId)
        if (cloudUid != null) {
            store.getThreadSnapshot(userId, contactId)?.let { thread ->
                messagingRepo.upsertContact(cloudUid, thread)
            }
        }
        wsManager.sendOrQueue(
            eventType = WsEventType.CHAT_STATE_UPDATE,
            userId = userId,
            payload = JSONObject().apply {
                put("userId", userId)
                put("contactId", contactId)
                put(field, value)
            },
            dedupeKey = "chat_state_${contactId}_$field"
        )
    }

    override suspend fun clearChatMessages(userId: String, contactId: String): Result<Unit> {
        val thread = store.getThreadSnapshot(userId, contactId)
        val res = store.clearChatMessages(userId, contactId)
        if (res.isSuccess) {
            val cloudUid = activeCloudUidFor(userId)
            if (thread?.peerUid?.isNotBlank() == true && cloudUid != null) {
                messagingRepo.clearChatMessages(cloudUid, thread.peerUid)
            }
            wsManager.sendOrQueue(
                eventType = WsEventType.CHAT_CLEAR,
                userId = userId,
                payload = JSONObject().apply {
                    put("userId", userId)
                    put("contactId", contactId)
                },
                dedupeKey = "chat_clear_$contactId"
            )
        }
        return res
    }

    override suspend fun renameChat(userId: String, contactId: String, newName: String): Result<Unit> {
        val res = store.renameChat(userId, contactId, newName)
        if (res.isSuccess) {
            emitChatStateUpdate(userId, contactId, "name", newName.trim().take(60))
        }
        return res
    }

    override suspend fun deleteChatPermanently(userId: String, contactId: String): Result<Unit> {
        val thread = store.getThreadSnapshot(userId, contactId)
        val res = store.deleteChatPermanently(userId, contactId)
        if (res.isSuccess) {
            val cloudUid = activeCloudUidFor(userId)
            if (cloudUid != null) {
                messagingRepo.deleteContact(cloudUid, contactId)
                if (thread?.peerUid?.isNotBlank() == true) {
                    messagingRepo.clearChatMessages(cloudUid, thread.peerUid)
                }
            }
            wsManager.sendOrQueue(
                eventType = WsEventType.CHAT_DELETE,
                userId = userId,
                payload = JSONObject().apply {
                    put("userId", userId)
                    put("contactId", contactId)
                },
                dedupeKey = "chat_del_$contactId"
            )
        }
        return res
    }

    override suspend fun reportUserAccount(
        userId: String,
        contact: ChatThread,
        reporterUsername: String,
        reason: String
    ): Result<ReportOutcome> {
        val res = store.reportUserAccount(
            usernameKey = userId,
            contact = contact,
            reporterUsername = reporterUsername,
            reason = reason
        )
        res.onSuccess { outcome ->
            if (outcome.ok) {
                wsManager.sendOrQueue(
                    eventType = WsEventType.MODERATION_REPORT,
                    userId = userId,
                    payload = JSONObject().apply {
                        put("reportedUid", contact.peerUid.ifBlank { contact.username })
                        put("reportedUsername", contact.username.ifBlank { contact.name })
                        put("reportedDisplayName", contact.name)
                        put("reporterUid", userId)
                        put("reporterUsername", reporterUsername.ifBlank { userId })
                        put("reason", reason.ifBlank { "Other" })
                        put("accountStatus", outcome.status)
                        put("reportCount", outcome.count)
                    }
                )
            }
        }
        return res
    }

    override fun observeModerationAlerts(): Flow<List<ModerationAlert>> =
        store.observeModerationAlerts()

    override fun observeAdminUsers(): Flow<List<AdminUserRecord>> =
        store.observeAdminUsers()

    override suspend fun ensureAdminConfigLocked(uid: String, email: String): Result<Unit> = runCatching {
        if (!isAdminEmail(email)) {
            throw SecurityException("Admin access is locked to verified $ADMIN_GMAIL.")
        }
        store.setAccountVerifiedState(uid = uid, username = "", verified = true)
    }

    override suspend fun ignoreModerationAlert(alertId: String): Result<Unit> {
        val res = store.ignoreModerationAlert(alertId)
        if (res.isSuccess) {
            wsManager.sendOrQueue(
                eventType = WsEventType.MODERATION_ACTION,
                userId = activeUserIdOrNull().orEmpty(),
                payload = JSONObject().apply {
                    put("action", "ignore")
                    put("alertId", alertId)
                },
                dedupeKey = "mod_ignore_$alertId"
            )
        }
        return res
    }

    override suspend fun banUserFromAlert(alert: ModerationAlert): Result<Unit> {
        val res = store.setAccountBanState(
            uid = alert.reportedUid,
            username = alert.reportedUsername,
            banned = true,
            alertIdToResolve = alert.id,
            resolvedStatus = "banned"
        )
        if (res.isSuccess) {
            wsManager.sendOrQueue(
                eventType = WsEventType.MODERATION_ACTION,
                userId = activeUserIdOrNull().orEmpty(),
                payload = JSONObject().apply {
                    put("action", "ban")
                    put("uid", alert.reportedUid)
                    put("username", alert.reportedUsername)
                    put("alertId", alert.id)
                },
                dedupeKey = "mod_ban_${alert.id}"
            )
        }
        return res
    }

    override suspend fun recoverUserFromAlert(alert: ModerationAlert): Result<Unit> {
        val res = store.setAccountBanState(
            uid = alert.reportedUid,
            username = alert.reportedUsername,
            banned = false,
            alertIdToResolve = alert.id,
            resolvedStatus = "recovered"
        )
        if (res.isSuccess) {
            wsManager.sendOrQueue(
                eventType = WsEventType.MODERATION_ACTION,
                userId = activeUserIdOrNull().orEmpty(),
                payload = JSONObject().apply {
                    put("action", "recover")
                    put("uid", alert.reportedUid)
                    put("username", alert.reportedUsername)
                    put("alertId", alert.id)
                },
                dedupeKey = "mod_recover_${alert.id}"
            )
        }
        return res
    }

    override suspend fun adminVerifyUser(uid: String, username: String, verified: Boolean): Result<Unit> {
        val res = store.setAccountVerifiedState(uid, username, verified)
        if (res.isSuccess) {
            wsManager.sendOrQueue(
                eventType = WsEventType.MODERATION_ACTION,
                userId = activeUserIdOrNull().orEmpty(),
                payload = JSONObject().apply {
                    put("action", "verify")
                    put("uid", uid)
                    put("username", username)
                    put("verified", verified)
                },
                dedupeKey = "mod_verify_$uid"
            )
        }
        return res
    }

    override suspend fun adminBanUser(uid: String, username: String): Result<Unit> {
        val res = store.setAccountBanState(uid = uid, username = username, banned = true)
        if (res.isSuccess) {
            wsManager.sendOrQueue(
                eventType = WsEventType.MODERATION_ACTION,
                userId = activeUserIdOrNull().orEmpty(),
                payload = JSONObject().apply {
                    put("action", "ban")
                    put("uid", uid)
                    put("username", username)
                },
                dedupeKey = "mod_ban_user_$uid"
            )
        }
        return res
    }

    override suspend fun adminUnbanUser(uid: String, username: String): Result<Unit> {
        val res = store.setAccountBanState(uid = uid, username = username, banned = false)
        if (res.isSuccess) {
            wsManager.sendOrQueue(
                eventType = WsEventType.MODERATION_ACTION,
                userId = activeUserIdOrNull().orEmpty(),
                payload = JSONObject().apply {
                    put("action", "unban")
                    put("uid", uid)
                    put("username", username)
                },
                dedupeKey = "mod_unban_user_$uid"
            )
        }
        return res
    }

    override suspend fun submitBanAppeal(
        userId: String,
        username: String,
        displayName: String,
        appealMessage: String,
        aiRecommendation: String,
        aiRiskLevel: String,
        aiAnalysis: String,
        aiPrompt: String
    ): Result<Unit> = submitBannedAppeal(
        store = store,
        wsManager = wsManager,
        userId = userId,
        username = username,
        displayName = displayName,
        appealMessage = appealMessage,
        aiRecommendation = aiRecommendation,
        aiRiskLevel = aiRiskLevel,
        aiAnalysis = aiAnalysis,
        aiPrompt = aiPrompt
    )

    sealed interface UsernameAuthResult {
        data class Success(
            val userId: String,
            val username: String,
            val displayName: String,
            val dob: String,
            val email: String = "",
            val emailVerified: Boolean = false,
            val isNewUser: Boolean = false
        ) : UsernameAuthResult

        data class Banned(
            val userId: String,
            val username: String,
            val displayName: String,
            val photoData: String?,
            val message: String = "Your ID is banned"
        ) : UsernameAuthResult

        data class Error(val message: String) : UsernameAuthResult
    }

    companion object {
        const val PRESENCE_STALE_MS = 150_000L

        fun normalizeUsername(raw: String): String {
            return raw.trim()
                .lowercase()
                .replace(Regex("\\s+"), "")
                .replace(Regex("[^a-z0-9_-]"), "_")
                .trim('_')
        }

        fun exactUsernameOrNull(raw: String): String? {
            val candidate = raw.trim().removePrefix("@").lowercase()
            return if (candidate.length in 2..40 && candidate.matches(Regex("^[a-z0-9_-]+$"))) {
                candidate
            } else {
                null
            }
        }

        data class ParsedProfileLookup(
            val username: String,
            val uid: String = "",
            val isLinkOrPayload: Boolean = false
        )

        fun parseProfileLookupInput(raw: String): ParsedProfileLookup? {
            val trimmed = raw.trim()
            if (trimmed.isBlank()) return null
            val lower = trimmed.lowercase()

            fun queryParam(input: String, key: String): String {
                val query = input.substringAfter("?", "")
                if (query.isBlank()) return ""
                return query.split("&")
                    .mapNotNull { part ->
                        val eq = part.indexOf('=')
                        if (eq <= 0) null else part.substring(0, eq) to part.substring(eq + 1)
                    }
                    .firstOrNull { (k, _) -> k.equals(key, ignoreCase = true) }
                    ?.second
                    ?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
                    ?.trim()
                    .orEmpty()
            }

            if (lower.startsWith("nomichat://")) {
                val uRaw = queryParam(trimmed, "username").ifBlank {
                    trimmed.removePrefix("nomichat://").substringAfter("/u/", "").substringBefore("?").substringBefore("/")
                }.removePrefix("@")
                val uid = queryParam(trimmed, "uid")
                val cleanU = exactUsernameOrNull(uRaw).orEmpty()
                return if (cleanU.isNotBlank() || uid.isNotBlank()) {
                    ParsedProfileLookup(username = cleanU, uid = uid, isLinkOrPayload = true)
                } else null
            }

            if (lower.startsWith("http://") || lower.startsWith("https://") || lower.contains("nomichat.app/u/")) {
                val withoutQuery = trimmed.substringBefore("?").substringBefore("#").trimEnd('/')
                val handleFromPath = when {
                    withoutQuery.contains("/u/", ignoreCase = true) -> {
                        val idx = withoutQuery.lastIndexOf("/u/", ignoreCase = true)
                        withoutQuery.substring(idx + 3).substringBefore("/")
                    }
                    withoutQuery.contains("/user/", ignoreCase = true) -> {
                        val idx = withoutQuery.lastIndexOf("/user/", ignoreCase = true)
                        withoutQuery.substring(idx + 6).substringBefore("/")
                    }
                    else -> ""
                }.ifBlank { queryParam(trimmed, "username") }.removePrefix("@")
                val uid = queryParam(trimmed, "uid")
                val cleanU = exactUsernameOrNull(handleFromPath).orEmpty()
                return if (cleanU.isNotBlank() || uid.isNotBlank()) {
                    ParsedProfileLookup(username = cleanU, uid = uid, isLinkOrPayload = true)
                } else null
            }

            if (lower.contains("username=")) {
                val rawHandle = trimmed.substringAfter("username=").substringBefore("&").removePrefix("@").trim()
                val uid = if (lower.contains("uid=")) trimmed.substringAfter("uid=").substringBefore("&").trim() else ""
                val cleanU = exactUsernameOrNull(rawHandle).orEmpty()
                return if (cleanU.isNotBlank() || uid.isNotBlank()) {
                    ParsedProfileLookup(username = cleanU, uid = uid, isLinkOrPayload = true)
                } else null
            }

            val plain = exactUsernameOrNull(trimmed) ?: return null
            return ParsedProfileLookup(username = plain, uid = "", isLinkOrPayload = false)
        }

        fun canViewerSeeProfile(
            profileVisibility: String?,
            allowedViewerUids: List<String>,
            maxProfileViewers: Long,
            ownerUid: String?,
            viewerUid: String,
            viewerUsername: String = ""
        ): Boolean {
            val cleanOwner = ownerUid.orEmpty()
            if (cleanOwner.isNotBlank() && viewerUid.isNotBlank() && cleanOwner == viewerUid) return true
            if (viewerUsername.isNotBlank() && cleanOwner.equals(viewerUsername, ignoreCase = true)) return true
            return when (ProfileVisibilityMode.fromKey(profileVisibility)) {
                ProfileVisibilityMode.EVERYONE -> true
                ProfileVisibilityMode.NOBODY -> false
                ProfileVisibilityMode.SELECTED -> {
                    val cleanLimit = maxProfileViewers.coerceAtLeast(0L)
                    val effectiveAllowed = if (cleanLimit > 0L) {
                        allowedViewerUids.take(cleanLimit.toInt())
                    } else {
                        allowedViewerUids
                    }
                    (viewerUid.isNotBlank() && effectiveAllowed.contains(viewerUid)) ||
                        (viewerUsername.isNotBlank() && effectiveAllowed.any {
                            it.equals(viewerUsername, ignoreCase = true)
                        })
                }
            }
        }

        fun mergeThreadWithDirectory(
            thread: ChatThread,
            entry: UserDirectoryEntry?,
            nowMillis: Long = System.currentTimeMillis(),
            viewerUid: String = thread.userId,
            viewerUsername: String = ""
        ): ChatThread {
            if (entry == null) {
                return thread.copy(online = false)
            }
            if (thread.peerUid.isNotBlank() &&
                !entry.ownerUid.isNullOrBlank() &&
                entry.ownerUid != thread.peerUid
            ) {
                return thread.copy(online = false)
            }
            val syncedName = if (thread.customRenamed) {
                thread.name
            } else {
                entry.displayName.trim().ifBlank { thread.name }
            }
            val syncedUsername = entry.username.trim().ifBlank { thread.username }
            val syncedPhone = if (syncedUsername.isNotBlank() && thread.phone.startsWith("@")) {
                "@$syncedUsername"
            } else {
                thread.phone
            }
            val syncedStatus = if (entry.accountStatus == "banned" || entry.bannedByAdmin) "banned" else "active"
            val visibleToViewer = canViewerSeeProfile(
                profileVisibility = entry.profileVisibility,
                allowedViewerUids = entry.allowedViewerUids,
                maxProfileViewers = entry.maxProfileViewers,
                ownerUid = entry.ownerUid,
                viewerUid = viewerUid,
                viewerUsername = viewerUsername
            )
            val syncedPhoto = if (visibleToViewer) {
                entry.photoData?.takeIf { it.isNotBlank() } ?: thread.photoData
            } else null
            val syncedBanner = if (visibleToViewer) {
                entry.bannerData?.takeIf { it.isNotBlank() } ?: thread.bannerData
            } else null
            val syncedBio = if (visibleToViewer) {
                entry.bio.trim().ifBlank { thread.bio }
            } else ""
            val syncedVerified = entry.verified && syncedStatus != "banned"
            val updatedMs = entry.updatedAt?.let { it.seconds * 1000L + it.nanoseconds / 1_000_000L }
            val withinWindow = updatedMs == null || (nowMillis - updatedMs) <= PRESENCE_STALE_MS
            val realOnline = entry.showOnlineStatus && entry.online && syncedStatus != "banned" && withinWindow
            return thread.copy(
                name = syncedName,
                username = syncedUsername,
                phone = syncedPhone,
                bio = syncedBio,
                photoData = syncedPhoto,
                bannerData = syncedBanner,
                online = realOnline,
                verified = syncedVerified,
                accountStatus = syncedStatus,
                peerUid = thread.peerUid.ifBlank { entry.ownerUid.orEmpty() },
                isRegisteredPeer = thread.isRegisteredPeer || !entry.ownerUid.isNullOrBlank()
            )
        }

        suspend fun signUpUsernameAccount(
            store: LocalAuthStore,
            wsManager: NeonWebSocketManager? = null,
            fullName: String,
            usernameInput: String,
            dob: String,
            password: String,
            rePassword: String
        ): UsernameAuthResult {
            val cleanName = fullName.trim().take(60)
            val cleanHandle = exactUsernameOrNull(usernameInput)
            val cleanDob = dob.trim().take(20)

            if (cleanName.isEmpty() || usernameInput.trim().isEmpty() || cleanDob.isEmpty() ||
                password.isEmpty() || rePassword.isEmpty()
            ) {
                return UsernameAuthResult.Error("Please fill in all fields.")
            }
            if (cleanHandle == null) {
                val stripped = normalizeUsername(usernameInput)
                return if (stripped.length < 2) {
                    UsernameAuthResult.Error("Username must be at least 2 characters.")
                } else {
                    UsernameAuthResult.Error("Username cannot contain spaces or special characters.")
                }
            }
            if (password.length < 6) {
                return UsernameAuthResult.Error("Password must be at least 6 characters.")
            }
            if (password != rePassword) {
                return UsernameAuthResult.Error("Passwords do not match.")
            }

            val uid = PasswordHasher.generateUsernameUid()
            return when (
                val outcome = store.signUpUser(
                    fullName = cleanName,
                    usernameInput = cleanHandle,
                    dob = cleanDob,
                    password = password,
                    rePassword = rePassword,
                    uid = uid
                )
            ) {
                is LocalAuthOutcome.Success -> {
                    val savedProfile = store.getAccountSnapshot(cleanHandle)
                    val finalUid = savedProfile?.userId?.ifBlank { uid } ?: uid
                    val fullSnapshot = store.exportAccountSnapshot(cleanHandle)
                    val registerPayload = JSONObject().apply {
                        put("userId", finalUid)
                        put("username", cleanHandle)
                        put("displayName", cleanName)
                        put("dob", cleanDob)
                        put("password", password)
                        fullSnapshot?.optString("passwordSalt", "")?.takeIf { it.isNotBlank() }?.let { put("passwordSalt", it) }
                        fullSnapshot?.optString("passwordHash", "")?.takeIf { it.isNotBlank() }?.let { put("passwordHash", it) }
                        put("provider", "username")
                        put("bio", savedProfile?.bio ?: "Dream Big... 💚")
                        put("accountStatus", "active")
                        if (fullSnapshot != null) put("account", fullSnapshot)
                        put("updatedAtSec", System.currentTimeMillis() / 1000L)
                    }

                    if (wsManager?.hasRemoteEndpoint() == true) {
                        val rpcResp = wsManager.sendAuthRpc(
                            eventType = WsEventType.AUTH_REGISTER,
                            userId = finalUid,
                            payload = registerPayload
                        )
                        if (rpcResp != null && !rpcResp.payload.optBoolean("ok", true)) {
                            val serverMsg = rpcResp.payload.optString("error", "")
                                .ifBlank { rpcResp.payload.optString("message", "Unable to register account.") }
                            store.rollbackAccountByUsername(cleanHandle)
                            return UsernameAuthResult.Error(serverMsg)
                        }
                    }

                    wsManager?.attachSession(finalUid, cleanHandle, forceReconnect = true)
                    wsManager?.sendOrQueue(
                        eventType = WsEventType.AUTH_REGISTER,
                        userId = finalUid,
                        payload = registerPayload,
                        dedupeKey = "auth_register_$finalUid"
                    )
                    if (fullSnapshot != null) {
                        wsManager?.sendOrQueue(
                            eventType = WsEventType.ACCOUNT_BACKUP,
                            userId = finalUid,
                            payload = JSONObject().apply {
                                put("userId", finalUid)
                                put("username", cleanHandle)
                                put("account", fullSnapshot)
                                put("updatedAtSec", System.currentTimeMillis() / 1000L)
                            },
                            dedupeKey = "backup_$finalUid"
                        )
                    }
                    wsManager?.sendOrQueue(
                        eventType = WsEventType.PROFILE_UPDATE,
                        userId = finalUid,
                        payload = JSONObject().apply {
                            put("userId", finalUid)
                            put("username", cleanHandle)
                            put("displayName", cleanName)
                            put("dob", cleanDob)
                            put("bio", savedProfile?.bio ?: "Dream Big... 💚")
                            put("online", true)
                            put("showOnlineStatus", true)
                            put("accountStatus", "active")
                            put("updatedAtSec", System.currentTimeMillis() / 1000L)
                        },
                        dedupeKey = "profile_$finalUid"
                    )
                    UsernameAuthResult.Success(
                        userId = finalUid,
                        username = cleanHandle,
                        displayName = cleanName,
                        dob = cleanDob
                    )
                }
                is LocalAuthOutcome.Banned -> {
                    val snap = store.getAccountSnapshot(cleanHandle)
                    UsernameAuthResult.Banned(
                        userId = snap?.userId?.ifBlank { uid } ?: uid,
                        username = cleanHandle,
                        displayName = snap?.displayName?.ifBlank { cleanName } ?: cleanName,
                        photoData = snap?.photoData,
                        message = outcome.message
                    )
                }
                is LocalAuthOutcome.Error -> UsernameAuthResult.Error(outcome.message)
            }
        }

        suspend fun loginUsernameAccount(
            store: LocalAuthStore,
            wsManager: NeonWebSocketManager? = null,
            usernameInput: String,
            password: String
        ): UsernameAuthResult {
            val cleanHandle = exactUsernameOrNull(usernameInput)
            if (usernameInput.trim().isEmpty() || password.isEmpty()) {
                return UsernameAuthResult.Error("Please enter both username and password.")
            }
            if (cleanHandle == null) {
                return if (normalizeUsername(usernameInput).length < 2) {
                    UsernameAuthResult.Error("Account Not Found")
                } else {
                    UsernameAuthResult.Error("Username cannot contain spaces or special characters.")
                }
            }

            val localOutcome = store.returningLogin(cleanHandle, password)
            if (localOutcome is LocalAuthOutcome.Error && wsManager?.hasRemoteEndpoint() == true) {
                val rpcResp = wsManager.sendAuthRpc(
                    eventType = WsEventType.AUTH_LOGIN,
                    userId = cleanHandle,
                    payload = JSONObject().apply {
                        put("username", cleanHandle)
                        put("password", password)
                        put("requestedAtMs", System.currentTimeMillis())
                    }
                )
                if (rpcResp != null) {
                    val respPayload = rpcResp.payload
                    val ok = respPayload.optBoolean("ok", false)
                    val isBanned = respPayload.optBoolean("banned", false) ||
                        respPayload.optString("accountStatus", "") == "banned"
                    if (isBanned) {
                        store.restoreAccountFromRemoteSnapshot(respPayload, rawPasswordFallback = password)
                        val snap = store.getAccountSnapshot(cleanHandle)
                        return UsernameAuthResult.Banned(
                            userId = snap?.userId?.ifBlank { cleanHandle } ?: cleanHandle,
                            username = cleanHandle,
                            displayName = snap?.displayName?.ifBlank { cleanHandle } ?: cleanHandle,
                            photoData = snap?.photoData,
                            message = respPayload.optString("message", "Your ID is banned").ifBlank { "Your ID is banned" }
                        )
                    }
                    if (ok) {
                        val restored = store.restoreAccountFromRemoteSnapshot(respPayload, rawPasswordFallback = password)
                        if (restored is LocalAuthOutcome.Success) {
                            val snap = store.getAccountSnapshot(cleanHandle)
                            val uid = snap?.userId?.ifBlank { cleanHandle } ?: cleanHandle
                            val name = snap?.displayName?.ifBlank { cleanHandle } ?: cleanHandle
                            val dob = snap?.dob?.ifBlank { "2000-01-01" } ?: "2000-01-01"
                            wsManager.attachSession(uid, cleanHandle, forceReconnect = true)
                            wsManager.requestBackendSync(uid)
                            return UsernameAuthResult.Success(
                                userId = uid,
                                username = cleanHandle,
                                displayName = name,
                                dob = dob,
                                email = snap?.email.orEmpty(),
                                emailVerified = snap?.verified == true && isAdminEmail(snap?.email)
                            )
                        } else if (restored is LocalAuthOutcome.Banned) {
                            val snap = store.getAccountSnapshot(cleanHandle)
                            return UsernameAuthResult.Banned(
                                userId = snap?.userId?.ifBlank { cleanHandle } ?: cleanHandle,
                                username = cleanHandle,
                                displayName = snap?.displayName?.ifBlank { cleanHandle } ?: cleanHandle,
                                photoData = snap?.photoData,
                                message = restored.message
                            )
                        }
                    } else {
                        val serverErr = respPayload.optString("error", "")
                            .ifBlank { respPayload.optString("message", "") }
                        if (serverErr.isNotBlank()) {
                            return UsernameAuthResult.Error(serverErr)
                        }
                    }
                }
            }

            return when (localOutcome) {
                is LocalAuthOutcome.Success -> {
                    val snap = store.getAccountSnapshot(cleanHandle)
                    val uid = snap?.userId?.ifBlank { cleanHandle } ?: cleanHandle
                    val name = snap?.displayName?.ifBlank { cleanHandle } ?: cleanHandle
                    val dob = snap?.dob?.ifBlank { "2000-01-01" } ?: "2000-01-01"
                    val fullSnapshot = store.exportAccountSnapshot(cleanHandle)
                    wsManager?.attachSession(uid, cleanHandle, forceReconnect = true)
                    if (fullSnapshot != null) {
                        wsManager?.sendOrQueue(
                            eventType = WsEventType.ACCOUNT_BACKUP,
                            userId = uid,
                            payload = JSONObject().apply {
                                put("userId", uid)
                                put("username", cleanHandle)
                                put("account", fullSnapshot)
                                put("updatedAtSec", System.currentTimeMillis() / 1000L)
                            },
                            dedupeKey = "backup_$uid"
                        )
                    }
                    wsManager?.requestBackendSync(uid)
                    UsernameAuthResult.Success(
                        userId = uid,
                        username = cleanHandle,
                        displayName = name,
                        dob = dob,
                        email = snap?.email.orEmpty(),
                        emailVerified = snap?.verified == true && isAdminEmail(snap?.email)
                    )
                }
                is LocalAuthOutcome.Banned -> {
                    val snap = store.getAccountSnapshot(cleanHandle)
                    UsernameAuthResult.Banned(
                        userId = snap?.userId?.ifBlank { cleanHandle } ?: cleanHandle,
                        username = cleanHandle,
                        displayName = snap?.displayName?.ifBlank { cleanHandle } ?: cleanHandle,
                        photoData = snap?.photoData,
                        message = localOutcome.message
                    )
                }
                is LocalAuthOutcome.Error -> UsernameAuthResult.Error(localOutcome.message)
            }
        }

        suspend fun loginGoogleAccount(
            store: LocalAuthStore,
            wsManager: NeonWebSocketManager? = null,
            uid: String,
            displayName: String,
            email: String,
            emailVerified: Boolean,
            preferredUsername: String = "",
            preferredDob: String = "2000-01-01",
            legacyUid: String = "",
            messagingRepo: FirestoreMessagingRepository? = null,
            viewTrackerRepo: FirestoreViewTrackerRepository? = null
        ): UsernameAuthResult {
            // Step 1: Check whether this Google account already exists locally or in Cloud Firestore / WebSocket
            val existingLocalOutcome = store.signInExistingGoogleAccount(
                uid = uid,
                displayName = displayName,
                email = email,
                emailVerified = emailVerified,
                legacyUid = legacyUid
            )
            if (existingLocalOutcome is UsernameAuthResult.Banned) {
                return existingLocalOutcome
            }

            var isNewUserFlow = existingLocalOutcome == null
            var baseOutcome: UsernameAuthResult? = existingLocalOutcome
            var activeLookupKey: String? = (existingLocalOutcome as? UsernameAuthResult.Success)?.userId

            // Check Cloud Firestore profile if authenticated under this UID
            if (messagingRepo?.currentAuthUid == uid && baseOutcome !is UsernameAuthResult.Banned) {
                val cloudSnap = messagingRepo.fetchUserProfile(uid)
                if (cloudSnap != null) {
                    val cloudRestored = store.restoreOrMergeCloudUserProfile(
                        uid = uid,
                        displayName = cloudSnap.displayName.ifBlank { displayName },
                        username = cloudSnap.username.ifBlank { preferredUsername },
                        email = cloudSnap.email.ifBlank { email },
                        bio = cloudSnap.bio,
                        dob = cloudSnap.dob,
                        photoData = cloudSnap.photoData,
                        bannerData = cloudSnap.bannerData,
                        profileVisibility = cloudSnap.profileVisibility,
                        allowedViewerUids = cloudSnap.allowedViewerUids,
                        maxProfileViewers = cloudSnap.maxProfileViewers,
                        online = cloudSnap.online,
                        showOnlineStatus = cloudSnap.showOnlineStatus,
                        verified = cloudSnap.verified || (emailVerified && isAdminEmail(email)),
                        accountStatus = cloudSnap.accountStatus,
                        themeMode = cloudSnap.themeMode,
                        notificationsEnabled = cloudSnap.notificationsEnabled,
                        smartAiEnabled = cloudSnap.smartAiEnabled,
                        appLockPinHash = cloudSnap.appLockPinHash
                    )
                    if (cloudRestored is UsernameAuthResult.Banned) {
                        return cloudRestored
                    }
                    if (cloudRestored is UsernameAuthResult.Success) {
                        baseOutcome = cloudRestored
                        activeLookupKey = cloudRestored.userId
                        isNewUserFlow = false
                    }
                }
            }

            // If not found locally or in Firestore, check optional remote WebSocket backend before creating a new user profile
            if (baseOutcome == null && wsManager?.hasRemoteEndpoint() == true) {
                val lookupPayload = JSONObject().apply {
                    put("userId", uid)
                    put("displayName", displayName)
                    put("email", email)
                    put("emailVerified", emailVerified)
                    put("dob", preferredDob.ifBlank { "2000-01-01" })
                    put("provider", "google")
                    put("mode", "lookup_or_signin")
                }
                val rpcResp = runCatching {
                    wsManager.sendAuthRpc(
                        eventType = WsEventType.AUTH_GOOGLE,
                        userId = uid,
                        payload = lookupPayload,
                        timeoutMs = 2500L
                    )
                }.getOrNull()
                if (rpcResp != null) {
                    val respPayload = rpcResp.payload
                    val isBanned = respPayload.optBoolean("banned", false) ||
                        respPayload.optString("accountStatus", "") == "banned"
                    if (isBanned) {
                        store.restoreAccountFromRemoteSnapshot(respPayload)
                        val snap = store.getAccountSnapshot(uid)
                        return UsernameAuthResult.Banned(
                            userId = snap?.userId?.ifBlank { uid } ?: uid,
                            username = snap?.username ?: uid,
                            displayName = snap?.displayName ?: displayName,
                            photoData = snap?.photoData,
                            message = respPayload.optString("message", "Your ID is banned").ifBlank { "Your ID is banned" }
                        )
                    }
                    val ok = respPayload.optBoolean("ok", false)
                    val remoteHasAccount = respPayload.has("account") ||
                        respPayload.optString("username", "").isNotBlank()
                    val remoteMarkedNew = respPayload.optBoolean("isNewUser", false)
                    if (ok && remoteHasAccount && !remoteMarkedNew) {
                        when (val restored = store.restoreAccountFromRemoteSnapshot(respPayload)) {
                            is LocalAuthOutcome.Success -> {
                                val snap = store.getAccountSnapshot(restored.username)
                                val rUid = snap?.userId?.ifBlank { uid } ?: uid
                                val rName = snap?.displayName?.ifBlank { displayName } ?: displayName
                                val rDob = snap?.dob?.ifBlank { "2000-01-01" } ?: "2000-01-01"
                                val rEmail = snap?.email?.ifBlank { email } ?: email
                                activeLookupKey = restored.username
                                isNewUserFlow = false
                                baseOutcome = UsernameAuthResult.Success(
                                    userId = rUid,
                                    username = restored.username,
                                    displayName = rName,
                                    dob = rDob,
                                    email = rEmail,
                                    emailVerified = emailVerified || (snap?.verified == true && isAdminEmail(rEmail)),
                                    isNewUser = false
                                )
                            }
                            is LocalAuthOutcome.Banned -> {
                                val snap = store.getAccountSnapshot(uid)
                                return UsernameAuthResult.Banned(
                                    userId = snap?.userId?.ifBlank { uid } ?: uid,
                                    username = snap?.username ?: uid,
                                    displayName = snap?.displayName ?: displayName,
                                    photoData = snap?.photoData,
                                    message = restored.message
                                )
                            }
                            is LocalAuthOutcome.Error -> Unit
                        }
                    }
                }
            }

            // Step 2: Run dedicated existing Sign-In flow OR separate New-User Registration flow
            val resolvedOutcome = if (baseOutcome is UsernameAuthResult.Success) {
                isNewUserFlow = false
                baseOutcome
            } else {
                isNewUserFlow = true
                store.registerNewGoogleAccount(
                    uid = uid,
                    displayName = displayName,
                    email = email,
                    emailVerified = emailVerified,
                    preferredUsername = preferredUsername,
                    preferredDob = preferredDob,
                    legacyUid = legacyUid
                )
            }

            if (resolvedOutcome is UsernameAuthResult.Success) {
                val effectiveLookup = activeLookupKey ?: resolvedOutcome.userId
                val googlePayload = JSONObject().apply {
                    put("userId", resolvedOutcome.userId)
                    put("username", resolvedOutcome.username)
                    put("displayName", resolvedOutcome.displayName)
                    put("email", email)
                    put("emailVerified", emailVerified)
                    put("dob", resolvedOutcome.dob)
                    put("provider", "google")
                    put("flow", if (isNewUserFlow) "signup" else "signin")
                    put("isNewUser", isNewUserFlow)
                }

                // When signing in an existing local account against a remote backend, reconcile any newer remote snapshot
                if (!isNewUserFlow && wsManager?.hasRemoteEndpoint() == true) {
                    val rpcResp = runCatching {
                        wsManager.sendAuthRpc(
                            eventType = WsEventType.AUTH_GOOGLE,
                            userId = resolvedOutcome.userId,
                            payload = googlePayload,
                            timeoutMs = 2500L
                        )
                    }.getOrNull()
                    if (rpcResp != null && rpcResp.payload.optBoolean("ok", false)) {
                        when (val restored = store.restoreAccountFromRemoteSnapshot(rpcResp.payload)) {
                            is LocalAuthOutcome.Success -> activeLookupKey = restored.username
                            is LocalAuthOutcome.Banned -> {
                                val snap = store.getAccountSnapshot(effectiveLookup)
                                return UsernameAuthResult.Banned(
                                    userId = snap?.userId?.ifBlank { resolvedOutcome.userId } ?: resolvedOutcome.userId,
                                    username = snap?.username ?: resolvedOutcome.username,
                                    displayName = snap?.displayName ?: resolvedOutcome.displayName,
                                    photoData = snap?.photoData,
                                    message = restored.message
                                )
                            }
                            is LocalAuthOutcome.Error -> Unit
                        }
                    }
                }

                val snap = store.getAccountSnapshot(activeLookupKey ?: resolvedOutcome.userId)
                val fullSnapshot = store.exportAccountSnapshot(activeLookupKey ?: resolvedOutcome.userId)
                val resolvedUserId = snap?.userId?.ifBlank { resolvedOutcome.userId } ?: resolvedOutcome.userId
                val resolvedHandle = snap?.username?.ifBlank { resolvedOutcome.username } ?: resolvedOutcome.username
                val resolvedName = snap?.displayName?.ifBlank { resolvedOutcome.displayName } ?: resolvedOutcome.displayName
                val resolvedDob = snap?.dob?.ifBlank { resolvedOutcome.dob } ?: resolvedOutcome.dob
                val resolvedEmail = snap?.email?.ifBlank { email } ?: email
                val resolvedVerified = (snap?.verified == true) || (emailVerified && isAdminEmail(resolvedEmail))

                val targetCloudUid = messagingRepo?.currentAuthUid?.takeIf { it == resolvedUserId || it == uid }
                if (targetCloudUid != null && snap != null) {
                    messagingRepo?.saveUserProfile(targetCloudUid, snap)
                    if (resolvedHandle.isNotBlank()) {
                        viewTrackerRepo?.publishPublicHandle(
                            userId = resolvedUserId,
                            username = resolvedHandle,
                            displayName = resolvedName,
                            photoData = snap.photoData,
                            bio = snap.bio,
                            bannerData = snap.bannerData,
                            online = snap.online,
                            showOnlineStatus = snap.showOnlineStatus,
                            verified = resolvedVerified,
                            accountStatus = snap.accountStatus
                        )
                    }
                }

                wsManager?.attachSession(resolvedUserId, resolvedHandle, forceReconnect = true)
                if (isNewUserFlow) {
                    wsManager?.sendOrQueue(
                        eventType = WsEventType.AUTH_REGISTER,
                        userId = resolvedUserId,
                        payload = JSONObject().apply {
                            put("userId", resolvedUserId)
                            put("username", resolvedHandle)
                            put("displayName", resolvedName)
                            put("dob", resolvedDob)
                            put("email", resolvedEmail)
                            put("provider", "google")
                            put("isNewUser", true)
                            if (fullSnapshot != null) put("account", fullSnapshot)
                        },
                        dedupeKey = "auth_reg_$resolvedUserId"
                    )
                }
                wsManager?.sendOrQueue(
                    eventType = WsEventType.AUTH_GOOGLE,
                    userId = resolvedUserId,
                    payload = googlePayload.apply {
                        put("userId", resolvedUserId)
                        put("username", resolvedHandle)
                        put("displayName", resolvedName)
                        if (fullSnapshot != null) put("account", fullSnapshot)
                    },
                    dedupeKey = "auth_google_${resolvedUserId}_${if (isNewUserFlow) "signup" else "signin"}"
                )
                if (fullSnapshot != null) {
                    wsManager?.sendOrQueue(
                        eventType = WsEventType.ACCOUNT_BACKUP,
                        userId = resolvedUserId,
                        payload = JSONObject().apply {
                            put("userId", resolvedUserId)
                            put("username", resolvedHandle)
                            put("account", fullSnapshot)
                            put("updatedAtSec", System.currentTimeMillis() / 1000L)
                        },
                        dedupeKey = "backup_$resolvedUserId"
                    )
                }
                wsManager?.sendOrQueue(
                    eventType = WsEventType.PROFILE_UPDATE,
                    userId = resolvedUserId,
                    payload = JSONObject().apply {
                        put("userId", resolvedUserId)
                        put("username", resolvedHandle)
                        put("displayName", resolvedName)
                        put("dob", resolvedDob)
                        put("bio", snap?.bio ?: "Dream Big... 💚")
                        put("photoData", snap?.photoData ?: JSONObject.NULL)
                        put("bannerData", snap?.bannerData ?: JSONObject.NULL)
                        put("online", true)
                        put("verified", resolvedVerified)
                        put("updatedAtSec", System.currentTimeMillis() / 1000L)
                    },
                    dedupeKey = "profile_$resolvedUserId"
                )
                wsManager?.requestBackendSync(resolvedUserId)
                return resolvedOutcome.copy(
                    userId = resolvedUserId,
                    username = resolvedHandle,
                    displayName = resolvedName,
                    dob = resolvedDob,
                    email = resolvedEmail,
                    emailVerified = emailVerified || resolvedVerified,
                    isNewUser = isNewUserFlow
                )
            }
            return resolvedOutcome
        }

        suspend fun validateUsernameSession(
            store: LocalAuthStore,
            userId: String,
            username: String
        ): UsernameAuthResult {
            val identifier = userId.trim().ifBlank { username.trim() }
            if (identifier.isBlank()) {
                return UsernameAuthResult.Error("Session expired. Please log in again.")
            }
            return when (val outcome = store.validateActiveSession(identifier)) {
                is LocalAuthOutcome.Success -> {
                    val snap = store.getAccountSnapshot(identifier)
                    val resolvedUid = snap?.userId?.ifBlank { userId.ifBlank { outcome.username } }
                        ?: userId.ifBlank { outcome.username }
                    val resolvedHandle = snap?.username?.ifBlank { username.ifBlank { outcome.username } }
                        ?: username.ifBlank { outcome.username }
                    UsernameAuthResult.Success(
                        userId = resolvedUid,
                        username = resolvedHandle,
                        displayName = snap?.displayName?.ifBlank { resolvedHandle } ?: resolvedHandle,
                        dob = snap?.dob?.ifBlank { "2000-01-01" } ?: "2000-01-01",
                        email = snap?.email.orEmpty(),
                        emailVerified = snap?.verified == true && isAdminEmail(snap?.email)
                    )
                }
                is LocalAuthOutcome.Banned -> {
                    val snap = store.getAccountSnapshot(identifier)
                    UsernameAuthResult.Banned(
                        userId = snap?.userId?.ifBlank { userId.ifBlank { identifier } } ?: userId.ifBlank { identifier },
                        username = snap?.username?.ifBlank { username } ?: username,
                        displayName = snap?.displayName?.ifBlank { username } ?: username,
                        photoData = snap?.photoData,
                        message = outcome.message
                    )
                }
                is LocalAuthOutcome.Error -> UsernameAuthResult.Error(outcome.message)
            }
        }

        suspend fun resolveAccountUidByUsername(
            store: LocalAuthStore,
            username: String
        ): Pair<String, String>? {
            val clean = normalizeUsername(username)
            if (clean.isBlank()) return null
            val summary = store.findAccountSummary(clean) ?: return null
            return summary.first to summary.second
        }

        suspend fun submitBannedAppeal(
            store: LocalAuthStore,
            wsManager: NeonWebSocketManager? = null,
            userId: String,
            username: String,
            displayName: String,
            appealMessage: String,
            aiRecommendation: String,
            aiRiskLevel: String,
            aiAnalysis: String,
            aiPrompt: String
        ): Result<Unit> {
            val cleanKey = username.ifBlank { userId }
            val res = store.submitBanAppeal(
                usernameKey = cleanKey,
                appealMessage = appealMessage,
                aiRecommendation = aiRecommendation,
                aiRiskLevel = aiRiskLevel,
                aiAnalysis = aiAnalysis,
                aiPrompt = aiPrompt
            )
            if (res.isSuccess) {
                wsManager?.sendOrQueue(
                    eventType = WsEventType.MODERATION_APPEAL,
                    userId = userId,
                    payload = JSONObject().apply {
                        put("reportedUid", userId)
                        put("reportedUsername", username)
                        put("reportedDisplayName", displayName)
                        put("appealMessage", appealMessage)
                        put("aiRecommendation", aiRecommendation)
                        put("aiRiskLevel", aiRiskLevel)
                        put("aiAnalysis", aiAnalysis)
                        put("aiPrompt", aiPrompt)
                    }
                )
            }
            return res
        }
    }
}
