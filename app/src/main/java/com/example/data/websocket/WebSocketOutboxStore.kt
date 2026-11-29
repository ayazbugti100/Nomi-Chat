package com.example.data.websocket

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File

/**
 * Durable FIFO outbox queue persisted to disk so messages and state changes sent while
 * offline or during transient socket drops are never lost and flush automatically on reconnect.
 */
class WebSocketOutboxStore(private val storageFile: File) {
    private val mutex = Mutex()
    private val _pendingCount = MutableStateFlow(0)
    val pendingCount: StateFlow<Int> = _pendingCount.asStateFlow()

    init {
        _pendingCount.value = runCatching { readListUnlocked().size }.getOrDefault(0)
    }

    private fun readListUnlocked(): MutableList<QueuedWsOperation> {
        if (!storageFile.exists()) return mutableListOf()
        return runCatching {
            val raw = storageFile.readText()
            if (raw.isBlank()) return@runCatching mutableListOf()
            val arr = JSONArray(raw)
            val list = mutableListOf<QueuedWsOperation>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                QueuedWsOperation.fromJson(obj)?.let { list.add(it) }
            }
            list
        }.getOrElse { mutableListOf() }
    }

    private fun writeListUnlocked(items: List<QueuedWsOperation>) {
        storageFile.parentFile?.mkdirs()
        val arr = JSONArray()
        items.forEach { arr.put(it.toJson()) }
        storageFile.writeText(arr.toString())
        _pendingCount.value = items.size
    }

    suspend fun enqueue(operation: QueuedWsOperation) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val items = readListUnlocked()
            if (operation.dedupeKey.isNotBlank()) {
                items.removeAll { it.dedupeKey == operation.dedupeKey }
            }
            items.add(operation)
            val bounded = if (items.size > MAX_OUTBOX_ITEMS) {
                items.takeLast(MAX_OUTBOX_ITEMS)
            } else {
                items
            }
            writeListUnlocked(bounded)
        }
    }

    suspend fun snapshot(): List<QueuedWsOperation> = withContext(Dispatchers.IO) {
        mutex.withLock {
            readListUnlocked()
        }
    }

    suspend fun removeById(id: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val items = readListUnlocked()
            val removed = items.removeAll { it.id == id }
            if (removed) {
                writeListUnlocked(items)
            }
        }
    }

    suspend fun incrementRetryOrDrop(id: String, maxRetries: Int = MAX_RETRIES) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val items = readListUnlocked()
            val idx = items.indexOfFirst { it.id == id }
            if (idx < 0) return@withLock
            val current = items[idx]
            if (current.retryCount + 1 >= maxRetries) {
                items.removeAt(idx)
            } else {
                items[idx] = current.copy(retryCount = current.retryCount + 1)
            }
            writeListUnlocked(items)
        }
    }

    suspend fun clearForUser(userId: String) = withContext(Dispatchers.IO) {
        if (userId.isBlank()) return@withContext
        mutex.withLock {
            val items = readListUnlocked()
            val removed = items.removeAll { it.userId == userId }
            if (removed) {
                writeListUnlocked(items)
            }
        }
    }

    suspend fun clearAll() = withContext(Dispatchers.IO) {
        mutex.withLock {
            writeListUnlocked(emptyList())
        }
    }

    companion object {
        private const val MAX_OUTBOX_ITEMS = 500
        private const val MAX_RETRIES = 20
    }
}
