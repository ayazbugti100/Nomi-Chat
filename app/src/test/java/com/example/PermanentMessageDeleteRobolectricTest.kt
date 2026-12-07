package com.example

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import com.example.audio.VoicePlaybackUiState
import com.example.data.local.LocalAuthStore
import com.example.data.model.ChatMessage
import com.example.data.model.ChatThemeStyle
import com.example.data.model.ChatThread
import com.example.data.network.NetworkConnectivityObserver
import com.example.data.network.NetworkStatus
import com.example.data.repository.NomiChatRepository
import com.example.data.websocket.NeonWebSocketManager
import com.example.data.websocket.WsEnvelope
import com.example.data.websocket.WsEventType
import com.example.ui.screens.MessageBubble
import com.example.ui.screens.rememberChatThemePalette
import com.example.ui.theme.NomiChatTheme
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PermanentMessageDeleteRobolectricTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var context: Context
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
    }

    @Test
    fun permanentDeleteOnSenderRemovesMessageFromBothLocalPeerAndUpdatesPreview() = runTest {
        val store = LocalAuthStore(context)
        val alice = NomiChatRepository.signUpUsernameAccount(
            store = store,
            fullName = "Alice",
            usernameInput = "alice_del",
            dob = "2000-01-01",
            password = "password123",
            rePassword = "password123"
        ) as NomiChatRepository.UsernameAuthResult.Success
        val bob = NomiChatRepository.signUpUsernameAccount(
            store = store,
            fullName = "Bob",
            usernameInput = "bob_del",
            dob = "2000-01-02",
            password = "password123",
            rePassword = "password123"
        ) as NomiChatRepository.UsernameAuthResult.Success

        val aliceContactId = store.addContact(
            usernameKey = alice.userId,
            name = "Bob",
            contactUsername = bob.username,
            phone = "@${bob.username}",
            threadType = "chat",
            peerUid = bob.userId,
            isRegisteredPeer = true
        ).getOrThrow()

        val snap = store.sendMessageWithDispatchSnapshot(
            usernameKey = alice.userId,
            contactId = aliceContactId,
            sender = "me",
            text = "hi",
            aiGenerated = false
        ).getOrThrow()

        val aliceBefore = store.observeMessages(alice.userId, aliceContactId).first()
        assertEquals(1, aliceBefore.size)
        assertEquals("hi", aliceBefore[0].text)

        val bobContactsBefore = store.observeContacts(bob.userId).first()
        val bobContactId = bobContactsBefore.first { it.username == alice.username }.id
        val bobBefore = store.observeMessages(bob.userId, bobContactId).first()
        assertEquals(1, bobBefore.size)
        assertEquals("hi", bobBefore[0].text)
        assertEquals(snap.sentMessage.id, bobBefore[0].senderMessageId)

        // Alice permanently deletes "hi"
        store.deleteMessage(alice.userId, aliceContactId, snap.sentMessage.id).getOrThrow()

        val aliceAfter = store.observeMessages(alice.userId, aliceContactId).first()
        val bobAfter = store.observeMessages(bob.userId, bobContactId).first()
        assertTrue("Alice thread should have no messages", aliceAfter.isEmpty())
        assertTrue("Bob thread should also have 'hi' permanently removed", bobAfter.isEmpty())

        val aliceThreadAfter = store.getThreadSnapshot(alice.userId, aliceContactId)!!
        val bobThreadAfter = store.getThreadSnapshot(bob.userId, bobContactId)!!
        assertEquals("", aliceThreadAfter.lastMessageText)
        assertEquals("", bobThreadAfter.lastMessageText)
    }

    @Test
    fun recipientDeletesMessage_syncsToSenderViaWebSocketDeletePayloadEvenWithDifferentContactIds() = runTest {
        val store = LocalAuthStore(context)
        val wsManager = NeonWebSocketManager.createForTesting(
            context = context,
            networkObserver = onlineObserver,
            outboxFileName = "test_del_outbox_${System.nanoTime()}.json"
        )

        val aliceAuth = NomiChatRepository.signUpUsernameAccount(
            store = store,
            wsManager = wsManager,
            fullName = "Alice WS",
            usernameInput = "alice_ws",
            dob = "2000-01-01",
            password = "password123",
            rePassword = "password123"
        ) as NomiChatRepository.UsernameAuthResult.Success
        val bobAuth = NomiChatRepository.signUpUsernameAccount(
            store = store,
            wsManager = wsManager,
            fullName = "Bob WS",
            usernameInput = "bob_ws",
            dob = "2000-01-02",
            password = "password123",
            rePassword = "password123"
        ) as NomiChatRepository.UsernameAuthResult.Success

        val bobRepo = NomiChatRepository(
            store = store,
            wsManager = wsManager,
            sessionUserId = bobAuth.userId,
            sessionUsername = bobAuth.username
        )

        // Seed Alice's message directly with distinct message ID and contact ID
        val aliceCid = "c_alice_to_bob"
        val aliceHi = ChatMessage(
            id = "m_alice_hi",
            userId = aliceAuth.userId,
            contactId = aliceCid,
            sender = "me",
            text = "hi",
            timeLabel = "12:00 PM"
        )
        store.importContactsAndMessages(
            usernameInput = aliceAuth.username,
            contacts = listOf(
                ChatThread(
                    id = aliceCid,
                    userId = aliceAuth.userId,
                    name = "Bob WS",
                    username = bobAuth.username,
                    peerUid = bobAuth.userId,
                    isRegisteredPeer = true,
                    lastMessageText = "hi",
                    lastMessageId = "m_alice_hi"
                )
            ),
            messagesMap = mapOf(aliceCid to listOf(aliceHi))
        )

        // Deliver over WebSocket envelope simulation to Bob -> creates different contactId & local msgId with senderMessageId = "m_alice_hi"
        val bobDeliveredCid = store.applyIncomingRemoteMessage(
            payload = JSONObject().apply {
                put("senderUserId", aliceAuth.userId)
                put("senderUsername", aliceAuth.username)
                put("senderDisplayName", "Alice WS")
                put("recipientUserId", bobAuth.userId)
                put("recipientUsername", bobAuth.username)
                put("senderMessageId", "m_alice_hi")
                put("messageId", "m_alice_hi")
                put("senderContactId", aliceCid)
                put("contactId", aliceCid)
                put("text", "hi")
                put("messageType", "text")
            },
            fallbackRecipientUserId = bobAuth.userId
        )!!
        assertFalse(bobDeliveredCid == aliceCid)
        val bobMsg = store.observeMessages(bobAuth.userId, bobDeliveredCid).first().single()
        assertEquals("m_alice_hi", bobMsg.senderMessageId)

        // Simulate a remote delete coming via WebSocket MESSAGE_DELETE payload
        val deleteEnvelopeJson = WsEnvelope(
            type = WsEventType.MESSAGE_DELETE,
            userId = bobAuth.userId,
            payload = JSONObject().apply {
                put("userId", bobAuth.userId)
                put("contactId", bobDeliveredCid)
                put("messageId", bobMsg.id)
                put("senderMessageId", "m_alice_hi")
                put("messageIds", JSONArray(listOf(bobMsg.id, "m_alice_hi")))
                put("recipientUserId", aliceAuth.userId)
                put("recipientUsername", aliceAuth.username)
                put("permanent", true)
            }
        ).toJsonString()

        val parsedEnvelope = WsEnvelope.fromJsonString(deleteEnvelopeJson)!!
        assertEquals(WsEventType.MESSAGE_DELETE, parsedEnvelope.type)

        store.applyRemoteMessageDelete(parsedEnvelope.payload)

        // Both Alice (despite different contactId) AND Bob must have "hi" removed
        assertTrue(store.observeMessages(aliceAuth.userId, aliceCid).first().isEmpty())
        assertTrue(store.observeMessages(bobAuth.userId, bobDeliveredCid).first().isEmpty())

        // Also test repo.deleteMessage captures senderMessageId before deleting
        store.importContactsAndMessages(
            usernameInput = bobAuth.username,
            contacts = listOf(
                ChatThread(
                    id = bobDeliveredCid,
                    userId = bobAuth.userId,
                    name = "Alice WS",
                    username = aliceAuth.username,
                    peerUid = aliceAuth.userId,
                    isRegisteredPeer = true,
                    lastMessageText = "hi2",
                    lastMessageId = "m_bob_hi2"
                )
            ),
            messagesMap = mapOf(
                bobDeliveredCid to listOf(
                    ChatMessage(
                        id = "m_bob_hi2",
                        userId = bobAuth.userId,
                        contactId = bobDeliveredCid,
                        sender = "them",
                        text = "hi2",
                        senderMessageId = "m_alice_hi2",
                        senderContactId = aliceCid
                    )
                )
            )
        )
        val preSnap = store.getMessageSnapshot(bobAuth.userId, bobDeliveredCid, "m_bob_hi2")
        assertEquals("m_alice_hi2", preSnap?.senderMessageId)
        val delRes = bobRepo.deleteMessage(bobAuth.userId, bobDeliveredCid, "m_bob_hi2")
        assertTrue(delRes.isSuccess)
        assertTrue(store.observeMessages(bobAuth.userId, bobDeliveredCid).first().isEmpty())

        // Re-delivering late duplicate via WebSocket must remain blocked permanently
        store.applyIncomingRemoteMessage(
            payload = JSONObject().apply {
                put("senderUserId", aliceAuth.userId)
                put("senderUsername", aliceAuth.username)
                put("recipientUserId", bobAuth.userId)
                put("recipientUsername", bobAuth.username)
                put("senderMessageId", "m_alice_hi2")
                put("messageId", "m_alice_hi2")
                put("senderContactId", aliceCid)
                put("text", "hi2")
            },
            fallbackRecipientUserId = bobAuth.userId
        )
        assertTrue(store.observeMessages(bobAuth.userId, bobDeliveredCid).first().isEmpty())
    }

    @Test
    fun messageBubbleLongPressOffersPermanentDeleteOnReceivedAndUnopenedOneSeenMessages() {
        val deletedIds = mutableListOf<String>()
        val receivedHi = ChatMessage(
            id = "msg_recv_hi",
            sender = "them",
            text = "hi",
            timeLabel = "12:01 PM"
        )
        val unopenedOneSeen = ChatMessage(
            id = "msg_oneseen_1",
            sender = "them",
            text = "secret photo/text",
            messageType = "text",
            isOneSeen = true,
            isOpened = false,
            timeLabel = "12:02 PM"
        )

        composeTestRule.setContent {
            NomiChatTheme {
                val palette = rememberChatThemePalette(ChatThemeStyle.CLASSIC, false)
                Column {
                    MessageBubble(
                        msg = receivedHi,
                        palette = palette,
                        playbackState = VoicePlaybackUiState(),
                        onDeleteMessage = { deletedIds.add(it.id) }
                    )
                    MessageBubble(
                        msg = unopenedOneSeen,
                        palette = palette,
                        playbackState = VoicePlaybackUiState(),
                        onDeleteMessage = { deletedIds.add(it.id) }
                    )
                }
            }
        }

        // Long-press received "hi" -> menu opens -> tap "Delete permanently"
        composeTestRule.onNodeWithText("hi").performTouchInput { longClick() }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("message_delete_action_msg_recv_hi").assertIsDisplayed().performClick()
        composeTestRule.waitForIdle()
        assertEquals(listOf("msg_recv_hi"), deletedIds)

        // Long-press unopened One-Seen message -> menu ALSO opens -> tap "Delete permanently"
        composeTestRule.onNodeWithTag("one_seen_pill_msg_oneseen_1").performTouchInput { longClick() }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("message_delete_action_msg_oneseen_1").assertIsDisplayed().performClick()
        composeTestRule.waitForIdle()
        assertEquals(listOf("msg_recv_hi", "msg_oneseen_1"), deletedIds)
    }
}
