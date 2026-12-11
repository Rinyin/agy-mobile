package com.agymobile.ui.screens

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.agymobile.data.remote.PairingUriParser
import com.agymobile.state.AgyUiState
import com.agymobile.ui.theme.AgyTheme
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.EnumMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

private enum class PairingMode {
    SCAN,
    MANUAL
}

/**
 * Minimalist server pairing screen supporting:
 * 1. Live CameraX + ZXing QR barcode scanning for `agybridge://v1/pair?...`
 * 2. Gallery QR image import via PickVisualMedia + ZXing decode
 * 3. Manual fallback form (Server name, URL, Bearer token) with live connection test feedback
 */
@Composable
fun PairingScreen(
    uiState: AgyUiState,
    canDismiss: Boolean,
    onPairFromUri: (String) -> Unit,
    onPairManual: (name: String, baseUrl: String, token: String) -> Unit,
    onClearPairingStatus: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()

    var mode by rememberSaveable { mutableStateOf(PairingMode.SCAN) }
    var localError by remember { mutableStateOf<String?>(null) }
    var isDecodingGallery by remember { mutableStateOf(false) }

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted
    }

    val galleryPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            localError = null
            onClearPairingStatus()
            isDecodingGallery = true
            coroutineScope.launch {
                val decoded = withContext(Dispatchers.Default) {
                    decodeQrFromGalleryUri(context, uri)
                }
                isDecodingGallery = false
                if (decoded == null) {
                    localError = "未在所选图片中识别到有效二维码，请确认截图清晰或改用手动输入。"
                } else if (!decoded.startsWith("agybridge://", ignoreCase = true)) {
                    localError = "识别到的二维码不是 AgyBridge 配对码（应以 agybridge://v1/pair 开头）。"
                } else {
                    onPairFromUri(decoded)
                }
            }
        }
    }

    // Manual form fields
    var serverName by rememberSaveable { mutableStateOf("") }
    var serverUrl by rememberSaveable { mutableStateOf("") }
    var serverToken by rememberSaveable { mutableStateOf("") }
    var showToken by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(uiState.pairingSuccessServerName) {
        if (!uiState.pairingSuccessServerName.isNullOrBlank()) {
            onClearPairingStatus()
            onClose()
        }
    }

    if (canDismiss) {
        BackHandler {
            onClearPairingStatus()
            onClose()
        }
    }

    val displayedError = localError ?: uiState.pairingError

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        // Minimalist top bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (canDismiss) {
                IconButton(
                    onClick = {
                        onClearPairingStatus()
                        onClose()
                    }
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "返回"
                    )
                }
            } else {
                Spacer(modifier = Modifier.width(12.dp))
            }

            Text(
                text = "将 Tern 连接到服务器",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f)
            )
        }

        // Mode switcher pills
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.Center
        ) {
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Row(
                    modifier = Modifier.padding(3.dp),
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    PairingModePill(
                        label = "扫码配对",
                        selected = mode == PairingMode.SCAN,
                        onClick = {
                            mode = PairingMode.SCAN
                            localError = null
                        }
                    )
                    PairingModePill(
                        label = "手动输入",
                        selected = mode == PairingMode.MANUAL,
                        onClick = {
                            mode = PairingMode.MANUAL
                            localError = null
                        }
                    )
                }
            }
        }

        if (uiState.isPairingInProgress || isDecodingGallery) {
            Spacer(modifier = Modifier.height(6.dp))
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.dp),
                color = MaterialTheme.colorScheme.onSurface,
                trackColor = MaterialTheme.colorScheme.outlineVariant
            )
        } else {
            Spacer(modifier = Modifier.height(8.dp))
            HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Live connection test / error feedback
            if (uiState.isPairingInProgress) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp
                        )
                        Column {
                            Text(
                                text = "正在测试连接并校验 Token…",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "请求 GET /api/v1/info 验证服务端可达性",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            if (!displayedError.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.ErrorOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(18.dp)
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = displayedError,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                            Text(
                                text = "请确认手机已开启 Tailscale / WireGuard 私网，且服务端 agy-bridge 正在运行。",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.85f)
                            )
                        }
                    }
                }
            }

            when (mode) {
                PairingMode.SCAN -> {
                    QrScannerSection(
                        hasCameraPermission = hasCameraPermission,
                        isBusy = uiState.isPairingInProgress || isDecodingGallery,
                        onRequestCameraPermission = {
                            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                        },
                        onQrDecoded = { text ->
                            if (!text.startsWith("agybridge://", ignoreCase = true)) {
                                localError = "识别到的二维码无效，请扫描 agy-bridge pair 生成的配对二维码。"
                            } else {
                                localError = null
                                onClearPairingStatus()
                                onPairFromUri(text)
                            }
                        },
                        onPickFromGallery = {
                            galleryPickerLauncher.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                            )
                        }
                    )
                }
                PairingMode.MANUAL -> {
                    ManualPairingForm(
                        serverName = serverName,
                        serverUrl = serverUrl,
                        serverToken = serverToken,
                        showToken = showToken,
                        isBusy = uiState.isPairingInProgress,
                        onNameChange = { serverName = it },
                        onUrlChange = { serverUrl = it },
                        onTokenChange = { serverToken = it },
                        onToggleShowToken = { showToken = !showToken },
                        onSubmit = {
                            localError = null
                            onClearPairingStatus()
                            onPairManual(
                                serverName.trim(),
                                serverUrl.trim(),
                                serverToken.trim()
                            )
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun PairingModePill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (selected) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.surfaceContainer,
        border = if (selected) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant) else null,
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .clickable(onClick = onClick)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge.copy(
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
            ),
            color = if (selected) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 7.dp)
        )
    }
}

