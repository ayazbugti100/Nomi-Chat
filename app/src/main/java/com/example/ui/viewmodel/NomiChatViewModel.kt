package com.example.ui.viewmodel

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import coil.annotation.ExperimentalCoilApi
import coil.imageLoader
import com.example.data.ai.BanAppealAiEvaluation
import com.example.data.ai.SmartReplyRepository
import com.example.data.media.MediaCompressor
import com.example.data.model.AdminUserRecord
import com.example.data.model.ChatMessage
import com.example.data.model.ChatPillFilter
import com.example.data.model.ChatThread
import com.example.data.model.DirectoryLookupResult
import com.example.data.model.IncomingMessageAlert
import com.example.data.model.MessageReceiptStatus
import com.example.data.model.ModerationAlert
import com.example.data.model.ProfileVisibilityMode
import com.example.data.model.STORY_DURATION_MS
import com.example.data.model.StoryFontStyle
import com.example.data.model.StoryItem
import com.example.data.model.StoryViewRecord
import com.example.data.model.ProfileChatViewRecord
import com.example.data.model.ViewTrackerSummary
import com.example.data.model.ThemeMode
import com.example.data.model.UiState
import com.example.data.model.UserProfile
import com.example.data.model.UserSetupOutcome
import com.example.data.model.isAdminEmail
import com.example.data.network.NetworkConnectivityObserver
import com.example.data.network.NetworkStatus
import com.example.data.preferences.UserAppPreferences
import com.example.data.preferences.UserPreferencesRepository
import com.example.data.repository.NomiDataSource
import com.example.data.websocket.WsConnectionState
import com.example.webrtc.CallSessionState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface UsernameSearchState {
    data object Idle : UsernameSearchState
    data object Loading : UsernameSearchState
    data class Found(val result: DirectoryLookupResult) : UsernameSearchState
    data class NotFound(val message: String = "Account Not Found") : UsernameSearchState
}

