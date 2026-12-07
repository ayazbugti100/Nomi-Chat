package com.example

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.LocalAuthStore
import com.example.data.model.STORY_DURATION_MS
import com.example.data.model.StoryItem
import com.example.data.model.StoryViewRecord
import com.example.data.model.ThemeMode
import com.example.data.model.UserProfile
import com.example.data.websocket.WsEnvelope
import com.example.data.websocket.WsEventType
import com.example.ui.screens.ProfileScreen
import com.example.ui.screens.StoryViewerScreen
import com.example.ui.theme.NomiChatTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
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
class ProfileStoryFeatureRobolectricTest {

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
    fun profileAvatarHasCleanUiWithoutExternalBadgesOrViewsPill_andOpensContextMenuOnLongPress() {
        val now = System.currentTimeMillis()
        val activeStory = StoryItem(
            id = "st_profile_1",
            userId = "usr_ayaz",
            authorName = "Ayaz Bugti",
            authorUsername = "ayaz",
            mediaData = "text_card:emerald",
            mediaType = "text",
            caption = "Live 24h update",
            viewedByUids = listOf("usr_zainab", "usr_bilal"),
            createdAtMs = now,
            expiresAtMs = now + STORY_DURATION_MS
        )
        var openedStories: List<StoryItem>? = null
        var postClicked = false
        var changePhotoClicked = false

        composeTestRule.setContent {
            NomiChatTheme(themeMode = ThemeMode.LIGHT) {
                ProfileScreen(
                    profile = UserProfile(
                        userId = "usr_ayaz",
                        username = "ayaz",
                        displayName = "Ayaz Bugti"
                    ),
                    themeMode = ThemeMode.LIGHT,
                    notificationsEnabled = true,
                    isAppLockEnabled = false,
                    onBackToChats = {},
                    onEditNameClick = {},
                    onEditBioClick = {},
                    onEditUsernameClick = {},
                    onEditDobClick = {},
                    onPhotoPicked = {},
                    onOpenPasscodeSetup = {},
                    onToggleNotifications = {},
                    onOpenAppearancePicker = {},
                    onOpenAddContact = {},
                    onLogoutClick = {},
                    myStories = listOf(activeStory),
                    onOpenMyStory = { openedStories = it },
                    onPostStoryClick = { postClicked = true },
                    onChangePhotoClick = { changePhotoClicked = true }
                )
            }
        }

        // 7-color rotating rainbow ring is present; external '+' badge, camera badge, and views pill are absent
        composeTestRule.mainClock.autoAdvance = false
        composeTestRule.mainClock.advanceTimeBy(120L)
        composeTestRule.onNodeWithTag("story_rainbow_ring", useUnmergedTree = true).assertExists()
        composeTestRule.onNodeWithTag("profile_add_story_plus", useUnmergedTree = true).assertDoesNotExist()
        composeTestRule.onNodeWithTag("change_photo_button", useUnmergedTree = true).assertDoesNotExist()
        composeTestRule.onNodeWithTag("profile_active_story_pill", useUnmergedTree = true).assertDoesNotExist()
        composeTestRule.onNodeWithText("Story live • 2 views").assertDoesNotExist()

        // Single tap on profile avatar opens story viewer when story is active
        composeTestRule.onNodeWithTag("profile_avatar_button").performClick()
        composeTestRule.mainClock.advanceTimeBy(450L)
        composeTestRule.waitForIdle()
        assertEquals(listOf(activeStory), openedStories)

        // Long-press opens floating context menu with Change Profile and Add Story
        composeTestRule.onNodeWithTag("profile_avatar_button").performTouchInput { longClick() }
        repeat(15) {
            composeTestRule.mainClock.advanceTimeBy(32L)
            composeTestRule.waitForIdle()
        }
        composeTestRule.onNodeWithTag("profile_avatar_context_menu").assertIsDisplayed()
        composeTestRule.onNodeWithText("Change Profile").assertIsDisplayed()
        composeTestRule.onNodeWithText("Add Story").assertIsDisplayed()

        // Tapping Add Story triggers story upload flow
        composeTestRule.onNodeWithTag("avatar_menu_add_story").performClick()
        assertTrue(postClicked)
        assertFalse(changePhotoClicked)
    }

