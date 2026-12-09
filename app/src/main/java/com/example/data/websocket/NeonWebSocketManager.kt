package com.example.data.websocket

import android.content.Context
import android.util.Log
import com.example.BuildConfig
import com.example.data.network.NetworkConnectivityObserver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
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
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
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
    private val networkObserver: NetworkConnectivityObserver,
    outboxFileName: String = "nomi_ws_outbox.json"
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val outboxStore = WebSocketOutboxStore(File(appContext.filesDir, outboxFileName))
    private val socketMutex = Mutex()
    private val drainMutex = Mutex()
    private val sessionGeneration = AtomicLong(0L)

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

    private val _incomingEvents = MutableSharedFlow<WsEnvelope>(
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val incomingEvents: SharedFlow<WsEnvelope> = _incomingEvents.asSharedFlow()

    private val pendingSyncLock = Any()
    private val pendingSyncEvents = ArrayDeque<WsEnvelope>()
    private val activeSyncCollectors = AtomicInteger(0)

    @Volatile
    private var currentSocket: WebSocket? = null

    @Volatile
    private var authenticatedSocket: WebSocket? = null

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
                    val hasLiveAuthSocket = currentSocket != null && authenticatedSocket === currentSocket
                    if (!hasLiveAuthSocket) {
                        _connectionState.value = WsConnectionState.OFFLINE
                    }
                } else {
                    if (_activeSocketUrl.value.isBlank()) {
                        _connectionState.value = WsConnectionState.LOCAL_SYNC
                        if (!isDetached && activeUserId.isNotBlank()) {
                            flushOutboxNow()
                        }
                    } else if (wasOffline || currentSocket == null || authenticatedSocket !== currentSocket) {
                        if (!isDetached && activeUserId.isNotBlank()) {
                            reconnectAttempt = 0
                            ensureConnectedNow()
                        }
                    }
                }
            }
        }
    }

    fun attachSession(userId: String, username: String = "", forceReconnect: Boolean = false) {
        val cleanUid = userId.trim()
        val cleanHandle = username.trim().removePrefix("@").lowercase()
        if (cleanUid.isBlank()) return

        val prevUid = activeUserId
        val prevHandle = activeUsername
        val userChanged = isDetached ||
            cleanUid != prevUid ||
            (cleanHandle.isNotBlank() && cleanHandle != prevHandle)

        isDetached = false
        activeUserId = cleanUid
        if (cleanHandle.isNotBlank()) {
            activeUsername = cleanHandle
        } else if (cleanUid != prevUid) {
            activeUsername = ""
        }

        if (userChanged || forceReconnect) {
            sessionGeneration.incrementAndGet()
            synchronized(pendingSyncLock) {
                pendingSyncEvents.clear()
            }
        }

        if (_activeSocketUrl.value.isBlank()) {
            _connectionState.value = WsConnectionState.LOCAL_SYNC
            scope.launch {
                flushOutboxNow()
            }
            return
        }

        val existingSock = currentSocket
        val isHealthyAuthSocket = existingSock != null && authenticatedSocket === existingSock
        if (userChanged || forceReconnect || existingSock == null) {
            reconnectAttempt = 0
            reconnectJob?.cancel()
            closeCurrentSocketQuietly()
            ensureConnectedNow()
        } else if (isHealthyAuthSocket) {
            scope.launch {
                flushOutboxNow()
                requestBackendSync(cleanUid)
            }
        }
    }

    fun detachSession(clearUserOutbox: Boolean = false) {
        val previousUid = activeUserId
        sessionGeneration.incrementAndGet()
        isDetached = true
        activeUserId = ""
        activeUsername = ""
        reconnectAttempt = 0
        reconnectJob?.cancel()
        reconnectJob = null
        synchronized(pendingSyncLock) {
            pendingSyncEvents.clear()
        }
        closeCurrentSocketQuietly()
        if (clearUserOutbox && previousUid.isNotBlank()) {
            scope.launch {
                runCatching { outboxStore.clearForUser(previousUid) }
            }
        }
        _connectionState.value = when {
            !networkOnline -> WsConnectionState.OFFLINE
            _activeSocketUrl.value.isNotBlank() -> WsConnectionState.CONNECTING
            else -> WsConnectionState.LOCAL_SYNC
        }
    }

    private fun sendAuthAndRoomJoin(sock: WebSocket, uid: String, handle: String): Boolean {
        if (uid.isBlank()) return false
        val cleanHandle = handle.trim().removePrefix("@").lowercase()
        val roomList = buildList {
            add("user_$uid")
            if (cleanHandle.isNotBlank() && cleanHandle != uid.lowercase()) {
                add("user_$cleanHandle")
            }
            add("global")
            add("broadcast")
        }
        val personalRooms = buildList {
            add("user_$uid")
            if (cleanHandle.isNotBlank() && cleanHandle != uid.lowercase()) {
                add("user_$cleanHandle")
            }
        }
        val authEnv = WsEnvelope(
            type = WsEventType.AUTH_RESUME,
            userId = uid,
            payload = JSONObject().apply {
                put("userId", uid)
                if (cleanHandle.isNotBlank()) put("username", cleanHandle)
                put("action", "auth")
                put("event", "auth")
                put("token", uid)
                put("room", "user_$uid")
                put("rooms", JSONArray(roomList))
            }
        )
        val authOk = runCatching { sock.send(authEnv.toJsonString()) }.getOrDefault(false)
        if (!authOk) return false

        val joinEnv = WsEnvelope(
            type = "join_room",
            userId = uid,
            payload = JSONObject().apply {
                put("room", "user_$uid")
                if (cleanHandle.isNotBlank()) put("username", cleanHandle)
                put("rooms", JSONArray(personalRooms))
            }
        )
        return runCatching { sock.send(joinEnv.toJsonString()) }.getOrDefault(false)
    }

    fun hasRemoteEndpoint(): Boolean = _activeSocketUrl.value.isNotBlank()

    suspend fun sendAuthRpc(
        eventType: String,
        userId: String,
        payload: JSONObject,
        timeoutMs: Long = 5000L
    ): WsEnvelope? = withContext(Dispatchers.IO) {
        val url = _activeSocketUrl.value
        if (url.isBlank()) return@withContext null

        val requestId = UUID.randomUUID().toString()
        val rpcPayload = JSONObject(payload.toString()).apply {
            put("requestId", requestId)
        }
        val requestEnvelope = WsEnvelope(
            type = eventType,
            userId = userId,
            payload = rpcPayload,
            id = requestId
        )
        val expectedUsername = rpcPayload.optString("username", "")
            .trim()
            .removePrefix("@")
            .lowercase()

        withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val completed = AtomicBoolean(false)
                var rpcSocket: WebSocket? = null

                fun finish(result: WsEnvelope?) {
                    if (completed.compareAndSet(false, true)) {
                        runCatching { rpcSocket?.close(1000, "RPC complete") }
                        if (cont.isActive) {
                            cont.resume(result)
                        }
                    }
                }

                val request = Request.Builder().url(url).build()
                rpcSocket = client.newWebSocket(
                    request,
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            val sent = runCatching {
                                webSocket.send(requestEnvelope.toJsonString())
                            }.getOrDefault(false)
                            if (!sent) {
                                finish(null)
                            }
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val env = WsEnvelope.fromJsonString(text) ?: return
                            if (env.type != WsEventType.AUTH_RESULT &&
                                env.type != WsEventType.SYNC_SNAPSHOT
                            ) {
                                return
                            }
                            val respReqId = env.payload.optString("requestId", "").trim()
                            val respUser = env.payload.optString("username", "")
                                .trim()
                                .removePrefix("@")
                                .lowercase()
                            val matches = (respReqId.isNotBlank() && respReqId == requestId) ||
                                (respReqId.isBlank() && (
                                    expectedUsername.isBlank() ||
                                        respUser.isBlank() ||
                                        respUser == expectedUsername
                                    ))
                            if (matches) {
                                finish(env)
                            }
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            finish(null)
                        }

                        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                            finish(null)
                        }

                        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                            finish(null)
                        }
                    }
                )

                cont.invokeOnCancellation {
                    completed.set(true)
                    runCatching { rpcSocket?.cancel() }
                }
            }
        }
    }

    fun updateEndpoint(rawUrl: String) {
        val clean = sanitizeSocketUrl(rawUrl)
        if (clean == _activeSocketUrl.value) return
        _activeSocketUrl.value = clean
        sessionGeneration.incrementAndGet()
        reconnectAttempt = 0
        reconnectJob?.cancel()
        reconnectJob = null
        closeCurrentSocketQuietly()
        if (clean.isBlank()) {
            _connectionState.value = if (networkOnline) WsConnectionState.LOCAL_SYNC else WsConnectionState.OFFLINE
            if (!isDetached && activeUserId.isNotBlank()) {
                scope.launch { flushOutboxNow() }
            }
        } else if (!isDetached && activeUserId.isNotBlank()) {
            ensureConnectedNow()
        } else {
            _connectionState.value = if (networkOnline) WsConnectionState.CONNECTING else WsConnectionState.OFFLINE
        }
    }

    fun onNetworkAvailable() {
        networkOnline = networkObserver.currentStatus().isConnected
        if (_activeSocketUrl.value.isBlank()) {
            _connectionState.value = WsConnectionState.LOCAL_SYNC
            if (!isDetached && activeUserId.isNotBlank()) {
                emitIncomingImmediately(
                    WsEnvelope(
                        type = WsEventType.SYNC_REQUEST,
                        userId = activeUserId
                    )
                )
            }
            return
        }
        if (!isDetached && activeUserId.isNotBlank()) {
            reconnectAttempt = 0
            ensureConnectedNow()
        }
    }

    fun requestBackendSync(userId: String = activeUserId) {
        val uid = userId.trim().ifBlank { activeUserId }
        if (uid.isBlank() || isDetached) return
        val env = WsEnvelope(
            type = WsEventType.SYNC_REQUEST,
            userId = uid,
            payload = JSONObject().apply {
                put("userId", uid)
                if (activeUsername.isNotBlank()) put("username", activeUsername)
                put("requestedAtMs", System.currentTimeMillis())
            }
        )
        if (_activeSocketUrl.value.isNotBlank()) {
            val sock = currentSocket
            if (sock != null && authenticatedSocket === sock) {
                if (!sendImmediateEnvelope(sock, env)) {
                    invalidateDeadSocket(sock)
                    ensureConnectedNow()
                }
            }
        } else {
            emitIncomingImmediately(env)
        }
    }

    /**
     * Sends an operation over the active authenticated WebSocket immediately if connected,
     * or persists it inside [WebSocketOutboxStore] so it replays automatically once connected
     * and authenticated.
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
            // Local real-time bus mode: emit directly to active collectors without offline pre-send block
            if (isDetached && isQueueableOfflineEvent(eventType) && userId.isNotBlank()) {
                outboxStore.enqueue(op)
                return false
            }
            emitIncomingImmediately(op.toEnvelope())
            return true
        }

        if (isDetached || activeUserId.isBlank()) {
            if (isQueueableOfflineEvent(eventType) && userId.isNotBlank()) {
                outboxStore.enqueue(op)
            }
            return false
        }

        val sock = currentSocket
        if (sock != null && authenticatedSocket === sock) {
            if (sendImmediateEnvelope(sock, op.toEnvelope())) {
                return true
            }
            // Socket was half-open/dead; clear it and trigger immediate reconnect below.
            invalidateDeadSocket(sock)
        }

        if (isQueueableOfflineEvent(eventType)) {
            outboxStore.enqueue(op)
        }
        if (currentSocket == null && !isDetached && activeUserId.isNotBlank()) {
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

    private fun operationBelongsToActiveSession(
        op: QueuedWsOperation,
        uid: String,
        handle: String
    ): Boolean {
        val normOpUid = op.userId.trim().removePrefix("@").lowercase()
        val normUid = uid.trim().removePrefix("@").lowercase()
        val normHandle = handle.trim().removePrefix("@").lowercase()
        if (normOpUid.isBlank()) return false
        return normOpUid == normUid || (normHandle.isNotBlank() && normOpUid == normHandle)
    }

    suspend fun flushOutboxNow(): Int {
        val targetUid = activeUserId
        val targetHandle = activeUsername
        if (isDetached || targetUid.isBlank()) return 0
        val url = _activeSocketUrl.value
        if (url.isBlank()) {
            return drainMutex.withLock {
                if (isDetached || activeUserId != targetUid) return@withLock 0
                var flushed = 0
                val pending = outboxStore.snapshot().filter {
                    operationBelongsToActiveSession(it, targetUid, targetHandle)
                }
                for (op in pending) {
                    if (isDetached || activeUserId != targetUid) break
                    _incomingEvents.emit(op.toEnvelope())
                    outboxStore.removeById(op.id)
                    flushed++
                }
                flushed
            }
        }
        val initialSock = currentSocket
        if (initialSock == null || authenticatedSocket !== initialSock) return 0
        return drainMutex.withLock {
            if (isDetached || activeUserId != targetUid) return@withLock 0
            var flushed = 0
            val pending = outboxStore.snapshot().filter {
                operationBelongsToActiveSession(it, targetUid, targetHandle)
            }
            for (op in pending) {
                if (isDetached || activeUserId != targetUid) break
                val activeSock = currentSocket
                if (activeSock == null || authenticatedSocket !== activeSock) break
                val sent = sendImmediateEnvelope(activeSock, op.toEnvelope())
                if (sent) {
                    outboxStore.removeById(op.id)
                    flushed++
                } else {
                    outboxStore.incrementRetryOrDrop(op.id)
                    invalidateDeadSocket(activeSock)
                    ensureConnectedNow()
                    break
                }
            }
            flushed
        }
    }

    suspend fun verifyConnectionHealth(): Boolean {
        val url = _activeSocketUrl.value
        if (url.isBlank()) return true
        if (!isDetached && activeUserId.isNotBlank() && (currentSocket == null || authenticatedSocket !== currentSocket)) {
            ensureConnectedNow()
        }
        return currentSocket != null || networkObserver.currentStatus().isConnected
    }

    fun ensureConnectedNow() {
        val url = _activeSocketUrl.value
        if (url.isBlank()) {
            _connectionState.value = WsConnectionState.LOCAL_SYNC
            return
        }
        if (isDetached || activeUserId.isBlank()) {
            return
        }
        val expectedGen = sessionGeneration.get()
        scope.launch {
            socketMutex.withLock {
                if (currentSocket != null ||
                    isDetached ||
                    activeUserId.isBlank() ||
                    sessionGeneration.get() != expectedGen
                ) {
                    return@withLock
                }
                val targetUrl = _activeSocketUrl.value
                if (targetUrl.isBlank()) return@withLock
                _connectionState.value = if (reconnectAttempt == 0) {
                    WsConnectionState.CONNECTING
                } else {
                    WsConnectionState.RECONNECTING
                }
                authenticatedSocket = null
                val request = Request.Builder()
                    .url(targetUrl)
                    .build()
                currentSocket = client.newWebSocket(request, socketListener)
            }
        }
    }

    internal fun registerSyncCollector(): List<WsEnvelope> {
        activeSyncCollectors.incrementAndGet()
        return synchronized(pendingSyncLock) {
            if (pendingSyncEvents.isEmpty()) {
                emptyList()
            } else {
                val drained = pendingSyncEvents.toList()
                pendingSyncEvents.clear()
                drained
            }
        }
    }

    internal fun unregisterSyncCollector() {
        val next = activeSyncCollectors.decrementAndGet()
        if (next < 0) {
            activeSyncCollectors.set(0)
        }
    }

    private fun isBufferedUntilSyncStarts(eventType: String): Boolean {
        return eventType != WsEventType.TYPING_STATUS &&
            eventType != WsEventType.USER_PRESENCE &&
            eventType != WsEventType.CALL_INVITE &&
            eventType != WsEventType.CALL_OFFER &&
            eventType != WsEventType.CALL_ANSWER &&
            eventType != WsEventType.CALL_ICE_CANDIDATE &&
            eventType != WsEventType.CALL_REJECT &&
            eventType != WsEventType.CALL_BUSY &&
            eventType != WsEventType.CALL_END &&
            eventType != WsEventType.CALL_MEDIA_STATE
    }

    private fun emitIncomingImmediately(envelope: WsEnvelope) {
        if (activeSyncCollectors.get() == 0 &&
            !isDetached &&
            activeUserId.isNotBlank() &&
            isBufferedUntilSyncStarts(envelope.type)
        ) {
            synchronized(pendingSyncLock) {
                while (pendingSyncEvents.size >= MAX_PENDING_SYNC_BUFFER) {
                    pendingSyncEvents.removeFirst()
                }
                pendingSyncEvents.addLast(envelope)
            }
        }
        val subs = _incomingEvents.subscriptionCount.value
        val ok = _incomingEvents.tryEmit(envelope)
        System.err.println("DBG_WS emitIncomingImmediately type=${envelope.type} subs=$subs tryEmit=$ok activeCollectors=${activeSyncCollectors.get()}")
        if (!ok) {
            scope.launch { _incomingEvents.emit(envelope) }
        }
    }

    private fun sendImmediateEnvelope(sock: WebSocket, envelope: WsEnvelope): Boolean {
        return runCatching { sock.send(envelope.toJsonString()) }.getOrDefault(false)
    }

    private fun invalidateDeadSocket(sock: WebSocket) {
        if (currentSocket === sock) {
            currentSocket = null
        }
        if (authenticatedSocket === sock) {
            authenticatedSocket = null
        }
        runCatching { sock.cancel() }
    }

    private fun closeCurrentSocketQuietly() {
        val sock = currentSocket
        currentSocket = null
        authenticatedSocket = null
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
        val expectedGen = sessionGeneration.get()
        reconnectJob?.cancel()
        val attempt = reconnectAttempt++
        val delayMs = min(MAX_RECONNECT_BACKOFF_MS, BASE_RECONNECT_BACKOFF_MS shl attempt.coerceAtMost(5))
        _connectionState.value = WsConnectionState.RECONNECTING
        reconnectJob = scope.launch {
            delay(delayMs)
            if (!isDetached &&
                activeUserId.isNotBlank() &&
                networkOnline &&
                currentSocket == null &&
                _activeSocketUrl.value.isNotBlank() &&
                sessionGeneration.get() == expectedGen
            ) {
                ensureConnectedNow()
            }
        }
    }

    private val socketListener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            val uid = activeUserId
            val handle = activeUsername
            if (currentSocket !== webSocket || isDetached || uid.isBlank()) {
                runCatching { webSocket.close(1000, "Stale session") }
                return
            }
            reconnectAttempt = 0
            val authSent = sendAuthAndRoomJoin(webSocket, uid, handle)
            if (!authSent) {
                invalidateDeadSocket(webSocket)
                scheduleReconnect()
                return
            }
            authenticatedSocket = webSocket
            _connectionState.value = WsConnectionState.CONNECTED
            scope.launch {
                if (currentSocket === webSocket && !isDetached && activeUserId == uid) {
                    flushOutboxNow()
                }
                if (currentSocket === webSocket && !isDetached && activeUserId == uid) {
                    requestBackendSync(uid)
                }
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            System.err.println("DBG_WS onMessage same=${currentSocket === webSocket} detached=$isDetached uid=$activeUserId text=${text.take(80)}")
            if (currentSocket !== webSocket || isDetached || activeUserId.isBlank()) return
            val envelope = WsEnvelope.fromJsonString(text)
            System.err.println("DBG_WS parsed=${envelope?.type}")
            if (envelope == null) return
            emitIncomingImmediately(envelope)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            System.err.println("DBG_WS onClosing same=${currentSocket === webSocket} code=$code reason=$reason")
            runCatching { webSocket.close(1000, null) }
            if (currentSocket === webSocket) {
                currentSocket = null
                if (authenticatedSocket === webSocket) {
                    authenticatedSocket = null
                }
                scheduleReconnect()
            }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            System.err.println("DBG_WS onClosed same=${currentSocket === webSocket} code=$code reason=$reason")
            if (currentSocket === webSocket) {
                currentSocket = null
                if (authenticatedSocket === webSocket) {
                    authenticatedSocket = null
                }
                scheduleReconnect()
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            System.err.println("DBG_WS onFailure same=${currentSocket === webSocket} err=${t.message}")
            Log.w(TAG, "WebSocket failure: ${t.message}")
            if (currentSocket === webSocket) {
                currentSocket = null
                if (authenticatedSocket === webSocket) {
                    authenticatedSocket = null
                }
                scheduleReconnect()
            }
        }
    }

    private fun isQueueableOfflineEvent(eventType: String): Boolean {
        return eventType != WsEventType.TYPING_STATUS &&
            eventType != WsEventType.USER_PRESENCE &&
            eventType != WsEventType.CALL_INVITE &&
            eventType != WsEventType.CALL_OFFER &&
            eventType != WsEventType.CALL_ANSWER &&
            eventType != WsEventType.CALL_ICE_CANDIDATE &&
            eventType != WsEventType.CALL_REJECT &&
            eventType != WsEventType.CALL_BUSY &&
            eventType != WsEventType.CALL_END &&
            eventType != WsEventType.CALL_MEDIA_STATE
    }

    companion object {
        private const val TAG = "NeonWebSocket"
        private const val HEARTBEAT_INTERVAL_SEC = 20L
        private const val BASE_RECONNECT_BACKOFF_MS = 1000L
        private const val MAX_RECONNECT_BACKOFF_MS = 30_000L
        private const val MAX_PENDING_SYNC_BUFFER = 256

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

        internal fun createForTesting(
            context: Context,
            networkObserver: NetworkConnectivityObserver,
            outboxFileName: String
        ): NeonWebSocketManager {
            return NeonWebSocketManager(
                context = context.applicationContext,
                networkObserver = networkObserver,
                outboxFileName = outboxFileName
            )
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
