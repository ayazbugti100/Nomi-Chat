package com.example.ui.screens

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.TorchState
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.example.R
import com.example.data.model.UserProfile
import com.example.ui.components.AvatarCircle
import com.example.ui.theme.EmeraldDark
import com.example.ui.theme.EmeraldMid
import com.example.ui.theme.EmeraldVibrant
import com.example.ui.theme.QrScannerScrim
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors

enum class QrCodeTab {
    MY_CODE,
    SCAN_CODE
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
fun QrCodeScreen(
    profile: UserProfile?,
    initialTab: QrCodeTab = QrCodeTab.MY_CODE,
    onBack: () -> Unit,
    onCopyLink: (String) -> Unit,
    onShareLink: (String) -> Unit,
    onSaveQr: (Bitmap) -> Unit,
    onScannedResult: (String) -> Unit,
    onScanError: (String) -> Unit,
    scanResetKey: Int = 0,
    isResolvingContact: Boolean = false,
    scannerFeedbackMessage: String? = null,
    onConsumeScannerFeedback: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    var selectedTab by remember(initialTab) { mutableStateOf(initialTab) }
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }

    // Auto-Max Screen Brightness ONLY while MY CODE is active; restore immediately on SCAN CODE or exit
    DisposableEffect(selectedTab, activity) {
        val window = activity?.window
        val originalBrightness = window?.attributes?.screenBrightness ?: -1f
        if (window != null && selectedTab == QrCodeTab.MY_CODE) {
            val lp = window.attributes
            lp.screenBrightness = 1.0f
            window.attributes = lp
        }
        onDispose {
            if (window != null) {
                val lp = window.attributes
                lp.screenBrightness = originalBrightness
                window.attributes = lp
            }
        }
    }

    BackHandler(onBack = onBack)

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        // Header + Top Tabs on crisp Surface
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shadowElevation = 2.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("qr_screen_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back",
                            tint = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = stringResource(R.string.qr_code_title),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }

                // Two top tabs: MY CODE and SCAN CODE
                Row(modifier = Modifier.fillMaxWidth()) {
                    QrTabButton(
                        label = stringResource(R.string.qr_tab_my_code),
                        selected = selectedTab == QrCodeTab.MY_CODE,
                        onClick = { selectedTab = QrCodeTab.MY_CODE },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("qr_tab_my_code")
                    )
                    QrTabButton(
                        label = stringResource(R.string.qr_tab_scan_code),
                        selected = selectedTab == QrCodeTab.SCAN_CODE,
                        onClick = { selectedTab = QrCodeTab.SCAN_CODE },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("qr_tab_scan_code")
                    )
                }
                HorizontalDivider(
                    thickness = 0.5.dp,
                    color = MaterialTheme.colorScheme.outlineVariant
                )
            }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when (selectedTab) {
                QrCodeTab.MY_CODE -> {
                    MyQrCodeTabContent(
                        profile = profile,
                        onCopyLink = { link ->
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            clipboard?.setPrimaryClip(
                                ClipData.newPlainText("Neon Chat profile link", link)
                            )
                            onCopyLink(link)
                        },
                        onShareLink = onShareLink,
                        onSaveQr = onSaveQr
                    )
                }
                QrCodeTab.SCAN_CODE -> {
                    QrScannerTabContent(
                        onScannedResult = onScannedResult,
                        onScanError = onScanError,
                        scanResetKey = scanResetKey,
                        isResolvingContact = isResolvingContact,
                        externalNotice = scannerFeedbackMessage,
                        onConsumeExternalNotice = onConsumeScannerFeedback
                    )
                }
            }
        }
    }
}

@Composable
private fun QrTabButton(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .heightIn(min = 48.dp)
            .clickable(onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.6.sp,
            maxLines = 1,
            softWrap = false,
            color = if (selected) EmeraldDark else MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(10.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(3.dp)
                .background(if (selected) EmeraldVibrant else Color.Transparent)
        )
    }
}