    @Test
    fun profileAvatarDoubleTapOpensContextMenuAndTriggersChangeProfile() {
        var changePhotoClicked = false

        composeTestRule.setContent {
            NomiChatTheme(themeMode = ThemeMode.LIGHT) {
                ProfileScreen(
                    profile = UserProfile(
                        userId = "usr_ayaz",
                        username = "ayaz",
                        displayName = "Ayaz Bugti"
                    ),
                    themeMode = ThemeMode.LIGHT,
                    notificationsEnabled = true,
                    isAppLockEnabled = false,
                    onBackToChats = {},
                    onEditNameClick = {},
                    onEditBioClick = {},
                    onEditUsernameClick = {},
                    onEditDobClick = {},
                    onPhotoPicked = {},
                    onOpenPasscodeSetup = {},
                    onToggleNotifications = {},
                    onOpenAppearancePicker = {},
                    onOpenAddContact = {},
                    onLogoutClick = {},
                    myStories = emptyList(),
                    onOpenMyStory = {},
                    onPostStoryClick = {},
                    onChangePhotoClick = { changePhotoClicked = true }
                )
            }
        }

        composeTestRule.onNodeWithTag("profile_avatar_button").performTouchInput { doubleClick() }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("profile_avatar_context_menu").assertIsDisplayed()
        composeTestRule.onNodeWithTag("avatar_menu_change_profile").performClick()
        assertTrue(changePhotoClicked)
    }

    @Test
    fun profileAvatarHidesRainbowRingAndDoesNotOpenStoryWhenNoStoryActive() {
        var openedStory = false

        composeTestRule.setContent {
            NomiChatTheme(themeMode = ThemeMode.LIGHT) {
                ProfileScreen(
                    profile = UserProfile(
                        userId = "usr_ayaz",
                        username = "ayaz",
                        displayName = "Ayaz Bugti"
                    ),
                    themeMode = ThemeMode.LIGHT,
                    notificationsEnabled = true,
                    isAppLockEnabled = false,
                    onBackToChats = {},
                    onEditNameClick = {},
                    onEditBioClick = {},
                    onEditUsernameClick = {},
                    onEditDobClick = {},
                    onPhotoPicked = {},
                    onOpenPasscodeSetup = {},
                    onToggleNotifications = {},
                    onOpenAppearancePicker = {},
                    onOpenAddContact = {},
                    onLogoutClick = {},
                    myStories = emptyList(),
                    onOpenMyStory = { openedStory = true },
                    onPostStoryClick = {}
                )
            }
        }

        composeTestRule.onNodeWithTag("story_rainbow_ring", useUnmergedTree = true).assertDoesNotExist()
        composeTestRule.onNodeWithTag("profile_active_story_pill").assertDoesNotExist()
        composeTestRule.onNodeWithTag("profile_avatar_button").performClick()
        assertFalse(openedStory)
    }

    @Test
    fun storyViewerOwnerDisplaysLiveViewCountAndOpensViewersList() {
        val now = System.currentTimeMillis()
        val story = StoryItem(
            id = "st_owner_1",
            userId = "usr_ayaz",
            authorName = "Ayaz Bugti",
            authorUsername = "ayaz",
            mediaData = "text_card:emerald",
            mediaType = "text",
            caption = "Hello Neon Chat",
            viewedByUids = listOf("usr_zainab", "usr_bilal"),
            createdAtMs = now,
            expiresAtMs = now + STORY_DURATION_MS
        )
        val viewerRecords = listOf(
            StoryViewRecord(
                id = "usr_zainab",
                viewerUid = "usr_zainab",
                viewerName = "Zainab Ali",
                viewerUsername = "zainab",
                viewedAtMs = now - 5_000L
            ),
            StoryViewRecord(
                id = "usr_bilal",
                viewerUid = "usr_bilal",
                viewerName = "Bilal Ahmed",
                viewerUsername = "bilal",
                viewedAtMs = now - 10_000L
            )
        )

        composeTestRule.mainClock.autoAdvance = false
        composeTestRule.setContent {
            NomiChatTheme(themeMode = ThemeMode.LIGHT) {
                StoryViewerScreen(
                    stories = listOf(story),
                    currentUserId = "usr_ayaz",
                    currentUsername = "ayaz",
                    observeStoryViews = { flowOf(viewerRecords) },
                    onStoryViewed = {},
                    onToggleLike = {},
                    onSendReaction = { _, _ -> },
                    onSendReply = { _, _ -> },
                    onDeleteStory = {},
                    onDismiss = {}
                )
            }
        }
        composeTestRule.mainClock.advanceTimeBy(150L)

        composeTestRule.onNodeWithTag("story_viewer_views_button").assertIsDisplayed()
        composeTestRule.onNodeWithText("Views • 2").assertIsDisplayed()

        composeTestRule.onNodeWithTag("story_viewer_views_button").performClick()
        repeat(30) {
            composeTestRule.mainClock.advanceTimeBy(32L)
            composeTestRule.waitForIdle()
        }
        composeTestRule.onNodeWithTag("story_views_sheet").assertExists()
        composeTestRule.onNodeWithText("Viewed by 2").assertIsDisplayed()
        composeTestRule.onNodeWithText("Zainab Ali").assertIsDisplayed()
        composeTestRule.onNodeWithText("Bilal Ahmed").assertIsDisplayed()
    }

