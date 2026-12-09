package com.example.data.repository

import android.content.Context
import android.util.Log
import com.example.data.model.ProfileChatViewRecord
import com.google.firebase.firestore.DocumentSnapshot.ServerTimestampBehavior
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.tasks.await

private const val TAG = "FirestoreViewTracker"

sealed interface PublicHandleLookupResult {
    data class Found(val data: Map<String, Any>) : PublicHandleLookupResult
    data object NotFound : PublicHandleLookupResult
    data class Unauthenticated(val message: String) : PublicHandleLookupResult
    data class Error(val message: String) : PublicHandleLookupResult
}

class FirestoreViewTrackerRepository(
    private val context: Context
) {
    private val firestore: FirebaseFirestore?
        get() = FirestoreProvider.get(context)

    val currentAuthUid: String?
        get() = FirestoreProvider.currentAuthUidOrNull()

    suspend fun publishPublicHandle(
        userId: String,
        username: String,
        displayName: String,
        photoData: String?,
        bio: String = "",
        bannerData: String? = null,
        online: Boolean = true,
        showOnlineStatus: Boolean = true,
        verified: Boolean = false,
        accountStatus: String = "active"
    ) {
        val uid = currentAuthUid ?: return
        val cleanHandle = username.trim().lowercase().removePrefix("@")
        if (cleanHandle.isBlank()) return
        val fs = firestore ?: return
        val docPath = "public_handles/$cleanHandle"
        runCatching {
            val docRef = fs.collection("public_handles").document(cleanHandle)
            val existing = docRef.get().await()
            val baseData = mutableMapOf<String, Any>(
                "authUid" to uid,
                "userId" to userId.ifBlank { uid },
                "handle" to cleanHandle,
                "displayName" to displayName.take(80),
                "photoData" to (photoData?.take(350000) ?: ""),
                "bannerData" to (bannerData?.take(350000) ?: ""),
                "bio" to bio.take(250),
                "online" to (online && showOnlineStatus && accountStatus != "banned"),
                "showOnlineStatus" to showOnlineStatus,
                "verified" to verified,
                "accountStatus" to if (accountStatus == "banned") "banned" else "active",
                "updatedAt" to FieldValue.serverTimestamp()
            )
            if (!existing.exists()) {
                baseData["createdAt"] = FieldValue.serverTimestamp()
            }
            docRef.set(baseData, SetOptions.merge()).await()
        }.onFailure { err ->
            FirestoreProvider.handleFirestoreError(err, "publishPublicHandle", docPath)
        }
    }

    suspend fun resolvePublicHandleDetailed(username: String): PublicHandleLookupResult {
        val cleanHandle = username.trim().lowercase().removePrefix("@")
        if (cleanHandle.isBlank()) return PublicHandleLookupResult.NotFound
        val authUid = currentAuthUid
        if (authUid.isNullOrBlank()) {
            return PublicHandleLookupResult.Unauthenticated("Connect Google Sync to look up cloud usernames.")
        }
        val fs = firestore ?: return PublicHandleLookupResult.Error("Cloud database unavailable.")
        return try {
            val snap = fs.collection("public_handles").document(cleanHandle).get().await()
            val data = snap.data
            if (snap.exists() && data != null) {
                PublicHandleLookupResult.Found(data)
            } else {
                PublicHandleLookupResult.NotFound
            }
        } catch (t: Throwable) {
            val code = (t as? com.google.firebase.firestore.FirebaseFirestoreException)?.code
            if (code == com.google.firebase.firestore.FirebaseFirestoreException.Code.PERMISSION_DENIED ||
                code == com.google.firebase.firestore.FirebaseFirestoreException.Code.UNAUTHENTICATED) {
                PublicHandleLookupResult.Unauthenticated("Connect Google Sync to look up cloud usernames.")
            } else {
                FirestoreProvider.handleFirestoreError(t, "resolvePublicHandleDetailed", "public_handles/$cleanHandle")
                PublicHandleLookupResult.Error(t.localizedMessage ?: "Network error looking up username.")
            }
        }
    }

    suspend fun resolvePublicHandle(username: String): Map<String, Any>? {
        return (resolvePublicHandleDetailed(username) as? PublicHandleLookupResult.Found)?.data
    }

    suspend fun isPublicHandleTakenByOther(username: String, selfAuthUid: String): Boolean {
        val cleanHandle = username.trim().lowercase().removePrefix("@")
        if (cleanHandle.isBlank()) return false
        val fs = firestore ?: return false
        return runCatching {
            val snap = fs.collection("public_handles").document(cleanHandle).get().await()
            if (!snap.exists()) return@runCatching false
            val ownerUid = snap.getString("authUid").orEmpty()
            ownerUid.isNotBlank() && ownerUid != selfAuthUid
        }.getOrDefault(false)
    }

    suspend fun deletePublicHandle(username: String) {
        val uid = currentAuthUid ?: return
        val cleanHandle = username.trim().lowercase().removePrefix("@")
        if (cleanHandle.isBlank()) return
        val fs = firestore ?: return
        runCatching {
            val docRef = fs.collection("public_handles").document(cleanHandle)
            val snap = docRef.get().await()
            if (snap.exists() && snap.getString("authUid") == uid) {
                docRef.delete().await()
            }
        }.onFailure { err ->
            FirestoreProvider.handleFirestoreError(err, "deletePublicHandle", "public_handles/$cleanHandle")
        }
    }

    suspend fun recordViewEvent(
        ownerAuthUid: String,
        viewerUserId: String,
        viewerName: String,
        viewerUsername: String,
        viewerPhotoData: String?,
        viewType: String
    ) {
        val viewerAuthUid = currentAuthUid ?: return
        if (ownerAuthUid.isBlank() || ownerAuthUid == viewerAuthUid) return
        val fs = firestore ?: return
        val path = "users/$ownerAuthUid/profile_chat_views/$viewerAuthUid"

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
                        "viewerPhotoData" to (viewerPhotoData?.take(350000) ?: ""),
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
                        "viewerPhotoData" to (viewerPhotoData?.take(350000) ?: snapshot.getString("viewerPhotoData").orEmpty()),
                        "viewType" to mergedType,
                        "viewedProfilePicture" to existingViewedPhoto,
                        "openedChat" to existingOpenedChat,
                        "seenByOwner" to false,
                        "viewCount" to FieldValue.increment(1L),
                        "viewedAtMs" to System.currentTimeMillis(),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                    transaction.update(viewRef, updates)
                }
            }.await()
        }.onFailure { err ->
            FirestoreProvider.handleFirestoreError(err, "recordViewEvent", path)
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
            .limit(100)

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
                batch.update(
                    docRef,
                    mapOf(
                        "seenByOwner" to true,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                )
            }
            batch.commit().await()
        }.onFailure { err ->
            FirestoreProvider.handleFirestoreError(err, "markAllViewsSeen", "users/$ownerAuthUid/profile_chat_views")
        }
    }
}
