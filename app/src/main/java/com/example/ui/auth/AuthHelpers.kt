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
import androidx.credentials.exceptions.GetCredentialInterruptedException
import androidx.credentials.exceptions.NoCredentialException
import com.example.R
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential.Companion.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext

private const val TAG = "AuthHelpers"
private const val AUTH_OPERATION_TIMEOUT_MS = 20_000L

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
    val idToken: String,
    val legacyUid: String = ""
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
        idToken = idToken,
        legacyUid = "gusr_$sub"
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

fun GoogleSignInAccountInfo.withFirebaseUser(fbUser: FirebaseUser): GoogleSignInAccountInfo {
    val resolvedEmail = fbUser.email?.trim()?.takeIf { it.isNotBlank() } ?: email
    val resolvedName = fbUser.displayName?.trim()?.takeIf { it.isNotBlank() }
        ?: displayName.ifBlank { resolvedEmail.substringBefore('@').ifBlank { "Google User" } }
    return copy(
        uid = fbUser.uid,
        email = resolvedEmail,
        emailVerified = fbUser.isEmailVerified || emailVerified || resolvedEmail.isNotBlank(),
        displayName = resolvedName,
        legacyUid = legacyUid.ifBlank { uid }
    )
}

fun firebaseUserToGoogleInfo(fbUser: FirebaseUser): GoogleSignInAccountInfo? {
    val email = fbUser.email?.trim().orEmpty()
    val name = fbUser.displayName?.trim().orEmpty()
        .ifBlank { email.substringBefore('@').ifBlank { "Google User" } }
    if (fbUser.uid.isBlank() || (email.isBlank() && fbUser.isAnonymous)) return null
    return GoogleSignInAccountInfo(
        uid = fbUser.uid,
        email = email,
        emailVerified = fbUser.isEmailVerified || email.isNotBlank(),
        displayName = name,
        idToken = ""
    )
}

private fun mapFirebaseAuthError(error: Throwable): String {
    return when (error) {
        is FirebaseNetworkException ->
            "Network error while signing in with Google. Check your internet connection and try again."
        is FirebaseAuthException -> when (error.errorCode) {
            "ERROR_USER_DISABLED" -> "Your account has been disabled."
            "ERROR_ACCOUNT_EXISTS_WITH_DIFFERENT_CREDENTIAL" ->
                "An account already exists with this email using a different sign-in method."
            "ERROR_INVALID_CREDENTIAL" ->
                "Google authentication token expired or was rejected. Please select your account again."
            "ERROR_OPERATION_NOT_ALLOWED" ->
                "Google Sign-In is not enabled in Firebase Authentication settings."
            else -> error.localizedMessage?.takeIf { it.isNotBlank() }
                ?: "Firebase Google authentication failed (${error.errorCode})."
        }
        else -> error.localizedMessage?.takeIf { it.isNotBlank() }
            ?: "Unable to complete Google Sign-In. Please try again."
    }
}

private suspend fun signInFirebaseWithGoogleIdToken(
    accountInfo: GoogleSignInAccountInfo
): Result<GoogleSignInAccountInfo> {
    return try {
        val firebaseCred = GoogleAuthProvider.getCredential(accountInfo.idToken, null)
        val authResult = withTimeoutOrNull(AUTH_OPERATION_TIMEOUT_MS) {
            FirebaseAuth.getInstance().signInWithCredential(firebaseCred).await()
        } ?: return Result.failure(
            IllegalStateException("Google Sign-In timed out while contacting Firebase. Please try again.")
        )
        val fbUser = authResult.user ?: FirebaseAuth.getInstance().currentUser
            ?: return Result.failure(
                IllegalStateException("Firebase authentication completed without an active user session.")
            )
        Result.success(accountInfo.withFirebaseUser(fbUser))
    } catch (e: CancellationException) {
        if (!coroutineContext.isActive) throw e
        Result.failure(e)
    } catch (t: Throwable) {
        Log.e(TAG, "Firebase signInWithCredential failed", t)
        Result.failure(IllegalStateException(mapFirebaseAuthError(t), t))
    }
}

