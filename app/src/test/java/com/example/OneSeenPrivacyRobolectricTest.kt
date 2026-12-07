package com.example

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.example.audio.VoicePlaybackUiState
import com.example.audio.VoiceRecordingUiState
import com.example.data.local.LocalAuthStore
import com.example.data.model.ChatMessage
import com.example.data.model.ChatThemeStyle
import com.example.data.model.ChatThread
import com.example.data.model.UiState
import com.example.data.network.NetworkConnectivityObserver
import com.example.data.network.NetworkStatus
import com.example.data.repository.NomiChatRepository
import com.example.data.websocket.NeonWebSocketManager
import com.example.data.websocket.WsEnvelope
import com.example.data.websocket.WsEventType
import com.example.ui.screens.ConversationScreen
import com.example.ui.screens.MessageBubble
import com.example.ui.screens.OneSeenViewerModal
import com.example.ui.screens.VoiceRecordingPopup
import com.example.ui.screens.rememberChatThemePalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OneSeenPrivacyRobolectricTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var context: Context
    private lateinit var onlineObserver: NetworkConnectivityObserver

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, "nomi_auth_users.json").delete()
        File(context.filesDir, "nomi_retired_usernames.json").delete()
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
    }

    @After
    fun tearDown() {
        runCatching { NeonWebSocketManager.getInstance(context).detachSession(clearUserOutbox = true) }
    }

    @Test
    fun `oneSeen message locks permanently on both sender and receiver via msg_opened sync`() = runBlocking {
        val store = LocalAuthStore(context)
        val wsManager = NeonWebSocketManager.createForTesting(
            context = context,
            networkObserver = onlineObserver,
            outboxFileName = "test_oneseen_outbox_${System.nanoTime()}.json"
        )

        val aliceAuth = NomiChatRepository.signUpUsernameAccount(
            store = store,
            wsManager = wsManager,
            fullName = "Alice OneSeen",
            usernameInput = "alice_os",
            dob = "2000-01-01",
            password = "password123",
            rePassword = "password123"
        ) as NomiChatRepository.UsernameAuthResult.Success

        val bobAuth = NomiChatRepository.signUpUsernameAccount(
            store = store,
            wsManager = wsManager,
            fullName = "Bob OneSeen",
            usernameInput = "bob_os",
            dob = "2000-01-01",
            password = "password123",
            rePassword = "password123"
        ) as NomiChatRepository.UsernameAuthResult.Success

        val aliceRepo = NomiChatRepository(store, wsManager, aliceAuth.userId, aliceAuth.username)
        val bobRepo = NomiChatRepository(store, wsManager, bobAuth.userId, bobAuth.username)

        val aliceContactId = aliceRepo.addContact(aliceAuth.userId, "Bob OneSeen", "bob_os", "@bob_os").getOrThrow()

        // Alice sends a One-Seen secret message
        aliceRepo.sendMessage(
            userId = aliceAuth.userId,
            contactId = aliceContactId,
            sender = "me",
            text = "Top Secret Code 9912",
            aiGenerated = false,
            isOneSeen = true,
            isOpened = false
        ).getOrThrow()

        val aliceSent = store.observeMessages(aliceAuth.userId, aliceContactId).first().single()
        assertTrue(aliceSent.isOneSeen)
        assertFalse(aliceSent.isOpened)

        // Simulate Bob receiving the remote message payload over WebSocket
        val incomingEnvelope = WsEnvelope(
            type = WsEventType.MESSAGE_SEND,
            payload = JSONObject().apply {
                put("senderUserId", aliceAuth.userId)
                put("senderUsername", "alice_os")
                put("senderDisplayName", "Alice OneSeen")
                put("recipientUserId", bobAuth.userId)
                put("recipientUsername", "bob_os")
                put("senderMessageId", aliceSent.id)
                put("messageId", aliceSent.id)
                put("text", "Top Secret Code 9912")
                put("messageType", "text")
                put("isOneSeen", true)
                put("oneSeen", true)
                put("isOpened", false)
                put("opened", false)
            }
        )
        val bobContactId = store.applyIncomingRemoteMessage(
            payload = incomingEnvelope.payload,
            fallbackRecipientUserId = bobAuth.userId
        )!!

        val bobReceived = store.observeMessages(bobAuth.userId, bobContactId).first().last()
        assertTrue(bobReceived.isOneSeen)
        assertFalse(bobReceived.isOpened)
        assertEquals(aliceSent.id, bobReceived.senderMessageId)

        // Bob opens and locks the One-Seen message
        bobRepo.markMessageOpened(bobAuth.userId, bobContactId, bobReceived.id).getOrThrow()

        // Bob's copy is permanently locked
        val bobLocked = store.observeMessages(bobAuth.userId, bobContactId).first().last()
        assertTrue(bobLocked.isOpened)

        // Alice receives the msg_opened payload over WebSocket and locks permanently
        store.applyRemoteMessageOpened(JSONObject().apply {
            put("id", bobReceived.senderMessageId ?: bobReceived.id)
            put("messageId", bobReceived.id)
            put("senderMessageId", bobReceived.senderMessageId)
            put("opened", true)
            put("isOpened", true)
        })

        val aliceLocked = store.observeMessages(aliceAuth.userId, aliceContactId).first().single()
        assertTrue(aliceLocked.isOpened)
    }

    @Test
    fun `conversationScreen toggles OneSeen icon and sends isOneSeen true`() {
        var sentText = ""
        var sentOneSeen = false
        val contact = ChatThread(id = "c1", name = "Bob", username = "bob", online = true)

        composeTestRule.setContent {
            MaterialTheme {
                ConversationScreen(
                    contact = contact,
                    messagesState = UiState.Success(emptyList()),
                    isContactTyping = false,
                    smartAiEnabled = false,
                    quickSuggestions = emptyList(),
                    isGeneratingSuggestions = false,
                    onToggleSmartAi = {},
                    onRequestSuggestions = {},
                    onDismissSuggestions = {},
                    onSendMessage = { text, isOneSeen ->
                        sentText = text
                        sentOneSeen = isOneSeen
                    },
                    onReportContact = {},
                    onBack = {},
                    networkStatus = NetworkStatus(isConnected = true, transportLabel = "Wi-Fi")
                )
            }
        }

        composeTestRule.onNodeWithTag("one_seen_toggle_button").assertIsDisplayed().performClick()
        composeTestRule.onNodeWithTag("message_input").performTextInput("Secret note")
        composeTestRule.onNodeWithTag("send_message_button").performClick()
        composeTestRule.waitForIdle()

        assertEquals("Secret note", sentText)
        assertTrue(sentOneSeen)
    }

    @Test
    fun `voiceRecordingPopup displays waveform timer controls and toggles OneSeen`() {
        var oneSeenState = false
        var pausedToggled = false
        var deleted = false
        var sent = false

        composeTestRule.setContent {
            MaterialTheme {
                VoiceRecordingPopup(
                    recordingState = VoiceRecordingUiState(
                        isRecording = true,
                        isPaused = false,
                        elapsedSec = 5L,
                        amplitudes = listOf(0.4f, 0.8f, 0.5f)
                    ),
                    isOneSeen = oneSeenState,
                    onToggleOneSeen = { oneSeenState = !oneSeenState },
                    onCancel = { deleted = true },
                    onTogglePause = { pausedToggled = true },
                    onSend = { sent = true }
                )
            }
        }

        composeTestRule.onNodeWithTag("voice_recording_popup").assertIsDisplayed()
        composeTestRule.onNodeWithText("0:05").assertIsDisplayed()
        composeTestRule.onNodeWithTag("voice_popup_one_seen_toggle").performClick()
        composeTestRule.onNodeWithTag("voice_record_pause_btn").performClick()
        composeTestRule.onNodeWithTag("voice_record_send_btn").performClick()
        composeTestRule.onNodeWithTag("voice_record_delete_btn").performClick()

        assertTrue(oneSeenState)
        assertTrue(pausedToggled)
        assertTrue(sent)
        assertTrue(deleted)
    }

    @Test
    fun `oneSeen pill opens viewer modal and locks on Done click`() {
        val msg = ChatMessage(
            id = "m_os_1",
            contactId = "c1",
            sender = "them",
            text = "Only see me once!",
            messageType = "text",
            isOneSeen = true,
            isOpened = false
        )
        var openedCalled = false
        var lockedMessage: ChatMessage? = null

        composeTestRule.setContent {
            MaterialTheme {
                MessageBubble(
                    msg = msg,
                    palette = rememberChatThemePalette(ChatThemeStyle.EMERALD, isDark = false),
                    playbackState = VoicePlaybackUiState(),
                    onOpenOneSeen = { openedCalled = true }
                )
                OneSeenViewerModal(
                    msg = msg,
                    onCloseAndLock = { lockedMessage = it }
                )
            }
        }

        composeTestRule.onNodeWithTag("one_seen_pill_m_os_1").assertIsDisplayed().performClick()
        assertTrue(openedCalled)

        composeTestRule.onNodeWithTag("one_seen_viewer_modal").assertIsDisplayed()
        composeTestRule.onNodeWithText("Only see me once!").assertIsDisplayed()
        composeTestRule.onNodeWithTag("one_seen_done_lock_btn").performClick()
        assertEquals("m_os_1", lockedMessage?.id)
    }

    @Test
    fun `opened oneSeen pill shows Opened and ignores clicks`() {
        val openedMsg = ChatMessage(
            id = "m_os_2",
            contactId = "c1",
            sender = "them",
            text = "Hidden",
            messageType = "text",
            isOneSeen = true,
            isOpened = true
        )
        var reopened = false

        composeTestRule.setContent {
            MaterialTheme {
                MessageBubble(
                    msg = openedMsg,
                    palette = rememberChatThemePalette(ChatThemeStyle.EMERALD, isDark = false),
                    playbackState = VoicePlaybackUiState(),
                    onOpenOneSeen = { reopened = true }
                )
            }
        }

        composeTestRule.onNodeWithTag("one_seen_pill_m_os_2").assertIsDisplayed().performClick()
        composeTestRule.onNodeWithText("Opened").assertIsDisplayed()
        assertFalse(reopened)
    }
}
