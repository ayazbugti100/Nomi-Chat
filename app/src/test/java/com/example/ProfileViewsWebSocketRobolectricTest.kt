package com.example

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.LocalAuthStore
import com.example.data.model.ProfileChatViewRecord
import com.example.data.model.ViewTrackerSummary
import com.example.data.network.NetworkConnectivityObserver
import com.example.data.network.NetworkStatus
import com.example.data.repository.NomiChatRepository
import com.example.data.websocket.NeonWebSocketManager
import com.example.data.websocket.WsEventType
import com.example.ui.screens.ProfileViewersHeaderIndicator
import com.example.ui.screens.ProfileViewersScreen
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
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
class ProfileViewsWebSocketRobolectricTest {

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
    fun recordViewEventPersistsInLocalAuthStoreAndSyncsViaWebSocketPayload() = runBlocking {
        val wsManager = NeonWebSocketManager.createForTesting(
            context = context,
            networkObserver = onlineObserver,
            outboxFileName = "test_ws_views_${System.nanoTime()}.json"
        )

        val alice = NomiChatRepository.signUpUsernameAccount(
            store = store,
            fullName = "Alice Viewer",
            usernameInput = "alice_views",
            dob = "2000-01-01",
            password = "password123",
            rePassword = "password123"
        ) as NomiChatRepository.UsernameAuthResult.Success

        val bob = NomiChatRepository.signUpUsernameAccount(
            store = store,
            fullName = "Bob Target",
            usernameInput = "bob_target",
            dob = "2000-01-02",
            password = "password123",
            rePassword = "password123"
        ) as NomiChatRepository.UsernameAuthResult.Success

        val aliceRepo = NomiChatRepository(store, wsManager, alice.userId, alice.username)
        val bobRepo = NomiChatRepository(store, wsManager, bob.userId, bob.username)

        // Alice views Bob's profile
        aliceRepo.recordViewEvent(
            ownerAuthUid = bob.userId,
            viewerUserId = alice.userId,
            viewerName = alice.displayName,
            viewerUsername = alice.username,
            viewerPhotoData = null,
            viewType = "profile_picture",
            ownerUsername = bob.username
        )

        // 1. Verify Bob's observed viewers updates locally
        val bobViewersAfterDirect = store.observeProfileViews(bob.userId).first()
        assertEquals(1, bobViewersAfterDirect.size)
        val firstRecord = bobViewersAfterDirect.first()
        assertEquals("alice_views", firstRecord.viewerUsername)
        assertEquals("Alice Viewer", firstRecord.viewerName)
        assertEquals(1L, firstRecord.viewCount)
        assertFalse("Initially unread by owner", firstRecord.seenByOwner)

        // 2. Simulate Charlie viewing Bob's profile arriving via WebSocket event payload
        val remoteCharliePayload = JSONObject().apply {
            put("type", WsEventType.PROFILE_CHAT_VIEW)
            put("ownerAuthUid", bob.userId)
            put("ownerUsername", bob.username)
            put("viewerUserId", "user_charlie_123")
            put("viewerUsername", "charlie_remote")
            put("viewerName", "Charlie Remote")
            put("viewType", "profile_picture")
            put("viewedAtMs", System.currentTimeMillis())
        }

        store.applyRemoteProfileChatView(
            currentUserId = bob.userId,
            payload = remoteCharliePayload
        )

        // 3. Verify Bob now has 2 viewers
        val bobViewersAfterRemote = store.observeProfileViews(bob.userId).first()
        assertEquals(2, bobViewersAfterRemote.size)
        assertTrue(bobViewersAfterRemote.any { it.viewerUsername == "charlie_remote" })
        assertTrue(bobViewersAfterRemote.any { it.viewerUsername == "alice_views" })

        // 4. Persistence check: Reload a fresh store instance from disk
        val freshStore = LocalAuthStore(context)
        val reloadedViewers = freshStore.observeProfileViews(bob.userId).first()
        assertEquals(2, reloadedViewers.size)
        assertTrue(reloadedViewers.any { it.viewerUsername == "charlie_remote" })

        // 5. Mark seen clears unread count
        bobRepo.markAllViewsSeen(bob.userId, listOf(alice.userId, "user_charlie_123"))

        val updatedViewers = freshStore.observeProfileViews(bob.userId).first()
        assertTrue("Records should now be marked seen", updatedViewers.all { it.seenByOwner })
    }

    @Test
    fun profileViewersHeaderIndicatorRendersCounter() {
        val viewerRecord = ProfileChatViewRecord(
            id = "view_123",
            viewerUid = "uid_alice",
            viewerName = "Alice Wonderland",
            viewerUsername = "alice_w",
            viewerPhotoData = null,
            viewType = "profile_picture",
            viewedProfilePicture = true,
            openedChat = false,
            seenByOwner = false,
            viewCount = 3L,
            viewedAtMs = System.currentTimeMillis()
        )

        val summary = ViewTrackerSummary(
            viewers = listOf(viewerRecord),
            unseenCount = 1,
            seenCount = 0,
            totalViewCount = 3L
        )

        composeTestRule.setContent {
            MaterialTheme {
                ProfileViewersHeaderIndicator(
                    summary = summary,
                    onClick = {}
                )
            }
        }

        // Verify header indicator components
        composeTestRule.onNodeWithTag("profile_views_header_button").assertIsDisplayed()
        composeTestRule.onNodeWithTag("profile_views_counter_badge", useUnmergedTree = true).assertExists()
        composeTestRule.onNodeWithText("1", useUnmergedTree = true).assertExists()
    }

    @Test
    fun profileViewersScreenRendersDetails() {
        val viewerRecord = ProfileChatViewRecord(
            id = "view_123",
            viewerUid = "uid_alice",
            viewerName = "Alice Wonderland",
            viewerUsername = "alice_w",
            viewerPhotoData = null,
            viewType = "profile_picture",
            viewedProfilePicture = true,
            openedChat = false,
            seenByOwner = false,
            viewCount = 3L,
            viewedAtMs = System.currentTimeMillis()
        )

        val summary = ViewTrackerSummary(
            viewers = listOf(viewerRecord),
            unseenCount = 1,
            seenCount = 0,
            totalViewCount = 3L
        )

        composeTestRule.setContent {
            MaterialTheme {
                ProfileViewersScreen(
                    summary = summary,
                    onBack = {},
                    onOpenSettings = {},
                    onOpenChatWithViewer = {}
                )
            }
        }

        composeTestRule.onNodeWithTag("profile_views_screen").assertIsDisplayed()
        composeTestRule.onNodeWithText("Alice Wonderland").assertIsDisplayed()
        composeTestRule.onNodeWithText("@alice_w").assertIsDisplayed()
    }
}