@OptIn(ExperimentalCoroutinesApi::class)
class NomiChatViewModel(
    private val repository: NomiDataSource,
    private val smartReplyRepository: SmartReplyRepository,
    private val preferencesRepository: UserPreferencesRepository,
    private val currentUserId: String,
    private val networkObserver: NetworkConnectivityObserver? = null,
    private val applicationContext: Context? = null,
    private val webRtcMediaEngineFactory: (() -> com.example.webrtc.WebRtcMediaEngine)? = null
) : ViewModel() {

    val callCoordinator = com.example.webrtc.WebRtcCallCoordinator(
        scope = viewModelScope,
        currentUserId = currentUserId,
        profileProvider = { (profileState.value as? UiState.Success)?.data },
        threadLookupByPeer = { uid, username ->
            val contacts = (allContactsState.value as? UiState.Success)?.data.orEmpty()
            contacts.firstOrNull {
                (uid.isNotBlank() && it.peerUid == uid) ||
                    (username.isNotBlank() && it.username.equals(username, ignoreCase = true))
            }
        },
        signalSender = com.example.webrtc.CallSignalSender { eventType, userId, payload ->
            repository.sendCallSignal(eventType, userId, payload)
        },
        mediaEngineFactory = {
            webRtcMediaEngineFactory?.invoke() ?: run {
                val ctx = applicationContext ?: throw IllegalStateException("Context unavailable for WebRTC")
                com.example.webrtc.AndroidWebRtcMediaEngine(ctx)
            }
        },
        onCallSummaryLogged = { contactId, mediaType, durationSec, direction, outcomeText ->
            viewModelScope.launch {
                repository.sendMessage(
                    userId = currentUserId,
                    contactId = contactId,
                    sender = if (direction == com.example.webrtc.CallDirection.OUTGOING) "me" else "them",
                    text = outcomeText,
                    aiGenerated = false,
                    messageType = "call",
                    durationSec = durationSec
                )
            }
        }
    )

    val callSessionState: StateFlow<CallSessionState> = callCoordinator.callState

    fun startVoiceCall(contact: ChatThread) {
        val targets = resolveTargetThreadsForDispatch(contact)
        if (_selectedBroadcastRecipientIds.value.isNotEmpty() && targets.isEmpty()) {
            _popupMessage.value = "Selected contacts or groups cannot be called."
            return
        }
        if (targets.size == 1 && (targets.first().isBanned || targets.first().blocked)) {
            _popupMessage.value = "Cannot call a blocked or banned user."
            return
        }
        callCoordinator.startOutgoingBroadcastCall(targets, com.example.webrtc.CallMediaType.VOICE)
    }

    fun startVideoCall(contact: ChatThread) {
        val targets = resolveTargetThreadsForDispatch(contact)
        if (_selectedBroadcastRecipientIds.value.isNotEmpty() && targets.isEmpty()) {
            _popupMessage.value = "Selected contacts or groups cannot be called."
            return
        }
        if (targets.size == 1 && (targets.first().isBanned || targets.first().blocked)) {
            _popupMessage.value = "Cannot call a blocked or banned user."
            return
        }
        callCoordinator.startOutgoingBroadcastCall(targets, com.example.webrtc.CallMediaType.VIDEO)
    }

    fun endActiveCall() = callCoordinator.endActiveCall()
    fun acceptIncomingCall() = callCoordinator.acceptIncomingCall()
    fun declineIncomingCall() = callCoordinator.declineIncomingCall()
    fun toggleMicMute() = callCoordinator.toggleMicMute()
    fun toggleSpeakerphone() = callCoordinator.toggleSpeakerphone()
    fun toggleLocalVideo() = callCoordinator.toggleLocalVideo()
    fun switchCamera() = callCoordinator.switchCamera()
    fun setMinimized(minimized: Boolean) = callCoordinator.setMinimized(minimized)

    private fun startWebRtcSignalingLoop() {
        if (isLoggedOut) return
        viewModelScope.launch {
            repository.observeIncomingCallSignals(currentUserId).collect { signal ->
                if (!isLoggedOut) {
                    callCoordinator.handleSignalEvent(signal)
                }
            }
        }
    }

    val isCloudSession: Boolean = repository.requiresInitialCloudSetup

    val wsConnectionState: StateFlow<WsConnectionState> = repository.observeConnectionState()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = WsConnectionState.LOCAL_SYNC
        )

    val pendingOutboxCount: StateFlow<Int> = repository.observePendingOutboxCount()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = 0
        )

    val networkStatus: StateFlow<NetworkStatus> = (
        networkObserver?.observe()
            ?: flowOf(NetworkStatus(isConnected = true, transportLabel = "Online"))
        ).stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = networkObserver?.currentStatus()
                ?: NetworkStatus(isConnected = true, transportLabel = "Online")
        )

    private var incomingSyncJob: Job? = null
    private var presenceHeartbeatJob: Job? = null
    private var networkRecoveryJob: Job? = null
    private var storyExpiryJob: Job? = null
    private var incomingAlertsJob: Job? = null
    private var isAppInForeground: Boolean = false
    @Volatile
    private var isLoggedOut: Boolean = false

    private val _incomingNotificationEvents = MutableSharedFlow<IncomingMessageAlert>(extraBufferCapacity = 24)
    val incomingNotificationEvents: Flow<IncomingMessageAlert> = _incomingNotificationEvents.asSharedFlow()

    val isAdminSession: StateFlow<Boolean> = combine(
        preferencesRepository.preferencesFlow,
        repository.observeUserProfile(currentUserId)
    ) { prefs, profile ->
        val email = prefs.activeEmail.ifBlank { profile?.email.orEmpty() }.trim()
        val verified = prefs.activeEmailVerified || profile?.verified == true
        repository.requiresInitialCloudSetup && verified && isAdminEmail(email)
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = false
    )

    private val _adminNotificationEvents = MutableSharedFlow<ModerationAlert>(extraBufferCapacity = 16)
    val adminNotificationEvents: Flow<ModerationAlert> = _adminNotificationEvents.asSharedFlow()

    private val _inAppAdminBanner = MutableStateFlow<ModerationAlert?>(null)
    val inAppAdminBanner: StateFlow<ModerationAlert?> = _inAppAdminBanner.asStateFlow()

    val moderationAlertsState: StateFlow<List<ModerationAlert>> = isAdminSession
        .flatMapLatest { isAdmin ->
            if (isAdmin) {
                repository.observeModerationAlerts()
                    .catch { err ->
                        if (err is CancellationException) throw err
                        Log.w(TAG, "Error observing moderation alerts", err)
                        emit(emptyList())
                    }
            } else {
                flowOf(emptyList())
            }
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = emptyList()
        )

    val pendingModerationCount: StateFlow<Int> = moderationAlertsState
        .map { list -> list.count { it.status == "pending" } }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = 0
        )

    val adminUsersState: StateFlow<List<AdminUserRecord>> = isAdminSession
        .flatMapLatest { isAdmin ->
            if (isAdmin) {
                repository.observeAdminUsers()
                    .catch { err ->
                        if (err is CancellationException) throw err
                        Log.w(TAG, "Error observing admin users", err)
                        emit(emptyList())
                    }
            } else {
                flowOf(emptyList())
            }
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = emptyList()
        )

    private val _isAdminActionLoading = MutableStateFlow(false)
    val isAdminActionLoading: StateFlow<Boolean> = _isAdminActionLoading.asStateFlow()

    private val _isSubmittingBanAppeal = MutableStateFlow(false)
    val isSubmittingBanAppeal: StateFlow<Boolean> = _isSubmittingBanAppeal.asStateFlow()

    private val _submittedBanAppealResult = MutableStateFlow<BanAppealAiEvaluation?>(null)
    val submittedBanAppealResult: StateFlow<BanAppealAiEvaluation?> = _submittedBanAppealResult.asStateFlow()

    private val _banAppealError = MutableStateFlow<String?>(null)
    val banAppealError: StateFlow<String?> = _banAppealError.asStateFlow()

    private val seenAdminAlertIds = mutableSetOf<String>()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _isSearchVisible = MutableStateFlow(false)
    val isSearchVisible: StateFlow<Boolean> = _isSearchVisible.asStateFlow()

    private val _selectedFilter = MutableStateFlow(ChatPillFilter.CHATS)
    val selectedFilter: StateFlow<ChatPillFilter> = _selectedFilter.asStateFlow()

    private val _activeContactId = MutableStateFlow<String?>(null)
    val activeContactId: StateFlow<String?> = _activeContactId.asStateFlow()

    private val _activePeerKey = MutableStateFlow<String?>(null)

    private val _isContactTyping = MutableStateFlow(false)
    val isContactTyping: StateFlow<Boolean> = _isContactTyping.asStateFlow()

    private val _replyingToMessage = MutableStateFlow<ChatMessage?>(null)
    val replyingToMessage: StateFlow<ChatMessage?> = _replyingToMessage.asStateFlow()

    private val _selectedBroadcastRecipientIds = MutableStateFlow<Set<String>>(emptySet())
    val selectedBroadcastRecipientIds: StateFlow<Set<String>> = _selectedBroadcastRecipientIds.asStateFlow()

    private val _quickSuggestions = MutableStateFlow<List<String>>(emptyList())
    val quickSuggestions: StateFlow<List<String>> = _quickSuggestions.asStateFlow()

    private val _isGeneratingSuggestions = MutableStateFlow(false)
    val isGeneratingSuggestions: StateFlow<Boolean> = _isGeneratingSuggestions.asStateFlow()

    private val _snackbarMessage = MutableStateFlow<String?>(null)
    val snackbarMessage: StateFlow<String?> = _snackbarMessage.asStateFlow()

    private val _popupMessage = MutableStateFlow<String?>(null)
    val popupMessage: StateFlow<String?> = _popupMessage.asStateFlow()

    private val _isBannedAccount = MutableStateFlow(false)
    val isBannedAccount: StateFlow<Boolean> = _isBannedAccount.asStateFlow()

    private val _authRejectionMessage = MutableStateFlow<String?>(null)
    val authRejectionMessage: StateFlow<String?> = _authRejectionMessage.asStateFlow()

    private val _isAppUnlocked = MutableStateFlow(false)
    val isAppUnlocked: StateFlow<Boolean> = _isAppUnlocked.asStateFlow()

    private val _usernameSearchState = MutableStateFlow<UsernameSearchState>(UsernameSearchState.Idle)
    val usernameSearchState: StateFlow<UsernameSearchState> = _usernameSearchState.asStateFlow()

    private val _isPostingStory = MutableStateFlow(false)
    val isPostingStory: StateFlow<Boolean> = _isPostingStory.asStateFlow()

    private val _isUploadingBanner = MutableStateFlow(false)
    val isUploadingBanner: StateFlow<Boolean> = _isUploadingBanner.asStateFlow()

    private val _isUploadingPhoto = MutableStateFlow(false)
    val isUploadingPhoto: StateFlow<Boolean> = _isUploadingPhoto.asStateFlow()

    private val _isSavingProfile = MutableStateFlow(false)
    val isSavingProfile: StateFlow<Boolean> = _isSavingProfile.asStateFlow()

    private val _profileSaveError = MutableStateFlow<String?>(null)
    val profileSaveError: StateFlow<String?> = _profileSaveError.asStateFlow()

    private val _isChangingPassword = MutableStateFlow(false)
    val isChangingPassword: StateFlow<Boolean> = _isChangingPassword.asStateFlow()

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    private val _localSeenStoryIds = MutableStateFlow<Set<String>>(emptySet())

    private val _inAppAlertBanner = MutableStateFlow<IncomingMessageAlert?>(null)
    val inAppAlertBanner: StateFlow<IncomingMessageAlert?> = _inAppAlertBanner.asStateFlow()

    private val storyNowTickMs = MutableStateFlow(System.currentTimeMillis())

    private var lastSuggestedMessageId: String? = null
    private var lastMarkedReadSignature: String? = null
    private var hasSyncedCloudSettings = false

    val preferences: StateFlow<UserAppPreferences> = preferencesRepository.preferencesFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = UserAppPreferences()
        )

    val profileState: StateFlow<UiState<UserProfile?>> = repository.observeUserProfile(currentUserId)
        .map<UserProfile?, UiState<UserProfile?>> { profile ->
            if (profile?.accountStatus == "banned" || profile?.bannedByAdmin == true) {
                _isBannedAccount.value = true
                _popupMessage.value = "Your ID is banned"
            } else if (profile != null) {
                _isBannedAccount.value = false
                if (!hasSyncedCloudSettings &&
                    (profile.themeMode.isNotBlank() ||
                        profile.notificationsEnabled != null ||
                        profile.smartAiEnabled != null ||
                        profile.appLockPinHash.isNotBlank())
                ) {
                    hasSyncedCloudSettings = true
                    viewModelScope.launch {
                        val current = preferencesRepository.preferencesFlow.first()
                        val resolvedTheme = ThemeMode.entries.firstOrNull { it.name == profile.themeMode } ?: current.themeMode
                        preferencesRepository.applyAccountSettings(
                            themeMode = resolvedTheme,
                            notificationsEnabled = profile.notificationsEnabled ?: current.notificationsEnabled,
                            smartAiEnabled = profile.smartAiEnabled ?: current.smartAiEnabled,
                            appLockPinHash = profile.appLockPinHash.ifBlank { current.appLockPinHash }
                        )
                    }
                }
            }
            UiState.Success(profile)
        }
        .catch { error ->
            if (error is CancellationException) throw error
            Log.w(TAG, "Error observing profile", error)
            emit(UiState.Error(error.message ?: "Failed to load profile"))
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = UiState.Loading
        )

    private val allContactsState: StateFlow<UiState<List<ChatThread>>> = repository.observeContacts(currentUserId)
        .map<List<ChatThread>, UiState<List<ChatThread>>> { UiState.Success(it) }
        .catch { error ->
            if (error is CancellationException) throw error
            Log.w(TAG, "Error observing contacts", error)
            emit(UiState.Error(error.message ?: "Failed to load chats"))
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = UiState.Loading
        )

    val broadcastCandidateThreads: StateFlow<List<ChatThread>> = allContactsState
        .map { state ->
            (state as? UiState.Success)?.data.orEmpty()
                .filter { !it.isBanned && !it.blocked }
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = emptyList()
        )

    fun setBroadcastRecipients(recipientIds: Set<String>) {
        val validIds = broadcastCandidateThreads.value.map { it.id }.toSet()
        _selectedBroadcastRecipientIds.value = if (validIds.isNotEmpty()) {
            recipientIds.intersect(validIds)
        } else {
            recipientIds
        }
    }

    fun clearBroadcastRecipients() {
        _selectedBroadcastRecipientIds.value = emptySet()
    }

    private fun resolveTargetThreadsForDispatch(fallbackContact: ChatThread): List<ChatThread> {
        val selectedIds = _selectedBroadcastRecipientIds.value
        if (selectedIds.isEmpty()) return listOf(fallbackContact)
        val available = (allContactsState.value as? UiState.Success)?.data.orEmpty()
        val pool = (listOf(fallbackContact) + available).distinctBy { it.id }
        return pool.filter { it.id in selectedIds && !it.isBanned && !it.blocked }
    }

    val viewTrackerState: StateFlow<ViewTrackerSummary> = combine(
        repository.observeViewers(repository.currentAuthUid?.takeIf { it.isNotBlank() } ?: currentUserId),
        allContactsState,
        profileState
    ) { viewers, contactsState, _ ->
        val contacts = (contactsState as? UiState.Success)?.data.orEmpty()
        val unseen = viewers.count { !it.seenByOwner }
        val seen = viewers.count { it.seenByOwner }
        val totalViews = viewers.sumOf { it.viewCount }

        val viewerUidSet = viewers.map { it.viewerUid }.toSet() + viewers.map { it.viewerAppUserId }.toSet() + currentUserId
        val nonViewers = contacts.filter { c ->
            c.peerUid !in viewerUidSet && c.username !in viewerUidSet
        }

        val previewPhotos = viewers.take(2).map { it.viewerPhotoData }

        ViewTrackerSummary(
            viewers = viewers,
            unseenCount = unseen,
            seenCount = seen,
            totalViewCount = totalViews,
            nonViewerContacts = nonViewers,
            nonViewerCount = nonViewers.size,
            previewAvatars = previewPhotos
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = ViewTrackerSummary()
    )

    fun markAllProfileViewsSeen() {
        val ownerKey = repository.currentAuthUid?.takeIf { it.isNotBlank() } ?: currentUserId
        val summary = viewTrackerState.value
        val unseenUids = summary.viewers
            .filter { !it.seenByOwner }
            .map { it.viewerUid.ifBlank { it.viewerUsername } }
            .filter { it.isNotBlank() }
        if (ownerKey.isNotBlank() && unseenUids.isNotEmpty()) {
            viewModelScope.launch {
                repository.markAllViewsSeen(ownerKey, unseenUids)
            }
        }
    }

    fun trackProfileOrChatView(targetContact: ChatThread, viewType: String) {
        if (targetContact.threadType == "group") return
        val peerAuthUid = targetContact.peerUid.takeIf { it.isNotBlank() }
            ?: targetContact.username.ifBlank { targetContact.id }
        val myProfile = (profileState.value as? UiState.Success)?.data
        val myName = myProfile?.displayName?.ifBlank { myProfile.username }.orEmpty().ifBlank { "Neon User" }
        val myUsername = myProfile?.username?.ifBlank { currentUserId }.orEmpty().ifBlank { currentUserId }
        val myPhoto = myProfile?.photoData

        viewModelScope.launch {
            repository.recordViewEvent(
                ownerAuthUid = peerAuthUid,
                viewerUserId = currentUserId,
                viewerName = myName,
                viewerUsername = myUsername,
                viewerPhotoData = myPhoto,
                viewType = viewType,
                ownerUsername = targetContact.username
            )
        }
    }

    fun scanAndAddQrContact(qrPayload: String, onSuccess: (ChatThread) -> Unit, onError: (String) -> Unit) {
        viewModelScope.launch {
            val result = repository.resolveUserByQrPayload(qrPayload)
            if (result == null) {
                onError("User not found from QR code.")
                return@launch
            }
            val myHandle = (profileState.value as? UiState.Success)?.data?.username.orEmpty()
            if (result.ownerUid == currentUserId ||
                (myHandle.isNotBlank() && result.username.equals(myHandle, ignoreCase = true))
            ) {
                onError("You cannot add your own username.")
                return@launch
            }
            val addRes = repository.addContact(
                userId = currentUserId,
                name = result.displayName,
                username = result.username,
                phone = "",
                threadType = "chat",
                peerUid = result.ownerUid,
                isRegisteredPeer = true,
                peerPhotoData = result.photoData,
                peerBio = result.bio
            )
            addRes.fold(
                onSuccess = { contactId ->
                    _selectedFilter.value = ChatPillFilter.CHATS
                    val thread = ChatThread(
                        id = contactId,
                        userId = currentUserId,
                        name = result.displayName,
                        username = result.username,
                        peerUid = result.ownerUid,
                        isRegisteredPeer = true,
                        photoData = result.photoData,
                        bio = result.bio,
                        verified = result.verified
                    )
                    _popupMessage.value = "Added ${result.displayName} to contacts!"
                    onSuccess(thread)
                },
                onFailure = { err ->
                    onError(err.localizedMessage ?: "Failed to add scanned contact.")
                }
            )
        }
    }

    fun openOrCreateChatWithViewer(
        viewerUid: String,
        viewerUsername: String,
        viewerName: String,
        viewerPhoto: String?,
        onSuccess: (String) -> Unit
    ) {
        viewModelScope.launch {
            val contacts = (allContactsState.value as? UiState.Success)?.data.orEmpty()
            val existing = contacts.firstOrNull {
                (viewerUid.isNotBlank() && it.peerUid == viewerUid) ||
                (viewerUsername.isNotBlank() && it.username.equals(viewerUsername, ignoreCase = true))
            }
            if (existing != null) {
                onSuccess(existing.id)
            } else {
                val addRes = repository.addContact(
                    userId = currentUserId,
                    name = viewerName.ifBlank { "Neon User" },
                    username = viewerUsername,
                    phone = "",
                    threadType = "chat",
                    peerUid = viewerUid.ifBlank { viewerUsername },
                    isRegisteredPeer = true,
                    peerPhotoData = viewerPhoto,
                    peerBio = ""
                )
                addRes.fold(
                    onSuccess = { contactId ->
                        _selectedFilter.value = ChatPillFilter.CHATS
                        onSuccess(contactId)
                    },
                    onFailure = {
                        _popupMessage.value = "Failed to open chat with viewer."
                    }
                )
            }
        }
    }

    val filteredContactsState: StateFlow<UiState<List<ChatThread>>> = combine(
        allContactsState,
        _searchQuery,
        _selectedFilter
    ) { state, query, filter ->
        when (state) {
            is UiState.Loading -> UiState.Loading
            is UiState.Error -> state
            is UiState.Success -> {
                val q = query.trim().lowercase()
                val parsedLinkHandle = com.example.data.repository.NomiChatRepository
                    .parseProfileLookupInput(query)
                    ?.username
                    ?.takeIf { it.isNotBlank() }
                val filtered = state.data.filter { thread ->
                    val matchesInbox = !thread.archived
                    val matchesTab = when (filter) {
                        ChatPillFilter.GROUPS -> thread.threadType == "group"
                        else -> true
                    }
                    val matchesQuery = q.isEmpty() ||
                        thread.name.lowercase().contains(q) ||
                        thread.username.lowercase().contains(q) ||
                        thread.phone.lowercase().contains(q) ||
                        (parsedLinkHandle != null && thread.username.equals(parsedLinkHandle, ignoreCase = true))
                    matchesInbox && matchesTab && matchesQuery
                }
                val ranked = filtered.sortedWith(
                    compareByDescending<ChatThread> { it.pinned }
                        .thenByDescending { it.unreadCount > 0L }
                        .thenByDescending { it.updatedAt?.seconds ?: 0L }
                )
                UiState.Success(ranked)
            }
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
        initialValue = UiState.Loading
    )

    val allThreadsState: StateFlow<List<ChatThread>> = allContactsState
        .map { state -> (state as? UiState.Success)?.data.orEmpty() }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = emptyList()
        )

    val archivedChatsState: StateFlow<List<ChatThread>> = allContactsState
        .map { state ->
            (state as? UiState.Success)?.data.orEmpty()
                .filter { it.archived }
                .sortedWith(
                    compareByDescending<ChatThread> { it.pinned }
                        .thenByDescending { it.unreadCount > 0L }
                        .thenByDescending { it.updatedAt?.seconds ?: 0L }
                )
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = emptyList()
        )

    val blockedContactsState: StateFlow<List<ChatThread>> = allContactsState
        .map { state ->
            (state as? UiState.Success)?.data.orEmpty().filter { it.blocked }
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = emptyList()
        )

    val totalUnreadCount: StateFlow<Int> = allContactsState
        .map { state ->
            when (state) {
                is UiState.Success -> state.data
                    .filter { !it.blocked && !it.archived && !it.isBanned }
                    .sumOf { it.unreadCount.coerceAtLeast(0L) }
                    .toInt()
                else -> 0
            }
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = 0
        )

    val activeContact: StateFlow<ChatThread?> = combine(
        allContactsState,
        _activeContactId,
        _activePeerKey
    ) { state, activeId, peerKey ->
        if (state is UiState.Success && activeId != null) {
            val resolved = state.data.firstOrNull { it.id == activeId }
                ?: peerKey?.let { key ->
                    state.data.firstOrNull { thread ->
                        (thread.peerUid.isNotBlank() && thread.peerUid == key) ||
                            (thread.username.isNotBlank() && thread.username.equals(key, ignoreCase = true))
                    }
                }
            resolved?.takeIf { !it.isBanned }
        } else null
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
        initialValue = null
    )

    val activeMessagesState: StateFlow<UiState<List<ChatMessage>>> = combine(
        activeContact.map { it?.id },
        _activeContactId
    ) { resolvedId, rawId ->
        resolvedId ?: rawId
    }
        .distinctUntilChanged()
        .flatMapLatest { contactId ->
            if (contactId.isNullOrBlank()) {
                flowOf(UiState.Success(emptyList()))
            } else {
                repository.observeMessages(currentUserId, contactId)
                    .map<List<ChatMessage>, UiState<List<ChatMessage>>> { UiState.Success(it) }
                    .catch { error ->
                        if (error is CancellationException) throw error
                        Log.w(TAG, "Error observing messages", error)
                        emit(UiState.Error(error.message ?: "Failed to load messages"))
                    }
            }
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = UiState.Loading
        )

    val activeStoriesState: StateFlow<List<StoryItem>> = combine(
        repository.observeStories(currentUserId)
            .catch { error ->
                if (error is CancellationException) throw error
                Log.w(TAG, "Error observing stories", error)
                emit(emptyList())
            },
        allContactsState,
        profileState,
        storyNowTickMs
    ) { rawStories, contactsState, profState, nowMs ->
        val myProfile = (profState as? UiState.Success)?.data
        val myHandle = myProfile?.username.orEmpty().trim()
        val contacts = (contactsState as? UiState.Success)?.data.orEmpty()
        fun isOwnStory(story: StoryItem): Boolean =
            story.userId == currentUserId ||
                (myHandle.isNotBlank() && story.authorUsername.equals(myHandle, ignoreCase = true))

        rawStories.filter { story ->
            if (story.expiresAtMs <= nowMs) return@filter false
            if (isOwnStory(story)) return@filter true
            contacts.any { c ->
                !c.blocked &&
                    c.accountStatus != "banned" &&
                    c.threadType == "chat" &&
                    (c.peerUid == story.userId ||
                        (story.authorUsername.isNotBlank() && c.username.equals(story.authorUsername, ignoreCase = true)))
            }
        }.map { story ->
            if (isOwnStory(story) && myProfile != null) {
                story.copy(
                    authorName = myProfile.displayName.ifBlank { story.authorName },
                    authorUsername = myProfile.username.ifBlank { story.authorUsername },
                    authorPhotoData = myProfile.photoData?.takeIf { it.isNotBlank() } ?: story.authorPhotoData
                )
            } else {
                val matchingContact = contacts.firstOrNull { c ->
                    c.peerUid == story.userId ||
                        (story.authorUsername.isNotBlank() && c.username.equals(story.authorUsername, ignoreCase = true))
                }
                if (matchingContact != null) {
                    story.copy(
                        authorName = matchingContact.name.ifBlank { story.authorName },
                        authorPhotoData = matchingContact.photoData?.takeIf { it.isNotBlank() } ?: story.authorPhotoData
                    )
                } else {
                    story
                }
            }
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
        initialValue = emptyList()
    )

    val seenStoryIdsState: StateFlow<Set<String>> = combine(
        _localSeenStoryIds,
        activeStoriesState
    ) { localSeen, stories ->
        val remoteSeen = stories
            .filter { currentUserId in it.viewedByUids }
            .map { it.id }
            .toSet()
        localSeen + remoteSeen
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
        initialValue = emptySet()
    )

    init {
        ensureInitialSetup()
        observeAutoSmartSuggestions()
        observeActiveThreadReadReceipts()
        startIncomingSyncLoop()
        observeIncomingMessageAlerts()
        observeAdminLockAndAlerts()
        observeActiveBannedGuard()
        observeNetworkRecovery()
        startStoryExpiryLoop()
        startWebRtcSignalingLoop()
    }

    private fun observeActiveThreadReadReceipts() {
        viewModelScope.launch {
            combine(activeContact, activeMessagesState) { contact, msgState ->
                contact to msgState
            }.collect { (contact, msgState) ->
                if (contact == null || contact.isBanned) {
                    lastMarkedReadSignature = null
                    return@collect
                }
                val messages = (msgState as? UiState.Success)?.data.orEmpty()
                val unreadIncomingCount = messages.count {
                    it.sender == "them" && it.receiptStatus != MessageReceiptStatus.READ.key
                }
                if (contact.unreadCount > 0L || unreadIncomingCount > 0) {
                    val signature = "${contact.id}:${contact.unreadCount}:$unreadIncomingCount"
                    if (lastMarkedReadSignature != signature) {
                        lastMarkedReadSignature = signature
                        repository.markThreadRead(currentUserId, contact.id)
                    }
                } else {
                    lastMarkedReadSignature = null
                }
            }
        }
    }

    private fun observeActiveBannedGuard() {
        viewModelScope.launch {
            combine(allContactsState, _activeContactId) { state, activeId ->
                if (state is UiState.Success && activeId != null) {
                    state.data.firstOrNull { it.id == activeId }
                } else null
            }.collect { openThread ->
                if (openThread != null && openThread.isBanned) {
                    _activeContactId.value = null
                    _activePeerKey.value = null
                    _isContactTyping.value = false
                    _replyingToMessage.value = null
                    _quickSuggestions.value = emptyList()
                    lastSuggestedMessageId = null
                    _popupMessage.value = "This account is banned."
                }
            }
        }
    }

    private fun observeAdminLockAndAlerts() {
        viewModelScope.launch {
            isAdminSession.collect { isAdmin ->
                if (isAdmin) {
                    val prefs = preferencesRepository.preferencesFlow.first()
                    repository.ensureAdminConfigLocked(currentUserId, prefs.activeEmail)
                } else {
                    seenAdminAlertIds.clear()
                    _inAppAdminBanner.value = null
                }
            }
        }
        viewModelScope.launch {
            combine(isAdminSession, moderationAlertsState) { isAdmin, alerts ->
                isAdmin to alerts
            }.collect { (isAdmin, alerts) ->
                if (!isAdmin) return@collect
                val unseenPending = alerts.filter { it.status == "pending" && it.id.isNotBlank() && seenAdminAlertIds.add(it.id) }
                if (unseenPending.isNotEmpty()) {
                    val latest = unseenPending.first()
                    _adminNotificationEvents.tryEmit(latest)
                    if (isAppInForeground) {
                        _inAppAdminBanner.value = latest
                    }
                }
            }
        }
    }

    fun dismissInAppAdminBanner() {
        _inAppAdminBanner.value = null
    }

    private fun startIncomingSyncLoop(forceRestart: Boolean = false) {
        if (isLoggedOut) return
        if (!forceRestart && incomingSyncJob?.isActive == true) return
        incomingSyncJob?.cancel()
        incomingSyncJob = viewModelScope.launch {
            repository.startIncomingSync(currentUserId) {
                if (isAppInForeground) activeContact.value?.id ?: _activeContactId.value else null
            }
        }
    }

    private fun startStoryExpiryLoop() {
        if (isLoggedOut) return
        storyExpiryJob?.cancel()
        storyExpiryJob = viewModelScope.launch {
            repository.purgeExpiredStories(currentUserId)
            while (isActive && !isLoggedOut) {
                delay(STORY_EXPIRY_CHECK_MS)
                storyNowTickMs.value = System.currentTimeMillis()
                repository.purgeExpiredStories(currentUserId)
            }
        }
    }

    private fun observeIncomingMessageAlerts() {
        if (isLoggedOut) return
        incomingAlertsJob?.cancel()
        incomingAlertsJob = viewModelScope.launch {
            repository.incomingAlerts.collect { alert ->
                if (isLoggedOut) return@collect
                val matchesUser = alert.recipientUserId.isEmpty() || alert.recipientUserId == currentUserId
                if (!matchesUser) return@collect
                if (!preferences.value.notificationsEnabled) return@collect
                val matchingContact = (allContactsState.value as? UiState.Success)?.data
                    ?.firstOrNull { it.id == alert.contactId }
                if (matchingContact?.muted == true || matchingContact?.blocked == true) return@collect
                val viewingSameThreadInForeground = isAppInForeground && _activeContactId.value == alert.contactId
                if (!viewingSameThreadInForeground) {
                    _incomingNotificationEvents.tryEmit(alert)
                    if (isAppInForeground) {
                        _inAppAlertBanner.value = alert
                    }
                }
            }
        }
    }

    fun dismissInAppAlertBanner() {
        _inAppAlertBanner.value = null
    }

    @Volatile
    private var lastForegroundSyncMs: Long = 0L

    fun setAppForeground(inForeground: Boolean) {
        if (isLoggedOut) {
            presenceHeartbeatJob?.cancel()
            return
        }
        isAppInForeground = inForeground
        if (inForeground) {
            storyNowTickMs.value = System.currentTimeMillis()
            if (incomingSyncJob?.isActive != true) {
                startIncomingSyncLoop()
            }
        }
        presenceHeartbeatJob?.cancel()
        if (inForeground) {
            presenceHeartbeatJob = viewModelScope.launch {
                if (isLoggedOut) return@launch
                repository.setUserPresence(currentUserId, true)
                repository.purgeExpiredStories(currentUserId)
                val now = System.currentTimeMillis()
                if (now - lastForegroundSyncMs >= 20_000L && currentUserId.isNotBlank()) {
                    lastForegroundSyncMs = now
                    launch { repository.refreshUserData(currentUserId) }
                }
                while (isActive && !isLoggedOut) {
                    delay(PRESENCE_HEARTBEAT_MS)
                    repository.setUserPresence(currentUserId, true)
                }
            }
        } else {
            viewModelScope.launch {
                if (!isLoggedOut) {
                    repository.setUserPresence(currentUserId, false)
                }
            }
        }
    }

    fun prepareImmediateLogout() {
        isLoggedOut = true
        isAppInForeground = false
        typingJob?.cancel()
        presenceHeartbeatJob?.cancel()
        incomingSyncJob?.cancel()
        networkRecoveryJob?.cancel()
        storyExpiryJob?.cancel()
        incomingAlertsJob?.cancel()
        callCoordinator.resetForLogout()
        repository.queueOfflinePresence(currentUserId)
    }

    suspend fun setOfflineBeforeLogout() {
        isLoggedOut = true
        presenceHeartbeatJob?.cancel()
        incomingSyncJob?.cancel()
        repository.setUserPresence(currentUserId, false)
    }

    private fun observeNetworkRecovery() {
        if (isLoggedOut) return
        networkRecoveryJob?.cancel()
        networkRecoveryJob = viewModelScope.launch {
            var wasDisconnected = !networkStatus.value.isConnected
            networkStatus.collect { status ->
                if (isLoggedOut) return@collect
                if (status.isConnected) {
                    if (wasDisconnected) {
                        wasDisconnected = false
                        repository.onNetworkReconnected()
                        ensureInitialSetup()
                        if (!isLoggedOut && incomingSyncJob?.isActive != true) {
                            startIncomingSyncLoop()
                        }
                    }
                } else {
                    wasDisconnected = true
                }
            }
        }
    }

    fun reconnectCloudSync() {
        if (isLoggedOut) return
        viewModelScope.launch {
            repository.onNetworkReconnected()
            ensureInitialSetup()
            startIncomingSyncLoop(forceRestart = false)
            val label = networkObserver?.currentStatus()?.transportLabel ?: networkStatus.value.transportLabel
            _snackbarMessage.value = "WebSocket sync active ($label)"
        }
    }

    fun updateWebSocketEndpoint(url: String) {
        repository.updateWebSocketEndpoint(url)
    }

    private fun ensureInitialSetup() {
        if (isLoggedOut || !repository.requiresInitialCloudSetup) return
        viewModelScope.launch {
            val prefs = preferencesRepository.preferencesFlow.first()
            val pendingPassword = com.example.data.security.PendingAuthCredentials.consumePassword()
            repository.ensureInitialUserSetup(
                userId = currentUserId,
                googleDisplayName = prefs.preferredDisplayName.ifBlank { prefs.activeUsername },
                googleEmail = prefs.activeEmail,
                preferredDisplayName = prefs.preferredDisplayName,
                preferredUsername = prefs.preferredUsername,
                preferredDob = prefs.preferredDob,
                authFlowMode = prefs.authFlowMode,
                returningIdentifier = prefs.returningIdentifier,
                pendingPassword = pendingPassword
            ).onSuccess { outcome ->
                when (outcome) {
                    is UserSetupOutcome.Allowed -> {
                        preferencesRepository.clearPendingSignInFlow()
                    }
                    is UserSetupOutcome.Banned -> {
                        _isBannedAccount.value = true
                        _popupMessage.value = "Your ID is banned"
                    }
                    is UserSetupOutcome.Rejected -> {
                        _authRejectionMessage.value = outcome.message
                    }
                }
            }.onFailure { err ->
                _snackbarMessage.value = err.localizedMessage ?: "Failed to initialize profile."
            }
        }
    }

    private fun observeAutoSmartSuggestions() {
        viewModelScope.launch {
            combine(
                activeContact,
                activeMessagesState,
                preferences
            ) { contact, msgState, prefs ->
                Triple(contact, msgState, prefs.smartAiEnabled)
            }.collect { (contact, msgState, aiEnabled) ->
                if (contact == null || !aiEnabled || contact.accountStatus == "banned" || contact.blocked) return@collect
                if (msgState is UiState.Success) {
                    val lastMsg = msgState.data.lastOrNull()
                    val suggestionKey = "${contact.id}:${lastMsg?.id ?: "empty"}"
                    val shouldGenerate = (lastSuggestedMessageId == null || lastMsg?.sender == "them") &&
                        lastSuggestedMessageId != suggestionKey
                    if (shouldGenerate) {
                        lastSuggestedMessageId = suggestionKey
                        generateThreeSmartReplies(contact, msgState.data, showErrorFeedback = false)
                    }
                }
            }
        }
    }

    fun toggleSearch() {
        val next = !_isSearchVisible.value
        _isSearchVisible.value = next
        if (!next) _searchQuery.value = ""
    }

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun selectPillFilter(filter: ChatPillFilter) {
        _selectedFilter.value = filter
    }

    fun openConversation(contactId: String) {
        val target = (allContactsState.value as? UiState.Success)?.data?.firstOrNull { it.id == contactId }
        if (target?.isBanned == true) {
            _popupMessage.value = "This account is banned."
            return
        }
        if (target?.locked == true) {
            _popupMessage.value = "Chat is locked. Tap 'Unlock chat' to open."
            return
        }
        if (target != null) {
            trackProfileOrChatView(target, "chat_open")
        }
        lastMarkedReadSignature = null
        _activePeerKey.value = target?.peerUid?.takeIf { it.isNotBlank() }
            ?: target?.username?.takeIf { it.isNotBlank() }
        _activeContactId.value = contactId
        _quickSuggestions.value = emptyList()
        lastSuggestedMessageId = null
        viewModelScope.launch {
            launch { repository.markThreadRead(currentUserId, contactId) }
            launch { repository.refreshPeerProfile(currentUserId, contactId) }
        }
    }

    fun closeConversation() {
        val prevId = _activeContactId.value
        _activeContactId.value = null
        _activePeerKey.value = null
        _isContactTyping.value = false
        _quickSuggestions.value = emptyList()
        _selectedBroadcastRecipientIds.value = emptySet()
        lastSuggestedMessageId = null
        if (!prevId.isNullOrBlank()) {
            viewModelScope.launch {
                repository.setContactTyping(currentUserId, prevId, false)
            }
        }
    }

    fun toggleLockChat(thread: ChatThread) {
        val nextLocked = !thread.locked
        viewModelScope.launch {
            repository.toggleLockChat(currentUserId, thread.id, nextLocked)
                .onSuccess {
                    if (nextLocked && _activeContactId.value == thread.id) {
                        _activeContactId.value = null
                        _activePeerKey.value = null
                    }
                    _popupMessage.value = if (nextLocked) "Chat locked" else "Chat unlocked"
                }
                .onFailure { err ->
                    _snackbarMessage.value = err.localizedMessage ?: "Unable to update chat lock."
                }
        }
    }

    fun toggleBlockChat(thread: ChatThread) {
        val nextBlocked = !thread.blocked
        viewModelScope.launch {
            repository.toggleBlockChat(currentUserId, thread.id, nextBlocked)
                .onSuccess {
                    _popupMessage.value = if (nextBlocked) "${thread.name} blocked" else "${thread.name} unblocked"
                }
                .onFailure { err ->
                    _snackbarMessage.value = err.localizedMessage ?: "Unable to update block state."
                }
        }
    }

    fun toggleArchiveChat(thread: ChatThread) {
        val nextArchived = !thread.archived
        viewModelScope.launch {
            repository.toggleArchiveChat(currentUserId, thread.id, nextArchived)
                .onSuccess {
                    if (nextArchived && _activeContactId.value == thread.id) {
                        _activeContactId.value = null
                        _activePeerKey.value = null
                    }
                    _popupMessage.value = if (nextArchived) "Chat moved to Archived" else "Chat unarchived"
                }
                .onFailure { err ->
                    _snackbarMessage.value = err.localizedMessage ?: "Unable to update archive status."
                }
        }
    }

    fun renameChat(thread: ChatThread, newName: String) {
        val cleanName = newName.trim().take(60)
        if (cleanName.isEmpty()) {
            _snackbarMessage.value = "Chat name cannot be empty."
            return
        }
        viewModelScope.launch {
            repository.renameChat(currentUserId, thread.id, cleanName)
                .onSuccess {
                    _popupMessage.value = "Chat renamed"
                }
                .onFailure { err ->
                    _snackbarMessage.value = err.localizedMessage ?: "Unable to rename chat."
                }
        }
    }

    fun deleteChatPermanently(thread: ChatThread) {
        viewModelScope.launch {
            repository.deleteChatPermanently(currentUserId, thread.id)
                .onSuccess {
                    if (_activeContactId.value == thread.id) {
                        _activeContactId.value = null
                        _activePeerKey.value = null
                    }
                    _popupMessage.value = "Chat deleted permanently"
                }
                .onFailure { err ->
                    _snackbarMessage.value = err.localizedMessage ?: "Unable to delete chat."
                }
        }
    }

    fun toggleMuteChat(thread: ChatThread) {
        val nextMuted = !thread.muted
        viewModelScope.launch {
            repository.toggleMuteChat(currentUserId, thread.id, nextMuted)
                .onSuccess {
                    _popupMessage.value = if (nextMuted) "Notifications muted" else "Notifications unmuted"
                }
                .onFailure { err ->
                    _snackbarMessage.value = err.localizedMessage ?: "Unable to update mute setting."
                }
        }
    }

    fun setDisappearingMessages(thread: ChatThread, seconds: Long) {
        viewModelScope.launch {
            repository.setDisappearingMessages(currentUserId, thread.id, seconds)
                .onSuccess {
                    _popupMessage.value = when (seconds) {
                        86_400L -> "Disappearing messages: 24 hours"
                        604_800L -> "Disappearing messages: 7 days"
                        7_776_000L -> "Disappearing messages: 90 days"
                        else -> "Disappearing messages turned off"
                    }
                }
                .onFailure { err ->
                    _snackbarMessage.value = err.localizedMessage ?: "Unable to update disappearing messages."
                }
        }
    }

    fun setChatTheme(thread: ChatThread, themeKey: String) {
        viewModelScope.launch {
            repository.setChatTheme(currentUserId, thread.id, themeKey)
                .onSuccess {
                    val label = com.example.data.model.ChatThemeStyle.fromKey(themeKey).label
                    _popupMessage.value = "Chat theme: $label"
                }
                .onFailure { err ->
                    _snackbarMessage.value = err.localizedMessage ?: "Unable to update chat theme."
                }
        }
    }

    fun clearChatMessages(thread: ChatThread) {
        viewModelScope.launch {
            repository.clearChatMessages(currentUserId, thread.id)
                .onSuccess {
                    _popupMessage.value = "Chat messages cleared"
                }
                .onFailure { err ->
                    _snackbarMessage.value = err.localizedMessage ?: "Unable to clear messages."
                }
        }
    }

    fun setReplyingToMessage(message: ChatMessage?) {
        _replyingToMessage.value = message
    }

    fun cancelReply() {
        _replyingToMessage.value = null
    }

    private var typingJob: Job? = null

    fun updateTypingStatus(isTyping: Boolean) {
        val contactId = _activeContactId.value ?: return
        typingJob?.cancel()
        typingJob = viewModelScope.launch {
            repository.setContactTyping(currentUserId, contactId, isTyping)
            if (isTyping) {
                delay(3000L)
                repository.setContactTyping(currentUserId, contactId, false)
            }
        }
    }

    fun deleteMessage(message: ChatMessage) {
        val contact = activeContact.value ?: return
        viewModelScope.launch {
            repository.deleteMessage(currentUserId, contact.id, message.id)
                .onSuccess {
                    _popupMessage.value = "Message deleted permanently"
                }
                .onFailure { err ->
                    _snackbarMessage.value = err.localizedMessage ?: "Failed to delete message."
                }
        }
    }

    fun sendMessage(text: String, isOneSeen: Boolean = false) {
        val contact = activeContact.value ?: return
        val hasExplicitTargets = _selectedBroadcastRecipientIds.value.isNotEmpty()
        val targets = resolveTargetThreadsForDispatch(contact)
        if (!hasExplicitTargets) {
            if (contact.accountStatus == "banned") {
                _popupMessage.value = "This account is banned."
                return
            }
            if (contact.blocked) {
                _popupMessage.value = "This user is blocked. Unblock to send messages."
                return
            }
        } else if (targets.isEmpty()) {
            _popupMessage.value = "Select at least one active group or contact."
            return
        }
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return

        val replying = _replyingToMessage.value
        _replyingToMessage.value = null
        _quickSuggestions.value = emptyList()
        val isSingleCurrentChat = targets.size == 1 && targets.first().id == contact.id
        viewModelScope.launch {
            typingJob?.cancel()
            for (target in targets) {
                val result = repository.sendMessage(
                    userId = currentUserId,
                    contactId = target.id,
                    sender = "me",
                    text = trimmed,
                    aiGenerated = false,
                    replyToText = if (isSingleCurrentChat) replying?.text?.take(200) else null,
                    replyToSender = if (isSingleCurrentChat) replying?.sender?.let { if (it == "me") "You" else contact.name } else null,
                    replyToMessageId = if (isSingleCurrentChat) replying?.id else null,
                    isOneSeen = isOneSeen
                )
                result.onFailure { err ->
                    _snackbarMessage.value = err.localizedMessage ?: "Failed to send message."
                }
            }
        }
    }

    fun sendVoiceMessage(mediaData: String, durationSec: Long, isOneSeen: Boolean = false) {
        val contact = activeContact.value ?: return
        val hasExplicitTargets = _selectedBroadcastRecipientIds.value.isNotEmpty()
        val targets = resolveTargetThreadsForDispatch(contact)
        if (!hasExplicitTargets) {
            if (contact.accountStatus == "banned") {
                _popupMessage.value = "This account is banned."
                return
            }
            if (contact.blocked) {
                _popupMessage.value = "This user is blocked. Unblock to send voice messages."
                return
            }
        } else if (targets.isEmpty()) {
            _popupMessage.value = "Select at least one active group or contact."
            return
        }
        if (mediaData.isBlank()) return
        val safeDuration = durationSec.coerceIn(1L, 600L)
        _quickSuggestions.value = emptyList()
        viewModelScope.launch {
            for (target in targets) {
                repository.sendMessage(
                    userId = currentUserId,
                    contactId = target.id,
                    sender = "me",
                    text = "",
                    aiGenerated = false,
                    messageType = "voice",
                    mediaData = mediaData,
                    durationSec = safeDuration,
                    isOneSeen = isOneSeen
                ).onFailure { err ->
                    _snackbarMessage.value = err.localizedMessage ?: "Failed to send voice message."
                }
            }
        }
    }

    fun markMessageOpened(message: ChatMessage) {
        val contact = activeContact.value ?: return
        viewModelScope.launch {
            repository.markMessageOpened(currentUserId, contact.id, message.id)
        }
    }

    fun sendImageMessageFromUri(context: Context, uri: Uri) {
        val contact = activeContact.value ?: return
        val hasExplicitTargets = _selectedBroadcastRecipientIds.value.isNotEmpty()
        val targets = resolveTargetThreadsForDispatch(contact)
        if (!hasExplicitTargets) {
            if (contact.accountStatus == "banned") {
                _popupMessage.value = "This account is banned."
                return
            }
            if (contact.blocked) {
                _popupMessage.value = "This user is blocked. Unblock to send photos."
                return
            }
        } else if (targets.isEmpty()) {
            _popupMessage.value = "Select at least one active group or contact."
            return
        }
        viewModelScope.launch {
            val encoded = withContext(Dispatchers.IO) {
                MediaCompressor.encodeChatImageDataUri(context, uri)
            }
            if (encoded == null) {
                _snackbarMessage.value = "Unable to process selected photo."
                return@launch
            }
            _quickSuggestions.value = emptyList()
            for (target in targets) {
                repository.sendMessage(
                    userId = currentUserId,
                    contactId = target.id,
                    sender = "me",
                    text = "📷 Photo",
                    aiGenerated = false,
                    messageType = "image",
                    mediaData = encoded
                ).onFailure { err ->
                    _snackbarMessage.value = err.localizedMessage ?: "Failed to send photo."
                }
            }
        }
    }

    fun sendImageMessageFromBitmap(bitmap: Bitmap) {
        val contact = activeContact.value ?: return
        val hasExplicitTargets = _selectedBroadcastRecipientIds.value.isNotEmpty()
        val targets = resolveTargetThreadsForDispatch(contact)
        if (!hasExplicitTargets) {
            if (contact.accountStatus == "banned") {
                _popupMessage.value = "This account is banned."
                return
            }
            if (contact.blocked) {
                _popupMessage.value = "This user is blocked. Unblock to send photos."
                return
            }
        } else if (targets.isEmpty()) {
            _popupMessage.value = "Select at least one active group or contact."
            return
        }
        viewModelScope.launch {
            val encoded = withContext(Dispatchers.IO) {
                MediaCompressor.encodeBitmapToChatDataUri(bitmap)
            }
            if (encoded == null) {
                _snackbarMessage.value = "Unable to encode captured photo."
                return@launch
            }
            _quickSuggestions.value = emptyList()
            for (target in targets) {
                repository.sendMessage(
                    userId = currentUserId,
                    contactId = target.id,
                    sender = "me",
                    text = "📷 Photo",
                    aiGenerated = false,
                    messageType = "image",
                    mediaData = encoded
                ).onFailure { err ->
                    _snackbarMessage.value = err.localizedMessage ?: "Failed to send photo."
                }
            }
        }
    }

    fun sendFileAttachmentMessage(context: Context, uri: Uri) {
        val contact = activeContact.value ?: return
        val hasExplicitTargets = _selectedBroadcastRecipientIds.value.isNotEmpty()
        val targets = resolveTargetThreadsForDispatch(contact)
        if (!hasExplicitTargets) {
            if (contact.accountStatus == "banned") {
                _popupMessage.value = "This account is banned."
                return
            }
            if (contact.blocked) {
                _popupMessage.value = "This user is blocked. Unblock to send attachments."
                return
            }
        } else if (targets.isEmpty()) {
            _popupMessage.value = "Select at least one active group or contact."
            return
        }
        viewModelScope.launch {
            val fileName = withContext(Dispatchers.IO) {
                MediaCompressor.resolveDisplayFileName(context, uri)
            }
            _quickSuggestions.value = emptyList()
            for (target in targets) {
                repository.sendMessage(
                    userId = currentUserId,
                    contactId = target.id,
                    sender = "me",
                    text = "📎 $fileName",
                    aiGenerated = false,
                    messageType = "file"
                ).onFailure { err ->
                    _snackbarMessage.value = err.localizedMessage ?: "Failed to send attachment."
                }
            }
        }
    }

    fun logVoiceCallAction() {
        val contact = activeContact.value ?: return
        if (contact.accountStatus == "banned" || contact.blocked) return
        viewModelScope.launch {
            repository.sendMessage(
                userId = currentUserId,
                contactId = contact.id,
                sender = "me",
                text = "📞 Voice call",
                aiGenerated = false,
                messageType = "call"
            )
        }
    }

    fun requestQuickSuggestions() {
        val contact = activeContact.value ?: return
        val history = (activeMessagesState.value as? UiState.Success)?.data.orEmpty()
        viewModelScope.launch {
            generateThreeSmartReplies(contact, history, showErrorFeedback = true)
        }
    }

    fun dismissQuickSuggestions() {
        _quickSuggestions.value = emptyList()
    }

    private suspend fun generateThreeSmartReplies(
        contact: ChatThread,
        history: List<ChatMessage>,
        showErrorFeedback: Boolean = false
    ) {
        if (_isGeneratingSuggestions.value) return
        _isGeneratingSuggestions.value = true
        try {
            val myName = (profileState.value as? UiState.Success)?.data?.displayName ?: "Friend"
            smartReplyRepository.generateQuickSuggestions(
                userName = myName,
                contactName = contact.name,
                recentMessages = history
            ).onSuccess { chips ->
                _quickSuggestions.value = chips.take(3)
            }.onFailure { err ->
                Log.w(TAG, "Smart suggestions unavailable: ${err.localizedMessage}", err)
                if (showErrorFeedback) {
                    val msg = if (!networkStatus.value.isConnected) {
                        "Connect to the internet for smart suggestions."
                    } else {
                        "Smart suggestions temporarily unavailable."
                    }
                    _snackbarMessage.value = msg
                }
            }
        } finally {
            _isGeneratingSuggestions.value = false
        }
    }

    fun reportActiveContact(reason: String = "Other") {
        val contact = activeContact.value ?: return
        reportContact(contact, reason)
    }

    fun reportContact(contact: ChatThread, reason: String = "Other") {
        val myHandle = (profileState.value as? UiState.Success)?.data?.username.orEmpty()
            .ifBlank { currentUserId }

        viewModelScope.launch {
            repository.reportUserAccount(
                userId = currentUserId,
                contact = contact,
                reporterUsername = myHandle,
                reason = reason.ifBlank { "Other" }
            ).onSuccess { outcome ->
                _popupMessage.value = outcome.message
            }.onFailure { err ->
                _popupMessage.value = err.localizedMessage ?: "Unable to submit report."
            }
        }
    }

    fun ignoreModerationAlert(alertId: String) {
        if (!isAdminSession.value) return
        _inAppAdminBanner.value = null
        viewModelScope.launch {
            _isAdminActionLoading.value = true
            try {
                repository.ignoreModerationAlert(alertId)
                    .onSuccess {
                        _popupMessage.value = "Alert ignored."
                    }
                    .onFailure { err ->
                        _popupMessage.value = err.localizedMessage ?: "Unable to ignore alert."
                    }
            } finally {
                _isAdminActionLoading.value = false
            }
        }
    }

    fun banUserFromAlert(alert: ModerationAlert) {
        if (!isAdminSession.value) return
        _inAppAdminBanner.value = null
        viewModelScope.launch {
            _isAdminActionLoading.value = true
            try {
                repository.banUserFromAlert(alert)
                    .onSuccess {
                        _popupMessage.value = "@${alert.reportedUsername} banned across sync."
                    }
                    .onFailure { err ->
                        _popupMessage.value = err.localizedMessage ?: "Unable to ban user."
                    }
            } finally {
                _isAdminActionLoading.value = false
            }
        }
    }

    fun recoverUserFromAlert(alert: ModerationAlert) {
        if (!isAdminSession.value) return
        _inAppAdminBanner.value = null
        viewModelScope.launch {
            _isAdminActionLoading.value = true
            try {
                repository.recoverUserFromAlert(alert)
                    .onSuccess {
                        val handleLabel = alert.reportedUsername.ifBlank { alert.reportedDisplayName.ifBlank { "Account" } }
                        _popupMessage.value = "@$handleLabel recovered and removed from banned list."
                    }
                    .onFailure { err ->
                        _popupMessage.value = err.localizedMessage ?: "Unable to recover user."
                    }
            } finally {
                _isAdminActionLoading.value = false
            }
        }
    }

    fun clearBanAppealFeedback() {
        _banAppealError.value = null
    }

    fun submitBanAppeal(appealText: String) {
        val cleanAppeal = appealText.trim().take(500)
        if (cleanAppeal.isBlank()) {
            _banAppealError.value = "Please explain why your account should be restored."
            return
        }
        val profile = (profileState.value as? UiState.Success)?.data
        val prefs = preferences.value
        val resolvedHandle = profile?.username?.takeIf { it.isNotBlank() }
            ?: prefs.preferredUsername.takeIf { it.isNotBlank() }
            ?: currentUserId.take(40)
        val resolvedDisplayName = profile?.displayName?.takeIf { it.isNotBlank() }
            ?: prefs.preferredDisplayName.takeIf { it.isNotBlank() }
            ?: resolvedHandle
        val reportCount = profile?.reportCount ?: 0L

        viewModelScope.launch {
            _isSubmittingBanAppeal.value = true
            _banAppealError.value = null
            try {
                val aiResult = smartReplyRepository.evaluateBanAppeal(
                    username = resolvedHandle,
                    displayName = resolvedDisplayName,
                    banReason = if (reportCount > 0L) "Reported ($reportCount reports)" else "Account moderation ban",
                    reportCount = reportCount,
                    appealText = cleanAppeal
                )
                val evaluation = aiResult.getOrElse { err ->
                    _banAppealError.value = err.localizedMessage ?: "Unable to evaluate appeal with AI right now. Please try again."
                    return@launch
                }
                repository.submitBanAppeal(
                    userId = currentUserId,
                    username = resolvedHandle,
                    displayName = resolvedDisplayName,
                    appealMessage = cleanAppeal,
                    aiRecommendation = evaluation.recommendation,
                    aiRiskLevel = evaluation.riskLevel,
                    aiAnalysis = evaluation.summary,
                    aiPrompt = evaluation.adminPrompt
                ).onSuccess {
                    _submittedBanAppealResult.value = evaluation
                    _popupMessage.value = "Appeal reviewed by AI and sent to moderation team."
                }.onFailure { err ->
                    _banAppealError.value = err.localizedMessage ?: "Unable to send appeal right now."
                }
            } finally {
                _isSubmittingBanAppeal.value = false
            }
        }
    }

    fun adminVerifyUser(user: AdminUserRecord, verified: Boolean) {
        if (!isAdminSession.value) return
        viewModelScope.launch {
            _isAdminActionLoading.value = true
            try {
                repository.adminVerifyUser(user.uid, user.username, verified)
                    .onFailure {
                        _popupMessage.value = "Failed to update verified badge: ${it.localizedMessage ?: "Sync error"}"
                    }
                    .onSuccess {
                        _popupMessage.value = if (verified) "Granted blue tick to @${user.username}" else "Removed blue tick from @${user.username}"
                    }
            } finally {
                _isAdminActionLoading.value = false
            }
        }
    }

    fun adminBanUser(user: AdminUserRecord) {
        if (!isAdminSession.value) return
        viewModelScope.launch {
            _isAdminActionLoading.value = true
            try {
                repository.adminBanUser(user.uid, user.username)
                    .onFailure {
                        _popupMessage.value = "Failed to ban user: ${it.localizedMessage ?: "Sync error"}"
                    }
                    .onSuccess {
                        _popupMessage.value = "Banned @${user.username} account"
                    }
            } finally {
                _isAdminActionLoading.value = false
            }
        }
    }

    fun adminUnbanUser(user: AdminUserRecord) {
        if (!isAdminSession.value) return
        viewModelScope.launch {
            _isAdminActionLoading.value = true
            try {
                repository.adminUnbanUser(user.uid, user.username)
                    .onFailure {
                        _popupMessage.value = "Failed to restore user: ${it.localizedMessage ?: "Sync error"}"
                    }
                    .onSuccess {
                        val handleLabel = user.username.ifBlank { user.displayName.ifBlank { "Account" } }
                        _popupMessage.value = "@$handleLabel recovered and removed from banned list."
                    }
            } finally {
                _isAdminActionLoading.value = false
            }
        }
    }

    fun findUserByUsername(username: String) {
        val rawClean = username.trim().removePrefix("@").lowercase()
        if (rawClean.isEmpty()) {
            _usernameSearchState.value = UsernameSearchState.NotFound("Please enter a username.")
            return
        }
        val parsed = com.example.data.repository.NomiChatRepository.parseProfileLookupInput(username)
        val clean = parsed?.username?.takeIf { it.isNotBlank() }
            ?: com.example.data.repository.NomiChatRepository.exactUsernameOrNull(username)
        if (clean == null) {
            _usernameSearchState.value = UsernameSearchState.NotFound("Account Not Found")
            return
        }
        val myHandle = (profileState.value as? UiState.Success)?.data?.username.orEmpty()
        _usernameSearchState.value = UsernameSearchState.Loading
        viewModelScope.launch {
            val existingContacts = (allContactsState.value as? UiState.Success)?.data.orEmpty()
            val existingThread = existingContacts.firstOrNull { c ->
                c.threadType == "chat" && c.username.equals(clean, ignoreCase = true)
            }
            if (existingThread != null) {
                _usernameSearchState.value = UsernameSearchState.NotFound(
                    "This username is already added. You cannot add it again."
                )
                return@launch
            }
            repository.lookupUserByUsername(clean, viewerUserId = currentUserId)
                .onSuccess { found ->
                    _usernameSearchState.value = when {
                        found == null || !found.username.equals(clean, ignoreCase = true) ->
                            UsernameSearchState.NotFound("Account Not Found")
                        found.ownerUid == currentUserId ||
                            (myHandle.isNotBlank() && found.username.equals(myHandle, ignoreCase = true)) ->
                            UsernameSearchState.NotFound("You cannot add your own username.")
                        else -> UsernameSearchState.Found(found)
                    }
                }
                .onFailure { err ->
                    val errMsg = err.localizedMessage?.trim().orEmpty()
                    _usernameSearchState.value = UsernameSearchState.NotFound(
                        errMsg.ifBlank { "Account Not Found" }
                    )
                }
        }
    }

    fun resetUsernameSearch() {
        _usernameSearchState.value = UsernameSearchState.Idle
    }

    fun addDirectChatByLinkAndOpen(rawInput: String) {
        val parsed = com.example.data.repository.NomiChatRepository.parseProfileLookupInput(rawInput)
        val clean = parsed?.username?.takeIf { it.isNotBlank() }
            ?: com.example.data.repository.NomiChatRepository.exactUsernameOrNull(rawInput)
        if (clean == null) {
            _popupMessage.value = "Account Not Found"
            return
        }
        val myHandle = (profileState.value as? UiState.Success)?.data?.username.orEmpty()
        viewModelScope.launch {
            val existingContacts = (allContactsState.value as? UiState.Success)?.data.orEmpty()
            val existingThread = existingContacts.firstOrNull { c ->
                c.threadType == "chat" && c.username.equals(clean, ignoreCase = true)
            }
            if (existingThread != null) {
                _isSearchVisible.value = false
                _searchQuery.value = ""
                openConversation(existingThread.id)
                return@launch
            }
            val lookupResult = repository.lookupUserByUsername(clean, viewerUserId = currentUserId)
            val found = if (lookupResult.isFailure) {
                val errMsg = lookupResult.exceptionOrNull()?.localizedMessage?.trim().orEmpty()
                _popupMessage.value = errMsg.ifBlank { "Account Not Found" }
                return@launch
            } else {
                lookupResult.getOrNull()
                    ?: parsed?.uid?.takeIf { it.isNotBlank() }?.let { uid ->
                        com.example.data.model.DirectoryLookupResult(
                            username = clean,
                            displayName = clean,
                            ownerUid = uid,
                            verified = true,
                            accountStatus = "active"
                        )
                    }
            }
            if (found == null) {
                _popupMessage.value = "Account Not Found"
                return@launch
            }
            if (found.ownerUid == currentUserId ||
                (myHandle.isNotBlank() && found.username.equals(myHandle, ignoreCase = true))
            ) {
                _popupMessage.value = "You cannot add your own username."
                return@launch
            }
            repository.addContact(
                userId = currentUserId,
                name = found.displayName,
                username = found.username,
                phone = "",
                threadType = "chat",
                peerUid = found.ownerUid,
                isRegisteredPeer = true,
                peerPhotoData = found.photoData,
                peerBio = found.bio
            ).onSuccess { contactId ->
                _isSearchVisible.value = false
                _searchQuery.value = ""
                _selectedFilter.value = ChatPillFilter.CHATS
                _popupMessage.value = "Added @${found.username} to chats!"
                openConversation(contactId)
            }.onFailure { err ->
                _popupMessage.value = err.localizedMessage?.ifBlank { "Account Not Found" } ?: "Account Not Found"
            }
        }
    }

    fun addDirectChatByUsername(
        username: String,
        onSuccess: () -> Unit
    ) {
        val rawClean = username.trim().removePrefix("@").lowercase()
        if (rawClean.isEmpty()) {
            _usernameSearchState.value = UsernameSearchState.NotFound("Please enter a username.")
            return
        }
        val parsed = com.example.data.repository.NomiChatRepository.parseProfileLookupInput(username)
        val clean = parsed?.username?.takeIf { it.isNotBlank() }
            ?: com.example.data.repository.NomiChatRepository.exactUsernameOrNull(username)
        if (clean == null) {
            _usernameSearchState.value = UsernameSearchState.NotFound("Account Not Found")
            return
        }
        val cachedFound = (_usernameSearchState.value as? UsernameSearchState.Found)?.result
            ?.takeIf { it.username.equals(clean, ignoreCase = true) }
        val myHandle = (profileState.value as? UiState.Success)?.data?.username.orEmpty()
        _usernameSearchState.value = UsernameSearchState.Loading
        viewModelScope.launch {
            val existingContacts = (allContactsState.value as? UiState.Success)?.data.orEmpty()
            val existingThread = existingContacts.firstOrNull { c ->
                c.threadType == "chat" && c.username.equals(clean, ignoreCase = true)
            }
            if (existingThread != null) {
                _usernameSearchState.value = UsernameSearchState.NotFound(
                    "This username is already added. You cannot add it again."
                )
                return@launch
            }
            val found = if (cachedFound != null) {
                cachedFound
            } else {
                val lookupResult = repository.lookupUserByUsername(clean, viewerUserId = currentUserId)
                if (lookupResult.isFailure) {
                    val errMsg = lookupResult.exceptionOrNull()?.localizedMessage?.trim().orEmpty()
                    _usernameSearchState.value = UsernameSearchState.NotFound(
                        errMsg.ifBlank { "Could not verify username right now. Please try again." }
                    )
                    return@launch
                }
                lookupResult.getOrNull()
            }
            if (found == null || !found.username.equals(clean, ignoreCase = true)) {
                _usernameSearchState.value = UsernameSearchState.NotFound("Account Not Found")
                return@launch
            }
            if (found.ownerUid == currentUserId ||
                (myHandle.isNotBlank() && found.username.equals(myHandle, ignoreCase = true))
            ) {
                _usernameSearchState.value = UsernameSearchState.NotFound("You cannot add your own username.")
                return@launch
            }

            repository.addContact(
                userId = currentUserId,
                name = found.displayName,
                username = found.username,
                phone = "",
                threadType = "chat",
                peerUid = found.ownerUid,
                isRegisteredPeer = true,
                peerPhotoData = found.photoData,
                peerBio = found.bio
            ).onSuccess {
                _usernameSearchState.value = UsernameSearchState.Idle
                _selectedFilter.value = ChatPillFilter.CHATS
                _popupMessage.value = if (found.isBanned) {
                    "Added @${found.username} (Banned — chat locked until recovered)."
                } else {
                    "Username added successfully."
                }
                onSuccess()
            }.onFailure { err ->
                val msg = err.localizedMessage?.trim().orEmpty()
                val errorText = when {
                    msg.contains("already added", ignoreCase = true) || msg.contains("already taken", ignoreCase = true) ->
                        "This username is already added. You cannot add it again."
                    msg == "Account Not Found" ->
                        "Account Not Found"
                    msg.isNotBlank() ->
                        msg
                    else ->
                        "Could not add username. Please try again."
                }
                _usernameSearchState.value = UsernameSearchState.NotFound(errorText)
            }
        }
    }

    fun addGroupChat(
        name: String,
        username: String = "",
        onSuccess: () -> Unit
    ) {
        val cleanName = name.trim()
        if (cleanName.isEmpty()) {
            _snackbarMessage.value = "Group name cannot be empty."
            return
        }
        viewModelScope.launch {
            repository.addContact(
                userId = currentUserId,
                name = cleanName,
                username = username,
                phone = "",
                threadType = "group",
                peerUid = "",
                isRegisteredPeer = false
            ).onSuccess {
                _usernameSearchState.value = UsernameSearchState.Idle
                _selectedFilter.value = ChatPillFilter.GROUPS
                _popupMessage.value = "Group added"
                onSuccess()
            }.onFailure { err ->
                _snackbarMessage.value = err.localizedMessage ?: "Could not create group."
            }
        }
    }

    fun updateProfileField(
        displayName: String? = null,
        username: String? = null,
        bio: String? = null,
        dob: String? = null,
        onSuccess: () -> Unit = {}
    ) {
        if (_isSavingProfile.value) return
        _profileSaveError.value = null
        viewModelScope.launch {
            _isSavingProfile.value = true
            try {
                repository.updateProfile(
                    userId = currentUserId,
                    displayName = displayName,
                    username = username,
                    bio = bio,
                    dob = dob
                ).onSuccess { movedToUsername ->
                    if (!movedToUsername.isNullOrBlank()) {
                        preferencesRepository.saveActiveSession(currentUserId, movedToUsername)
                    }
                    _profileSaveError.value = null
                    _snackbarMessage.value = "Profile updated"
                    onSuccess()
                }.onFailure { err ->
                    val errMsg = err.localizedMessage ?: "Failed to update profile."
                    _profileSaveError.value = errMsg
                    _snackbarMessage.value = errMsg
                }
            } finally {
                _isSavingProfile.value = false
            }
        }
    }

    @OptIn(ExperimentalCoilApi::class)
    private fun clearCoilImageCaches(context: Context) {
        runCatching {
            val loader = context.imageLoader
            loader.memoryCache?.clear()
            loader.diskCache?.clear()
        }
    }

    fun updateProfilePhotoFromUri(context: Context, uri: Uri) {
        if (_isUploadingPhoto.value) return
        viewModelScope.launch {
            _isUploadingPhoto.value = true
            try {
                val encoded = withContext(Dispatchers.IO) {
                    MediaCompressor.encodeAvatarDataUri(context, uri)
                }
                if (encoded == null) {
                    _snackbarMessage.value = "Unable to process selected image."
                    return@launch
                }
                repository.updateProfile(
                    userId = currentUserId,
                    photoData = encoded
                ).onSuccess {
                    clearCoilImageCaches(context)
                    _snackbarMessage.value = "Profile photo updated"
                }.onFailure { err ->
                    _snackbarMessage.value = err.localizedMessage ?: "Failed to upload photo."
                }
            } finally {
                _isUploadingPhoto.value = false
            }
        }
    }

    fun updateProfileBannerFromUri(context: Context, uri: Uri) {
        if (_isUploadingBanner.value) return
        viewModelScope.launch {
            _isUploadingBanner.value = true
            try {
                val encoded = withContext(Dispatchers.IO) {
                    MediaCompressor.encodeBannerDataUri(context, uri)
                }
                if (encoded == null) {
                    _snackbarMessage.value = "Unable to process selected banner image."
                    return@launch
                }
                repository.updateProfile(
                    userId = currentUserId,
                    bannerData = encoded
                ).onSuccess {
                    clearCoilImageCaches(context)
                    _popupMessage.value = "Profile banner updated"
                }.onFailure { err ->
                    _snackbarMessage.value = err.localizedMessage ?: "Failed to upload banner."
                }
            } finally {
                _isUploadingBanner.value = false
            }
        }
    }

    fun updatePrivacySettings(
        visibility: ProfileVisibilityMode,
        allowedViewerIds: List<String>,
        maxViewers: Long,
        showOnlineStatus: Boolean = true
    ) {
        viewModelScope.launch {
            repository.updatePrivacySettings(
                userId = currentUserId,
                profileVisibility = visibility.key,
                allowedViewerUids = allowedViewerIds,
                maxProfileViewers = maxViewers,
                showOnlineStatus = showOnlineStatus
            ).onSuccess {
                _popupMessage.value = "Privacy settings updated"
            }.onFailure { err ->
                _snackbarMessage.value = err.localizedMessage ?: "Unable to update privacy settings."
            }
        }
    }

    fun changePassword(
        currentPassword: String,
        newPassword: String,
        onSuccess: () -> Unit = {}
    ) {
        if (_isChangingPassword.value) return
        viewModelScope.launch {
            _isChangingPassword.value = true
            try {
                repository.changePassword(
                    userId = currentUserId,
                    currentPassword = currentPassword,
                    newPassword = newPassword
                ).onSuccess {
                    _popupMessage.value = "Password updated successfully"
                    onSuccess()
                }.onFailure { err ->
                    _snackbarMessage.value = err.localizedMessage ?: "Unable to update password."
                }
            } finally {
                _isChangingPassword.value = false
            }
        }
    }

    fun refreshAllData() {
        if (_isRefreshing.value) return
        viewModelScope.launch {
            _isRefreshing.value = true
            try {
                repository.onNetworkReconnected()
                val uid = currentUserId
                if (uid.isNotBlank()) {
                    repository.purgeExpiredStories(uid)
                    repository.refreshUserData(uid).onFailure { err ->
                        _snackbarMessage.value = err.localizedMessage ?: "Refresh failed."
                    }
                }
            } finally {
                _isRefreshing.value = false
            }
        }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch {
            preferencesRepository.setThemeMode(mode)
            repository.syncAccountSettings(currentUserId, themeMode = mode)
        }
    }

    fun setNotificationsEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setNotificationsEnabled(enabled)
            repository.syncAccountSettings(currentUserId, notificationsEnabled = enabled)
        }
    }

    fun setSmartAiEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setSmartAiEnabled(enabled)
            repository.syncAccountSettings(currentUserId, smartAiEnabled = enabled)
        }
    }

    fun setAppLockPin(pin: String) {
        viewModelScope.launch {
            val hash = preferencesRepository.setAppLockPin(pin)
            repository.syncAccountSettings(currentUserId, appLockPinHash = hash)
            _isAppUnlocked.value = true
            _snackbarMessage.value = if (pin.isBlank()) "App Lock PIN disabled" else "App Lock PIN updated"
        }
    }

    fun verifyPin(pin: String): Boolean {
        val ok = preferencesRepository.verifyAppLockPin(pin, preferences.value.appLockPinHash)
        if (ok) _isAppUnlocked.value = true
        return ok
    }

    fun postStoryFromUri(
        context: Context,
        uri: Uri?,
        caption: String,
        storyFont: String = StoryFontStyle.NOTO_NASTALIQ.key,
        onSuccess: () -> Unit
    ) {
        postRichStory(
            context = context,
            uri = uri,
            caption = caption,
            storyFont = storyFont,
            onSuccess = onSuccess
        )
    }

    fun postRichStory(
        context: Context,
        uri: Uri?,
        caption: String,
        storyFont: String = StoryFontStyle.NOTO_NASTALIQ.key,
        musicTag: String = "",
        overlayText: String = "",
        overlayColorHex: Long = 0xFFFFFFFFL,
        overlayYFraction: Float = 0.5f,
        overlayXFraction: Float = 0.5f,
        stickersJson: String = "",
        drawingJson: String = "",
        cropMode: String = "crop",
        rotationDegrees: Int = 0,
        onError: (String) -> Unit = {},
        onSuccess: () -> Unit
    ) {
        if (_isPostingStory.value) return
        val cleanCaption = caption.trim()
        val cleanOverlayText = overlayText.trim()
        if (uri == null && cleanCaption.isEmpty() && cleanOverlayText.isEmpty() && drawingJson.isBlank() && stickersJson.isBlank()) {
            val msg = "Choose a photo, video, or audio file, or add text, stickers, or drawing."
            _snackbarMessage.value = msg
            onError(msg)
            return
        }
        viewModelScope.launch {
            _isPostingStory.value = true
            try {
                var resolvedMusicTag = musicTag.trim().take(80)
                val (encodedMedia, resolvedMediaType) = if (uri != null) {
                    withContext(Dispatchers.IO) {
                        when (MediaCompressor.detectStoryMediaKind(context, uri)) {
                            MediaCompressor.StoryMediaKind.VIDEO -> MediaCompressor.encodeVideoStoryDataUri(context, uri)
                            MediaCompressor.StoryMediaKind.AUDIO -> {
                                if (resolvedMusicTag.isBlank()) {
                                    resolvedMusicTag = MediaCompressor.extractAudioMetadataLabel(context, uri)
                                }
                                MediaCompressor.encodeAudioStoryDataUri(context, uri)
                            }
                            MediaCompressor.StoryMediaKind.IMAGE -> MediaCompressor.encodeStoryImageDataUri(context, uri) to "image"
                        }
                    }
                } else {
                    "text_card:emerald" to "text"
                }
                if (encodedMedia == null) {
                    val msg = "Unable to process selected media. Try a smaller photo, video, or audio file."
                    _snackbarMessage.value = msg
                    onError(msg)
                    return@launch
                }
                repository.postStory(
                    userId = currentUserId,
                    mediaData = encodedMedia,
                    caption = cleanCaption,
                    storyFont = StoryFontStyle.fromKey(storyFont).key,
                    mediaType = resolvedMediaType,
                    musicTag = resolvedMusicTag,
                    overlayText = cleanOverlayText.take(180),
                    overlayColorHex = overlayColorHex,
                    overlayYFraction = overlayYFraction.toDouble().coerceIn(0.08, 0.92),
                    overlayXFraction = overlayXFraction.toDouble().coerceIn(0.08, 0.92),
                    stickersJson = stickersJson,
                    drawingJson = drawingJson,
                    cropMode = if (cropMode == "fit") "fit" else "crop",
                    rotationDegrees = ((rotationDegrees % 360 + 360) % 360).toLong()
                ).onSuccess {
                    storyNowTickMs.value = System.currentTimeMillis()
                    _popupMessage.value = "Story posted for 24 hours"
                    onSuccess()
                }.onFailure { err ->
                    val msg = err.localizedMessage ?: "Failed to post story."
                    _snackbarMessage.value = msg
                    onError(msg)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "postRichStory failed", e)
                val msg = e.localizedMessage ?: "Unable to post story. Please try again."
                _snackbarMessage.value = msg
                onError(msg)
            } finally {
                _isPostingStory.value = false
            }
        }
    }

    fun observeStoryViews(storyId: String): Flow<List<StoryViewRecord>> {
        return combine(
            repository.observeStoryViews(currentUserId, storyId)
                .catch { error ->
                    if (error is CancellationException) throw error
                    Log.w(TAG, "Error observing story views", error)
                    emit(emptyList())
                },
            allContactsState,
            profileState
        ) { views, contactsState, profState ->
            val contacts = (contactsState as? UiState.Success)?.data.orEmpty()
            val myProfile = (profState as? UiState.Success)?.data
            views.map { record ->
                if (record.viewerUid == currentUserId && myProfile != null) {
                    record.copy(
                        viewerName = myProfile.displayName.ifBlank { record.viewerName },
                        viewerUsername = myProfile.username.ifBlank { record.viewerUsername },
                        viewerPhotoData = myProfile.photoData?.takeIf { it.isNotBlank() } ?: record.viewerPhotoData
                    )
                } else {
                    val match = contacts.firstOrNull { c ->
                        (record.viewerUid.isNotBlank() && c.peerUid == record.viewerUid) ||
                            (record.viewerUsername.isNotBlank() && c.username.equals(record.viewerUsername, ignoreCase = true))
                    }
                    if (match != null) {
                        record.copy(
                            viewerName = match.name.ifBlank { record.viewerName },
                            viewerPhotoData = match.photoData?.takeIf { it.isNotBlank() } ?: record.viewerPhotoData
                        )
                    } else {
                        record
                    }
                }
            }
        }
    }

    private fun isCurrentUsersStory(story: StoryItem): Boolean {
        val myHandle = (profileState.value as? UiState.Success)?.data?.username.orEmpty().trim()
        return story.userId == currentUserId ||
            (myHandle.isNotBlank() && story.authorUsername.equals(myHandle, ignoreCase = true))
    }

    fun recordStoryView(story: StoryItem) {
        if (story.id.isBlank()) return
        _localSeenStoryIds.value = _localSeenStoryIds.value + story.id
        if (!isCurrentUsersStory(story) && currentUserId !in story.viewedByUids) {
            viewModelScope.launch {
                repository.recordStoryView(currentUserId, story.id)
            }
        }
    }

    fun toggleStoryLike(story: StoryItem) {
        if (story.id.isBlank()) return
        val currentlyLiked = currentUserId in story.likedByUids
        viewModelScope.launch {
            repository.reactToStory(
                userId = currentUserId,
                storyId = story.id,
                liked = !currentlyLiked
            ).onFailure { err ->
                _snackbarMessage.value = err.localizedMessage ?: "Unable to update story like."
            }
        }
    }

    fun sendStoryReaction(story: StoryItem, emoji: String) {
        val cleanEmoji = emoji.trim()
        if (story.id.isBlank() || cleanEmoji.isEmpty()) return
        viewModelScope.launch {
            repository.reactToStory(
                userId = currentUserId,
                storyId = story.id,
                reactionEmoji = cleanEmoji
            )
            if (!isCurrentUsersStory(story)) {
                repository.replyToStory(currentUserId, story, cleanEmoji)
            }
            _popupMessage.value = "Reacted $cleanEmoji to ${story.authorName}'s story"
        }
    }

    fun replyToStory(story: StoryItem, replyText: String) {
        val clean = replyText.trim()
        if (story.id.isBlank() || clean.isEmpty()) return
        viewModelScope.launch {
            repository.replyToStory(currentUserId, story, clean)
                .onSuccess {
                    _popupMessage.value = "Reply sent to ${story.authorName}"
                }
                .onFailure { err ->
                    _snackbarMessage.value = err.localizedMessage ?: "Failed to send story reply."
                }
        }
    }

    fun deleteStory(story: StoryItem) {
        viewModelScope.launch {
            repository.deleteStory(currentUserId, story.id)
                .onSuccess {
                    storyNowTickMs.value = System.currentTimeMillis()
                    _popupMessage.value = "Story deleted"
                }
                .onFailure { err ->
                    _snackbarMessage.value = err.localizedMessage ?: "Failed to delete story."
                }
        }
    }

    fun clearSnackbar() {
        _snackbarMessage.value = null
    }

    fun clearPopup() {
        _popupMessage.value = null
    }

    fun clearProfileSaveError() {
        _profileSaveError.value = null
    }

    fun clearAuthRejection() {
        _authRejectionMessage.value = null
    }

    private companion object {
        const val TAG = "NomiChatVM"
        const val STOP_TIMEOUT_MILLIS = 5000L
        const val PRESENCE_HEARTBEAT_MS = 60_000L
        const val STORY_EXPIRY_CHECK_MS = 30_000L
    }
}
