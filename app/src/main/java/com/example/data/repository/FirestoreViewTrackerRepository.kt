package com.example.data.repository

import android.content.Context
import android.util.Log
import com.example.R
import com.example.data.model.ProfileChatViewRecord
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentSnapshot.ServerTimestampBehavior
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreSettings
import com.google.firebase.firestore.Query
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.tasks.await
import java.util.UUID

private const val TAG = "FirestoreViewTracker"

class FirestoreViewTrackerRepository(
    private val context: Context
) {
    private val auth: FirebaseAuth? by lazy {
        runCatching { FirebaseAuth.getInstance() }.getOrNull()
    }

    private val dbId: String by lazy {
        try {
            context.getString(R.string.firestore_database_id)
        } catch (_: Exception) {
            "ai-studio-android-nomichat-c179c243-5000-4f9b-91a8-e4e3c0ffa23a"
        }
    }

    private val firestore: FirebaseFirestore? by lazy {
        runCatching {
            FirebaseFirestore.getInstance(dbId).apply {
                firestoreSettings = FirebaseFirestoreSettings.Builder()
                    .setPersistenceEnabled(true)
                    .build()
            }
        }.getOrNull()
    }

    val currentAuthUid: String? get() = auth?.currentUser?.uid

    suspend fun publishPublicHandle(
        userId: String,
        username: String,
        displayName: String,
        photoData: String?
    ) {
        val uid = currentAuthUid ?: return
        val cleanHandle = username.trim().lowercase().removePrefix("@")
        if (cleanHandle.isBlank()) return
        val fs = firestore ?: return
        runCatching {
            val docRef = fs.collection("public_handles").document(cleanHandle)
            val data = mapOf(
                "authUid" to uid,
                "userId" to userId,
                "handle" to cleanHandle,
                "displayName" to displayName.take(80),
                "photoData" to (photoData?.take(150000) ?: ""),
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            )
            docRef.set(data).await()
        }.onFailure { err ->
            Log.w(TAG, "Failed to publish public handle $cleanHandle: ${err.message}")
        }
    }

    suspend fun resolvePublicHandle(username: String): Map<String, Any>? {
        val cleanHandle = username.trim().lowercase().removePrefix("@")
        if (cleanHandle.isBlank()) return null
        val fs = firestore ?: return null
        return runCatching {
            val snap = fs.collection("public_handles").document(cleanHandle).get().await()
            snap.data
        }.getOrNull()
    }

    suspend fun recordViewEvent(
        ownerAuthUid: String,
        viewerUserId: String,
        viewerName: String,
        viewerUsername: String,
        viewerPhotoData: String?,
        viewType: String // "profile_picture", "chat_open", "both"
    ) {
        val viewerAuthUid = currentAuthUid ?: return
        if (ownerAuthUid.isBlank() || ownerAuthUid == viewerAuthUid) return
        val fs = firestore ?: return

        runCatching {
            val viewRef = fs
                .collection("users")
                .document(ownerAuthUid)
                .collection("profile_chat_views")
                .document(viewerAuthUid)

            fs.runTransaction { transaction ->
                val snapshot = transaction.get(viewRef)
                val viewedPhoto = viewType == "profile_picture" || viewType == "both"
                val openedChat = viewType == "chat_open" || viewType == "both"

                if (!snapshot.exists()) {
                    val newData = mapOf(
                        "ownerUid" to ownerAuthUid,
                        "viewerUid" to viewerAuthUid,
                        "viewerAppUserId" to viewerUserId,
                        "viewerName" to viewerName.take(80),
                        "viewerUsername" to viewerUsername.take(60),
                        "viewerPhotoData" to (viewerPhotoData?.take(150000) ?: ""),
                        "viewType" to viewType,
                        "viewedProfilePicture" to viewedPhoto,
                        "openedChat" to openedChat,
                        "seenByOwner" to false,
                        "viewCount" to 1L,
                        "viewedAtMs" to System.currentTimeMillis(),
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                    transaction.set(viewRef, newData)
                } else {
                    val existingType = snapshot.getString("viewType") ?: "profile_picture"
                    val mergedType = when {
                        existingType == viewType -> viewType
                        else -> "both"
                    }
                    val existingViewedPhoto = snapshot.getBoolean("viewedProfilePicture") == true || viewedPhoto
                    val existingOpenedChat = snapshot.getBoolean("openedChat") == true || openedChat

                    val updates = mapOf(
                        "viewerAppUserId" to viewerUserId,
                        "viewerName" to viewerName.take(80),
                        "viewerUsername" to viewerUsername.take(60),
                        "viewerPhotoData" to (viewerPhotoData?.take(150000) ?: snapshot.getString("viewerPhotoData").orEmpty()),
                        "viewType" to mergedType,
                        "viewedProfilePicture" to existingViewedPhoto,
                        "openedChat" to existingOpenedChat,
                        "seenByOwner" to false, // reset unseen state for owner when new view occurs
                        "viewCount" to FieldValue.increment(1L),
                        "viewedAtMs" to System.currentTimeMillis(),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                    transaction.update(viewRef, updates)
                }
            }.await()
        }.onFailure { err ->
            Log.w(TAG, "Failed to record view event for owner $ownerAuthUid: ${err.message}")
        }
    }

    fun observeViewers(ownerAuthUid: String): Flow<List<ProfileChatViewRecord>> = callbackFlow {
        if (ownerAuthUid.isBlank()) {
            trySend(emptyList())
            close()
            return@callbackFlow
        }

        val fs = firestore
        if (fs == null) {
            trySend(emptyList())
            close()
            return@callbackFlow
        }

        val queryRef = fs
            .collection("users")
            .document(ownerAuthUid)
            .collection("profile_chat_views")
            .orderBy("viewedAtMs", Query.Direction.DESCENDING)

        val listener = queryRef.addSnapshotListener { snapshot, error ->
            if (error != null) {
                Log.w(TAG, "Error observing profile chat views: ${error.message}")
                trySend(emptyList())
                return@addSnapshotListener
            }
            if (snapshot != null) {
                val list = snapshot.documents.mapNotNull { doc ->
                    runCatching {
                        val record = doc.toObject(ProfileChatViewRecord::class.java, ServerTimestampBehavior.ESTIMATE)
                        record?.copy(id = doc.id)
                    }.getOrNull()
                }
                trySend(list)
            } else {
                trySend(emptyList())
            }
        }

        awaitClose {
            listener.remove()
        }
    }

    suspend fun markAllViewsSeen(ownerAuthUid: String, viewerUids: List<String>) {
        if (ownerAuthUid.isBlank() || viewerUids.isEmpty()) return
        val fs = firestore ?: return
        runCatching {
            val batch = fs.batch()
            for (vUid in viewerUids) {
                val docRef = fs
                    .collection("users")
                    .document(ownerAuthUid)
                    .collection("profile_chat_views")
                    .document(vUid)
                batch.update(docRef, mapOf(
                    "seenByOwner" to true,
                    "updatedAt" to FieldValue.serverTimestamp()
                ))
            }
            batch.commit().await()
        }.onFailure { err ->
            Log.w(TAG, "Failed to mark views seen: ${err.message}")
        }
    }
}
