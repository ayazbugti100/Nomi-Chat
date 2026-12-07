package com.example.ui.auth

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.util.Base64
import android.util.Log
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.Credential
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import com.example.R
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential.Companion.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.auth.OAuthProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext

private const val TAG = "AuthHelpers"

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

data class GoogleSignInAccountInfo(
    val uid: String,
    val email: String,
    val emailVerified: Boolean,
    val displayName: String,
    val idToken: String
)

fun decodeGoogleIdTokenClaims(idToken: String): GoogleSignInAccountInfo {
    val parts = idToken.split(".")
    val payloadJson = if (parts.size >= 2) {
        val decodedBytes = Base64.decode(parts[1], Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        String(decodedBytes, Charsets.UTF_8)
    } else "{}"
    val obj = JSONObject(payloadJson)
    val sub = obj.optString("sub", "guser_${System.currentTimeMillis()}")
    val email = obj.optString("email", "")
    val emailVerified = obj.optBoolean("email_verified", email.isNotBlank())
    val name = obj.optString("name", email.substringBefore('@').ifBlank { "Google User" })
    return GoogleSignInAccountInfo(
        uid = "gusr_$sub",
        email = email,
        emailVerified = emailVerified,
        displayName = name,
        idToken = idToken
    )
}

private fun extractGoogleAccountInfo(cred: Credential): GoogleSignInAccountInfo? {
    val token = when {
        cred is GoogleIdTokenCredential -> cred.idToken
        cred is CustomCredential && cred.type == TYPE_GOOGLE_ID_TOKEN_CREDENTIAL -> {
            runCatching { GoogleIdTokenCredential.createFrom(cred.data).idToken }.getOrNull()
        }
        else -> runCatching { GoogleIdTokenCredential.createFrom(cred.data).idToken }.getOrNull()
    }?.takeIf { it.isNotBlank() } ?: return null
    return decodeGoogleIdTokenClaims(token)
}

private fun isLikelyExplicitUserCancel(e: Throwable, elapsedMs: Long): Boolean {
    if (e !is GetCredentialCancellationException) return false
    val msg = e.message.orEmpty().lowercase()
    val looksLikePlayServicesAbort =
        msg.contains("16") ||
            msg.contains("28444") ||
            msg.contains("caller") ||
            msg.contains("provider") ||
            msg.contains("developer") ||
            msg.contains("configuration") ||
            msg.contains("failed") ||
            msg.contains("unavailable") ||
            msg.contains("reauth") ||
            msg.contains("no credential") ||
            msg.contains("internal") ||
            msg.contains("network") ||
            msg.contains("timeout") ||
            msg.contains("play services") ||
            msg.contains("empty")
    if (looksLikePlayServicesAbort) return false
    return elapsedMs > 2500L
}

fun attemptAutoSignIn(
    context: Context,
    credentialManager: CredentialManager,
    onAuthSuccess: (GoogleSignInAccountInfo) -> Unit,
    onUnauthenticated: () -> Unit,
    scope: CoroutineScope
): kotlinx.coroutines.Job? {
    val clientId = try {
        context.getString(R.string.default_web_client_id)
    } catch (_: Exception) {
        onUnauthenticated()
        return null
    }

    val googleIdOption = GetGoogleIdOption.Builder()
        .setFilterByAuthorizedAccounts(true)
        .setServerClientId(clientId)
        .setAutoSelectEnabled(true)
        .build()

    val request = GetCredentialRequest.Builder()
        .addCredentialOption(googleIdOption)
        .build()

    return scope.launch {
        try {
            val activityContext = context.findActivity() ?: context
            val cred = credentialManager.getCredential(activityContext, request).credential
            val accountInfo = extractGoogleAccountInfo(cred)
            if (accountInfo != null) {
                onAuthSuccess(accountInfo)
            } else {
                onUnauthenticated()
            }
        } catch (e: CancellationException) {
            if (!coroutineContext.isActive) throw e
            onUnauthenticated()
        } catch (_: Exception) {
            onUnauthenticated()
        }
    }
}

fun onGoogleSignInClicked(
    context: Context,
    credentialManager: CredentialManager,
    onAuthSuccess: (GoogleSignInAccountInfo) -> Unit,
    onAuthError: (String) -> Unit,
    scope: CoroutineScope,
    onAuthCancelled: () -> Unit = {}
) {
    val clientId = try {
        context.getString(R.string.default_web_client_id)
    } catch (_: Exception) {
        onAuthError("Google Sign-In configuration missing: default_web_client_id not found")
        return
    }

    val dispatched = AtomicBoolean(false)
    fun finishSuccess(info: GoogleSignInAccountInfo) {
        if (dispatched.compareAndSet(false, true)) {
            onAuthSuccess(info)
        }
    }

    fun finishError(msg: String) {
        if (dispatched.compareAndSet(false, true)) {
            onAuthError(msg)
        }
    }

    fun finishCancelled() {
        if (dispatched.compareAndSet(false, true)) {
            onAuthCancelled()
        }
    }

    scope.launch {
        try {
            val activityContext = context.findActivity() ?: context
            val activity = context.findActivity()

            suspend fun completeWithTokenAccount(accountInfo: GoogleSignInAccountInfo) {
                withContext(Dispatchers.IO) {
                    withTimeoutOrNull(2500L) {
                        runCatching {
                            val firebaseCred = GoogleAuthProvider.getCredential(accountInfo.idToken, null)
                            FirebaseAuth.getInstance().signInWithCredential(firebaseCred).await()
                        }
                    }
                }
                finishSuccess(accountInfo)
            }

            // Attempt 1: Sign in with Google button flow
            val start1 = System.currentTimeMillis()
            val firstFailure: Throwable? = try {
                val signInOption = GetSignInWithGoogleOption.Builder(serverClientId = clientId).build()
                val request1 = GetCredentialRequest.Builder()
                    .addCredentialOption(signInOption)
                    .build()
                val cred = credentialManager.getCredential(activityContext, request1).credential
                val info = extractGoogleAccountInfo(cred)
                if (info != null) {
                    completeWithTokenAccount(info)
                    return@launch
                }
                IllegalStateException("Unexpected credential type received.")
            } catch (e: CancellationException) {
                if (!coroutineContext.isActive) throw e
                Log.w(TAG, "GetSignInWithGoogleOption coroutine canceled while scope active", e)
                e
            } catch (e: Throwable) {
                val elapsed1 = System.currentTimeMillis() - start1
                if (isLikelyExplicitUserCancel(e, elapsed1)) {
                    Log.w(TAG, "Google Sign-In cancelled by user after ${elapsed1}ms", e)
                    finishCancelled()
                    return@launch
                }
                Log.w(TAG, "GetSignInWithGoogleOption fell back after ${elapsed1}ms: ${e.message}", e)
                e
            }

            // Attempt 2: GetGoogleIdOption with filterByAuthorizedAccounts = false
            val start2 = System.currentTimeMillis()
            val secondFailure: Throwable? = try {
                val googleIdOption = GetGoogleIdOption.Builder()
                    .setFilterByAuthorizedAccounts(false)
                    .setServerClientId(clientId)
                    .setAutoSelectEnabled(false)
                    .build()
                val request2 = GetCredentialRequest.Builder()
                    .addCredentialOption(googleIdOption)
                    .build()
                val cred = credentialManager.getCredential(activityContext, request2).credential
                val info = extractGoogleAccountInfo(cred)
                if (info != null) {
                    completeWithTokenAccount(info)
                    return@launch
                }
                IllegalStateException("Unexpected Google ID credential.")
            } catch (e: CancellationException) {
                if (!coroutineContext.isActive) throw e
                Log.w(TAG, "GetGoogleIdOption coroutine canceled while scope active", e)
                e
            } catch (e: Throwable) {
                val elapsed2 = System.currentTimeMillis() - start2
                if (isLikelyExplicitUserCancel(e, elapsed2)) {
                    Log.w(TAG, "Google ID picker cancelled by user after ${elapsed2}ms", e)
                    finishCancelled()
                    return@launch
                }
                Log.w(TAG, "GetGoogleIdOption fell back after ${elapsed2}ms: ${e.message}", e)
                e
            }

            // Attempt 3: Firebase OAuth browser flow fallback when Play Services Credential Manager drops/unavailable
            if (activity != null) {
                try {
                    val firebaseAuth = FirebaseAuth.getInstance()
                    val pendingTask = firebaseAuth.pendingAuthResult
                    val authResult = if (pendingTask != null) {
                        pendingTask.await()
                    } else {
                        val provider = OAuthProvider.newBuilder("google.com")
                            .setScopes(listOf("email", "profile"))
                            .build()
                        firebaseAuth
                            .startActivityForSignInWithProvider(activity, provider)
                            .await()
                    }
                    val fbUser = authResult.user
                    if (fbUser != null) {
                        val email = fbUser.email.orEmpty().trim()
                        val displayName = fbUser.displayName.orEmpty().trim()
                            .ifBlank { email.substringBefore('@').ifBlank { "Google User" } }
                        val accountInfo = GoogleSignInAccountInfo(
                            uid = "gusr_${fbUser.uid}",
                            email = email,
                            emailVerified = fbUser.isEmailVerified || email.isNotBlank(),
                            displayName = displayName,
                            idToken = ""
                        )
                        finishSuccess(accountInfo)
                        return@launch
                    }
                } catch (e: CancellationException) {
                    if (!coroutineContext.isActive) throw e
                    Log.w(TAG, "Firebase OAuth task cancelled before completion", e)
                    finishCancelled()
                    return@launch
                } catch (e: Throwable) {
                    val msg = e.message.orEmpty()
                    val className = e::class.java.simpleName
                    if (className.contains("Canceled", ignoreCase = true) ||
                        msg.contains("canceled by user", ignoreCase = true) ||
                        msg.contains("flow was canceled", ignoreCase = true)
                    ) {
                        finishCancelled()
                        return@launch
                    }
                    Log.e(TAG, "Firebase OAuth fallback failed", e)
                    val friendly = when {
                        secondFailure is NoCredentialException || firstFailure is NoCredentialException ->
                            "No Google account is signed in on this device. Add a Google account in Settings or check your internet connection."
                        else -> e.localizedMessage
                            ?: secondFailure?.localizedMessage
                            ?: firstFailure?.localizedMessage
                            ?: "Google Sign-In failed. Check your internet connection and try again."
                    }
                    finishError(friendly)
                    return@launch
                }
            }

            val finalErr = secondFailure ?: firstFailure
            val friendlyMsg = when (finalErr) {
                is NoCredentialException -> "No Google account found on this device. Add a Google account in device Settings or use Username Login."
                is GetCredentialCancellationException -> "Google Sign-In did not complete on this device. Please try again or use Username Login."
                is GetCredentialException -> finalErr.localizedMessage ?: "Google Sign-In failed. Please try again."
                else -> finalErr?.localizedMessage ?: "Google Sign-In failed. Please try again."
            }
            finishError(friendlyMsg)
        } catch (e: CancellationException) {
            if (!coroutineContext.isActive) {
                finishError("Google Sign-In was interrupted. Please try again.")
                throw e
            }
            finishCancelled()
        } catch (t: Throwable) {
            Log.e(TAG, "Unexpected error during Google Sign-In", t)
            finishError(t.localizedMessage ?: "Google Sign-In failed. Please try again.")
        } finally {
            if (!dispatched.get()) {
                finishError("Google Sign-In did not complete. Please try again.")
            }
        }
    }
}

fun signOutUser(
    credentialManager: CredentialManager,
    scope: CoroutineScope,
    onSignOutComplete: () -> Unit = {}
) {
    runCatching { FirebaseAuth.getInstance().signOut() }
    onSignOutComplete()
    scope.launch(Dispatchers.IO) {
        withTimeoutOrNull(1500L) {
            try {
                credentialManager.clearCredentialState(ClearCredentialStateRequest())
            } catch (e: Exception) {
                Log.w(TAG, "Failed to clear credential state: ${e.message}")
            }
        }
    }
}
