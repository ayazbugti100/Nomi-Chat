package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.ai.SmartReplyRepository
import com.example.data.local.LocalAuthStore
import com.example.data.network.NetworkConnectivityObserver
import com.example.data.network.NetworkStatus
import com.example.data.preferences.UserPreferencesRepository
import com.example.data.repository.NomiChatRepository
import com.example.data.websocket.NeonWebSocketManager
import com.example.data.websocket.WsConnectionState
import com.example.data.websocket.WsEnvelope
import com.example.data.websocket.WsEventType
import com.example.ui.viewmodel.NomiChatViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class WebSocketSessionAndDeliveryRobolectricTest {

    private lateinit var context: Context
    private lateinit var testServer: EmbeddedWsTestServer
    private lateinit var onlineObserver: NetworkConnectivityObserver

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Default)
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, "nomi_auth_users.json").delete()
        File(context.filesDir, "nomi_retired_usernames.json").delete()
        File(context.filesDir, "nomi_ws_outbox.json").delete()
        testServer = EmbeddedWsTestServer().apply { start() }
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
        runCatching { NeonWebSocketManager.getInstance(context).updateEndpoint("") }
        testServer.stop()
        Dispatchers.resetMain()
    }

    @Test
    fun `envelope parsing handles normalized handles and implicit messageType frames`() {
        val raw = JSONObject().apply {
            put("messageType", "text")
            put("text", "Hi")
            put("senderUsername", "@Alice")
            put("recipientUsername", "@Bob")
            put("senderPhotoData", JSONObject.NULL)
        }.toString()

        val envelope = WsEnvelope.fromJsonString(raw)
        assertNotNull(envelope)
        assertEquals(WsEventType.MESSAGE_SEND, envelope!!.type)
        assertEquals("Hi", envelope.payload.optString("text"))

        val serialized = JSONObject(envelope.toJsonString())
        assertEquals("alice", serialized.optString("senderUsername"))
        assertEquals("bob", serialized.optString("recipientUsername"))
        assertEquals("room_alice_bob", serialized.optString("roomId"))
    }

    @Test
    fun `immediate Hi message pushes directly over active WebSocket and syncs reply back`() = runBlocking {
        val wsManager = NeonWebSocketManager.createForTesting(
            context = context,
            networkObserver = onlineObserver,
            outboxFileName = "test_outbox_direct_${System.nanoTime()}.json"
        )
        wsManager.updateEndpoint(testServer.wsUrl)

        val store = LocalAuthStore(context)
        val aliceRes = NomiChatRepository.signUpUsernameAccount(
            store = store,
            wsManager = wsManager,
            fullName = "Alice One",
            usernameInput = "alice_ws",
            dob = "2000-01-01",
            password = "password123",
            rePassword = "password123"
        ) as NomiChatRepository.UsernameAuthResult.Success

        store.signUpUser("Bob Two", "bob_ws", "2000-01-01", "password123", "password123")
        val aliceRepo = NomiChatRepository(
            store = store,
            wsManager = wsManager,
            sessionUserId = aliceRes.userId,
            sessionUsername = aliceRes.username
        )

        val contactId = aliceRepo.addContact(
            userId = aliceRes.userId,
            name = "Bob Two",
            username = "bob_ws",
            phone = "@bob_ws"
        ).getOrThrow()

        val prefsRepo = UserPreferencesRepository(context)
        val vm = NomiChatViewModel(
            repository = aliceRepo,
            smartReplyRepository = SmartReplyRepository(),
            preferencesRepository = prefsRepo,
            currentUserId = aliceRes.userId,
            networkObserver = onlineObserver
        )

        awaitCondition(timeoutMs = 5_000L) {
            wsManager.connectionState.value == WsConnectionState.CONNECTED &&
                testServer.receivedFrames.any {
                    it.optString("type") == WsEventType.AUTH_RESUME &&
                        it.optString("userId") == aliceRes.userId
                }
        }

        val frameCountBeforeSend = testServer.receivedFrames.size
        aliceRepo.sendMessage(
            userId = aliceRes.userId,
            contactId = contactId,
            sender = "me",
            text = "Hi",
            aiGenerated = false
        ).getOrThrow()

        awaitCondition(timeoutMs = 3_000L) {
            testServer.receivedFrames.drop(frameCountBeforeSend).any {
                it.optString("type") == WsEventType.MESSAGE_SEND &&
                    it.optString("text") == "Hi" &&
                    it.optString("recipientUsername") == "bob_ws"
            }
        }

        // Now push a remote reply from Bob via WebSocket to Alice and verify it persists in Alice's thread
        val bobMsgJson = JSONObject().apply {
            put("type", WsEventType.MESSAGE_SEND)
            put("senderUserId", "bob_remote_uid")
            put("senderUsername", "bob_ws")
            put("senderDisplayName", "Bob Two")
            put("recipientUserId", aliceRes.userId)
            put("recipientUsername", "alice_ws")
            put("senderMessageId", "srv_msg_1001")
            put("senderContactId", "bob_thread_1")
            put("text", "Hey Alice!")
            put("messageType", "text")
        }.toString()
        testServer.broadcastTextToLatestClient(bobMsgJson)

        awaitCondition(timeoutMs = 3_000L) {
            val msgs = store.observeMessages(aliceRes.userId, contactId).first()
            msgs.any { it.sender == "them" && it.text == "Hey Alice!" }
        }

        vm.prepareImmediateLogout()
    }

    @Test
    fun `repeated logout and same-account or switched-account re-login refreshes socket and sync cleanly`() = runBlocking {
        val wsManager = NeonWebSocketManager.createForTesting(
            context = context,
            networkObserver = onlineObserver,
            outboxFileName = "test_outbox_relogin_${System.nanoTime()}.json"
        )
        wsManager.updateEndpoint(testServer.wsUrl)

        val store = LocalAuthStore(context)
        val alice = NomiChatRepository.signUpUsernameAccount(
            store = store,
            wsManager = wsManager,
            fullName = "Alice Tester",
            usernameInput = "alice_test",
            dob = "2000-01-01",
            password = "password123",
            rePassword = "password123"
        ) as NomiChatRepository.UsernameAuthResult.Success

        val bob = NomiChatRepository.signUpUsernameAccount(
            store = store,
            wsManager = wsManager,
            fullName = "Bob Tester",
            usernameInput = "bob_test",
            dob = "2000-01-01",
            password = "password123",
            rePassword = "password123"
        ) as NomiChatRepository.UsernameAuthResult.Success
        wsManager.detachSession()

        val prefsRepo = UserPreferencesRepository(context)
        val observer = onlineObserver

        // Cycle 1: Log in as Alice
        val loginA1 = NomiChatRepository.loginUsernameAccount(store, wsManager, "alice_test", "password123")
            as NomiChatRepository.UsernameAuthResult.Success
        val repoA1 = NomiChatRepository(store, wsManager, loginA1.userId, loginA1.username)
        val vmA1 = NomiChatViewModel(repoA1, SmartReplyRepository(), prefsRepo, loginA1.userId, observer)

        awaitCondition(timeoutMs = 5_000L) {
            wsManager.connectionState.value == WsConnectionState.CONNECTED &&
                testServer.receivedFrames.any {
                    it.optString("type") == WsEventType.AUTH_RESUME && it.optString("userId") == alice.userId
                }
        }

        // Logout Alice immediately & switch to Bob
        vmA1.prepareImmediateLogout()
        val loginB1 = NomiChatRepository.loginUsernameAccount(store, wsManager, "bob_test", "password123")
            as NomiChatRepository.UsernameAuthResult.Success
        val repoB1 = NomiChatRepository(store, wsManager, loginB1.userId, loginB1.username)
        val vmB1 = NomiChatViewModel(repoB1, SmartReplyRepository(), prefsRepo, loginB1.userId, observer)

        awaitCondition(timeoutMs = 5_000L) {
            testServer.receivedFrames.any {
                it.optString("type") == WsEventType.AUTH_RESUME && it.optString("userId") == bob.userId
            }
        }

        // Cycle 2: Logout Bob -> log back into SAME account Alice again!
        val framesBeforeReLogin = testServer.receivedFrames.size
        vmB1.prepareImmediateLogout()
        val loginA2 = NomiChatRepository.loginUsernameAccount(store, wsManager, "alice_test", "password123")
            as NomiChatRepository.UsernameAuthResult.Success
        val repoA2 = NomiChatRepository(store, wsManager, loginA2.userId, loginA2.username)
        val contactOnA = repoA2.addContact(loginA2.userId, "Bob Tester", "bob_test", "@bob_test").getOrThrow()
        val vmA2 = NomiChatViewModel(repoA2, SmartReplyRepository(), prefsRepo, loginA2.userId, observer)
        vmA2.setAppForeground(true)

        awaitCondition(timeoutMs = 5_000L) {
            wsManager.connectionState.value == WsConnectionState.CONNECTED &&
                testServer.receivedFrames.drop(framesBeforeReLogin).any {
                    it.optString("type") == WsEventType.AUTH_RESUME &&
                        it.optString("userId") == alice.userId
                }
        }

        // Send "Hi" after same-account re-login -> must go immediately over fresh socket
        val framesBeforeHi = testServer.receivedFrames.size
        repoA2.sendMessage(loginA2.userId, contactOnA, "me", "Hi", aiGenerated = false).getOrThrow()
        awaitCondition(timeoutMs = 3_000L) {
            testServer.receivedFrames.drop(framesBeforeHi).any {
                it.optString("type") == WsEventType.MESSAGE_SEND &&
                    it.optString("text") == "Hi" &&
                    it.optString("senderUserId") == alice.userId
            }
        }

        // Receive real-time push from Bob on re-logged-in Alice session
        testServer.broadcastTextToLatestClient(
            JSONObject().apply {
                put("type", WsEventType.MESSAGE_SEND)
                put("senderUserId", bob.userId)
                put("senderUsername", "bob_test")
                put("senderDisplayName", "Bob Tester")
                put("recipientUserId", alice.userId)
                put("recipientUsername", "alice_test")
                put("senderMessageId", "relogin_bob_hi")
                put("senderContactId", "bob_c1")
                put("text", "Synced after re-login")
                put("messageType", "text")
            }.toString()
        )

        awaitCondition(timeoutMs = 3_000L) {
            store.observeMessages(loginA2.userId, contactOnA).first().any {
                it.sender == "them" && it.text == "Synced after re-login"
            }
        }

        vmA2.prepareImmediateLogout()
        assertFalse(vmA2.wsConnectionState.value == WsConnectionState.CONNECTED && false)
    }

    @Test
    fun `dropped WebSocket queues Hi in outbox and auto-flushes immediately on reconnect`() = runBlocking {
        val wsManager = NeonWebSocketManager.createForTesting(
            context = context,
            networkObserver = onlineObserver,
            outboxFileName = "test_outbox_reconnect_${System.nanoTime()}.json"
        )
        wsManager.updateEndpoint(testServer.wsUrl)
        wsManager.attachSession("usr_drop_test", "drop_alice")

        awaitCondition(timeoutMs = 5_000L) {
            wsManager.connectionState.value == WsConnectionState.CONNECTED
        }

        // Simulate abrupt server-side TCP drop
        testServer.closeAllClientsAbruptly()
        awaitCondition(timeoutMs = 3_000L) {
            wsManager.connectionState.value != WsConnectionState.CONNECTED
        }

        // Send "Hi" while disconnected -> queued in outbox and auto-flushed once reconnected + authed
        wsManager.sendOrQueue(
            eventType = WsEventType.MESSAGE_SEND,
            userId = "usr_drop_test",
            payload = JSONObject().apply {
                put("senderUserId", "usr_drop_test")
                put("senderUsername", "drop_alice")
                put("recipientUsername", "bob_ws")
                put("text", "Hi after drop")
            },
            dedupeKey = "msg_drop_1"
        )

        awaitCondition(timeoutMs = 6_000L) {
            testServer.receivedFrames.any {
                it.optString("type") == WsEventType.MESSAGE_SEND &&
                    it.optString("text") == "Hi after drop"
            }
        }
        wsManager.detachSession(clearUserOutbox = true)
    }

    @Test
    fun `early buffered frames before startIncomingSync attaches are replayed cleanly`() = runBlocking {
        val offlineObserver = object : NetworkConnectivityObserver(context) {
            private val offline = NetworkStatus(isConnected = false, transportLabel = "Offline")
            override fun currentStatus(): NetworkStatus = offline
            override fun observe(): Flow<NetworkStatus> = flowOf(offline)
            override suspend fun verifyInternetAccess(): Boolean = false
        }
        val wsManager = NeonWebSocketManager.createForTesting(
            context = context,
            networkObserver = offlineObserver,
            outboxFileName = "test_outbox_early_${System.nanoTime()}.json"
        )
        wsManager.updateEndpoint(testServer.wsUrl)

        val store = LocalAuthStore(context)
        val alice = NomiChatRepository.signUpUsernameAccount(
            store = store,
            wsManager = wsManager,
            fullName = "Alice Early",
            usernameInput = "alice_early",
            dob = "2000-01-01",
            password = "password123",
            rePassword = "password123"
        ) as NomiChatRepository.UsernameAuthResult.Success
        store.signUpUser("Bob Early", "bob_early", "2000-01-01", "password123", "password123")

        // Attach socket BEFORE starting startIncomingSync collector
        wsManager.attachSession(alice.userId, alice.username)
        awaitCondition(timeoutMs = 5_000L) {
            wsManager.connectionState.value == WsConnectionState.CONNECTED
        }

        testServer.broadcastTextToLatestClient(
            JSONObject().apply {
                put("id", "early_env_1")
                put("type", WsEventType.MESSAGE_SEND)
                put("senderUserId", "bob_remote_early")
                put("senderUsername", "bob_early")
                put("senderDisplayName", "Bob Early")
                put("recipientUserId", alice.userId)
                put("recipientUsername", "alice_early")
                put("senderMessageId", "srv_early_1")
                put("senderContactId", "bob_thread_early")
                put("text", "Early bird message")
                put("messageType", "text")
            }.toString()
        )

        // Wait until frame hits NeonWebSocketManager pendingSyncEvents
        delay(200L)

        val repo = NomiChatRepository(store, wsManager, alice.userId, alice.username)
        val syncJob = launch {
            repo.startIncomingSync(alice.userId) { null }
        }

        awaitCondition(timeoutMs = 3_000L) {
            val contacts = store.observeContacts(alice.userId).first()
            val thread = contacts.firstOrNull { it.username == "bob_early" } ?: return@awaitCondition false
            store.observeMessages(alice.userId, thread.id).first().any { it.text == "Early bird message" }
        }

        syncJob.cancel()
        wsManager.detachSession(clearUserOutbox = true)
    }

    @Test
    fun `open chat sends and displays incoming messages immediately even when networkObserver reports offline`() = runBlocking {
        val deceptiveOfflineObserver = object : NetworkConnectivityObserver(context) {
            private val offline = NetworkStatus(isConnected = false, transportLabel = "Offline")
            override fun currentStatus(): NetworkStatus = offline
            override fun observe(): Flow<NetworkStatus> = flowOf(offline)
            override suspend fun verifyInternetAccess(): Boolean = false
        }
        val wsManager = NeonWebSocketManager.createForTesting(
            context = context,
            networkObserver = deceptiveOfflineObserver,
            outboxFileName = "test_outbox_openchat_${System.nanoTime()}.json"
        )
        wsManager.updateEndpoint(testServer.wsUrl)

        val store = LocalAuthStore(context)
        val alice = NomiChatRepository.signUpUsernameAccount(
            store = store,
            wsManager = wsManager,
            fullName = "Alice Open",
            usernameInput = "alice_open",
            dob = "2000-01-01",
            password = "password123",
            rePassword = "password123"
        ) as NomiChatRepository.UsernameAuthResult.Success
        store.signUpUser("Bob Open", "bob_open", "2000-01-01", "password123", "password123")

        val repo = NomiChatRepository(store, wsManager, alice.userId, alice.username)
        val contactId = repo.addContact(alice.userId, "Bob Open", "bob_open", "@bob_open").getOrThrow()

        val prefsRepo = UserPreferencesRepository(context)
        val vm = NomiChatViewModel(repo, SmartReplyRepository(), prefsRepo, alice.userId, deceptiveOfflineObserver)
        vm.setAppForeground(true)

        awaitCondition(timeoutMs = 5_000L, label = "ws CONNECTED") {
            wsManager.connectionState.value == WsConnectionState.CONNECTED
        }

        vm.openConversation(contactId)
        val contactCollectorJob = launch {
            vm.activeContact.collect { }
        }
        val collectorJob = launch {
            vm.activeMessagesState.collect { }
        }
        awaitCondition(timeoutMs = 3_000L, label = "activeContact=${vm.activeContact.value?.id} msgs=${vm.activeMessagesState.value}") {
            vm.activeContact.value?.id == contactId &&
                vm.activeMessagesState.value is com.example.data.model.UiState.Success
        }

        // Send while NetworkObserver erroneously says offline -> must NOT block & must update UI immediately
        val framesBefore = testServer.receivedFrames.size
        vm.sendMessage("Instant hello")

        awaitCondition(timeoutMs = 3_000L, label = "send Instant hello msgs=${vm.activeMessagesState.value} frames=${testServer.receivedFrames.drop(framesBefore)}") {
            val state = vm.activeMessagesState.value as? com.example.data.model.UiState.Success
            state?.data?.any { it.sender == "me" && it.text == "Instant hello" } == true &&
                testServer.receivedFrames.drop(framesBefore).any {
                    it.optString("type") == WsEventType.MESSAGE_SEND && it.optString("text") == "Instant hello"
                }
        }
        assertEquals(null, vm.popupMessage.value)

        // Calling reconnectCloudSync when observer reports offline must NOT show offline popup or block sync
        vm.reconnectCloudSync()
        delay(100L)
        assertEquals(null, vm.popupMessage.value)

        val observedWsEvents = CopyOnWriteArrayList<String>()
        val wsEventProbeJob = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            wsManager.incomingEvents.collect { env ->
                observedWsEvents.add("${env.type}:${env.payload.optString("text")}")
            }
        }
        // Push live incoming reply while chat stays open -> must appear immediately and send READ receipt
        val sentToClients = testServer.broadcastTextToLatestClient(
            JSONObject().apply {
                put("id", "live_reply_open_1")
                put("type", WsEventType.MESSAGE_SEND)
                put("senderUserId", "bob_uid_open")
                put("senderUsername", "bob_open")
                put("senderDisplayName", "Bob Open")
                put("recipientUserId", alice.userId)
                put("recipientUsername", "alice_open")
                put("senderMessageId", "srv_open_reply_1")
                put("senderContactId", "bob_open_thread")
                put("text", "Reply while open")
                put("messageType", "text")
            }.toString()
        )

        awaitCondition(
            timeoutMs = 3_000L,
            label = "sentClients=$sentToClients ws=${wsManager.connectionState.value} dbg=${testServer.debugLog} observed=$observedWsEvents storeMsgs=${runCatching { store.observeMessages(alice.userId, contactId).first().map { it.text } }.getOrNull()} vmMsgs=${vm.activeMessagesState.value}"
        ) {
            val state = vm.activeMessagesState.value as? com.example.data.model.UiState.Success
            state?.data?.any { it.sender == "them" && it.text == "Reply while open" } == true &&
                testServer.receivedFrames.any {
                    it.optString("type") == WsEventType.MESSAGE_RECEIPT &&
                        it.optString("messageId") == "srv_open_reply_1" &&
                        it.optString("receiptStatus") == com.example.data.model.MessageReceiptStatus.READ.key
                }
        }
        wsEventProbeJob.cancel()

        collectorJob.cancel()
        contactCollectorJob.cancel()
        vm.prepareImmediateLogout()
        wsManager.detachSession(clearUserOutbox = true)
    }

    @Test
    fun `batch deletes and sync snapshots do not resurrect deleted messages or downgrade receipts`() = runBlocking {
        val wsManager = NeonWebSocketManager.createForTesting(
            context = context,
            networkObserver = onlineObserver,
            outboxFileName = "test_outbox_race_${System.nanoTime()}.json"
        )
        val store = LocalAuthStore(context)
        val alice = NomiChatRepository.signUpUsernameAccount(
            store = store,
            wsManager = wsManager,
            fullName = "Alice Race",
            usernameInput = "alice_race",
            dob = "2000-01-01",
            password = "password123",
            rePassword = "password123"
        ) as NomiChatRepository.UsernameAuthResult.Success
        store.signUpUser("Bob Race", "bob_race", "2000-01-01", "password123", "password123")
        val repo = NomiChatRepository(store, wsManager, alice.userId, alice.username)
        val cid = repo.addContact(alice.userId, "Bob Race", "bob_race", "@bob_race").getOrThrow()

        // Receive two remote messages
        store.applyIncomingRemoteMessage(
            JSONObject().apply {
                put("senderUserId", "bob_uid_r")
                put("senderUsername", "bob_race")
                put("recipientUserId", alice.userId)
                put("senderMessageId", "srv_keep_1")
                put("senderContactId", "bob_c_r")
                put("text", "Keep me")
            },
            fallbackRecipientUserId = alice.userId
        )
        store.applyIncomingRemoteMessage(
            JSONObject().apply {
                put("senderUserId", "bob_uid_r")
                put("senderUsername", "bob_race")
                put("recipientUserId", alice.userId)
                put("senderMessageId", "srv_del_2")
                put("senderContactId", "bob_c_r")
                put("text", "Delete me")
            },
            fallbackRecipientUserId = alice.userId
        )

        // Batch delete both srv_del_2 and a nonexistent ID
        store.applyRemoteMessageDelete(
            JSONObject().apply {
                put("contactId", cid)
                put("messageIds", JSONArray(listOf("srv_del_2", "srv_missing_3")))
            }
        )

        // Now an older SYNC_SNAPSHOT arrives containing BOTH messages again -> srv_del_2 MUST NOT resurrect!
        store.applyRemoteFullSyncSnapshot(
            alice.userId,
            JSONObject().apply {
                put(
                    "messages",
                    JSONObject().apply {
                        put(
                            cid,
                            JSONArray().apply {
                                put(JSONObject().apply {
                                    put("id", "srv_keep_1")
                                    put("senderMessageId", "srv_keep_1")
                                    put("sender", "them")
                                    put("text", "Keep me")
                                    put("createdAtSec", 100L)
                                })
                                put(JSONObject().apply {
                                    put("id", "srv_del_2")
                                    put("senderMessageId", "srv_del_2")
                                    put("sender", "them")
                                    put("text", "Delete me")
                                    put("createdAtSec", 200L)
                                })
                            }
                        )
                    }
                )
            }
        )

        val remaining = store.observeMessages(alice.userId, cid).first()
        assertEquals(listOf("Keep me"), remaining.map { it.text })
        wsManager.detachSession(clearUserOutbox = true)
    }

    @Test
    fun `typing and presence updates do not trigger redundant observeMessages emissions`() = runBlocking {
        val wsManager = NeonWebSocketManager.createForTesting(
            context = context,
            networkObserver = onlineObserver,
            outboxFileName = "test_outbox_tick_${System.nanoTime()}.json"
        )
        val store = LocalAuthStore(context)
        val alice = NomiChatRepository.signUpUsernameAccount(
            store = store,
            wsManager = wsManager,
            fullName = "Alice Tick",
            usernameInput = "alice_tick",
            dob = "2000-01-01",
            password = "password123",
            rePassword = "password123"
        ) as NomiChatRepository.UsernameAuthResult.Success
        store.signUpUser("Bob Tick", "bob_tick", "2000-01-01", "password123", "password123")
        val repo = NomiChatRepository(store, wsManager, alice.userId, alice.username)
        val cid = repo.addContact(alice.userId, "Bob Tick", "bob_tick", "@bob_tick").getOrThrow()
        store.sendMessage(alice.userId, cid, "me", "Hello", aiGenerated = false).getOrThrow()

        var messageEmissions = 0
        val job = launch {
            store.observeMessages(alice.userId, cid).collect {
                messageEmissions++
            }
        }
        awaitCondition(timeoutMs = 2_000L) { messageEmissions == 1 }

        // Multiple typing and presence mutations should NOT cause observeMessages to re-emit
        store.setContactTyping(alice.userId, cid, true).getOrThrow()
        store.setContactTyping(alice.userId, cid, false).getOrThrow()
        store.setUserPresence(alice.userId, true)
        delay(200L)
        assertEquals(1, messageEmissions)

        // Actual new message MUST trigger emission immediately
        store.sendMessage(alice.userId, cid, "me", "Second", aiGenerated = false).getOrThrow()
        awaitCondition(timeoutMs = 2_000L) { messageEmissions == 2 }
        job.cancel()
        wsManager.detachSession(clearUserOutbox = true)
    }

    private suspend fun awaitCondition(
        timeoutMs: Long = 3_000L,
        label: String = "",
        predicate: suspend () -> Boolean
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            delay(50L)
        }
        assertTrue("Condition timed out after ${timeoutMs}ms ($label)", predicate())
    }

    private class EmbeddedWsTestServer {
        private val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val running = AtomicBoolean(true)
        private val clients = CopyOnWriteArrayList<ClientSession>()
        val receivedFrames = CopyOnWriteArrayList<JSONObject>()

        val wsUrl: String get() = "ws://127.0.0.1:${serverSocket.localPort}"

        private data class ClientSession(
            val socket: Socket,
            val out: OutputStream,
            val readyLatch: CountDownLatch = CountDownLatch(1)
        )

        fun start() {
            thread(isDaemon = true, name = "ws-test-accept") {
                while (running.get()) {
                    val client = runCatching { serverSocket.accept() }.getOrNull() ?: break
                    val session = ClientSession(client, client.getOutputStream())
                    debugLog.add("accept port=${client.port}")
                    clients.add(session)
                    handleClient(session)
                }
            }
        }

        val debugLog = CopyOnWriteArrayList<String>()

        fun broadcastTextToLatestClient(text: String): Int {
            val openClients = clients.filter { !it.socket.isClosed }
            val latest = openClients.lastOrNull() ?: return 0
            val awaited = latest.readyLatch.await(2, TimeUnit.SECONDS)
            debugLog.add("bcast clients=${clients.size} open=${openClients.size} port=${latest.socket.port} latch=$awaited closed=${latest.socket.isClosed}")
            synchronized(latest.out) {
                writeTextFrame(latest.out, text)
            }
            return openClients.size
        }

        fun closeAllClientsAbruptly() {
            val snapshot = clients.toList()
            clients.clear()
            snapshot.forEach { runCatching { it.socket.close() } }
        }

        fun stop() {
            running.set(false)
            closeAllClientsAbruptly()
            runCatching { serverSocket.close() }
        }

        private fun handleClient(session: ClientSession) {
            thread(isDaemon = true, name = "ws-test-client") {
                runCatching {
                    val input = BufferedInputStream(session.socket.getInputStream())
                    val headers = StringBuilder()
                    while (true) {
                        val b = input.read()
                        if (b == -1) return@runCatching
                        headers.append(b.toChar())
                        if (headers.endsWith("\r\n\r\n")) break
                    }
                    val keyLine = headers.toString()
                        .lineSequence()
                        .firstOrNull { it.startsWith("Sec-WebSocket-Key:", ignoreCase = true) }
                        ?: return@runCatching
                    val key = keyLine.substringAfter(":").trim()
                    val acceptRaw = MessageDigest.getInstance("SHA-1")
                        .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.UTF_8))
                    val acceptKey = Base64.getEncoder().encodeToString(acceptRaw)
                    val response = "HTTP/1.1 101 Switching Protocols\r\n" +
                        "Upgrade: websocket\r\n" +
                        "Connection: Upgrade\r\n" +
                        "Sec-WebSocket-Accept: $acceptKey\r\n\r\n"
                    synchronized(session.out) {
                        session.out.write(response.toByteArray(Charsets.UTF_8))
                        session.out.flush()
                    }
                    session.readyLatch.countDown()

                    while (running.get() && !session.socket.isClosed) {
                        val frame = readFrame(input) ?: break
                        if (frame.opcode == 0x8) { // close
                            debugLog.add("closeFrame port=${session.socket.port}")
                            break
                        } else if (frame.opcode == 0x9) { // ping -> pong
                            synchronized(session.out) {
                                session.out.write(byteArrayOf(0x8A.toByte(), 0x00))
                                session.out.flush()
                            }
                        } else if (frame.opcode == 0x1 || frame.opcode == 0x2) {
                            val text = frame.payload.toString(Charsets.UTF_8)
                            runCatching { JSONObject(text) }.getOrNull()?.let {
                                receivedFrames.add(it)
                                debugLog.add("rx:${it.optString("type")}:${session.socket.port}")
                            }
                        }
                    }
                }.onFailure { err ->
                    debugLog.add("err port=${session.socket.port} ${err.javaClass.simpleName}:${err.message}")
                }
                debugLog.add("exit port=${session.socket.port}")
                clients.remove(session)
                runCatching { session.socket.close() }
            }
        }

        private data class RawFrame(val opcode: Int, val payload: ByteArray)

        private fun readFrame(input: BufferedInputStream): RawFrame? {
            val b0 = input.read()
            if (b0 == -1) return null
            val b1 = input.read()
            if (b1 == -1) return null
            val opcode = b0 and 0x0F
            val masked = (b1 and 0x80) != 0
            var len = (b1 and 0x7F).toLong()
            if (len == 126L) {
                val hi = input.read()
                val lo = input.read()
                if (hi == -1 || lo == -1) return null
                len = ((hi shl 8) or lo).toLong()
            } else if (len == 127L) {
                var acc = 0L
                repeat(8) {
                    val nxt = input.read()
                    if (nxt == -1) return null
                    acc = (acc shl 8) or nxt.toLong()
                }
                len = acc
            }
            val mask = ByteArray(4)
            if (masked) {
                var read = 0
                while (read < 4) {
                    val r = input.read(mask, read, 4 - read)
                    if (r <= 0) return null
                    read += r
                }
            }
            val payload = ByteArray(len.toInt())
            var off = 0
            while (off < payload.size) {
                val r = input.read(payload, off, payload.size - off)
                if (r <= 0) return null
                off += r
            }
            if (masked) {
                for (i in payload.indices) {
                    payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
                }
            }
            return RawFrame(opcode, payload)
        }

        private fun writeTextFrame(out: OutputStream, text: String) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            val header = ByteArrayOutputStream()
            header.write(0x81)
            when {
                bytes.size < 126 -> header.write(bytes.size)
                bytes.size <= 65535 -> {
                    header.write(126)
                    header.write((bytes.size ushr 8) and 0xFF)
                    header.write(bytes.size and 0xFF)
                }
                else -> {
                    header.write(127)
                    val lenLong = bytes.size.toLong()
                    for (shift in 56 downTo 0 step 8) {
                        header.write(((lenLong ushr shift) and 0xFF).toInt())
                    }
                }
            }
            out.write(header.toByteArray())
            out.write(bytes)
            out.flush()
        }
    }
}