@Composable
private fun QrScannerSection(
    hasCameraPermission: Boolean,
    isBusy: Boolean,
    onRequestCameraPermission: () -> Unit,
    onQrDecoded: (String) -> Unit,
    onPickFromGallery: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = "在服务器终端运行 agy-bridge pair，用 Tern 对准终端二维码即可自动完成连接校验与加密保存。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xFF111111)),
            contentAlignment = Alignment.Center
        ) {
            if (hasCameraPermission) {
                CameraQrPreview(
                    isPaused = isBusy,
                    onQrDetected = onQrDecoded,
                    modifier = Modifier.fillMaxSize()
                )
                ScannerCornerOverlay(modifier = Modifier.fillMaxSize())
            } else {
                Column(
                    modifier = Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.CameraAlt,
                        contentDescription = null,
                        modifier = Modifier.size(34.dp),
                        tint = Color(0xFFB4B4B4)
                    )
                    Text(
                        text = "需要相机权限以扫描配对二维码",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color(0xFFECECEC)
                    )
                    Button(
                        onClick = onRequestCameraPermission,
                        shape = RoundedCornerShape(999.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.QrCodeScanner,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("授予相机权限")
                    }
                }
            }
        }

        OutlinedButton(
            onClick = onPickFromGallery,
            enabled = !isBusy,
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(
                imageVector = Icons.Filled.PhotoLibrary,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text("从相册导入二维码图片")
        }

        Text(
            text = "支持格式：agybridge://v1/pair?name=...&url=...&token=...",
            style = AgyTheme.codeTypography.badgeMono,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun CameraQrPreview(
    isPaused: Boolean,
    onQrDetected: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val mainExecutor = remember(context) { ContextCompat.getMainExecutor(context) }
    val pausedFlag = remember { AtomicBoolean(false) }
    val lastDecodedText = remember { AtomicReference<String?>(null) }
    val lastDecodedAt = remember { AtomicLong(0L) }
    val currentOnQrDetected by rememberUpdatedState(onQrDetected)

    LaunchedEffect(isPaused) {
        pausedFlag.set(isPaused)
    }

    val previewView = remember(context) {
        PreviewView(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }

    DisposableEffect(lifecycleOwner, previewView) {
        val analyzerExecutor = Executors.newSingleThreadExecutor()
        val disposed = AtomicBoolean(false)
        val cameraProviderFuture = ProcessCameraProvider.getInstance(context)
        var boundProvider: ProcessCameraProvider? = null

        val qrReader = MultiFormatReader().apply {
            setHints(
                EnumMap<DecodeHintType, Any>(DecodeHintType::class.java).apply {
                    put(DecodeHintType.POSSIBLE_FORMATS, listOf(BarcodeFormat.QR_CODE))
                    put(DecodeHintType.TRY_HARDER, true)
                }
            )
        }

        cameraProviderFuture.addListener(
            {
                if (disposed.get()) return@addListener
                runCatching {
                    val provider = cameraProviderFuture.get()
                    if (disposed.get()) {
                        provider.unbindAll()
                        return@addListener
                    }
                    boundProvider = provider
                    val preview = Preview.Builder().build().also {
                        it.surfaceProvider = previewView.surfaceProvider
                    }
                    val analysis = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()
                        .also { imageAnalysis ->
                            imageAnalysis.setAnalyzer(analyzerExecutor) { imageProxy ->
                                processQrImageProxy(
                                    imageProxy = imageProxy,
                                    reader = qrReader,
                                    isPaused = pausedFlag.get() || disposed.get(),
                                    onDecoded = { decoded ->
                                        val now = System.currentTimeMillis()
                                        if (decoded != lastDecodedText.get() || now - lastDecodedAt.get() > 3500L) {
                                            lastDecodedText.set(decoded)
                                            lastDecodedAt.set(now)
                                            mainExecutor.execute {
                                                if (!disposed.get()) {
                                                    currentOnQrDetected(decoded)
                                                }
                                            }
                                        }
                                    }
                                )
                            }
                        }

                    provider.unbindAll()
                    provider.bindToLifecycle(
                        lifecycleOwner,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        preview,
                        analysis
                    )
                }
            },
            mainExecutor
        )

        onDispose {
            disposed.set(true)
            runCatching { boundProvider?.unbindAll() }
            analyzerExecutor.shutdownNow()
        }
    }

    AndroidView(
        factory = { previewView },
        modifier = modifier
    )
}

@Composable
private fun ScannerCornerOverlay(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val boxSize = size.minDimension * 0.64f
        val left = (size.width - boxSize) / 2f
        val top = (size.height - boxSize) / 2f
        val right = left + boxSize
        val bottom = top + boxSize
        val cornerLen = 26.dp.toPx()
        val stroke = 3.dp.toPx()
        val color = Color.White.copy(alpha = 0.92f)

        // Top-left
        drawLine(color, Offset(left, top), Offset(left + cornerLen, top), stroke, StrokeCap.Round)
        drawLine(color, Offset(left, top), Offset(left, top + cornerLen), stroke, StrokeCap.Round)
        // Top-right
        drawLine(color, Offset(right, top), Offset(right - cornerLen, top), stroke, StrokeCap.Round)
        drawLine(color, Offset(right, top), Offset(right, top + cornerLen), stroke, StrokeCap.Round)
        // Bottom-left
        drawLine(color, Offset(left, bottom), Offset(left + cornerLen, bottom), stroke, StrokeCap.Round)
        drawLine(color, Offset(left, bottom), Offset(left, bottom - cornerLen), stroke, StrokeCap.Round)
        // Bottom-right
        drawLine(color, Offset(right, bottom), Offset(right - cornerLen, bottom), stroke, StrokeCap.Round)
        drawLine(color, Offset(right, bottom), Offset(right, bottom - cornerLen), stroke, StrokeCap.Round)
    }
}

private fun processQrImageProxy(
    imageProxy: ImageProxy,
    reader: MultiFormatReader,
    isPaused: Boolean,
    onDecoded: (String) -> Unit
) {
    try {
        if (isPaused) return
        val yPlane = imageProxy.planes.firstOrNull() ?: return
        val width = imageProxy.width
        val height = imageProxy.height
        val rowStride = yPlane.rowStride
        val pixelStride = yPlane.pixelStride
        val buffer = yPlane.buffer
        val data = ByteArray(width * height)

        if (rowStride == width && pixelStride == 1) {
            buffer.rewind()
            buffer.get(data, 0, minOf(buffer.remaining(), data.size))
        } else {
            val rowBuffer = ByteArray(rowStride)
            buffer.rewind()
            for (row in 0 until height) {
                val toRead = minOf(rowStride, buffer.remaining())
                if (toRead <= 0) break
                buffer.get(rowBuffer, 0, toRead)
                if (pixelStride == 1) {
                    System.arraycopy(rowBuffer, 0, data, row * width, minOf(width, toRead))
                } else {
                    for (col in 0 until width) {
                        val srcIdx = col * pixelStride
                        if (srcIdx < toRead) {
                            data[row * width + col] = rowBuffer[srcIdx]
                        }
                    }
                }
            }
        }

        val source = PlanarYUVLuminanceSource(
            data,
            width,
            height,
            0,
            0,
            width,
            height,
            false
        )
        val bitmap = BinaryBitmap(HybridBinarizer(source))
        val result = try {
            reader.decodeWithState(bitmap)
        } catch (_: NotFoundException) {
            null
        } finally {
            reader.reset()
        }

        val text = result?.text?.trim()
        if (!text.isNullOrBlank()) {
            onDecoded(text)
        }
    } catch (_: Exception) {
        // Ignore single-frame decode errors cleanly
    } finally {
        imageProxy.close()
    }
}

private fun decodeQrFromGalleryUri(context: Context, uri: Uri): String? {
    return runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, bounds)
        }
        val maxDim = maxOf(bounds.outWidth, bounds.outHeight).coerceAtLeast(1)
        var sampleSize = 1
        while (maxDim / sampleSize > 1600) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bmp = context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOpts)
        } ?: return null

        try {
            val width = bmp.width
            val height = bmp.height
            val pixels = IntArray(width * height)
            bmp.getPixels(pixels, 0, width, 0, 0, width, height)
            val source = RGBLuminanceSource(width, height, pixels)
            val binaryBitmap = BinaryBitmap(HybridBinarizer(source))
            val reader = MultiFormatReader().apply {
                setHints(
                    EnumMap<DecodeHintType, Any>(DecodeHintType::class.java).apply {
                        put(DecodeHintType.POSSIBLE_FORMATS, listOf(BarcodeFormat.QR_CODE))
                        put(DecodeHintType.TRY_HARDER, true)
                    }
                )
            }
            reader.decode(binaryBitmap).text?.trim()
        } finally {
            bmp.recycle()
        }
    }.getOrNull()
}

