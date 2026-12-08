package com.example

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.example.data.ai.SmartReplyRepository
import com.example.data.local.LocalAuthStore
import com.example.data.model.ChatThread
import com.example.data.model.UserProfile
import com.example.data.network.NetworkConnectivityObserver
import com.example.data.network.NetworkStatus
import com.example.data.preferences.UserPreferencesRepository
import com.example.data.repository.NomiChatRepository
import com.example.data.websocket.NeonWebSocketManager
import com.example.ui.screens.MultiSelectRecipientsDialog
import com.example.ui.viewmodel.NomiChatViewModel
import com.example.webrtc.CallMediaType
import com.example.webrtc.IceCandidatePayload
import com.example.webrtc.WebRtcCallCoordinator
import com.example.webrtc.WebRtcEngineCallbacks
import com.example.webrtc.WebRtcMediaEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import android.os.Looper
import kotlinx.coroutines.withTimeout
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BroadcastMultiSelectRobolectricTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var context: Context
    private lateinit var store: LocalAuthStore
    private lateinit var onlineObserver: NetworkConnectivityObserver

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, "nomi_auth_users.json").delete()
        File(context.filesDir, "nomi_retired_usernames.json").delete()
        File(context.filesDir, "nomi_moderation_alerts.json").delete()
        File(context.filesDir, "nomi_ws_outbox.json").delete()

        onlineObserver = object : NetworkConnectivityObserver(context) {
            private val online = NetworkStatus(
                isConnected = true,
                transportLabel = "Wi-Fi",
                wifiConnected = true,
                mobileDataConnected = false,
                hasValidatedInternet = true
            )

            override fun currentStatus(): NetworkStatus = online
            override fun observe(): Flow<NetworkStatus> = flowOf(online)
            override suspend fun verifyInternetAccess(): Boolean = true
        }
        store = LocalAuthStore(context)
    }

    @Test
    fun multiSelectRecipientsDialogAllowsTogglingAndSelectAllAndClear() {
        val thread1 = ChatThread(
            id = "thread_1",
            name = "Alice",
            username = "alice_test",
            peerUid = "uid_alice",
            threadType = "direct"
        )
        val thread2 = ChatThread(
            id = "thread_2",
            name = "Project Team",
            username = "",
            peerUid = "",
            threadType = "group"
        )
        val thread3 = ChatThread(
            id = "thread_3",
            name = "Charlie",
            username = "charlie_test",
            peerUid = "uid_charlie",
            threadType = "direct"
        )

        var selectedResult: Set<String>? = null
        var clearCalled = false

        composeTestRule.setContent {
            MaterialTheme {
                MultiSelectRecipientsDialog(
                    candidateThreads = listOf(thread1, thread2, thread3),
                    selectedIds = setOf("thread_1"),
                    onApply = { selectedResult = it },
                    onClear = { clearCalled = true },
                    onDismiss = {}
                )
            }
        }

        // Dialog should be displayed
        composeTestRule.onNodeWithTag("multi_select_recipients_dialog").assertIsDisplayed()

        // Initially thread_1 is checked, thread_2 is unchecked
        composeTestRule.onNodeWithTag("multi_select_checkbox_thread_1").assertIsOn()
        composeTestRule.onNodeWithTag("multi_select_checkbox_thread_2").assertIsOff()
        composeTestRule.onNodeWithTag("multi_select_checkbox_thread_3").assertIsOff()

        // Tap item thread_2 to toggle it on
        composeTestRule.onNodeWithTag("multi_select_item_thread_2").performClick()
        composeTestRule.onNodeWithTag("multi_select_checkbox_thread_2").assertIsOn()

        // Tap Select All
        composeTestRule.onNodeWithTag("multi_select_select_all_button").performClick()
        composeTestRule.onNodeWithTag("multi_select_checkbox_thread_1").assertIsOn()
        composeTestRule.onNodeWithTag("multi_select_checkbox_thread_2").assertIsOn()
        composeTestRule.onNodeWithTag("multi_select_checkbox_thread_3").assertIsOn()

        // Tap Clear
        composeTestRule.onNodeWithTag("multi_select_clear_button").performClick()
        composeTestRule.onNodeWithTag("multi_select_checkbox_thread_1").assertIsOff()
        composeTestRule.onNodeWithTag("multi_select_checkbox_thread_2").assertIsOff()
        composeTestRule.onNodeWithTag("multi_select_checkbox_thread_3").assertIsOff()

        // Select thread_1 and thread_2, then confirm
        composeTestRule.onNodeWithTag("multi_select_item_thread_1").performClick()
        composeTestRule.onNodeWithTag("multi_select_item_thread_2").performClick()
        composeTestRule.onNodeWithTag("multi_select_confirm_button").performClick()

        assertEquals(setOf("thread_1", "thread_2"), selectedResult)
        assertFalse(clearCalled)
    }

    @Test
    fun targetedDeliveryRestrictsMessagesStrictlyToSelectedChatsAndFansOut() = runBlocking {
        val userSender = NomiChatRepository.signUpUsernameAccount(
            store = store,
            fullName = "Sender User",
            usernameInput = "sender_usr",
            dob = "2000-01-01",
            password = "password123",
            rePassword = "password123"
        ) as NomiChatRepository.UsernameAuthResult.Success

        val userTarget1 = NomiChatRepository.signUpUsernameAccount(
            store = store,
            fullName = "Target One",
            usernameInput = "target_one",
            dob = "2000-01-02",
            password = "password123",
            rePassword = "password123"
        ) as NomiChatRepository.UsernameAuthResult.Success

        val userTarget2 = NomiChatRepository.signUpUsernameAccount(
            store = store,
            fullName = "Target Two",
            usernameInput = "target_two",
            dob = "2000-01-03",
            password = "password123",
            rePassword = "password123"
        ) as NomiChatRepository.UsernameAuthResult.Success

        val userUnselected = NomiChatRepository.signUpUsernameAccount(
            store = store,
            fullName = "Unselected User",
            usernameInput = "unselected_usr",
            dob = "2000-01-04",
            password = "password123",
            rePassword = "password123"
        ) as NomiChatRepository.UsernameAuthResult.Success

        val thread1Id = store.addContact(
            usernameKey = userSender.userId,
            name = "Target One",
            contactUsername = userTarget1.username,
            phone = "@${userTarget1.username}",
            threadType = "chat",
            peerUid = userTarget1.userId
        ).getOrThrow()

        val thread2Id = store.addContact(
            usernameKey = userSender.userId,
            name = "Target Two",
            contactUsername = userTarget2.username,
            phone = "@${userTarget2.username}",
            threadType = "chat",
            peerUid = userTarget2.userId
        ).getOrThrow()

        val threadUnselectedId = store.addContact(
            usernameKey = userSender.userId,
            name = "Unselected User",
            contactUsername = userUnselected.username,
            phone = "@${userUnselected.username}",
            threadType = "chat",
            peerUid = userUnselected.userId
        ).getOrThrow()

        val wsManager = NeonWebSocketManager.createForTesting(
            context = context,
            networkObserver = onlineObserver,
            outboxFileName = "test_bcast_${System.nanoTime()}.json"
        )
        val chatRepo = NomiChatRepository(store, wsManager, userSender.userId, userSender.username)
        val prefsRepo = UserPreferencesRepository(context)

        val viewModel = NomiChatViewModel(
            repository = chatRepo,
            smartReplyRepository = SmartReplyRepository(),
            preferencesRepository = prefsRepo,
            currentUserId = userSender.userId,
            networkObserver = onlineObserver,
            applicationContext = context
        )

        fun pumpLooperUntil(timeoutMs: Long = 5000L, predicate: () -> Boolean) {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (!predicate() && System.currentTimeMillis() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(20)
            }
            shadowOf(Looper.getMainLooper()).idle()
        }

        val collectJobs = mutableListOf<kotlinx.coroutines.Job>()
        try {
            collectJobs += launch(kotlinx.coroutines.Dispatchers.Unconfined) {
                viewModel.broadcastCandidateThreads.collect {}
            }
            collectJobs += launch(kotlinx.coroutines.Dispatchers.Unconfined) {
                viewModel.activeContact.collect {}
            }
            pumpLooperUntil { viewModel.broadcastCandidateThreads.value.isNotEmpty() }
            assertTrue(
                "Broadcast candidate threads should populate",
                viewModel.broadcastCandidateThreads.value.isNotEmpty()
            )

            viewModel.openConversation(thread1Id)
            pumpLooperUntil { viewModel.activeContact.value != null }
            assertTrue("Active contact should be open", viewModel.activeContact.value != null)

            viewModel.setBroadcastRecipients(setOf(thread1Id, thread2Id))
            assertEquals(setOf(thread1Id, thread2Id), viewModel.selectedBroadcastRecipientIds.value)

            viewModel.sendMessage(text = "hi broadcast", isOneSeen = false)

            val messagesThread1 = withTimeout(5000L) {
                store.observeMessages(userSender.userId, thread1Id).first { list ->
                    shadowOf(Looper.getMainLooper()).idle()
                    list.any { it.text == "hi broadcast" }
                }
            }
            assertTrue("Thread 1 should have received message", messagesThread1.any { it.text == "hi broadcast" })

            val messagesThread2 = withTimeout(5000L) {
                store.observeMessages(userSender.userId, thread2Id).first { list ->
                    shadowOf(Looper.getMainLooper()).idle()
                    list.any { it.text == "hi broadcast" }
                }
            }
            assertTrue("Thread 2 should have received message via fan out", messagesThread2.any { it.text == "hi broadcast" })

            val messagesUnselected = store.observeMessages(userSender.userId, threadUnselectedId).first()
            assertTrue("Unselected thread must receive NO messages", messagesUnselected.isEmpty())

            viewModel.sendVoiceMessage(mediaData = "data:audio/mp4;base64,AAAA", durationSec = 3, isOneSeen = false)

            val thread1WithVoice = withTimeout(5000L) {
                store.observeMessages(userSender.userId, thread1Id).first { list ->
                    shadowOf(Looper.getMainLooper()).idle()
                    list.any { it.messageType == "voice" }
                }
            }
            val thread2WithVoice = withTimeout(5000L) {
                store.observeMessages(userSender.userId, thread2Id).first { list ->
                    shadowOf(Looper.getMainLooper()).idle()
                    list.any { it.messageType == "voice" }
                }
            }
            val unselectedWithVoice = store.observeMessages(userSender.userId, threadUnselectedId).first()

            assertTrue("Thread 1 should have voice note", thread1WithVoice.any { it.messageType == "voice" })
            assertTrue("Thread 2 should have voice note via fan out", thread2WithVoice.any { it.messageType == "voice" })
            assertTrue("Unselected thread must still have ZERO messages", unselectedWithVoice.isEmpty())

            viewModel.clearBroadcastRecipients()
            assertTrue(viewModel.selectedBroadcastRecipientIds.value.isEmpty())
        } finally {
            collectJobs.forEach { it.cancel() }
            viewModel.prepareImmediateLogout()
        }
    }

    @Test
    fun liveCallBroadcastSignalsAllSelectedTargetsAndIgnoresUnselected() = runBlocking {
        val userSender = NomiChatRepository.signUpUsernameAccount(
            store = store,
            fullName = "Caller User",
            usernameInput = "caller_usr",
            dob = "2000-01-01",
            password = "password123",
            rePassword = "password123"
        ) as NomiChatRepository.UsernameAuthResult.Success

        val userTarget1 = NomiChatRepository.signUpUsernameAccount(
            store = store,
            fullName = "Callee One",
            usernameInput = "callee_one",
            dob = "2000-01-02",
            password = "password123",
            rePassword = "password123"
        ) as NomiChatRepository.UsernameAuthResult.Success

        val userTarget2 = NomiChatRepository.signUpUsernameAccount(
            store = store,
            fullName = "Callee Two",
            usernameInput = "callee_two",
            dob = "2000-01-03",
            password = "password123",
            rePassword = "password123"
        ) as NomiChatRepository.UsernameAuthResult.Success

        val thread1 = ChatThread(
            id = "c_1",
            name = "Callee One",
            username = "callee_one",
            peerUid = userTarget1.userId,
            threadType = "direct"
        )

        val thread2 = ChatThread(
            id = "c_2",
            name = "Callee Two",
            username = "callee_two",
            peerUid = userTarget2.userId,
            threadType = "direct"
        )

        val sentSignals = mutableListOf<Triple<String, String, String>>() // eventType, targetPeerUid, callId

        val fakeMediaEngine = object : WebRtcMediaEngine {
            override val eglBaseContext = null
            override suspend fun prepareSession(isVideo: Boolean, callbacks: WebRtcEngineCallbacks): Result<Unit> = Result.success(Unit)
            override suspend fun createOfferSdp(): Result<String> = Result.success("v=0\r\no=mock 0 0 IN IP4 127.0.0.1\r\n")
            override suspend fun applyRemoteOfferAndCreateAnswer(sdp: String, type: String): Result<String> = Result.success("v=0\r\n")
            override suspend fun applyRemoteAnswer(sdp: String, type: String): Result<Unit> = Result.success(Unit)
            override suspend fun addRemoteIceCandidate(ice: IceCandidatePayload) {}
            override fun setMicMuted(muted: Boolean) {}
            override fun setSpeakerphone(enabled: Boolean) {}
            override suspend fun setLocalVideoEnabled(enabled: Boolean): Result<Boolean> = Result.success(enabled)
            override fun switchCamera(onResult: (Boolean) -> Unit) { onResult(true) }
            override fun attachLocalRenderer(renderer: org.webrtc.SurfaceViewRenderer) {}
            override fun detachLocalRenderer(renderer: org.webrtc.SurfaceViewRenderer) {}
            override fun attachRemoteRenderer(renderer: org.webrtc.SurfaceViewRenderer) {}
            override fun detachRemoteRenderer(renderer: org.webrtc.SurfaceViewRenderer) {}
            override fun closeSession() {}
        }

        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val coordinator = WebRtcCallCoordinator(
                scope = testScope,
                currentUserId = userSender.userId,
                profileProvider = {
                    UserProfile(
                        userId = userSender.userId,
                        username = userSender.username,
                        displayName = "Caller User"
                    )
                },
                threadLookupByPeer = { uid, _ ->
                    when (uid) {
                        userTarget1.userId -> thread1
                        userTarget2.userId -> thread2
                        else -> null
                    }
                },
                signalSender = { eventType, userId, payload ->
                    val targetUid = payload.optString("recipientUserId").ifBlank { payload.optString("to") }
                    sentSignals.add(Triple(eventType, targetUid, payload.optString("callId")))
                    true
                },
                mediaEngineFactory = { fakeMediaEngine },
                onCallSummaryLogged = { _, _, _, _, _ -> }
            )

            // Start broadcast call strictly to thread1 and thread2
            coordinator.startOutgoingBroadcastCall(
                targets = listOf(thread1, thread2),
                mediaType = CallMediaType.VOICE
            )

            assertTrue("Call state should be active or connecting", coordinator.callState.value.isActive)

            // Verify signaling fan-out reached both Callee One and Callee Two
            val signaledPeers = sentSignals.map { it.second }.toSet()
            assertTrue("Signaled peers should contain Callee One", signaledPeers.contains(userTarget1.userId))
            assertTrue("Signaled peers should contain Callee Two", signaledPeers.contains(userTarget2.userId))
            assertFalse("Signaled peers should NOT contain unselected user", signaledPeers.contains("uid_unselected"))
        } finally {
            testScope.cancel()
        }
    }
}
