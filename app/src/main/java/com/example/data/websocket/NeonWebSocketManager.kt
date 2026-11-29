package com.example.data.websocket

import android.content.Context
import android.util.Log
import com.example.BuildConfig
import com.example.data.network.NetworkConnectivityObserver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * Permanent, locked-in WebSocket real-time engine for Neon Chat.
 *
 * Responsibilities:
 * - Maintains a persistent OkHttp WebSocket connection with 20s ping/pong heartbeat.
 * - Automatically reconnects with exponential backoff when the connection drops or internet returns.
 * - Queues any offline or failed outbound operations into [WebSocketOutboxStore] and drains FIFO on reconnect.
 * - Provides [sendFeatureEvent] & [observeFeatureEvents] extension hooks so future features integrate cleanly
 *   into the same WebSocket transport without altering or breaking existing chat/profile/sync flows.
 */
class NeonWebSocketManager private constructor(
    context: Context,
    private val networkObserver: NetworkConnectivityObserver
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val outboxStore = WebSocketOutboxStore(File(appContext.filesDir, "nomi_ws_outbox.json"))
    private val socketMutex = Mutex()
    private val drainMutex = Mutex()

    private val client: OkHttpClient = OkHttpClient.Builder()
        .pingInterval(HEARTBEAT_INTERVAL_SEC, TimeUnit.SECONDS)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val _activeSocketUrl = MutableStateFlow(sanitizeSocketUrl(BuildConfig.WEBSOCKET_URL))
    val activeSocketUrl: StateFlow<String> = _activeSocketUrl.asStateFlow()

    private val _connectionState = MutableStateFlow(
        if (_activeSocketUrl.value.isNotBlank()) WsConnectionState.CONNECTING else WsConnectionState.LOCAL_SYNC
    )
    val connectionState: StateFlow<WsConnectionState> = _connectionState.asStateFlow()

    val pendingCount: StateFlow<Int> = outboxStore.pendingCount

    private val _incomingEvents = MutableSharedFlow<WsEnvelope>(extraBufferCapacity = 128)
    val incomingEvents: SharedFlow<WsEnvelope> = _incomingEvents.asSharedFlow()

    @Volatile
    private var currentSocket: WebSocket? = null

    @Volatile
    private var activeUserId: String = ""

    @Volatile
    private var activeUsername: String = ""

    @Volatile
    private var reconnectAttempt: Int = 0

    @Volatile
    private var reconnectJob: Job? = null

    @Volatile
    private var networkOnline: Boolean = networkObserver.currentStatus().isConnected

    @Volatile
    private var isDetached: Boolean = false

    init {
        scope.launch {
            networkObserver.observe().collect { status ->
                val wasOffline = !networkOnline
                networkOnline = status.isConnected
                if (!status.isConnected) {
                    _connectionState.value = WsConnectionState.OFFLINE
                    reconnectJob?.cancel()
                    closeCurrentSocketQuietly()
                } else {
                    if (_activeSocketUrl.value.isBlank()) {
                        _connectionState.value = WsConnectionState.LOCAL_SYNC
                        if (activeUserId.isNotBlank()) {
                            flushOutboxNow()
                        }
                    } else if (wasOffline || currentSocket == null) {
                        if (!isDetached && activeUserId.isNotBlank()) {
                            reconnectAttempt = 0
                            ensureConnectedNow()
                        }
                    }
                }
            }
        }
    }

    fun attachSession(userId: String, username: String = "") {
        val cleanUid = userId.trim()
        val cleanHandle = username.trim().lowercase()
        if (cleanUid.isBlank()) return
        val userChanged = cleanUid != activeUserId || (cleanHandle.isNotBlank() && cleanHandle != activeUsername)
        isDetached = false
        activeUserId = cleanUid
        if (cleanHandle.isNotBlank()) {
            activeUsername = cleanHandle
        }

        if (_activeSocketUrl.value.isBlank()) {
            _connectionState.value = if (networkOnline) WsConnectionState.LOCAL_SYNC else WsConnectionState.OFFLINE
            scope.launch {
                flushOutboxNow()
            }
        } else {
            if (userChanged) {
                reconnectAttempt = 0
                reconnectJob?.cancel()
                closeCurrentSocketQuietly()
                ensureConnectedNow()
            } else if (currentSocket == null) {
                ensureConnectedNow()
            } else {
                sendAuthAndRoomJoin(cleanUid, activeUsername)
                scope.launch {
                    flushOutboxNow()
                    requestBackendSync(cleanUid)
                }
            }
        }
    }

    fun detachSession() {
        val previousUid = activeUserId
        isDetached = true
        activeUserId = ""
        activeUsername = ""
        reconnectJob?.cancel()
        closeCurrentSocketQuietly()
        if (previousUid.isNotBlank()) {
            scope.launch {
                runCatching { outboxStore.clearForUser(previousUid) }
            }
        }
        _connectionState.value = if (_activeSocketUrl.value.isNotBlank()) {
            if (networkOnline) WsConnectionState.CONNECTING else WsConnectionState.OFFLINE
        } else {
            WsConnectionState.LOCAL_SYNC
        }
    }

    private fun sendAuthAndRoomJoin(uid: String, handle: String) {
        if (uid.isBlank()) return
        val authEnv = WsEnvelope(
            type = WsEventType.AUTH_RESUME,
            userId = uid,
            payload = JSONObject().apply {
                put("userId", uid)
                put("username", handle)
                put("action", "auth")
                put("event", "auth")
                put("token", uid)
                put("room", "user_$uid")
                put("rooms", JSONArray(listOf("user_$uid", "user_$handle", "global", "broadcast")))
            }
        )
        sendImmediateEnvelope(authEnv)
        val joinEnv = WsEnvelope(
            type = "join_room",
            userId = uid,
            payload = JSONObject().apply {
                put("room", "user_$uid")
                put("username", handle)
                put("rooms", JSONArray(listOf("user_$uid", "user_$handle")))
            }
        )
        sendImmediateEnvelope(joinEnv)
    }

    fun updateEndpoint(rawUrl: String) {
        val clean = sanitizeSocketUrl(rawUrl)
        if (clean == _activeSocketUrl.value) return
        _activeSocketUrl.value = clean
        reconnectAttempt = 0
        reconnectJob?.cancel()
        closeCurrentSocketQuietly()
        if (clean.isBlank()) {
            _connectionState.value = if (networkOnline) WsConnectionState.LOCAL_SYNC else WsConnectionState.OFFLINE
        } else {
            ensureConnectedNow()
        }
    }

    fun onNetworkAvailable() {
        networkOnline = networkObserver.currentStatus().isConnected
        if (!networkOnline) {
            _connectionState.value = WsConnectionState.OFFLINE
            return
        }
        if (_activeSocketUrl.value.isBlank()) {
            _connectionState.value = WsConnectionState.LOCAL_SYNC
            scope.launch {
                _incomingEvents.emit(
                    WsEnvelope(
                        type = WsEventType.SYNC_REQUEST,
                        userId = activeUserId
                    )
                )
            }
            return
        }
        reconnectAttempt = 0
        ensureConnectedNow()
    }

    fun requestBackendSync(userId: String = activeUserId) {
        val uid = userId.trim().ifBlank { activeUserId }
        if (uid.isBlank()) return
        val env = WsEnvelope(
            type = WsEventType.SYNC_REQUEST,
            userId = uid,
            payload = JSONObject().apply {
                put("userId", uid)
                put("username", activeUsername)
                put("requestedAtMs", System.currentTimeMillis())
            }
        )
        if (_activeSocketUrl.value.isNotBlank() && currentSocket != null) {
            sendImmediateEnvelope(env)
        } else {
            scope.launch { _incomingEvents.emit(env) }
        }
    }

    /**
     * Sends an operation over the active WebSocket immediately if connected, or persists it
     * inside [WebSocketOutboxStore] so it replays automatically once connected.
     */
    suspend fun sendOrQueue(
        eventType: String,
        userId: String,
        payload: JSONObject,
        dedupeKey: String = "",
        featureKey: String = ""
    ): Boolean {
        val url = _activeSocketUrl.value
        val op = QueuedWsOperation(
            eventType = eventType,
            userId = userId,
            payloadJson = payload.toString(),
            dedupeKey = dedupeKey,
            featureKey = featureKey
        )
        if (url.isBlank()) {
            // Local real-time bus mode: always broadcast to internal listeners, and queue if offline
            if (!networkOnline && isQueueableOfflineEvent(eventType)) {
                outboxStore.enqueue(op)
                return false
            }
            scope.launch {
                _incomingEvents.emit(op.toEnvelope())
            }
            return true
        }
        val sock = currentSocket
        if (networkOnline && sock != null && sendImmediateEnvelope(op.toEnvelope())) {
            return true
        }
        if (isQueueableOfflineEvent(eventType)) {
            outboxStore.enqueue(op)
        }
        if (networkOnline && currentSocket == null && !isDetached && activeUserId.isNotBlank()) {
            ensureConnectedNow()
        }
        return false
    }

    /**
     * Permanent extension hook for all future features.
     * Any new feature can send and listen via its own [featureKey] over the locked-in WebSocket.
     */
    suspend fun sendFeatureEvent(
        featureKey: String,
        userId: String,
        payload: JSONObject,
        dedupeKey: String = ""
    ): Boolean {
        val cleanFeature = featureKey.trim()
        require(cleanFeature.isNotBlank()) { "featureKey cannot be blank." }
        return sendOrQueue(
            eventType = WsEventType.FEATURE_EVENT,
            userId = userId,
            payload = payload,
            dedupeKey = dedupeKey,
            featureKey = cleanFeature
        )
    }

    fun observeFeatureEvents(featureKey: String): Flow<WsEnvelope> {
        val cleanFeature = featureKey.trim()
        return incomingEvents.filter {
            it.type == WsEventType.FEATURE_EVENT && it.featureKey == cleanFeature
        }
    }

    suspend fun emitIncomingForSync(envelope: WsEnvelope) {
        _incomingEvents.emit(envelope)
    }

    suspend fun flushOutboxNow(): Int {
        val targetUid = activeUserId
        if (targetUid.isBlank()) return 0
        if (!networkOnline) return 0
        val url = _activeSocketUrl.value
        if (url.isBlank()) {
            return drainMutex.withLock {
                var flushed = 0
                val pending = outboxStore.snapshot().filter { it.userId == targetUid }
                for (op in pending) {
                    _incomingEvents.emit(op.toEnvelope())
                    outboxStore.removeById(op.id)
                    flushed++
                }
                flushed
            }
        }
        val sock = currentSocket ?: return 0
        return drainMutex.withLock {
            var flushed = 0
            val pending = outboxStore.snapshot().filter { it.userId == targetUid }
            for (op in pending) {
                val activeSock = currentSocket ?: break
                val sent = runCatching { activeSock.send(op.toEnvelope().toJsonString()) }.getOrDefault(false)
                if (sent) {
                    outboxStore.removeById(op.id)
                    flushed++
                } else {
                    outboxStore.incrementRetryOrDrop(op.id)
                    break
                }
            }
            flushed
        }
    }

    suspend fun verifyConnectionHealth(): Boolean {
        val url = _activeSocketUrl.value
        if (url.isBlank()) return networkObserver.currentStatus().isConnected
        if (!networkObserver.currentStatus().isConnected) return false
        if (currentSocket == null) {
            ensureConnectedNow()
        }
        return currentSocket != null || networkObserver.currentStatus().isConnected
    }

    fun ensureConnectedNow() {
        val url = _activeSocketUrl.value
        if (url.isBlank()) {
            _connectionState.value = if (networkOnline) WsConnectionState.LOCAL_SYNC else WsConnectionState.OFFLINE
            return
        }
        if (!networkOnline) {
            _connectionState.value = WsConnectionState.OFFLINE
            return
        }
        scope.launch {
            socketMutex.withLock {
                if (currentSocket != null || !networkOnline) return@withLock
                val targetUrl = _activeSocketUrl.value
                if (targetUrl.isBlank()) return@withLock
                _connectionState.value = if (reconnectAttempt == 0) {
                    WsConnectionState.CONNECTING
                } else {
                    WsConnectionState.RECONNECTING
                }
                val request = Request.Builder()
                    .url(targetUrl)
                    .build()
                currentSocket = client.newWebSocket(request, socketListener)
            }
        }
    }

    private fun sendImmediateEnvelope(envelope: WsEnvelope): Boolean {
        val sock = currentSocket ?: return false
        return runCatching { sock.send(envelope.toJsonString()) }.getOrDefault(false)
    }

    private fun closeCurrentSocketQuietly() {
        val sock = currentSocket
        currentSocket = null
        runCatching { sock?.close(1000, "Session reset") }
    }

    private fun scheduleReconnect() {
        if (isDetached || activeUserId.isBlank()) {
            _connectionState.value = if (_activeSocketUrl.value.isBlank()) {
                if (networkOnline) WsConnectionState.LOCAL_SYNC else WsConnectionState.OFFLINE
            } else {
                if (networkOnline) WsConnectionState.CONNECTING else WsConnectionState.OFFLINE
            }
            return
        }
        if (_activeSocketUrl.value.isBlank()) {
            _connectionState.value = if (networkOnline) WsConnectionState.LOCAL_SYNC else WsConnectionState.OFFLINE
            return
        }
        if (!networkOnline) {
            _connectionState.value = WsConnectionState.OFFLINE
            return
        }
        reconnectJob?.cancel()
        val attempt = reconnectAttempt++
        val delayMs = min(MAX_RECONNECT_BACKOFF_MS, BASE_RECONNECT_BACKOFF_MS shl attempt.coerceAtMost(5))
        _connectionState.value = WsConnectionState.RECONNECTING
        reconnectJob = scope.launch {
            delay(delayMs)
            if (!isDetached && activeUserId.isNotBlank() && networkOnline && currentSocket == null && _activeSocketUrl.value.isNotBlank()) {
                ensureConnectedNow()
            }
        }
    }

    private val socketListener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            reconnectAttempt = 0
            _connectionState.value = WsConnectionState.CONNECTED
            scope.launch {
                val uid = activeUserId
                val handle = activeUsername
                if (uid.isNotBlank() && !isDetached) {
                    sendAuthAndRoomJoin(uid, handle)
                }
                flushOutboxNow()
                if (uid.isNotBlank() && !isDetached) {
                    requestBackendSync(uid)
                }
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val envelope = WsEnvelope.fromJsonString(text) ?: return
            scope.launch {
                _incomingEvents.emit(envelope)
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            runCatching { webSocket.close(1000, null) }
            if (currentSocket === webSocket) {
                currentSocket = null
            }
            scheduleReconnect()
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (currentSocket === webSocket) {
                currentSocket = null
            }
            scheduleReconnect()
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            Log.w(TAG, "WebSocket failure: ${t.message}")
            if (currentSocket === webSocket) {
                currentSocket = null
            }
            scheduleReconnect()
        }
    }

    private fun isQueueableOfflineEvent(eventType: String): Boolean {
        return eventType != WsEventType.TYPING_STATUS && eventType != WsEventType.USER_PRESENCE
    }

    companion object {
        private const val TAG = "NeonWebSocket"
        private const val HEARTBEAT_INTERVAL_SEC = 20L
        private const val BASE_RECONNECT_BACKOFF_MS = 1000L
        private const val MAX_RECONNECT_BACKOFF_MS = 30_000L

        @Volatile
        private var instance: NeonWebSocketManager? = null

        fun getInstance(context: Context): NeonWebSocketManager {
            return instance ?: synchronized(this) {
                instance ?: NeonWebSocketManager(
                    context = context.applicationContext,
                    networkObserver = NetworkConnectivityObserver(context.applicationContext)
                ).also { instance = it }
            }
        }

        fun sanitizeSocketUrl(raw: String?): String {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isBlank()) return ""
            return if (trimmed.startsWith("ws://", ignoreCase = true) ||
                trimmed.startsWith("wss://", ignoreCase = true)
            ) {
                trimmed
            } else {
                ""
            }
        }
    }
}
