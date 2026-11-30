package com.example.ui.screens

import android.content.Context
import android.media.AudioManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.VideocamOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.example.ui.components.AvatarCircle
import kotlinx.coroutines.delay
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.R
import com.example.webrtc.CallMediaType
import com.example.webrtc.CallPhase
import com.example.webrtc.CallSessionState
import com.example.webrtc.WebRtcCallCoordinator
import org.webrtc.SurfaceViewRenderer

private val CallBgDark = Color(0xFF0D1B13)
private val CallBgLight = Color(0xFF11261B)
private val CallPanelDark = Color(0xFF162E21).copy(alpha = 0.94f)
private val CallPanelLight = Color(0xFF1E3A2B).copy(alpha = 0.94f)
private val CallSubtleText = Color(0xFF94A3B8)
private val CallEndRed = Color(0xFFEF4444)
private val CallAcceptGreen = Color(0xFF22C55E)
private val MintOnlineGlow = Color(0xFF34D399)

@Composable
fun WebRtcCallScreenOverlay(
    callCoordinator: WebRtcCallCoordinator,
    callState: CallSessionState
) {
    if (!callState.isActive && callState.phase != CallPhase.IDLE) return
    if (!callState.isActive) return

    val context = LocalContext.current
    var elapsedSec by remember(callState.callId) { mutableLongStateOf(0L) }

    LaunchedEffect(callState.callId, callState.phase) {
        if (callState.phase == CallPhase.CONNECTED) {
            while (true) {
                delay(1000L)
                elapsedSec += 1L
            }
        } else {
            elapsedSec = 0L
        }
    }

    if (callState.isMinimized) {
        MinimizedCallPill(
            callState = callState,
            elapsedSec = elapsedSec,
            onExpand = { callCoordinator.setMinimized(false) },
            onEndCall = { callCoordinator.endActiveCall() }
        )
        return
    }

    Dialog(
        onDismissRequest = { callCoordinator.setMinimized(true) },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = CallBgDark
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                // Background video renderer if remote video is active
                if (callState.isRemoteVideoEnabled && callCoordinator.eglBaseContext != null) {
                    AndroidView(
                        factory = { ctx ->
                            SurfaceViewRenderer(ctx).apply {
                                callCoordinator.attachRemoteRenderer(this)
                            }
                        },
                        modifier = Modifier.fillMaxSize(),
                        update = { renderer ->
                            callCoordinator.attachRemoteRenderer(renderer)
                        }
                    )
                } else {
                    // Gradient background for voice or camera off
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                Brush.verticalGradient(
                                    listOf(CallBgDark, CallBgLight, Color(0xFF07110C))
                                )
                            )
                    )
                }

                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .statusBarsPadding()
                        .navigationBarsPadding()
                        .padding(horizontal = 20.dp, vertical = 20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.SpaceBetween
                ) {
                    // Top Bar
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(
                            onClick = { callCoordinator.setMinimized(true) }
                        ) {
                            Icon(
                                imageVector = Icons.Default.Fullscreen,
                                contentDescription = "Minimize call",
                                tint = Color.White
                            )
                        }
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = if (callState.mediaType == CallMediaType.VIDEO) "Encrypted Video Call" else "Encrypted Voice Call",
                                style = MaterialTheme.typography.labelMedium,
                                color = CallSubtleText
                            )
                            Text(
                                text = when (callState.phase) {
                                    CallPhase.OUTGOING_RINGING -> "Ringing…"
                                    CallPhase.INCOMING_RINGING -> "Incoming call…"
                                    CallPhase.CONNECTING -> "Connecting…"
                                    CallPhase.CONNECTED -> formatDurationTimer(elapsedSec)
                                    else -> "Call active"
                                },
                                style = MaterialTheme.typography.titleMedium,
                                color = MintOnlineGlow,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        Spacer(modifier = Modifier.size(48.dp))
                    }

                    // Middle Section: Local Video PiP or Large Avatar
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        contentAlignment = Alignment.Center
                    ) {
                        if (callState.phase == CallPhase.INCOMING_RINGING) {
                            IncomingRingingCard(
                                callState = callState,
                                onAccept = { callCoordinator.acceptIncomingCall() },
                                onDecline = { callCoordinator.declineIncomingCall() }
                            )
                        } else if (!callState.isRemoteVideoEnabled) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(16.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(172.dp)
                                        .clip(CircleShape)
                                        .background(Color.White.copy(alpha = 0.08f)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    AvatarCircle(
                                        name = callState.peerName,
                                        photoData = callState.peerPhotoData,
                                        size = 160.dp,
                                        borderColor = Color.White.copy(alpha = 0.2f)
                                    )
                                }
                                Text(
                                    text = callState.peerName,
                                    fontSize = 26.sp,
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold
                                )
                                if (callState.peerUsername.isNotBlank()) {
                                    Text(
                                        text = "@${callState.peerUsername}",
                                        fontSize = 14.sp,
                                        color = CallSubtleText
                                    )
                                }
                                if (callState.statusNote.isNotBlank()) {
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = Color.White.copy(alpha = 0.12f)
                                    ) {
                                        Text(
                                            text = callState.statusNote,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = Color.White,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                                        )
                                    }
                                }
                            }
                        }

                        // Local Video PiP overlay (bottom right) when local video is enabled
                        if (callState.isLocalVideoEnabled && callCoordinator.eglBaseContext != null) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(8.dp)
                                    .size(110.dp, 160.dp)
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(Color.Black)
                            ) {
                                AndroidView(
                                    factory = { ctx ->
                                        SurfaceViewRenderer(ctx).apply {
                                            callCoordinator.attachLocalRenderer(this)
                                        }
                                    },
                                    modifier = Modifier.fillMaxSize(),
                                    update = { renderer ->
                                        callCoordinator.attachLocalRenderer(renderer)
                                    }
                                )
                            }
                        }
                    }

                    // Bottom Control Panel
                    if (callState.phase != CallPhase.INCOMING_RINGING) {
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .widthIn(max = 520.dp),
                            shape = RoundedCornerShape(24.dp),
                            color = CallPanelDark,
                            tonalElevation = 8.dp
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    CallControlButton(
                                        icon = Icons.Default.VolumeUp,
                                        label = "Speaker",
                                        isActive = callState.isSpeakerOn,
                                        testTag = "call_speaker_btn",
                                        modifier = Modifier.weight(1f),
                                        onClick = { callCoordinator.toggleSpeakerphone() }
                                    )
                                    CallControlButton(
                                        icon = if (callState.isLocalVideoEnabled) Icons.Default.Videocam else Icons.Default.VideocamOff,
                                        label = "Video",
                                        isActive = callState.isLocalVideoEnabled,
                                        testTag = "call_video_btn",
                                        modifier = Modifier.weight(1f),
                                        onClick = { callCoordinator.toggleLocalVideo() }
                                    )
                                    CallControlButton(
                                        icon = if (callState.isMicMuted) Icons.Default.MicOff else Icons.Default.Mic,
                                        label = "Mute",
                                        isActive = callState.isMicMuted,
                                        testTag = "call_mute_btn",
                                        modifier = Modifier.weight(1f),
                                        onClick = { callCoordinator.toggleMicMute() }
                                    )
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    if (callState.isLocalVideoEnabled) {
                                        CallControlButton(
                                            icon = Icons.Default.Cameraswitch,
                                            label = "Flip",
                                            isActive = false,
                                            testTag = "call_flip_btn",
                                            modifier = Modifier.weight(1f),
                                            onClick = { callCoordinator.switchCamera() }
                                        )
                                    }
                                    CallControlButton(
                                        icon = Icons.Default.CallEnd,
                                        label = "End",
                                        isActive = false,
                                        isDanger = true,
                                        testTag = "call_end_btn",
                                        modifier = Modifier.weight(if (callState.isLocalVideoEnabled) 2f else 1f),
                                        onClick = { callCoordinator.endActiveCall() }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun IncomingRingingCard(
    callState: CallSessionState,
    onAccept: () -> Unit,
    onDecline: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp),
        shape = RoundedCornerShape(28.dp),
        color = Color(0xFF14291E),
        tonalElevation = 12.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(110.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.08f)),
                contentAlignment = Alignment.Center
            ) {
                AvatarCircle(
                    name = callState.peerName,
                    photoData = callState.peerPhotoData,
                    size = 100.dp
                )
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = callState.peerName,
                    fontSize = 24.sp,
                    color = Color.White,
                    fontWeight = FontWeight.Bold
                )
                if (callState.peerUsername.isNotBlank()) {
                    Text(
                        text = "@${callState.peerUsername}",
                        fontSize = 14.sp,
                        color = CallSubtleText
                    )
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = if (callState.mediaType == CallMediaType.VIDEO) "Incoming video call…" else "Incoming voice call…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MintOnlineGlow,
                    fontWeight = FontWeight.Medium
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(20.dp)
            ) {
                Surface(
                    modifier = Modifier
                        .weight(1f)
                        .height(56.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .clickable(onClick = onDecline)
                        .testTag("call_decline_btn"),
                    shape = RoundedCornerShape(18.dp),
                    color = CallEndRed
                ) {
                    Row(
                        modifier = Modifier.fillMaxSize(),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(imageVector = Icons.Default.CallEnd, contentDescription = "Decline", tint = Color.White)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(text = "Decline", color = Color.White, fontWeight = FontWeight.Bold)
                    }
                }

                Surface(
                    modifier = Modifier
                        .weight(1f)
                        .height(56.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .clickable(onClick = onAccept)
                        .testTag("call_accept_btn"),
                    shape = RoundedCornerShape(18.dp),
                    color = CallAcceptGreen
                ) {
                    Row(
                        modifier = Modifier.fillMaxSize(),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(imageVector = Icons.Default.Call, contentDescription = "Accept", tint = Color.White)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(text = "Accept", color = Color.White, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@Composable
private fun MinimizedCallPill(
    callState: CallSessionState,
    elapsedSec: Long,
    onExpand: () -> Unit,
    onEndCall: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .statusBarsPadding(),
        shape = RoundedCornerShape(20.dp),
        color = Color(0xFF163323),
        tonalElevation = 8.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onExpand)
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                AvatarCircle(
                    name = callState.peerName,
                    photoData = callState.peerPhotoData,
                    size = 38.dp
                )
                Column {
                    Text(
                        text = callState.peerName,
                        style = MaterialTheme.typography.titleSmall,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = formatDurationTimer(elapsedSec),
                        style = MaterialTheme.typography.labelSmall,
                        color = MintOnlineGlow
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                IconButton(onClick = onExpand, modifier = Modifier.size(36.dp)) {
                    Icon(imageVector = Icons.Default.Fullscreen, contentDescription = "Expand", tint = Color.White)
                }
                IconButton(onClick = onEndCall, modifier = Modifier.size(36.dp)) {
                    Icon(imageVector = Icons.Default.CallEnd, contentDescription = "End call", tint = CallEndRed)
                }
            }
        }
    }
}

@Composable
private fun CallControlButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    isActive: Boolean,
    testTag: String,
    modifier: Modifier = Modifier,
    isDanger: Boolean = false,
    onClick: () -> Unit
) {
    val containerColor = when {
        isDanger -> CallEndRed
        isActive -> Color.White
        else -> Color.White.copy(alpha = 0.08f)
    }
    val contentColor = when {
        isDanger -> Color.White
        isActive -> Color(0xFF111827)
        else -> Color.White
    }
    Surface(
        modifier = modifier
            .heightIn(min = 60.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .testTag(testTag),
        shape = RoundedCornerShape(16.dp),
        color = containerColor
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = contentColor,
                modifier = Modifier.size(22.dp)
            )
            Spacer(modifier = Modifier.height(3.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