@Composable
private fun MyQrCodeTabContent(
    profile: UserProfile?,
    onCopyLink: (String) -> Unit,
    onShareLink: (String) -> Unit,
    onSaveQr: (Bitmap) -> Unit
) {
    val cleanHandle = profile?.username?.trim().orEmpty().removePrefix("@")
    val uid = profile?.userId.orEmpty().trim()
    val effectiveHandle = cleanHandle.ifBlank { uid }
    val displayName = profile?.displayName?.trim().orEmpty().ifBlank { "Neon User" }
    val profileLink = "https://nomichat.app/u/$effectiveHandle"
    val qrPayload = if (uid.isNotBlank()) {
        "https://nomichat.app/u/$effectiveHandle?uid=$uid"
    } else {
        profileLink
    }

    val qrBitmap = remember(qrPayload) {
        runCatching {
            val writer = QRCodeWriter()
            val bitMatrix = writer.encode(qrPayload, BarcodeFormat.QR_CODE, 512, 512)
            val width = bitMatrix.width
            val height = bitMatrix.height
            val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565)
            for (x in 0 until width) {
                for (y in 0 until height) {
                    bmp.setPixel(
                        x,
                        y,
                        if (bitMatrix[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
                    )
                }
            }
            bmp
        }.getOrNull()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(horizontal = 20.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Custom Neon Chat QR Card Design
        Surface(
            shape = RoundedCornerShape(26.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 4.dp,
            shadowElevation = 8.dp,
            border = borderStrokeForTheme(),
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 420.dp)
                .testTag("qr_profile_card")
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 18.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                AvatarCircle(
                    name = displayName,
                    photoData = profile?.photoData,
                    size = 72.dp,
                    borderColor = EmeraldMid.copy(alpha = 0.5f)
                )

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = displayName,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center
                    )
                    Text(
                        text = if (effectiveHandle.isNotBlank()) "@$effectiveHandle" else "@neon_user",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                }

                // Scannable QR Code
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = Color.White,
                    shadowElevation = 2.dp,
                    modifier = Modifier.size(196.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(14.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        if (qrBitmap != null) {
                            Image(
                                bitmap = qrBitmap.asImageBitmap(),
                                contentDescription = "User QR Code",
                                modifier = Modifier
                                    .fillMaxSize()
                                    .testTag("qr_code_image")
                            )
                        } else {
                            CircularProgressIndicator(color = EmeraldDark)
                        }
                    }
                }

                // Neon Chat Branding at bottom of card
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(30.dp)
                            .clip(CircleShape)
                            .background(EmeraldVibrant),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Chat,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    Text(
                        text = stringResource(R.string.app_name),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }

                Text(
                    text = stringResource(R.string.qr_card_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
            }
        }

        // Single-line action buttons below card: Copy Link, Share, Save
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 420.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Button(
                onClick = { onCopyLink(profileLink) },
                colors = ButtonDefaults.buttonColors(containerColor = EmeraldDark),
                shape = RoundedCornerShape(16.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
                modifier = Modifier
                    .weight(1.25f)
                    .height(48.dp)
                    .testTag("qr_action_copy_link_button")
            ) {
                Icon(
                    imageVector = Icons.Default.ContentCopy,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(17.dp)
                )
                Spacer(modifier = Modifier.width(5.dp))
                Text(
                    text = stringResource(R.string.qr_action_copy_link),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
            }

            OutlinedButton(
                onClick = { onShareLink(profileLink) },
                shape = RoundedCornerShape(16.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("qr_action_share_button")
            ) {
                Icon(
                    imageVector = Icons.Default.Share,
                    contentDescription = null,
                    tint = EmeraldDark,
                    modifier = Modifier.size(17.dp)
                )
                Spacer(modifier = Modifier.width(5.dp))
                Text(
                    text = stringResource(R.string.qr_action_share),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
            }

            OutlinedButton(
                onClick = { if (qrBitmap != null) onSaveQr(qrBitmap) },
                shape = RoundedCornerShape(16.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("qr_action_save_button")
            ) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = null,
                    tint = EmeraldDark,
                    modifier = Modifier.size(17.dp)
                )
                Spacer(modifier = Modifier.width(5.dp))
                Text(
                    text = stringResource(R.string.qr_action_save),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun QrScannerTabContent(
    onScannedResult: (String) -> Unit,
    onScanError: (String) -> Unit,
    scanResetKey: Int = 0,
    isResolvingContact: Boolean = false,
    externalNotice: String? = null,
    onConsumeExternalNotice: () -> Unit = {}
) {
    val context = LocalContext.current
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val currentOnScanned by rememberUpdatedState(onScannedResult)
    val currentOnError by rememberUpdatedState(onScanError)

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        )
    }
    var hasScanned by remember(scanResetKey) { mutableStateOf(false) }
    var isDecodingGallery by remember { mutableStateOf(false) }
    var isFlashOn by remember { mutableStateOf(false) }
    var pendingFlashState by remember { mutableStateOf<Boolean?>(null) }
    var boundCamera by remember { mutableStateOf<Camera?>(null) }
    var scannerNotice by remember { mutableStateOf<String?>(null) }

    val displayedNotice = externalNotice?.takeIf { it.isNotBlank() } ?: scannerNotice

    LaunchedEffect(displayedNotice) {
        if (!displayedNotice.isNullOrBlank()) {
            delay(2800L)
            scannerNotice = null
            if (!externalNotice.isNullOrBlank()) {
                onConsumeExternalNotice()
            }
        }
    }

    DisposableEffect(boundCamera, lifecycleOwner) {
        val cam = boundCamera
        val observer = androidx.lifecycle.Observer<Int> { state ->
            when (state) {
                TorchState.ON -> isFlashOn = true
                TorchState.OFF -> isFlashOn = false
            }
        }
        cam?.cameraInfo?.torchState?.observe(lifecycleOwner, observer)
        onDispose {
            cam?.cameraInfo?.torchState?.removeObserver(observer)
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted
    }

    val processSelectedImageUri: (Uri?) -> Unit = { uri ->
        if (uri != null) {
            scope.launch {
                isDecodingGallery = true
                scannerNotice = null
                val decoded = decodeQrFromImageUri(context, uri)
                isDecodingGallery = false
                if (!decoded.isNullOrBlank()) {
                    hasScanned = true
                    currentOnScanned(decoded)
                } else {
                    val errMsg = context.getString(R.string.qr_no_code_in_image)
                    scannerNotice = errMsg
                    currentOnError(errMsg)
                }
            }
        }
    }

    // Zero-permission Android Photo Picker for QR image decoding + Content fallback for custom OEM ROMs
    val galleryPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
        onResult = processSelectedImageUri
    )
    val fallbackGalleryLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent(),
        onResult = processSelectedImageUri
    )

    LaunchedEffect(Unit) {
        if (!hasCameraPermission) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        if (hasCameraPermission) {
            val previewView = remember(context) { PreviewView(context) }
            val analyzerExecutor = remember { Executors.newSingleThreadExecutor() }

            DisposableEffect(lifecycleOwner, previewView) {
                val cameraProviderFuture = ProcessCameraProvider.getInstance(context)
                val mainExecutor = ContextCompat.getMainExecutor(context)
                var cameraProvider: ProcessCameraProvider? = null

                cameraProviderFuture.addListener({
                    val provider = runCatching { cameraProviderFuture.get() }.getOrNull() ?: return@addListener
                    cameraProvider = provider
                    val preview = Preview.Builder().build().also {
                        it.setSurfaceProvider(previewView.surfaceProvider)
                    }
                    val reader = MultiFormatReader().apply {
                        setHints(
                            mapOf(
                                DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                                DecodeHintType.TRY_HARDER to true
                            )
                        )
                    }
                    val imageAnalyzer = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()
                        .also { analysis ->
                            analysis.setAnalyzer(analyzerExecutor) { imageProxy ->
                                try {
                                    if (!hasScanned && !isDecodingGallery && !isResolvingContact && imageProxy.planes.isNotEmpty()) {
                                        val yPlane = imageProxy.planes[0]
                                        val buffer = yPlane.buffer
                                        val bytes = ByteArray(buffer.remaining())
                                        buffer.get(bytes)
                                        val strideWidth = (yPlane.rowStride / yPlane.pixelStride.coerceAtLeast(1))
                                            .coerceAtLeast(imageProxy.width)
                                        val source = PlanarYUVLuminanceSource(
                                            bytes,
                                            strideWidth,
                                            imageProxy.height,
                                            0,
                                            0,
                                            imageProxy.width,
                                            imageProxy.height,
                                            false
                                        )
                                        val bitmap = BinaryBitmap(HybridBinarizer(source))
                                        val rawValue = runCatching { reader.decodeWithState(bitmap)?.text }
                                            .getOrNull()
                                            ?.trim()
                                        reader.reset()
                                        if (!rawValue.isNullOrBlank() && !hasScanned) {
                                            hasScanned = true
                                            mainExecutor.execute {
                                                currentOnScanned(rawValue)
                                            }
                                        }
                                    }
                                } catch (_: Exception) {
                                } finally {
                                    imageProxy.close()
                                }
                            }
                        }

                    try {
                        provider.unbindAll()
                        val camera = provider.bindToLifecycle(
                            lifecycleOwner,
                            CameraSelector.DEFAULT_BACK_CAMERA,
                            preview,
                            imageAnalyzer
                        )
                        boundCamera = camera
                        val requestedFlash = pendingFlashState
                        if (requestedFlash != null) {
                            pendingFlashState = null
                            if (camera.cameraInfo.hasFlashUnit()) {
                                isFlashOn = requestedFlash
                                camera.cameraControl.enableTorch(requestedFlash)
                            } else if (requestedFlash) {
                                isFlashOn = false
                                val msg = context.getString(R.string.qr_flash_unavailable)
                                scannerNotice = msg
                                currentOnError(msg)
                            }
                        }
                    } catch (e: Exception) {
                        Log.e("QrScanner", "Use case binding failed", e)
                    }
                }, mainExecutor)

                onDispose {
                    runCatching { boundCamera?.cameraControl?.enableTorch(false) }
                    boundCamera = null
                    pendingFlashState = null
                    isFlashOn = false
                    runCatching { cameraProvider?.unbindAll() }
                    analyzerExecutor.shutdown()
                }
            }

            AndroidView(
                factory = { previewView },
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("qr_camera_preview_view")
            )

            // Dimmed viewfinder with centered rounded-square cutout & prompt
            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                val frameSide = min(maxWidth, maxHeight) * 0.66f
                val cornerRadiusDp = 16.dp
                val promptOffsetTop = (maxHeight / 2f) + (frameSide / 2f) + 22.dp

                Canvas(
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                ) {
                    drawRect(color = QrScannerScrim)
                    val boxSizePx = frameSide.toPx()
                    val cornerPx = cornerRadiusDp.toPx()
                    val left = (size.width - boxSizePx) / 2f
                    val top = (size.height - boxSizePx) / 2f
                    drawRoundRect(
                        color = Color.Transparent,
                        topLeft = Offset(left, top),
                        size = Size(boxSizePx, boxSizePx),
                        cornerRadius = CornerRadius(cornerPx, cornerPx),
                        blendMode = BlendMode.Clear
                    )
                    drawRoundRect(
                        color = Color.White.copy(alpha = 0.72f),
                        topLeft = Offset(left, top),
                        size = Size(boxSizePx, boxSizePx),
                        cornerRadius = CornerRadius(cornerPx, cornerPx),
                        style = Stroke(width = 1.75.dp.toPx())
                    )
                }

                Text(
                    text = stringResource(R.string.qr_scan_prompt),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    color = Color.White,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = promptOffsetTop, start = 24.dp, end = 24.dp)
                        .testTag("qr_scanner_prompt_text")
                )
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text(
                    text = "Camera permission is required to scan QR codes, or pick a QR image from your gallery below.",
                    color = Color.White,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(16.dp))
                Button(
                    onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) },
                    colors = ButtonDefaults.buttonColors(containerColor = EmeraldDark)
                ) {
                    Text("Grant Permission", color = Color.White)
                }
            }
        }

        if (isDecodingGallery || isResolvingContact) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.55f)),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(color = EmeraldVibrant)
            }
        }

        // In-scanner status feedback positioned clearly above bottom controls
        if (!displayedNotice.isNullOrBlank()) {
            Surface(
                color = Color(0xE6141A17),
                shape = RoundedCornerShape(14.dp),
                shadowElevation = 6.dp,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(horizontal = 24.dp)
                    .padding(bottom = 96.dp)
                    .testTag("qr_scanner_feedback_banner")
            ) {
                Text(
                    text = displayedNotice,
                    color = Color.White,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                )
            }
        }

        // Bottom controls: Gallery QR upload on bottom-left, Flashlight toggle on bottom-right
        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp, vertical = 22.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = {
                    if (!isDecodingGallery && !isResolvingContact) {
                        val photoPickerAvailable = runCatching {
                            ActivityResultContracts.PickVisualMedia.isPhotoPickerAvailable(context)
                        }.getOrDefault(false)
                        if (photoPickerAvailable) {
                            runCatching {
                                galleryPickerLauncher.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                )
                            }.onFailure {
                                fallbackGalleryLauncher.launch("image/*")
                            }
                        } else {
                            runCatching {
                                fallbackGalleryLauncher.launch("image/*")
                            }.onFailure {
                                galleryPickerLauncher.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                )
                            }
                        }
                    }
                },
                modifier = Modifier
                    .size(52.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.52f))
                    .border(1.dp, Color.White.copy(alpha = 0.28f), CircleShape)
                    .testTag("qr_scanner_gallery_button")
            ) {
                Icon(
                    imageVector = Icons.Default.PhotoLibrary,
                    contentDescription = stringResource(R.string.qr_gallery_desc),
                    tint = Color.White,
                    modifier = Modifier.size(24.dp)
                )
            }

            IconButton(
                onClick = {
                    if (!hasCameraPermission) {
                        permissionLauncher.launch(Manifest.permission.CAMERA)
                        return@IconButton
                    }
                    val cam = boundCamera
                    val next = !isFlashOn
                    if (cam == null) {
                        pendingFlashState = next
                        isFlashOn = next
                        return@IconButton
                    }
                    if (!cam.cameraInfo.hasFlashUnit()) {
                        val msg = context.getString(R.string.qr_flash_unavailable)
                        scannerNotice = msg
                        currentOnError(msg)
                        return@IconButton
                    }
                    isFlashOn = next
                    val future = cam.cameraControl.enableTorch(next)
                    future.addListener({
                        try {
                            future.get()
                        } catch (e: ExecutionException) {
                            val cause = e.cause
                            if (cause !is androidx.camera.core.CameraControl.OperationCanceledException &&
                                cause !is CancellationException
                            ) {
                                isFlashOn = cam.cameraInfo.torchState.value == TorchState.ON
                                val msg = context.getString(R.string.qr_flash_unavailable)
                                scannerNotice = msg
                                currentOnError(msg)
                            }
                        } catch (_: CancellationException) {
                            // Superseded by a newer torch request
                        } catch (_: Exception) {
                            isFlashOn = cam.cameraInfo.torchState.value == TorchState.ON
                            val msg = context.getString(R.string.qr_flash_unavailable)
                            scannerNotice = msg
                            currentOnError(msg)
                        }
                    }, ContextCompat.getMainExecutor(context))
                },
                modifier = Modifier
                    .size(52.dp)
                    .clip(CircleShape)
                    .background(
                        if (isFlashOn) EmeraldDark.copy(alpha = 0.9f)
                        else Color.Black.copy(alpha = 0.52f)
                    )
                    .border(
                        1.dp,
                        if (isFlashOn) EmeraldVibrant else Color.White.copy(alpha = 0.28f),
                        CircleShape
                    )
                    .testTag("qr_scanner_flash_button")
            ) {
                Icon(
                    imageVector = if (isFlashOn) Icons.Default.FlashOn else Icons.Default.FlashOff,
                    contentDescription = stringResource(R.string.qr_flash_desc),
                    tint = Color.White,
                    modifier = Modifier.size(24.dp)
                )
            }
        }
    }
}

