package com.example.ui.auth

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AlternateEmail
import androidx.compose.material.icons.filled.Cake
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.credentials.CredentialManager
import com.example.R
import com.example.data.ai.BanAppealAiEvaluation
import com.example.data.ai.SmartReplyRepository
import com.example.data.local.LocalAuthStore
import com.example.data.model.AuthFlowMode
import com.example.data.network.NetworkStatus
import com.example.data.repository.NomiChatRepository
import com.example.data.security.PasswordHasher
import com.example.data.security.PendingAuthCredentials
import com.example.data.websocket.NeonWebSocketManager
import com.example.ui.components.USERNAME_CHAR_REGEX
import com.example.ui.components.USERNAME_FORMAT_REGEX
import com.example.ui.components.UsernameValidationMessage
import com.example.ui.components.handleUsernameInput
import com.example.ui.components.sanitizeUsernameInput
import com.example.ui.screens.BanAppealSubmissionCard
import com.example.ui.theme.ErrorContainerLight
import com.example.ui.theme.ErrorRed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

private enum class AuthTab {
    SIGN_UP,
    LOGIN
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AuthScreen(
    initialErrorMessage: String? = null,
    initialIsLoginTab: Boolean = false,
    onDismissInitialError: () -> Unit = {},
    onSavePreferredIdentity: suspend (
        displayName: String,
        username: String,
        dob: String,
        authFlowMode: AuthFlowMode,
        returningIdentifier: String
    ) -> Unit,
    onDirectAuthSuccess: suspend (
        userId: String,
        username: String,
        displayName: String,
        dob: String,
        authFlowMode: AuthFlowMode
    ) -> Unit = { _, _, _, _, _ -> },
    onGoogleAuthSuccess: suspend (GoogleSignInAccountInfo) -> String? = { null },
    onAuthSuccess: () -> Unit,
    networkStatus: NetworkStatus = NetworkStatus(),
    onCustomGoogleSignIn: (
        (
            onSuccess: (GoogleSignInAccountInfo) -> Unit,
            onError: (String) -> Unit,
            onCancelled: () -> Unit
        ) -> Unit
    )? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val localAuthStore = remember(context) { LocalAuthStore(context.applicationContext) }
    val wsManager = remember(context) { NeonWebSocketManager.getInstance(context.applicationContext) }
    val credentialManager = remember(context) { CredentialManager.create(context) }
    val smartReplyRepository = remember { SmartReplyRepository() }

    var activeTab by remember(initialIsLoginTab) {
        mutableStateOf(if (initialIsLoginTab) AuthTab.LOGIN else AuthTab.SIGN_UP)
    }
    var displayName by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var dob by remember { mutableStateOf("") }
    var signupPassword by remember { mutableStateOf("") }
    var signupRePassword by remember { mutableStateOf("") }
    var showSignupPassword by remember { mutableStateOf(false) }
    var showSignupRePassword by remember { mutableStateOf(false) }

    var loginIdentifier by remember { mutableStateOf("") }
    var loginPassword by remember { mutableStateOf("") }
    var showLoginPassword by remember { mutableStateOf(false) }

    var isLoading by remember { mutableStateOf(false) }
    var isGoogleLoading by remember { mutableStateOf(false) }
    val isAuthBusy = isLoading || isGoogleLoading
    var errorMessage by remember(initialErrorMessage) { mutableStateOf(initialErrorMessage) }
    var showDatePicker by remember { mutableStateOf(false) }
    var signUpInvalidCharWarning by remember { mutableStateOf(false) }
    var signUpShakeCount by remember { mutableIntStateOf(0) }
    var loginInvalidCharWarning by remember { mutableStateOf(false) }
    var loginShakeCount by remember { mutableIntStateOf(0) }

    var bannedAppealUsername by remember { mutableStateOf<String?>(null) }
    var bannedAppealUserId by remember { mutableStateOf<String?>(null) }
    var bannedAppealDisplayName by remember { mutableStateOf("") }
    var isSubmittingAppeal by remember { mutableStateOf(false) }
    var appealError by remember { mutableStateOf<String?>(null) }
    var submittedAppealEval by remember { mutableStateOf<BanAppealAiEvaluation?>(null) }

    fun clearError() {
        if (errorMessage != null) {
            errorMessage = null
            onDismissInitialError()
        }
        bannedAppealUsername = null
        bannedAppealUserId = null
        bannedAppealDisplayName = ""
        appealError = null
        submittedAppealEval = null
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFFEEF2F0))
    ) {
        // Clean Green Header (No Dark Banner)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    brush = Brush.linearGradient(
                        colors = listOf(Color(0xFF0D5C36), Color(0xFF16A35B))
                    )
                )
                .statusBarsPadding()
                .padding(horizontal = 20.dp, vertical = 18.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "Neon Chat",
                fontSize = 25.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.4.sp,
                color = Color.White
            )
        }

        // Dead-center authentication card (vertically and horizontally balanced)
        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .navigationBarsPadding()
        ) {
            val viewportHeight = maxHeight
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .imePadding(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = viewportHeight)
                        .padding(horizontal = 16.dp, vertical = 20.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .widthIn(max = 400.dp),
                        shape = RoundedCornerShape(26.dp),
                        color = Color(0xFFF4F7F5),
                        shadowElevation = 12.dp,
                        border = BorderStroke(1.dp, Color.White)
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 22.dp)
                        ) {
                            // Tab Switcher (Sign Up / Returning Login)
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = Color(0xFFE9EFEC),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(bottom = 18.dp)
                            ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(4.dp)
                    ) {
                        AuthTabButton(
                            label = "Sign Up",
                            selected = activeTab == AuthTab.SIGN_UP,
                            enabled = !isAuthBusy,
                            modifier = Modifier.weight(1f),
                            testTag = "auth_tab_signup",
                            onClick = {
                                if (!isAuthBusy) {
                                    activeTab = AuthTab.SIGN_UP
                                    PendingAuthCredentials.clear()
                                    clearError()
                                }
                            }
                        )
                        AuthTabButton(
                            label = "Returning Login",
                            selected = activeTab == AuthTab.LOGIN,
                            enabled = !isAuthBusy,
                            modifier = Modifier.weight(1f),
                            testTag = "auth_tab_login",
                            onClick = {
                                if (!isAuthBusy) {
                                    activeTab = AuthTab.LOGIN
                                    PendingAuthCredentials.clear()
                                    clearError()
                                }
                            }
                        )
                    }
                }

                if (activeTab == AuthTab.SIGN_UP) {
                    NeonAuthInputField(
                        value = displayName,
                        onValueChange = {
                            displayName = it
                            clearError()
                        },
                        placeholder = "Full Name",
                        leadingIcon = Icons.Default.Person,
                        enabled = !isAuthBusy,
                        testTag = "auth_display_name_input"
                    )
                    Spacer(modifier = Modifier.height(12.dp))

                    val cleanSignUpUser = username.removePrefix("@")
                    val isSignUpUserLengthValid = cleanSignUpUser.length in 2..40
                    val isSignUpUserFormatValid = cleanSignUpUser.matches(USERNAME_CHAR_REGEX)
                    val hasSignUpUsernameError = errorMessage != null && (errorMessage!!.contains("username", ignoreCase = true) || errorMessage!!.contains("taken", ignoreCase = true))
                    val isSignUpUserValid = cleanSignUpUser.isNotEmpty() && isSignUpUserLengthValid && isSignUpUserFormatValid && !hasSignUpUsernameError && !signUpInvalidCharWarning
                    val isSignUpUserInvalid = hasSignUpUsernameError || signUpInvalidCharWarning || (cleanSignUpUser.isNotEmpty() && (!isSignUpUserLengthValid || !isSignUpUserFormatValid))

                    NeonAuthInputField(
                        value = username,
                        onValueChange = { raw ->
                            val sanitized = handleUsernameInput(raw = raw, maxLength = 40)
                            username = sanitized.value
                            signUpInvalidCharWarning = sanitized.hadDisallowedInput
                            if (sanitized.hadDisallowedInput) {
                                signUpShakeCount++
                            }
                            clearError()
                        },
                        placeholder = "Username (Unique)",
                        leadingIcon = Icons.Default.AlternateEmail,
                        enabled = !isAuthBusy,
                        trailingIcon = {
                            if (isSignUpUserValid) {
                                Icon(
                                    imageVector = Icons.Default.CheckCircle,
                                    contentDescription = "Valid username",
                                    tint = Color(0xFF117A43),
                                    modifier = Modifier.size(20.dp)
                                )
                            } else if (isSignUpUserInvalid && (cleanSignUpUser.isNotEmpty() || signUpInvalidCharWarning)) {
                                Icon(
                                    imageVector = Icons.Default.Cancel,
                                    contentDescription = "Invalid username",
                                    tint = ErrorRed,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        },
                        testTag = "auth_username_input"
                    )

                    val signUpUserMsg: String? = when {
                        signUpInvalidCharWarning -> "Forbidden symbols detected! Alphanumeric only."
                        cleanSignUpUser.isNotEmpty() && !isSignUpUserLengthValid -> "Username must be 2–40 characters"
                        cleanSignUpUser.isNotEmpty() && !isSignUpUserFormatValid -> "Forbidden symbols detected!"
                        else -> null
                    }
                    if (signUpUserMsg != null) {
                        Spacer(modifier = Modifier.height(6.dp))
                        UsernameValidationMessage(
                            message = signUpUserMsg,
                            isError = true,
                            isSuccess = false,
                            shakeTrigger = signUpShakeCount,
                            testTag = "username_message",
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    Spacer(modifier = Modifier.height(12.dp))

                    NeonAuthInputField(
                        value = dob,
                        onValueChange = {
                            dob = it.filter { ch -> ch.isDigit() || ch == '-' || ch == '/' }.take(12)
                            clearError()
                        },
                        placeholder = "Date of Birth",
                        leadingIcon = Icons.Default.Cake,
                        enabled = !isAuthBusy,
                        trailingIcon = {
                            IconButton(
                                onClick = { if (!isAuthBusy) showDatePicker = true },
                                enabled = !isAuthBusy,
                                modifier = Modifier.testTag("auth_dob_picker_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Default.DateRange,
                                    contentDescription = "Pick Date of Birth",
                                    tint = Color(0xFF117A43),
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        },
                        testTag = "auth_dob_input"
                    )
                    Spacer(modifier = Modifier.height(12.dp))

                    NeonAuthInputField(
                        value = signupPassword,
                        onValueChange = {
                            signupPassword = it
                            clearError()
                        },
                        placeholder = "Password",
                        leadingIcon = Icons.Default.Lock,
                        isPassword = !showSignupPassword,
                        enabled = !isAuthBusy,
                        trailingIcon = {
                            IconButton(
                                onClick = { showSignupPassword = !showSignupPassword },
                                modifier = Modifier.testTag("auth_signup_password_toggle")
                            ) {
                                Icon(
                                    imageVector = if (showSignupPassword) Icons.Default.Visibility else Icons.Default.VisibilityOff,
                                    contentDescription = "Toggle password visibility",
                                    tint = Color(0xFF117A43),
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        },
                        testTag = "auth_signup_password_input"
                    )
                    Spacer(modifier = Modifier.height(12.dp))

                    NeonAuthInputField(
                        value = signupRePassword,
                        onValueChange = {
                            signupRePassword = it
                            clearError()
                        },
                        placeholder = "Re-enter Password",
                        leadingIcon = Icons.Default.Lock,
                        isPassword = !showSignupRePassword,
                        enabled = !isAuthBusy,
                        trailingIcon = {
                            IconButton(
                                onClick = { showSignupRePassword = !showSignupRePassword },
                                modifier = Modifier.testTag("auth_signup_repassword_toggle")
                            ) {
                                Icon(
                                    imageVector = if (showSignupRePassword) Icons.Default.Visibility else Icons.Default.VisibilityOff,
                                    contentDescription = "Toggle re-enter password visibility",
                                    tint = Color(0xFF117A43),
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        },
                        testTag = "auth_signup_repassword_input"
                    )
                    Spacer(modifier = Modifier.height(14.dp))
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("auth_login_box")
                    ) {
                        Text(
                            text = "Username",
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = Color(0xFF2B332F),
                            modifier = Modifier.padding(bottom = 6.dp)
                        )
                        NeonAuthInputField(
                            value = loginIdentifier,
                            onValueChange = { raw ->
                                val sanitized = sanitizeUsernameInput(
                                    raw = raw,
                                    maxLength = 40,
                                    allowLeadingAt = true,
                                    forceLowercase = true
                                )
                                loginIdentifier = sanitized.value
                                loginInvalidCharWarning = sanitized.hadDisallowedInput
                                clearError()
                            },
                            placeholder = "Enter your username",
                            leadingIcon = Icons.Default.AlternateEmail,
                            enabled = !isAuthBusy,
                            testTag = "auth_login_identifier_input"
                        )
                        Spacer(modifier = Modifier.height(16.dp))

                        Text(
                            text = "Password",
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = Color(0xFF2B332F),
                            modifier = Modifier.padding(bottom = 6.dp)
                        )
                        NeonAuthInputField(
                            value = loginPassword,
                            onValueChange = {
                                loginPassword = it
                                clearError()
                            },
                            placeholder = "Enter your password",
                            leadingIcon = Icons.Default.Lock,
                            isPassword = !showLoginPassword,
                            enabled = !isAuthBusy,
                            trailingIcon = {
                                IconButton(
                                    onClick = { showLoginPassword = !showLoginPassword },
                                    modifier = Modifier.testTag("auth_login_password_toggle")
                                ) {
                                    Icon(
                                        imageVector = if (showLoginPassword) Icons.Default.Visibility else Icons.Default.VisibilityOff,
                                        contentDescription = "Toggle login password visibility",
                                        tint = Color(0xFF117A43),
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            },
                            testTag = "auth_login_password_input"
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                    }
                }

                    val showBanner = errorMessage != null &&
                        !errorMessage.orEmpty().contains("PERMISSION_DENIED", ignoreCase = true) &&
                        !errorMessage.orEmpty().contains("Missing or insufficient permissions", ignoreCase = true)

                    if (showBanner) {
                        Surface(
                            color = ErrorContainerLight,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.2.dp, ErrorRed.copy(alpha = 0.7f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("auth_error_banner")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 11.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.ErrorOutline,
                                    contentDescription = "Error",
                                    tint = ErrorRed,
                                    modifier = Modifier.size(20.dp)
                                )
                                Text(
                                    text = errorMessage.orEmpty(),
                                    color = ErrorRed,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }

                    if (bannedAppealUsername != null) {
                        val appealHandle = bannedAppealUsername.orEmpty()
                        BanAppealSubmissionCard(
                            username = appealHandle,
                            isSubmitting = isSubmittingAppeal,
                            errorMessage = appealError,
                            submittedEvaluation = submittedAppealEval,
                            onClearError = { appealError = null },
                            onSubmitAppeal = { appealText ->
                                val cleanAppeal = appealText.trim().take(500)
                                val resolvedHandle = appealHandle
                                if (cleanAppeal.isBlank()) {
                                    appealError = "Please explain why your account should be restored."
                                    return@BanAppealSubmissionCard
                                }
                                isSubmittingAppeal = true
                                appealError = null
                                scope.launch {
                                    try {
                                        val aiResult = smartReplyRepository.evaluateBanAppeal(
                                            username = resolvedHandle,
                                            displayName = bannedAppealDisplayName.ifBlank { resolvedHandle },
                                            banReason = "Account moderation ban",
                                            reportCount = 0L,
                                            appealText = cleanAppeal
                                        )
                                        val evaluation = aiResult.getOrElse { err ->
                                            appealError = err.localizedMessage ?: "Unable to evaluate appeal right now."
                                            return@launch
                                        }
                                        val targetUid = bannedAppealUserId?.takeIf { it.startsWith("usr_") }
                                            ?: NomiChatRepository.resolveAccountUidByUsername(localAuthStore, resolvedHandle)?.first
                                            ?: PasswordHasher.generateUsernameUid()

                                        NomiChatRepository.submitBannedAppeal(
                                            store = localAuthStore,
                                            wsManager = wsManager,
                                            userId = targetUid,
                                            username = resolvedHandle,
                                            displayName = bannedAppealDisplayName.ifBlank { resolvedHandle },
                                            appealMessage = cleanAppeal,
                                            aiRecommendation = evaluation.recommendation,
                                            aiRiskLevel = evaluation.riskLevel,
                                            aiAnalysis = evaluation.summary,
                                            aiPrompt = evaluation.adminPrompt
                                        ).onSuccess {
                                            submittedAppealEval = evaluation
                                        }.onFailure { err ->
                                            appealError = err.localizedMessage ?: "Failed to submit appeal."
                                        }
                                    } finally {
                                        isSubmittingAppeal = false
                                    }
                                }
                            }
                        )
                    }

                    Spacer(modifier = Modifier.height(4.dp))

                    val submitShape = RoundedCornerShape(14.dp)
                    val submitBackgroundBrush = if (activeTab == AuthTab.SIGN_UP) {
                        Brush.horizontalGradient(
                            colors = listOf(Color(0xFF0D5C36), Color(0xFF16A35B), Color(0xFF1DB954))
                        )
                    } else {
                        SolidColor(Color(0xFF1DB954))
                    }

                    Button(
                        onClick = {
                            if (isAuthBusy) return@Button
                            if (activeTab == AuthTab.SIGN_UP) {
                                val cleanName = displayName.trim()
                                val cleanUser = NomiChatRepository.normalizeUsername(username)
                                val cleanDob = dob.trim()
                                if (cleanName.isEmpty() || cleanUser.isEmpty() || cleanDob.isEmpty() ||
                                    signupPassword.isEmpty() || signupRePassword.isEmpty()
                                ) {
                                    errorMessage = "Please fill in all fields."
                                    return@Button
                                }
                                if (signupPassword.length < 6) {
                                    errorMessage = "Password must be at least 6 characters."
                                    return@Button
                                }
                                if (signupPassword != signupRePassword) {
                                    errorMessage = "Passwords do not match."
                                    return@Button
                                }
                                if (cleanUser.length < 2) {
                                    errorMessage = "Username must be at least 2 characters."
                                    signUpShakeCount++
                                    return@Button
                                }
                                if (!USERNAME_FORMAT_REGEX.matches(cleanUser)) {
                                    errorMessage = "Username cannot contain spaces or special characters."
                                    signUpShakeCount++
                                    return@Button
                                }
                                clearError()
                                isLoading = true
                                scope.launch {
                                    try {
                                        val outcome = withTimeoutOrNull(20_000L) {
                                            NomiChatRepository.signUpUsernameAccount(
                                                store = localAuthStore,
                                                wsManager = wsManager,
                                                fullName = cleanName,
                                                usernameInput = cleanUser,
                                                dob = cleanDob,
                                                password = signupPassword,
                                                rePassword = signupRePassword
                                            )
                                        }
                                        if (outcome == null) {
                                            errorMessage = "Sign up timed out. Please try again."
                                            return@launch
                                        }
                                        when (outcome) {
                                            is NomiChatRepository.UsernameAuthResult.Success -> {
                                                PendingAuthCredentials.clear()
                                                onDirectAuthSuccess(
                                                    outcome.userId,
                                                    outcome.username,
                                                    outcome.displayName,
                                                    outcome.dob,
                                                    AuthFlowMode.SIGN_UP
                                                )
                                            }
                                            is NomiChatRepository.UsernameAuthResult.Banned -> {
                                                errorMessage = outcome.message
                                                bannedAppealUsername = outcome.username
                                                bannedAppealUserId = outcome.userId
                                                bannedAppealDisplayName = outcome.displayName
                                            }
                                            is NomiChatRepository.UsernameAuthResult.Error -> {
                                                val msg = outcome.message
                                                if (msg.contains("PERMISSION_DENIED", ignoreCase = true) ||
                                                    msg.contains("Missing or insufficient permissions", ignoreCase = true)
                                                ) {
                                                    val fallbackUid = PasswordHasher.generateUsernameUid()
                                                    when (val localRes = localAuthStore.signUpUser(cleanName, cleanUser, cleanDob, signupPassword, uid = fallbackUid)) {
                                                        is com.example.data.local.LocalAuthOutcome.Success -> {
                                                            PendingAuthCredentials.clear()
                                                            onDirectAuthSuccess(
                                                                fallbackUid,
                                                                cleanUser,
                                                                cleanName,
                                                                cleanDob,
                                                                AuthFlowMode.SIGN_UP
                                                            )
                                                        }
                                                        is com.example.data.local.LocalAuthOutcome.Banned -> {
                                                            errorMessage = localRes.message
                                                        }
                                                        is com.example.data.local.LocalAuthOutcome.Error -> {
                                                            errorMessage = localRes.message
                                                        }
                                                    }
                                                } else if (msg.contains("already taken", ignoreCase = true) ||
                                                    msg.contains("already exists", ignoreCase = true)
                                                ) {
                                                    errorMessage = "$msg Please switch to Returning Login."
                                                } else {
                                                    errorMessage = msg
                                                }
                                            }
                                        }
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        errorMessage = e.localizedMessage ?: "Unable to create account right now. Please try again."
                                    } finally {
                                        isLoading = false
                                    }
                                }
                            } else {
                                val cleanUser = NomiChatRepository.normalizeUsername(loginIdentifier)
                                if (cleanUser.isEmpty() || loginPassword.isEmpty()) {
                                    errorMessage = "Please enter both username and password."
                                    return@Button
                                }
                                if (cleanUser.length < 2) {
                                    errorMessage = "Username must be at least 2 characters."
                                    loginShakeCount++
                                    return@Button
                                }
                                if (!USERNAME_FORMAT_REGEX.matches(cleanUser)) {
                                    errorMessage = "Username cannot contain spaces or special characters."
                                    loginShakeCount++
                                    return@Button
                                }
                                clearError()
                                isLoading = true
                                scope.launch {
                                    try {
                                        val outcome = withTimeoutOrNull(20_000L) {
                                            NomiChatRepository.loginUsernameAccount(
                                                store = localAuthStore,
                                                wsManager = wsManager,
                                                usernameInput = cleanUser,
                                                password = loginPassword
                                            )
                                        }
                                        if (outcome == null) {
                                            errorMessage = "Login timed out. Please try again."
                                            return@launch
                                        }
                                        when (val result = outcome) {
                                            is NomiChatRepository.UsernameAuthResult.Success -> {
                                                PendingAuthCredentials.clear()
                                                onDirectAuthSuccess(
                                                    result.userId,
                                                    result.username,
                                                    result.displayName,
                                                    result.dob,
                                                    AuthFlowMode.RETURNING_LOGIN
                                                )
                                            }
                                            is NomiChatRepository.UsernameAuthResult.Banned -> {
                                                errorMessage = result.message
                                                bannedAppealUsername = result.username
                                                bannedAppealUserId = result.userId
                                                bannedAppealDisplayName = result.displayName
                                            }
                                            is NomiChatRepository.UsernameAuthResult.Error -> {
                                                errorMessage = result.message
                                            }
                                        }
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        errorMessage = e.localizedMessage ?: "Unable to log in."
                                    } finally {
                                        isLoading = false
                                    }
                                }
                            }
                        },
                        enabled = !isLoading && !isGoogleLoading,
                        shape = submitShape,
                        colors = ButtonDefaults.buttonColors(containerColor = Color.Transparent),
                        elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp)
                            .clip(submitShape)
                            .background(brush = submitBackgroundBrush, shape = submitShape)
                            .testTag(if (activeTab == AuthTab.SIGN_UP) "auth_signup_button" else "auth_login_button")
                    ) {
                        if (isLoading) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(22.dp),
                                color = Color.White,
                                strokeWidth = 2.5.dp
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(
                                text = stringResource(R.string.signing_in),
                                fontWeight = FontWeight.SemiBold,
                                color = Color.White,
                                fontSize = 15.5.sp
                            )
                        } else {
                            Text(
                                text = if (activeTab == AuthTab.SIGN_UP) "Continue to Neon Chat" else "Log In",
                                fontWeight = FontWeight.SemiBold,
                                color = Color.White,
                                fontSize = 15.5.sp
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        HorizontalDivider(
                            modifier = Modifier.weight(1f),
                            thickness = 1.dp,
                            color = Color(0xFFD4DDD8)
                        )
                        Text(
                            text = "or",
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = Color(0xFF5B6660),
                            modifier = Modifier.padding(horizontal = 12.dp)
                        )
                        HorizontalDivider(
                            modifier = Modifier.weight(1f),
                            thickness = 1.dp,
                            color = Color(0xFFD4DDD8)
                        )
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    OutlinedButton(
                        onClick = {
                            if (isAuthBusy) return@OutlinedButton
                            clearError()
                            isGoogleLoading = true
                            val handleGoogleSuccess: (GoogleSignInAccountInfo) -> Unit = { accountInfo ->
                                scope.launch {
                                    try {
                                        var callbackTimedOut = true
                                        var err: String? = null
                                        withTimeoutOrNull(20_000L) {
                                            err = onGoogleAuthSuccess(accountInfo)
                                            callbackTimedOut = false
                                        }
                                        if (callbackTimedOut) {
                                            errorMessage = "Sign-in took too long. Please try again."
                                        } else if (!err.isNullOrBlank()) {
                                            errorMessage = err
                                        } else {
                                            onAuthSuccess()
                                        }
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        errorMessage = e.localizedMessage ?: "Google Sign-In failed."
                                    } finally {
                                        isGoogleLoading = false
                                    }
                                }
                            }
                            val handleGoogleError: (String) -> Unit = { msg ->
                                isGoogleLoading = false
                                errorMessage = msg
                            }
                            val handleGoogleCancelled: () -> Unit = {
                                isGoogleLoading = false
                            }
                            if (onCustomGoogleSignIn != null) {
                                onCustomGoogleSignIn(
                                    handleGoogleSuccess,
                                    handleGoogleError,
                                    handleGoogleCancelled
                                )
                            } else {
                                onGoogleSignInClicked(
                                    context = context,
                                    credentialManager = credentialManager,
                                    onAuthSuccess = handleGoogleSuccess,
                                    onAuthError = handleGoogleError,
                                    onAuthCancelled = handleGoogleCancelled,
                                    scope = scope
                                )
                            }
                        },
                        enabled = !isLoading && !isGoogleLoading,
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = Color.White,
                            contentColor = Color(0xFF1E2421)
                        ),
                        border = BorderStroke(1.5.dp, Color(0xFFD4DDD8)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp)
                            .testTag("auth_google_button")
                    ) {
                        if (isGoogleLoading) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                color = Color(0xFF117A43),
                                strokeWidth = 2.2.dp
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(
                                text = stringResource(R.string.signing_in),
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color(0xFF1E2421)
                            )
                        } else {
                            GoogleGLogoIcon(modifier = Modifier.size(20.dp))
                            Spacer(modifier = Modifier.width(12.dp))
                            Text(
                                text = "Continue with Google",
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color(0xFF1E2421)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = Color(0xFFEAF3EE),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Lock,
                                contentDescription = null,
                                tint = Color(0xFF0E5A36),
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = "Instant @username account access, real-time WebSocket messaging & offline auto-queue sync (${networkStatus.transportLabel}).",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFF2B332F),
                                fontSize = 12.sp,
                                lineHeight = 16.5.sp,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                        }
                    }
                }
            }
        }

        if (showDatePicker) {
            val datePickerState = rememberDatePickerState()
            DatePickerDialog(
                onDismissRequest = { showDatePicker = false },
                confirmButton = {
                    TextButton(
                        onClick = {
                            val millis = datePickerState.selectedDateMillis
                            if (millis != null) {
                                val formatter = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
                                    timeZone = TimeZone.getTimeZone("UTC")
                                }
                                dob = formatter.format(Date(millis))
                                clearError()
                            }
                            showDatePicker = false
                        }
                    ) {
                        Text(stringResource(R.string.save), color = Color(0xFF0E5A36))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showDatePicker = false }) {
                        Text(stringResource(R.string.cancel))
                    }
                }
            ) {
                DatePicker(state = datePickerState)
            }
        }
    }
}

@Composable
private fun GoogleGLogoIcon(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val strokeWidth = size.minDimension * 0.21f
        val inset = strokeWidth / 2f
        val arcSize = Size(size.width - strokeWidth, size.height - strokeWidth)
        val topLeft = Offset(inset, inset)
        val stroke = Stroke(width = strokeWidth, cap = StrokeCap.Butt)

        drawArc(
            color = Color(0xFFEA4335),
            startAngle = 215f,
            sweepAngle = 105f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = stroke
        )
        drawArc(
            color = Color(0xFFFBBC05),
            startAngle = 142f,
            sweepAngle = 76f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = stroke
        )
        drawArc(
            color = Color(0xFF34A853),
            startAngle = 42f,
            sweepAngle = 103f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = stroke
        )
        drawArc(
            color = Color(0xFF4285F4),
            startAngle = -4f,
            sweepAngle = 49f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = stroke
        )
        drawLine(
            color = Color(0xFF4285F4),
            start = Offset(size.width * 0.50f, size.height * 0.50f),
            end = Offset(size.width - inset * 0.25f, size.height * 0.50f),
            strokeWidth = strokeWidth,
            cap = StrokeCap.Butt
        )
    }
}

@Composable
private fun AuthTabButton(
    label: String,
    selected: Boolean,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    testTag: String,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(11.dp),
        color = if (selected) Color(0xFF0E5A36) else Color.Transparent,
        shadowElevation = if (selected) 4.dp else 0.dp,
        modifier = modifier
            .height(44.dp)
            .clip(RoundedCornerShape(11.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .testTag(testTag)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 10.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = label,
                fontSize = 14.5.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = when {
                    selected -> Color.White
                    enabled -> Color(0xFF5B6660)
                    else -> Color(0xFF9AA39E)
                },
                maxLines = 1
            )
        }
    }
}

@Composable
private fun NeonAuthInputField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    leadingIcon: ImageVector,
    isPassword: Boolean = false,
    enabled: Boolean = true,
    trailingIcon: @Composable (() -> Unit)? = null,
    testTag: String
) {
    var isFocused by remember { mutableStateOf(false) }
    val borderColor = if (isFocused) Color(0xFF159954) else Color(0xFFD4DDD8)

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = if (enabled) Color(0xFFF4F7F5) else Color(0xFFEAEEEC),
        border = BorderStroke(1.5.dp, borderColor),
        modifier = Modifier
            .fillMaxWidth()
            .height(50.dp)
            .testTag(testTag)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = leadingIcon,
                contentDescription = null,
                tint = Color(0xFF117A43),
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(12.dp))

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.CenterStart
            ) {
                if (value.isEmpty()) {
                    Text(
                        text = placeholder,
                        fontSize = 14.5.sp,
                        color = Color(0xFF77827C)
                    )
                }
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    enabled = enabled,
                    singleLine = true,
                    textStyle = TextStyle(
                        fontSize = 14.5.sp,
                        color = Color(0xFF1E2421),
                        fontWeight = FontWeight.Normal
                    ),
                    cursorBrush = SolidColor(Color(0xFF159954)),
                    visualTransformation = if (isPassword) PasswordVisualTransformation() else VisualTransformation.None,
                    modifier = Modifier
                        .fillMaxWidth()
                        .onFocusChanged { isFocused = it.isFocused }
                )
            }

            if (trailingIcon != null) {
                Box(contentAlignment = Alignment.Center) {
                    trailingIcon()
                }
            }
        }
    }
}
