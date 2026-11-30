package com.example

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.LocalAuthStore
import com.example.data.model.ChatPillFilter
import com.example.data.model.ChatThread
import com.example.data.model.UiState
import com.example.ui.screens.ChatsScreen
import kotlinx.coroutines.flow.first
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
class DuplicateThreadAndCallsRobolectricTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, "nomi_auth_users.json").delete()
        File(context.filesDir, "nomi_retired_usernames.json").delete()
    }

    @Test
    fun `messages calls and voice notes to same user sync into a single chat thread`() = runTest {
        val store = LocalAuthStore(context)
        store.signUpUser("Alice One", "alice_dup", "2000-01-01", "pass123", "pass123")
        store.signUpUser("Bob Two", "bob_dup", "2000-01-01", "pass123", "pass123")

        val contactId = store.addContact(
            usernameKey = "alice_dup",
            name = "",
            contactUsername = "@bob_dup",
            phone = "",
            threadType = "chat"
        ).getOrThrow()

        // 1. Send text "hi"
        store.sendMessage("alice_dup", contactId, "me", "hi", aiGenerated = false).getOrThrow()
        // 2. Make a call
        store.sendMessage(
            usernameKey = "alice_dup",
            contactId = contactId,
            sender = "me",
            text = "📞 Voice call",
            aiGenerated = false,
            messageType = "call"
        ).getOrThrow()
        // 3. Send a voice note
        store.sendMessage(
            usernameKey = "alice_dup",
            contactId = contactId,
            sender = "me",
            text = "",
            aiGenerated = false,
            messageType = "voice",
            mediaData = "data:audio/mp4;base64,QUFBQQ==",
            durationSec = 4L
        ).getOrThrow()

        // 4. Remote incoming messages with varied @/casing and peerUid still land in the SAME thread on Bob's side
        store.applyIncomingRemoteMessage(
            JSONObject().apply {
                put("recipientUserId", "bob_dup")
                put("recipientUsername", "@Bob_Dup")
                put("senderUserId", "u_alice_remote")
                put("senderUsername", "@ALICE_DUP")
                put("senderDisplayName", "Alice One")
                put("senderMessageId", "remote_msg_1")
                put("text", "Remote follow-up")
                put("messageType", "text")
                put("createdAtSec", (System.currentTimeMillis() / 1000L) + 1L)
            }
        )
        store.applyIncomingRemoteMessage(
            JSONObject().apply {
                put("recipientUserId", "bob_dup")
                put("senderUserId", "alice_dup")
                put("senderUsername", "alice_dup")
                put("senderDisplayName", "Alice One")
                put("senderMessageId", "remote_voice_2")
                put("text", "🎤 Voice message (0:05)")
                put("messageType", "voice")
                put("mediaData", "data:audio/mp4;base64,QkJCQg==")
                put("durationSec", 5L)
                put("createdAtSec", (System.currentTimeMillis() / 1000L) + 2L)
            }
        )

        val aliceContacts = store.observeContacts("alice_dup").first()
        assertEquals(1, aliceContacts.size)
        val aliceMessages = store.observeMessages("alice_dup", aliceContacts.first().id).first()
        assertEquals(3, aliceMessages.size)

        val bobContacts = store.observeContacts("bob_dup").first()
        assertEquals(1, bobContacts.size)
        val bobMessages = store.observeMessages("bob_dup", bobContacts.first().id).first()
        assertEquals(5, bobMessages.size)
    }

    @Test
    fun `pre-existing duplicate threads for the same user consolidate automatically into one thread`() = runTest {
        val store = LocalAuthStore(context)
        store.signUpUser("Nomi Owner", "nomi_merge", "2000-01-01", "pass123", "pass123")
        store.signUpUser("Peer User", "peer_merge", "2000-01-01", "pass123", "pass123")

        val authFile = File(context.filesDir, "nomi_auth_users.json")
        val root = JSONObject(authFile.readText())
        val acc = root.getJSONObject("nomi_merge")
        acc.put(
            "contacts",
            JSONArray().apply {
                put(JSONObject().apply {
                    put("id", "c_dup_1")
                    put("userId", "nomi_merge")
                    put("name", "Peer User")
                    put("username", "peer_merge")
                    put("phone", "@peer_merge")
                    put("threadType", "chat")
                    put("peerUid", "peer_merge")
                    put("unreadCount", 1L)
                    put("updatedAtSec", 100L)
                })
                put(JSONObject().apply {
                    put("id", "c_dup_2")
                    put("userId", "nomi_merge")
                    put("name", "Peer User")
                    put("username", "@Peer_Merge")
                    put("phone", "@peer_merge")
                    put("threadType", "chat")
                    put("peerUid", "")
                    put("unreadCount", 2L)
                    put("updatedAtSec", 200L)
                })
            }
        )
        acc.put(
            "messages",
            JSONObject().apply {
                put("c_dup_1", JSONArray().apply {
                    put(JSONObject().apply {
                        put("id", "m_1")
                        put("contactId", "c_dup_1")
                        put("sender", "me")
                        put("text", "hi")
                        put("messageType", "text")
                        put("createdAtSec", 100L)
                    })
                })
                put("c_dup_2", JSONArray().apply {
                    put(JSONObject().apply {
                        put("id", "m_2")
                        put("contactId", "c_dup_2")
                        put("sender", "them")
                        put("text", "📞 Voice call")
                        put("messageType", "call")
                        put("createdAtSec", 200L)
                    })
                })
            }
        )
        root.put("nomi_merge", acc)
        authFile.writeText(root.toString())

        val contacts = store.observeContacts("nomi_merge").first()
        assertEquals(1, contacts.size)
        val mergedThread = contacts.first()
        assertTrue(mergedThread.hasCallHistory)
        assertEquals("incoming", mergedThread.lastCallDirection)
        assertEquals(3L, mergedThread.unreadCount)

        val mergedMessages = store.observeMessages("nomi_merge", mergedThread.id).first()
        assertEquals(2, mergedMessages.size)
        assertEquals(listOf("hi", "📞 Voice call"), mergedMessages.map { it.text })
    }

    @Test
    fun `adding contact keeps Recent Calls empty until an actual call occurs`() = runTest {
        val store = LocalAuthStore(context)
        store.signUpUser("Caller Owner", "caller_owner", "2000-01-01", "pass123", "pass123")
        store.signUpUser("Callee User", "callee_user", "2000-01-01", "pass123", "pass123")

        val contactId = store.addContact(
            usernameKey = "caller_owner",
            name = "",
            contactUsername = "@callee_user",
            phone = "",
            threadType = "chat"
        ).getOrThrow()

        // Sending normal text message must NOT add to Recent Calls
        store.sendMessage("caller_owner", contactId, "me", "hi", aiGenerated = false).getOrThrow()
        var ownerContacts = store.observeContacts("caller_owner").first()
        assertEquals(1, ownerContacts.size)
        assertFalse(ownerContacts.first().hasCallHistory)

        // Making an actual call adds both caller (outgoing) and callee (incoming) to call history
        store.sendMessage(
            usernameKey = "caller_owner",
            contactId = contactId,
            sender = "me",
            text = "📞 Voice call",
            aiGenerated = false,
            messageType = "call"
        ).getOrThrow()

        ownerContacts = store.observeContacts("caller_owner").first()
        assertTrue(ownerContacts.first().hasCallHistory)
        assertEquals("outgoing", ownerContacts.first().lastCallDirection)

        val calleeContacts = store.observeContacts("callee_user").first()
        assertEquals(1, calleeContacts.size)
        assertTrue(calleeContacts.first().hasCallHistory)
        assertEquals("incoming", calleeContacts.first().lastCallDirection)
    }

    @Test
    fun `calls tab shows empty state when contact has no call history and displays call once placed`() {
        val addedContactNoCall = ChatThread(
            id = "c_no_call",
            userId = "u1",
            name = "Zara NoCall",
            username = "zara_nocall",
            threadType = "chat",
            hasCallHistory = false
        )

        composeTestRule.setContent {
            MaterialTheme {
                ChatsScreen(
                    contactsState = UiState.Success(listOf(addedContactNoCall)),
                    selectedFilter = ChatPillFilter.CALLS,
                    isSearchVisible = false,
                    searchQuery = "",
                    onToggleSearch = {},
                    onSearchQueryChange = {},
                    onSelectFilter = {},
                    onOpenProfile = {},
                    onOpenPremium = {},
                    onOpenChat = {},
                    onToggleBlockChat = {},
                    onDeleteChat = {},
                    onAddContactClick = {}
                )
            }
        }

        composeTestRule.onNodeWithTag("empty_calls_state").assertIsDisplayed()
        composeTestRule.onNodeWithText("No recent calls").assertIsDisplayed()
        composeTestRule.onNodeWithText("Zara NoCall").assertDoesNotExist()
    }

    @Test
    fun `calls tab displays contact once an actual call occurs`() {
        val contactWithCall = ChatThread(
            id = "c_with_call",
            userId = "u1",
            name = "Zara WithCall",
            username = "zara_withcall",
            threadType = "chat",
            hasCallHistory = true,
            lastCallDirection = "outgoing",
            lastCallTimeLabel = "10:15 AM",
            lastCallAtSec = 1000L
        )

        composeTestRule.setContent {
            MaterialTheme {
                ChatsScreen(
                    contactsState = UiState.Success(listOf(contactWithCall)),
                    selectedFilter = ChatPillFilter.CALLS,
                    isSearchVisible = false,
                    searchQuery = "",
                    onToggleSearch = {},
                    onSearchQueryChange = {},
                    onSelectFilter = {},
                    onOpenProfile = {},
                    onOpenPremium = {},
                    onOpenChat = {},
                    onToggleBlockChat = {},
                    onDeleteChat = {},
                    onAddContactClick = {}
                )
            }
        }

        composeTestRule.onNodeWithText("Recent Calls").assertIsDisplayed()
        composeTestRule.onNodeWithText("Zara WithCall").assertIsDisplayed()
        composeTestRule.onNodeWithText("Outgoing call • 10:15 AM").assertIsDisplayed()
    }
}