internal fun decodeQrFromBitmap(rawBitmap: Bitmap): String? {
    fun flattenAndPadWhite(src: Bitmap, paddingPx: Int = 24): Bitmap? {
        if (src.width <= 0 || src.height <= 0) return null
        return runCatching {
            val out = Bitmap.createBitmap(
                src.width + paddingPx * 2,
                src.height + paddingPx * 2,
                Bitmap.Config.ARGB_8888
            )
            val canvas = android.graphics.Canvas(out)
            canvas.drawColor(android.graphics.Color.WHITE)
            canvas.drawBitmap(src, paddingPx.toFloat(), paddingPx.toFloat(), null)
            out
        }.getOrNull()
    }

    fun tryDecode(bmp: Bitmap): String? {
        val padded = flattenAndPadWhite(bmp, paddingPx = 24) ?: return null
        val width = padded.width
        val height = padded.height
        val pixels = IntArray(width * height)
        padded.getPixels(pixels, 0, width, 0, 0, width, height)
        val source = RGBLuminanceSource(width, height, pixels)
        val reader = MultiFormatReader().apply {
            setHints(
                mapOf(
                    DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                    DecodeHintType.TRY_HARDER to true
                )
            )
        }

        val candidates = listOf(
            BinaryBitmap(HybridBinarizer(source)),
            BinaryBitmap(GlobalHistogramBinarizer(source)),
            BinaryBitmap(HybridBinarizer(source.invert())),
            BinaryBitmap(GlobalHistogramBinarizer(source.invert()))
        )
        for (candidate in candidates) {
            val decoded = runCatching { reader.decodeWithState(candidate)?.text?.trim() }.getOrNull()
            reader.reset()
            if (!decoded.isNullOrBlank()) return decoded
        }
        return null
    }

    tryDecode(rawBitmap)?.let { return it }

    // High-DPI screenshot pass: downscale cleanly to ~900px max dimension to crisp anti-aliased finder edges
    val maxDim = maxOf(rawBitmap.width, rawBitmap.height)
    if (maxDim > 1050) {
        val scale = 900f / maxDim.toFloat()
        val targetW = (rawBitmap.width * scale).toInt().coerceAtLeast(64)
        val targetH = (rawBitmap.height * scale).toInt().coerceAtLeast(64)
        val scaled = runCatching { Bitmap.createScaledBitmap(rawBitmap, targetW, targetH, true) }.getOrNull()
        if (scaled != null) {
            tryDecode(scaled)?.let { return it }
        }
    }

    // Multi-region sliding crop pass for phone screenshots and padded gallery QR cards
    val w = rawBitmap.width
    val h = rawBitmap.height
    val minDim = minOf(w, h)
    if (w > 48 && h > 48) {
        val scales = listOf(0.84f, 0.68f)
        val positions = listOf(0.28f, 0.40f, 0.50f, 0.60f, 0.72f)
        for (cropScale in scales) {
            val cropSide = (minDim * cropScale).toInt().coerceIn(32, minDim)
            val maxLeft = (w - cropSide).coerceAtLeast(0)
            val maxTop = (h - cropSide).coerceAtLeast(0)
            for (pos in positions) {
                val left = if (w > h * 1.15f) ((w - cropSide) * pos).toInt().coerceIn(0, maxLeft) else maxLeft / 2
                val top = if (h >= w) ((h - cropSide) * pos).toInt().coerceIn(0, maxTop) else maxTop / 2
                val cropped = runCatching {
                    Bitmap.createBitmap(rawBitmap, left, top, cropSide, cropSide)
                }.getOrNull() ?: continue
                tryDecode(cropped)?.let { return it }
            }
        }
    }
    return null
}

private suspend fun decodeQrFromImageUri(context: Context, uri: Uri): String? = withContext(Dispatchers.Default) {
    runCatching {
        val rawBitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val source = ImageDecoder.createSource(context.contentResolver, uri)
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val maxDim = maxOf(info.size.width, info.size.height)
                if (maxDim > 2400) {
                    decoder.setTargetSampleSize((maxDim / 2400).coerceAtLeast(1))
                }
            }
        } else {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, bounds)
            }
            val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
            val opts = BitmapFactory.Options().apply {
                inSampleSize = if (maxDim > 2400) (maxDim / 2400).coerceAtLeast(1) else 1
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, opts)
            }
        } ?: return@runCatching null

        decodeQrFromBitmap(rawBitmap)
    }.getOrNull()
}

@Composable
private fun borderStrokeForTheme(): androidx.compose.foundation.BorderStroke? {
    val surface = MaterialTheme.colorScheme.surface
    val isDark = (surface.red * 0.299f + surface.green * 0.587f + surface.blue * 0.114f) < 0.5f
    return if (isDark) {
        androidx.compose.foundation.BorderStroke(1.dp, Color.White.copy(alpha = 0.12f))
    } else {
        null
    }
}
