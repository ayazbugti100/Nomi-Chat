package com.example.data.repository

import android.content.Context
import android.util.Log
import com.example.R
import com.google.firebase.FirebaseApp
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.FirebaseFirestoreSettings
import kotlin.coroutines.cancellation.CancellationException

private const val TAG = "FirestoreProvider"
private const val DEFAULT_DATABASE_ID = "ai-studio-android-nomichat-c179c243-5000-4f9b-91a8-e4e3c0ffa23a"

object FirestoreProvider {
    @Volatile
    private var cachedFirestore: FirebaseFirestore? = null

    fun resolveDatabaseId(context: Context): String {
        return try {
            context.applicationContext.getString(R.string.firestore_database_id)
                .takeIf { it.isNotBlank() } ?: DEFAULT_DATABASE_ID
        } catch (_: Exception) {
            DEFAULT_DATABASE_ID
        }
    }

    fun get(context: Context): FirebaseFirestore? {
        cachedFirestore?.let { return it }
        synchronized(this) {
            cachedFirestore?.let { return it }
            val appCtx = context.applicationContext
            return try {
                if (FirebaseApp.getApps(appCtx).isEmpty()) {
                    FirebaseApp.initializeApp(appCtx)
                }
                if (FirebaseApp.getApps(appCtx).isEmpty()) {
                    return null
                }
                val dbId = resolveDatabaseId(appCtx)
                val instance = FirebaseFirestore.getInstance(dbId)
                runCatching {
                    instance.firestoreSettings = FirebaseFirestoreSettings.Builder()
                        .setPersistenceEnabled(true)
                        .build()
                }.onFailure { err ->
                    Log.w(TAG, "Firestore settings already configured or unsupported: ${err.message}")
                }
                cachedFirestore = instance
                instance
            } catch (t: Throwable) {
                Log.w(TAG, "Firestore unavailable in this environment: ${t.message}")
                null
            }
        }
    }

    fun authOrNull(): FirebaseAuth? = runCatching { FirebaseAuth.getInstance() }.getOrNull()

    fun currentAuthUidOrNull(): String? = authOrNull()?.currentUser?.takeIf { !it.isAnonymous }?.uid

    fun canonicalDmChatId(uidA: String, uidB: String): String {
        val sorted = listOf(uidA.trim(), uidB.trim()).filter { it.isNotBlank() }.sorted()
        return if (sorted.size == 2) {
            "dm_${sorted[0]}__${sorted[1]}"
        } else {
            "dm_${sorted.joinToString("__")}"
        }
    }

    fun sanitizeId(raw: String, maxLen: Int = 120): String {
        return raw.trim()
            .replace("/", "_")
            .replace("..", "_")
            .take(maxLen)
    }

    fun Any?.asSafeLong(default: Long = 0L): Long = when (this) {
        is Number -> this.toLong()
        is Timestamp -> this.seconds * 1000L + this.nanoseconds / 1_000_000L
        else -> default
    }

    fun handleFirestoreError(error: Throwable, operation: String, path: String) {
        if (error is CancellationException) throw error
        val ffe = error as? FirebaseFirestoreException
        val codeStr = ffe?.code?.name ?: error::class.java.simpleName
        Log.e(
            TAG,
            "Firestore error [$codeStr] during $operation at '$path' (authUid=${currentAuthUidOrNull()}): ${error.message}",
            error
        )
    }
}
