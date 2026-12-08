package com.example

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.LocalAuthOutcome
import com.example.data.local.LocalAuthStore
import com.example.data.model.isAdminEmail
import com.example.data.repository.NomiChatRepository
import com.example.ui.auth.AuthScreen
import com.example.ui.auth.GoogleSignInAccountInfo
import com.example.ui.theme.NomiChatTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
class AuthAlgorithmRobolectricTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, "nomi_auth_users.json").delete()
        File(context.filesDir, "nomi_retired_usernames.json").delete()
        File(context.filesDir, "nomi_moderation_alerts.json").delete()
    }

    private fun typeIntoField(containerTag: String, text: String) {
        composeTestRule.onNode(
            hasSetTextAction() and hasAnyAncestor(hasTestTag(containerTag)),
            useUnmergedTree = true
        ).performScrollTo().performTextInput(text)
    }

    @Test
    fun tabSwitchingIsLockedWhileGoogleAuthIsLoading_andUnlocksWithoutFalseCancelAlert() {
        var triggerCancelled: (() -> Unit)? = null

        composeTestRule.setContent {
            NomiChatTheme {
                AuthScreen(
                    onSavePreferredIdentity = { _, _, _, _, _ -> },
                    onAuthSuccess = {},
                    onCustomGoogleSignIn = { _, _, onCancelled ->
                        triggerCancelled = onCancelled
                    }
                )
            }
        }

        // Tap Continue with Google -> enters loading state
        composeTestRule.onNodeWithTag("auth_google_button").performScrollTo().performClick()
        composeTestRule.waitForIdle()

        // Tabs must be disabled during active Google loading so user cannot abort mid-flow
        composeTestRule.onNodeWithTag("auth_tab_signup").performScrollTo().assertIsNotEnabled()
        composeTestRule.onNodeWithTag("auth_tab_login").performScrollTo().assertIsNotEnabled()
        composeTestRule.onNodeWithTag("auth_tab_login").performClick()
        composeTestRule.waitForIdle()

        // Still on Sign Up tab (display name field remains present, login box is not shown)
        composeTestRule.onNodeWithTag("auth_display_name_input").performScrollTo().assertIsDisplayed()

        // Cancelling Google picker finishes loading cleanly without showing a false cancellation error alert
        composeTestRule.runOnUiThread {
            triggerCancelled?.invoke()
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("auth_error_banner").assertDoesNotExist()

        // Tabs unlock after completion
        composeTestRule.onNodeWithTag("auth_tab_login").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("auth_login_box").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun tabSwitchingIsLockedWhileSignUpSubmissionIsRunning() {
        val gate = CompletableDeferred<Unit>()
        var signedUpUser = ""

        composeTestRule.setContent {
            NomiChatTheme {
                AuthScreen(
                    onSavePreferredIdentity = { _, _, _, _, _ -> },
                    onDirectAuthSuccess = { _, username, _, _, _ ->
                        signedUpUser = username
                        gate.await()
                    },
                    onAuthSuccess = {}
                )
            }
        }

        typeIntoField("auth_display_name_input", "Ayaz Bugti")
        typeIntoField("auth_username_input", "ayaz_test1")
        typeIntoField("auth_dob_input", "2000-01-01")
        typeIntoField("auth_signup_password_input", "secret123")
        typeIntoField("auth_signup_repassword_input", "secret123")

        composeTestRule.onNodeWithTag("auth_signup_button").performScrollTo().performClick()
        composeTestRule.waitUntil(timeoutMillis = 3000L) { signedUpUser == "ayaz_test1" }

        composeTestRule.onNodeWithTag("auth_tab_login").performScrollTo().assertIsNotEnabled()
        composeTestRule.onNodeWithTag("auth_tab_login").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("auth_display_name_input").performScrollTo().assertIsDisplayed()

        gate.complete(Unit)
        composeTestRule.waitForIdle()
    }

    @Test
    fun signUpRejectsDuplicateAndReturningLoginRestoresAccountAndBlocksBanned() = runTest {
        val store = LocalAuthStore(context)

        val first = NomiChatRepository.signUpUsernameAccount(
            store = store,
            fullName = "Alice Owner",
            usernameInput = "  @Alice_One ",
            dob = "1999-04-10",
            password = "password123",
            rePassword = "password123"
        )
        assertTrue(first is NomiChatRepository.UsernameAuthResult.Success)
        assertEquals("alice_one", (first as NomiChatRepository.UsernameAuthResult.Success).username)

        // Duplicate username rejected in Sign Up
        val dup = NomiChatRepository.signUpUsernameAccount(
            store = store,
            fullName = "Alice Clone",
            usernameInput = "ALICE_ONE",
            dob = "1999-04-10",
            password = "password123",
            rePassword = "password123"
        )
        assertTrue(dup is NomiChatRepository.UsernameAuthResult.Error)

        // Returning Login: not found & wrong password & success
        val notFound = NomiChatRepository.loginUsernameAccount(
            store = store,
            usernameInput = "@missing_user",
            password = "password123"
        )
        assertTrue(notFound is NomiChatRepository.UsernameAuthResult.Error)
        assertEquals("Account Not Found", (notFound as NomiChatRepository.UsernameAuthResult.Error).message)

        val wrongPw = NomiChatRepository.loginUsernameAccount(
            store = store,
            usernameInput = "@Alice_One",
            password = "wrong_password"
        )
        assertTrue(wrongPw is NomiChatRepository.UsernameAuthResult.Error)

        val ok = NomiChatRepository.loginUsernameAccount(
            store = store,
            usernameInput = " @ALICE_ONE ",
            password = "password123"
        )
        assertTrue(ok is NomiChatRepository.UsernameAuthResult.Success)
        assertEquals("alice_one", (ok as NomiChatRepository.UsernameAuthResult.Success).username)

        // Banned via bannedByAdmin flag cannot log in
        val adminUid = first.userId
        val rootFile = File(context.filesDir, "nomi_auth_users.json")
        val root = JSONObject(rootFile.readText())
        val acc = root.getJSONObject("alice_one")
        acc.put("bannedByAdmin", true)
        root.put("alice_one", acc)
        rootFile.writeText(root.toString())

        val bannedRes = store.returningLogin(adminUid, "password123")
        assertTrue(bannedRes is LocalAuthOutcome.Banned)
    }

    @Test
    fun googleUpsertAndRemoteRestorePreserveCanonicalAccountAndAdminVerificationWithoutDuplicates() = runTest {
        val store = LocalAuthStore(context)

        // First-time Google sign-in creates admin account cleanly
        val firstGoogle = store.upsertGoogleAccount(
            uid = "gusr_owner_100",
            displayName = "Owner Admin",
            email = "ayazbugti100@gmail.com",
            emailVerified = true
        )
        assertTrue(firstGoogle is NomiChatRepository.UsernameAuthResult.Success)
        val firstSuccess = firstGoogle as NomiChatRepository.UsernameAuthResult.Success
        assertTrue(isAdminEmail(firstSuccess.email))
        assertTrue(firstSuccess.emailVerified)

        // Subsequent Google sign-in logs into existing account instead of failing
        val secondGoogle = store.upsertGoogleAccount(
            uid = "gusr_owner_100",
            displayName = "Owner Admin",
            email = "ayazbugti100@gmail.com",
            emailVerified = true
        )
        assertTrue(secondGoogle is NomiChatRepository.UsernameAuthResult.Success)
        assertEquals(firstSuccess.userId, (secondGoogle as NomiChatRepository.UsernameAuthResult.Success).userId)
        assertEquals(firstSuccess.username, secondGoogle.username)

        // Remote snapshot restore with matching email updates existing entry in place (no duplicate account)
        val remotePayload = JSONObject().apply {
            put("ok", true)
            put("account", JSONObject().apply {
                put("userId", "usr_canonical_owner")
                put("username", "ayaz_bugti")
                put("displayName", "Ayaz Bugti")
                put("email", "ayazbugti100@gmail.com")
                put("provider", "google")
                put("verified", true)
                put("contacts", JSONArray())
            })
        }
        val restored = store.restoreAccountFromRemoteSnapshot(remotePayload)
        assertTrue(restored is LocalAuthOutcome.Success)

        val root = JSONObject(File(context.filesDir, "nomi_auth_users.json").readText())
        assertEquals(1, root.length())
        val restoredSnap = store.getAccountSnapshot("ayaz_bugti")
        assertNotNull(restoredSnap)
        assertEquals("usr_canonical_owner", restoredSnap?.userId)
        assertEquals("ayazbugti100@gmail.com", restoredSnap?.email)
        assertTrue(restoredSnap?.verified == true)
    }

    @Test
    fun googleSignInFromReturningLoginUiTriggersSuccessAndCompletesLoading() {
        var receivedEmail = ""
        var authCompleted = false

        composeTestRule.setContent {
            NomiChatTheme {
                AuthScreen(
                    initialIsLoginTab = true,
                    onSavePreferredIdentity = { _, _, _, _, _ -> },
                    onGoogleAuthSuccess = { info ->
                        receivedEmail = info.email
                        null
                    },
                    onAuthSuccess = {
                        authCompleted = true
                    },
                    onCustomGoogleSignIn = { onSuccess, _, _ ->
                        onSuccess(
                            GoogleSignInAccountInfo(
                                uid = "gusr_admin_27",
                                email = "ayazbugti27@gmail.com",
                                emailVerified = true,
                                displayName = "Owner Admin",
                                idToken = "fake.jwt.token"
                            )
                        )
                    }
                )
            }
        }

        composeTestRule.onNodeWithTag("auth_login_box").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("auth_google_button").performScrollTo().performClick()
        composeTestRule.waitUntil(timeoutMillis = 3000L) { authCompleted }

        assertEquals("ayazbugti27@gmail.com", receivedEmail)
        assertFalse(receivedEmail.isBlank())
    }

    @Test
    fun smartGoogleAuth_runsNewRegistrationOnceThenSignsInDirectlyForExistingAccount() = runTest {
        val store = LocalAuthStore(context)

        // First selection -> account does not exist yet -> runs new-user registration flow
        val regResult = NomiChatRepository.loginGoogleAccount(
            store = store,
            wsManager = null,
            uid = "gusr_smart_1",
            displayName = "Smart User",
            email = "smartuser@gmail.com",
            emailVerified = true
        )
        assertTrue(regResult is NomiChatRepository.UsernameAuthResult.Success)
        val created = regResult as NomiChatRepository.UsernameAuthResult.Success
        assertTrue(created.isNewUser)
        assertEquals("smartuser", created.username)

        // Second selection -> account already exists -> signs in directly (isNewUser = false)
        val signInResult = NomiChatRepository.loginGoogleAccount(
            store = store,
            wsManager = null,
            uid = "gusr_smart_1",
            displayName = "Smart User Updated",
            email = "smartuser@gmail.com",
            emailVerified = true,
            preferredUsername = "different_ignored_handle"
        )
        assertTrue(signInResult is NomiChatRepository.UsernameAuthResult.Success)
        val signedIn = signInResult as NomiChatRepository.UsernameAuthResult.Success
        assertFalse(signedIn.isNewUser)
        assertEquals(created.userId, signedIn.userId)
        assertEquals(created.username, signedIn.username)
    }

    @Test
    fun legacyGoogleUidPromotesToCanonicalFirebaseUidWithoutCreatingDuplicateAccount() = runTest {
        val store = LocalAuthStore(context)

        val initial = NomiChatRepository.loginGoogleAccount(
            store = store,
            wsManager = null,
            uid = "gusr_sub_999",
            displayName = "Legacy User",
            email = "legacy@gmail.com",
            emailVerified = true
        ) as NomiChatRepository.UsernameAuthResult.Success
        assertTrue(initial.isNewUser)
        assertEquals("gusr_sub_999", initial.userId)

        val promoted = NomiChatRepository.loginGoogleAccount(
            store = store,
            wsManager = null,
            uid = "firebase_uid_999",
            displayName = "Legacy User",
            email = "legacy@gmail.com",
            emailVerified = true,
            legacyUid = "gusr_sub_999"
        ) as NomiChatRepository.UsernameAuthResult.Success

        assertFalse(promoted.isNewUser)
        assertEquals("firebase_uid_999", promoted.userId)
        assertEquals(initial.username, promoted.username)

        val root = JSONObject(File(context.filesDir, "nomi_auth_users.json").readText())
        assertEquals(2, root.length())
        val userObj = root.optJSONObject("gusr_sub_999") ?: root.optJSONObject("firebase_uid_999")
        assertNotNull(userObj)
        assertEquals("firebase_uid_999", userObj?.optString("userId"))
    }

    @Test
    fun syncedCloudMessageDeduplicatesAndRespectsPermanentDelete() = runTest {
        val store = LocalAuthStore(context)
        val user = NomiChatRepository.loginGoogleAccount(
            store = store,
            wsManager = null,
            uid = "fb_uid_sync_1",
            displayName = "Sync Owner",
            email = "syncowner@gmail.com",
            emailVerified = true
        ) as NomiChatRepository.UsernameAuthResult.Success

        val cid = store.applySyncedCloudMessage(
            ownerKey = user.userId,
            cloudDocId = "m_cloud_1",
            isFromMe = false,
            peerUid = "fb_uid_peer_2",
            peerUsername = "peer_two",
            peerDisplayName = "Peer Two",
            peerPhotoData = null,
            text = "Hello from Firestore",
            messageType = "text",
            mediaData = null,
            durationSec = 0L,
            timeLabel = "12:00 PM",
            createdAtMs = 1_700_000_000_000L,
            receiptStatus = "sent",
            isOneSeen = false,
            isOpened = false,
            aiGenerated = false,
            replyToText = null,
            replyToSender = null,
            replyToMessageId = null
        )
        assertNotNull(cid)

        // Applying same doc ID with updated receipt updates in-place instead of duplicating
        store.applySyncedCloudMessage(
            ownerKey = user.userId,
            cloudDocId = "m_cloud_1",
            isFromMe = false,
            peerUid = "fb_uid_peer_2",
            peerUsername = "peer_two",
            peerDisplayName = "Peer Two",
            peerPhotoData = null,
            text = "Hello from Firestore",
            messageType = "text",
            mediaData = null,
            durationSec = 0L,
            timeLabel = "12:00 PM",
            createdAtMs = 1_700_000_000_000L,
            receiptStatus = "read",
            isOneSeen = false,
            isOpened = false,
            aiGenerated = false,
            replyToText = null,
            replyToSender = null,
            replyToMessageId = null
        )

        val msgsBeforeDelete = store.observeMessages(user.userId, cid!!).first()
        assertEquals(1, msgsBeforeDelete.size)
        assertEquals("read", msgsBeforeDelete.first().receiptStatus)

        // Permanent remote delete removes the message
        store.applyRemoteMessageDelete(
            JSONObject().apply {
                put("userId", user.userId)
                put("messageId", "m_cloud_1")
            }
        )
        val msgsAfterDelete = store.observeMessages(user.userId, cid).first()
        assertTrue(msgsAfterDelete.isEmpty())
    }

    @Test
    fun returningLogin_ayazbugti100_succeeds_persists_and_supports_password_update() = runTest {
        val store = LocalAuthStore(context)

        // 1. Returning login with ayazbugti100 and ayazbugti363 succeeds immediately
        val loginResult = store.returningLogin("ayazbugti100", "ayazbugti363")
        assertTrue(loginResult is LocalAuthOutcome.Success)
        val accountKey = (loginResult as LocalAuthOutcome.Success).username
        assertEquals("ayazbugti100", accountKey)

        // 2. Profile snapshot verifies admin status and verification
        val profile = store.getAccountSnapshot("ayazbugti100")
        assertNotNull(profile)
        assertEquals("usr_ayazbugti100", profile?.userId)
        assertEquals("ayazbugti100", profile?.username)
        assertEquals("ayazbugti100@gmail.com", profile?.email)
        assertTrue(profile?.verified == true)
        assertEquals("active", profile?.accountStatus)

        // 3. Password change
        val pwChange = store.changePassword("ayazbugti100", "ayazbugti363", "newSecretPass363")
        assertTrue(pwChange.isSuccess)

        // 4. Old password fails
        val oldLogin = store.returningLogin("ayazbugti100", "ayazbugti363")
        assertTrue(oldLogin is LocalAuthOutcome.Error)
        assertEquals("Invalid username or password.", (oldLogin as LocalAuthOutcome.Error).message)

        // 5. New password succeeds
        val newLogin = store.returningLogin("ayazbugti100", "newSecretPass363")
        assertTrue(newLogin is LocalAuthOutcome.Success)

        // 6. Persistence across fresh store instances
        val freshStore = LocalAuthStore(context)
        val freshLogin = freshStore.returningLogin("ayazbugti100", "newSecretPass363")
        assertTrue(freshLogin is LocalAuthOutcome.Success)

        // 7. Ban state reflection
        freshStore.setAccountBanState("usr_ayazbugti100", "ayazbugti100", true)
        val bannedLogin = freshStore.returningLogin("ayazbugti100", "newSecretPass363")
        assertTrue(bannedLogin is LocalAuthOutcome.Banned)

        freshStore.setAccountBanState("usr_ayazbugti100", "ayazbugti100", false)
        val unbannedLogin = freshStore.returningLogin("ayazbugti100", "newSecretPass363")
        assertTrue(unbannedLogin is LocalAuthOutcome.Success)
    }
}
