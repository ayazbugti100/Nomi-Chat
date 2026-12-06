package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.LocalAuthStore
import com.example.data.model.UserProfile
import com.example.data.repository.NomiChatRepository
import com.example.ui.screens.AddContactDialog
import com.example.ui.screens.QrCodeScreen
import com.example.ui.screens.QrCodeTab
import com.example.ui.screens.decodeQrFromBitmap
import com.example.ui.viewmodel.UsernameSearchState
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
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
class QrCodeAndProfileLinkRobolectricTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, "nomichat_local_auth.json").delete()
    }

    @Test
    fun parseProfileLookupInput_supportsCanonicalLinksDeepLinksAndHandles() {
        val httpsLink = NomiChatRepository.parseProfileLookupInput("https://nomichat.app/u/nnmm")
        assertNotNull(httpsLink)
        assertEquals("nnmm", httpsLink?.username)
        assertTrue(httpsLink?.isLinkOrPayload == true)

        val httpsWithUid = NomiChatRepository.parseProfileLookupInput("https://nomichat.app/u/bugti_dev?uid=u_991")
        assertEquals("bugti_dev", httpsWithUid?.username)
        assertEquals("u_991", httpsWithUid?.uid)
        assertTrue(httpsWithUid?.isLinkOrPayload == true)

        val deepLink = NomiChatRepository.parseProfileLookupInput("nomichat://user?username=nnmm&uid=u_555")
        assertEquals("nnmm", deepLink?.username)
        assertEquals("u_555", deepLink?.uid)
        assertTrue(deepLink?.isLinkOrPayload == true)

        val handle = NomiChatRepository.parseProfileLookupInput("@nnmm")
        assertEquals("nnmm", handle?.username)
        assertEquals(false, handle?.isLinkOrPayload)
    }

    @Test
    fun localAuthStore_allowsRemoteRegisteredPeerAndHandlesIncomingContactAddWs() = runBlocking {
        val store = LocalAuthStore(context)
        store.signUpUser("Local User", "nnmm", "2000-01-01", "pass123", "pass123")

        val addRemoteRes = store.addContact(
            usernameKey = "nnmm",
            name = "Remote Friend",
            contactUsername = "remote_friend",
            phone = "",
            threadType = "chat",
            peerUid = "uid_remote_1",
            isRegisteredPeer = true,
            peerBioOverride = "Hello from cloud"
        )
        assertTrue(addRemoteRes.isSuccess)

        val payload = JSONObject().apply {
            put("senderUserId", "uid_scanner_2")
            put("senderUsername", "scanner_alex")
            put("senderDisplayName", "Alex Scanner")
            put("senderBio", "Scanned your QR!")
            put("recipientUserId", "nnmm")
            put("recipientUsername", "nnmm")
            put("threadType", "chat")
        }
        store.applyRemoteContactAdd(activeUserId = "nnmm", payload = payload)

        val contacts = store.observeContacts("nnmm").first()
        assertTrue(contacts.any { it.username == "remote_friend" && it.peerUid == "uid_remote_1" })
        assertTrue(contacts.any { it.username == "scanner_alex" && it.name == "Alex Scanner" })
    }

    @Test
    fun addContactDialog_extractsUsernameAndSearchesWhenPastingProfileLink() {
        var searchedQuery = ""
        composeTestRule.setContent {
            MaterialTheme {
                AddContactDialog(
                    usernameSearchState = UsernameSearchState.Idle,
                    onSearchUsername = { searchedQuery = it },
                    onDismiss = {},
                    onAddDirectChat = {},
                    onAddGroup = { _, _ -> }
                )
            }
        }

        composeTestRule.onNodeWithTag("add_contact_username_input")
            .performTextInput("https://nomichat.app/u/nnmm")
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("add_contact_username_input").assertTextContains("nnmm")
        assertEquals("nnmm", searchedQuery)
    }

    @Test
    fun qrCodeScreen_showsTwoTabsCopyLinkAndNeonChatBranding() {
        var copiedLink = ""
        composeTestRule.setContent {
            MaterialTheme {
                QrCodeScreen(
                    profile = UserProfile(
                        userId = "u_123",
                        username = "nnmm",
                        displayName = "bugti"
                    ),
                    initialTab = QrCodeTab.MY_CODE,
                    onBack = {},
                    onCopyLink = { copiedLink = it },
                    onShareLink = {},
                    onSaveQr = {},
                    onScannedResult = {},
                    onScanError = {}
                )
            }
        }

        composeTestRule.onNodeWithTag("qr_tab_my_code").assertIsDisplayed()
        composeTestRule.onNodeWithTag("qr_tab_scan_code").assertIsDisplayed()
        composeTestRule.onNodeWithText("Neon Chat").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("qr_action_copy_link_button").performScrollTo().assertIsDisplayed().performClick()
        assertEquals("https://nomichat.app/u/nnmm", copiedLink)

        composeTestRule.onNodeWithTag("qr_tab_scan_code").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("qr_scanner_gallery_button").assertIsDisplayed()
        composeTestRule.onNodeWithTag("qr_scanner_flash_button").assertIsDisplayed()
    }

    @Test
    fun qrCodeScreen_displaysScannerFeedbackBannerAboveBottomControls() {
        composeTestRule.setContent {
            MaterialTheme {
                QrCodeScreen(
                    profile = UserProfile(
                        userId = "u_123",
                        username = "nnmm",
                        displayName = "bugti"
                    ),
                    initialTab = QrCodeTab.SCAN_CODE,
                    onBack = {},
                    onCopyLink = {},
                    onShareLink = {},
                    onSaveQr = {},
                    onScannedResult = {},
                    onScanError = {},
                    scannerFeedbackMessage = "No QR code found in that image."
                )
            }
        }

        composeTestRule.onNodeWithTag("qr_scanner_gallery_button").assertIsDisplayed()
        composeTestRule.onNodeWithTag("qr_scanner_flash_button").assertIsDisplayed()
        composeTestRule.onNodeWithTag("qr_scanner_feedback_banner").assertIsDisplayed()
        composeTestRule.onNodeWithText("No QR code found in that image.").assertIsDisplayed()
    }

    @Test
    fun decodeQrFromBitmap_readsDirectQrCenteredAndUpperOffCenterTallScreenshots() {
        val payload = "https://nomichat.app/u/nnmm?uid=u_123"
        val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 256, 256)
        val qrBmp = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
        for (x in 0 until 256) {
            for (y in 0 until 256) {
                qrBmp.setPixel(
                    x,
                    y,
                    if (matrix[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
                )
            }
        }
        assertEquals(payload, decodeQrFromBitmap(qrBmp))

        // Simulate tall 1080x2400 ColorOS screenshot where the QR code sits upper-center in a card
        val tallScreenshot = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888)
        val tallCanvas = Canvas(tallScreenshot)
        tallCanvas.drawColor(android.graphics.Color.WHITE)
        val scaledQr = Bitmap.createScaledBitmap(qrBmp, 460, 460, false)
        tallCanvas.drawBitmap(scaledQr, (1080f - 460f) / 2f, 680f, null)
        assertEquals(payload, decodeQrFromBitmap(tallScreenshot))

        // Simulate full phone screenshot with header/card margins around the centered QR code
        val screenshot = Bitmap.createBitmap(720, 1440, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(screenshot)
        canvas.drawColor(android.graphics.Color.LTGRAY)
        canvas.drawBitmap(qrBmp, (720f - 256f) / 2f, (1440f - 256f) / 2f, null)
        assertEquals(payload, decodeQrFromBitmap(screenshot))
    }
}