fun attemptAutoSignIn(
    context: Context,
    credentialManager: CredentialManager,
    onAuthSuccess: (GoogleSignInAccountInfo) -> Unit,
    onUnauthenticated: () -> Unit,
    scope: CoroutineScope
): Job? {
    val existingUser = runCatching { FirebaseAuth.getInstance().currentUser }.getOrNull()
    if (existingUser != null && !existingUser.isAnonymous) {
        val info = firebaseUserToGoogleInfo(existingUser)
        if (info != null) {
            onAuthSuccess(info)
            return null
        }
    }

    val clientId = try {
        context.getString(R.string.default_web_client_id)
    } catch (_: Exception) {
        onUnauthenticated()
        return null
    }
    if (clientId.isBlank()) {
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
            val credResponse = withTimeoutOrNull(12_000L) {
                credentialManager.getCredential(activityContext, request)
            }
            val accountInfo = credResponse?.credential?.let(::extractGoogleAccountInfo)
            if (accountInfo == null) {
                onUnauthenticated()
                return@launch
            }
            signInFirebaseWithGoogleIdToken(accountInfo).fold(
                onSuccess = { firebaseAccount -> onAuthSuccess(firebaseAccount) },
                onFailure = { onUnauthenticated() }
            )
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
        onAuthError("Google Sign-In configuration missing: default_web_client_id not found.")
        return
    }
    if (clientId.isBlank()) {
        onAuthError("Google Sign-In configuration missing: server client ID is blank.")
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
            val signInOption = GetSignInWithGoogleOption.Builder(serverClientId = clientId).build()
            val primaryRequest = GetCredentialRequest.Builder()
                .addCredentialOption(signInOption)
                .build()

            val credential = try {
                withTimeoutOrNull(AUTH_OPERATION_TIMEOUT_MS) {
                    credentialManager.getCredential(activityContext, primaryRequest).credential
                } ?: run {
                    finishError("Google account selection timed out. Please try again.")
                    return@launch
                }
            } catch (e: GetCredentialCancellationException) {
                Log.i(TAG, "Google Sign-In cancelled by user: ${e.message}")
                finishCancelled()
                return@launch
            } catch (e: NoCredentialException) {
                Log.w(TAG, "GetSignInWithGoogleOption returned NoCredentialException; retrying with GetGoogleIdOption", e)
                val fallbackOption = GetGoogleIdOption.Builder()
                    .setFilterByAuthorizedAccounts(false)
                    .setServerClientId(clientId)
                    .setAutoSelectEnabled(false)
                    .build()
                val fallbackRequest = GetCredentialRequest.Builder()
                    .addCredentialOption(fallbackOption)
                    .build()
                try {
                    withTimeoutOrNull(AUTH_OPERATION_TIMEOUT_MS) {
                        credentialManager.getCredential(activityContext, fallbackRequest).credential
                    } ?: run {
                        finishError("Google account selection timed out. Please try again.")
                        return@launch
                    }
                } catch (_: GetCredentialCancellationException) {
                    finishCancelled()
                    return@launch
                } catch (_: NoCredentialException) {
                    finishError("No Google account found on this device. Add a Google account in device Settings and try again.")
                    return@launch
                } catch (fallbackErr: GetCredentialException) {
                    Log.e(TAG, "Fallback Google ID picker failed", fallbackErr)
                    finishError(
                        fallbackErr.localizedMessage?.takeIf { it.isNotBlank() }
                            ?: "Unable to open Google account picker. Please try again."
                    )
                    return@launch
                }
            } catch (e: GetCredentialInterruptedException) {
                Log.w(TAG, "Google Sign-In interrupted", e)
                finishError("Google Sign-In was interrupted. Please tap Continue with Google again.")
                return@launch
            } catch (e: GetCredentialException) {
                Log.e(TAG, "CredentialManager error: ${e.type} - ${e.message}", e)
                finishError(
                    e.localizedMessage?.takeIf { it.isNotBlank() }
                        ?: "Unable to complete Google Sign-In. Please check Play Services and internet connection."
                )
                return@launch
            }

            val tokenAccount = extractGoogleAccountInfo(credential)
            if (tokenAccount == null) {
                finishError("Google account did not return a valid ID token. Please try again.")
                return@launch
            }

            signInFirebaseWithGoogleIdToken(tokenAccount).fold(
                onSuccess = { firebaseAccount ->
                    finishSuccess(firebaseAccount)
                },
                onFailure = { authErr ->
                    if (authErr is CancellationException) {
                        finishCancelled()
                    } else {
                        finishError(authErr.localizedMessage ?: "Google Sign-In failed.")
                    }
                }
            )
        } catch (e: CancellationException) {
            finishCancelled()
            if (!coroutineContext.isActive) throw e
        } catch (t: Throwable) {
            Log.e(TAG, "Unexpected error during Google Sign-In", t)
            finishError(t.localizedMessage ?: "Unable to complete Google Sign-In. Please try again.")
        } finally {
            if (!dispatched.get()) {
                finishCancelled()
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
    scope.launch(Dispatchers.IO) {
        withContext(NonCancellable) {
            withTimeoutOrNull(2_000L) {
                try {
                    credentialManager.clearCredentialState(ClearCredentialStateRequest())
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to clear credential state: ${e.message}")
                }
            }
        }
        withContext(Dispatchers.Main) {
            onSignOutComplete()
        }
    }
}