    @Test
    fun websocketStoryPostViewAndDeleteSyncLiveInLocalStore() = runTest {
        val store = LocalAuthStore(context)
        store.signUpUser("Owner User", "owner_ws", "2000-01-01", "pass123", "pass123")
        val ownerSnap = store.getAccountSnapshot("owner_ws")!!

        val now = System.currentTimeMillis()
        val rawStoryPost = WsEnvelope(
            type = WsEventType.STORY_POST,
            userId = "usr_peer_1",
            payload = JSONObject().apply {
                put("storyId", "st_remote_ws_1")
                put("userId", "usr_peer_1")
                put("authorUsername", "peer_ws")
                put("authorName", "Peer WS")
                put("mediaType", "audio")
                put("musicTag", "Sunset Chill")
                put("mediaData", "data:audio/mp4;base64,AAAAIGZ0eXBNNEEg")
                put("createdAtMs", now)
                put("expiresAtMs", now + STORY_DURATION_MS)
            }
        ).toJsonString()

        val parsedPost = WsEnvelope.fromJsonString(rawStoryPost)!!
        assertEquals(WsEventType.STORY_POST, parsedPost.type)
        store.applyRemoteStoryPost(parsedPost.payload)

        val activeAfterPost = store.observeStories(ownerSnap.userId).first()
        assertEquals(1, activeAfterPost.size)
        assertEquals("st_remote_ws_1", activeAfterPost.first().id)
        assertEquals("audio", activeAfterPost.first().mediaType)
        assertEquals("Sunset Chill", activeAfterPost.first().musicTag)

        // Incoming WebSocket STORY_VIEW updates live views list and view count
        val rawStoryView = WsEnvelope(
            type = WsEventType.STORY_VIEW,
            userId = ownerSnap.userId,
            payload = JSONObject().apply {
                put("storyId", "st_remote_ws_1")
                put("viewerUid", ownerSnap.userId)
                put("viewerUsername", ownerSnap.username)
                put("viewerName", ownerSnap.displayName)
                put("viewedAtMs", now + 1000L)
            }
        ).toJsonString()

        val parsedView = WsEnvelope.fromJsonString(rawStoryView)!!
        assertEquals(WsEventType.STORY_VIEW, parsedView.type)
        store.applyRemoteStoryView(parsedView.payload)

        val viewsAfter = store.observeStoryViews("usr_peer_1", "st_remote_ws_1").first()
        assertEquals(1, viewsAfter.size)
        assertEquals(ownerSnap.userId, viewsAfter.first().viewerUid)
        assertEquals("Owner User", viewsAfter.first().viewerName)

        // Incoming WebSocket STORY_DELETE removes story live
        val rawStoryDelete = WsEnvelope(
            type = WsEventType.STORY_DELETE,
            userId = "usr_peer_1",
            payload = JSONObject().apply {
                put("storyId", "st_remote_ws_1")
                put("userId", "usr_peer_1")
            }
        ).toJsonString()
        val parsedDelete = WsEnvelope.fromJsonString(rawStoryDelete)!!
        assertEquals(WsEventType.STORY_DELETE, parsedDelete.type)
        store.applyRemoteStoryDelete(parsedDelete.payload)

        val activeAfterDelete = store.observeStories(ownerSnap.userId).first()
        assertTrue(activeAfterDelete.isEmpty())
    }
}