@Composable
private fun ManualPairingForm(
    serverName: String,
    serverUrl: String,
    serverToken: String,
    showToken: Boolean,
    isBusy: Boolean,
    onNameChange: (String) -> Unit,
    onUrlChange: (String) -> Unit,
    onTokenChange: (String) -> Unit,
    onToggleShowToken: () -> Unit,
    onSubmit: () -> Unit
) {
    val trimmedUrl = serverUrl.trim()
    val isPublicCleartextHttp = remember(trimmedUrl) {
        PairingUriParser.isInsecurePublicHttpUrl(trimmedUrl)
    }
    var acknowledgedCleartextUrl by remember { mutableStateOf<String?>(null) }
    val cleartextConfirmed = !isPublicCleartextHttp || acknowledgedCleartextUrl == trimmedUrl
    val canSubmit = !isBusy && trimmedUrl.isNotBlank() && serverToken.isNotBlank() && cleartextConfirmed
    val agyColors = AgyTheme.colors

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(
            text = "手动填写 Ubuntu 服务器的私有网络地址（如 Tailscale IP）与 agy-bridge Bearer Token，凭证将通过 Android Keystore AES-GCM 加密存储。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        OutlinedTextField(
            value = serverName,
            onValueChange = onNameChange,
            label = { Text("服务器名称（可选）") },
            placeholder = { Text("例如：ubuntu-dev-01") },
            singleLine = true,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        )

        OutlinedTextField(
            value = serverUrl,
            onValueChange = onUrlChange,
            label = { Text("Bridge 地址") },
            placeholder = { Text("http://100.64.0.10:8787") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        )

        if (isPublicCleartextHttp) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = agyColors.warningContainer,
                border = BorderStroke(1.dp, agyColors.warning.copy(alpha = 0.5f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.ErrorOutline,
                            contentDescription = null,
                            tint = agyColors.warning,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = "检测到非私网/非组网地址使用明文 HTTP。Bearer Token 与会话内容可能在公网传输中被窃听，强烈建议改用 Tailscale / WireGuard / 局域网地址或 HTTPS。",
                            style = MaterialTheme.typography.bodySmall,
                            color = agyColors.onWarningContainer
                        )
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable {
                                acknowledgedCleartextUrl = if (acknowledgedCleartextUrl == trimmedUrl) {
                                    null
                                } else {
                                    trimmedUrl
                                }
                            }
                            .padding(end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = acknowledgedCleartextUrl == trimmedUrl,
                            onCheckedChange = { checked ->
                                acknowledgedCleartextUrl = if (checked) trimmedUrl else null
                            }
                        )
                        Text(
                            text = "我已知晓风险，仍要使用明文 HTTP 连接",
                            style = MaterialTheme.typography.labelMedium,
                            color = agyColors.onWarningContainer
                        )
                    }
                }
            }
        }

        OutlinedTextField(
            value = serverToken,
            onValueChange = onTokenChange,
            label = { Text("Bearer Token") },
            placeholder = { Text("粘贴服务端生成的访问 Token") },
            singleLine = true,
            visualTransformation = if (showToken) {
                VisualTransformation.None
            } else {
                PasswordVisualTransformation()
            },
            trailingIcon = {
                IconButton(onClick = onToggleShowToken) {
                    Icon(
                        imageVector = if (showToken) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                        contentDescription = if (showToken) "隐藏 Token" else "显示 Token"
                    )
                }
            },
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(modifier = Modifier.height(4.dp))

        Button(
            onClick = onSubmit,
            enabled = canSubmit,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
        ) {
            if (isBusy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onPrimary
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("正在连接测试…")
            } else {
                Text("测试连接并保存")
            }
        }
    }
}
