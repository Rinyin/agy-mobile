package com.agymobile.ui.components

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.WrapText
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.agymobile.model.AttachmentPreviewState
import com.agymobile.ui.theme.AgyTheme
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.delay

/**
 * Clean minimalist viewer for tapped chat/pending attachments:
 * - [AttachmentPreviewState.ImageReady]: full-screen immersive viewer with pinch-to-zoom, pan & double-tap zoom
 * - [AttachmentPreviewState.TextReady]: syntax-highlighted line-numbered reader with Copy & Word-Wrap toggle
 * - [AttachmentPreviewState.BinaryReady]: clean metadata card launching external `ACTION_VIEW` via FileProvider
 * - [AttachmentPreviewState.Loading] / [AttachmentPreviewState.Error]: subtle centered dialogs
 */
@Composable
fun AttachmentPreviewDialog(
    state: AttachmentPreviewState,
    onCreateShareableUri: (String) -> Uri?,
    onDismiss: () -> Unit
) {
    when (state) {
        is AttachmentPreviewState.ImageReady -> ImageAttachmentDialog(
            state = state,
            onCreateShareableUri = onCreateShareableUri,
            onDismiss = onDismiss
        )
        is AttachmentPreviewState.TextReady -> TextAttachmentDialog(
            state = state,
            onCreateShareableUri = onCreateShareableUri,
            onDismiss = onDismiss
        )
        is AttachmentPreviewState.BinaryReady -> BinaryAttachmentDialog(
            state = state,
            onCreateShareableUri = onCreateShareableUri,
            onDismiss = onDismiss
        )
        is AttachmentPreviewState.Loading -> LoadingAttachmentDialog(
            state = state,
            onDismiss = onDismiss
        )
        is AttachmentPreviewState.Error -> ErrorAttachmentDialog(
            state = state,
            onDismiss = onDismiss
        )
    }
}

@Composable
private fun ImageAttachmentDialog(
    state: AttachmentPreviewState.ImageReady,
    onCreateShareableUri: (String) -> Uri?,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val dismissThresholdPx = remember(density) { with(density) { 116.dp.toPx() } }

    var targetScale by remember(state) { mutableFloatStateOf(1f) }
    var isPinching by remember(state) { mutableStateOf(false) }
    val animatedScale by animateFloatAsState(
        targetValue = targetScale,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "image_zoom_scale"
    )
    val effectiveScale = if (isPinching) targetScale else animatedScale

    var offset by remember(state) { mutableStateOf(Offset.Zero) }
    var rawDragY by remember(state) { mutableFloatStateOf(0f) }
    var isVerticalDragging by remember(state) { mutableStateOf(false) }
    val animatedDragY by animateFloatAsState(
        targetValue = rawDragY,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "image_dismiss_drag_y"
    )
    val effectiveDragY = if (isVerticalDragging) rawDragY else animatedDragY

    var showChrome by remember(state) { mutableStateOf(true) }
    var externalError by remember(state) { mutableStateOf<String?>(null) }

    val imageData: Any? = remember(state.filePath, state.localUri) {
        when {
            state.filePath.isNotBlank() -> File(state.filePath)
            !state.localUri.isNullOrBlank() -> state.localUri
            else -> null
        }
    }

    if (!externalError.isNullOrBlank()) {
        LaunchedEffect(externalError) {
            delay(2600)
            externalError = null
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        BoxWithConstraints(
            modifier = Modifier.fillMaxSize()
        ) {
            val viewportWidthPx = constraints.maxWidth.toFloat().coerceAtLeast(1f)
            val viewportHeightPx = constraints.maxHeight.toFloat().coerceAtLeast(1f)
            val backdropAlpha = (1f - (abs(effectiveDragY) / (viewportHeightPx * 0.45f))).coerceIn(0.18f, 1f)

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xFF0C0C0E).copy(alpha = backdropAlpha))
            ) {
                // Interactive canvas: pinch-to-zoom, pan, swipe-down-to-dismiss at 1x, single-tap chrome toggle & spring double-tap zoom
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(state) {
                            awaitEachGesture {
                                awaitFirstDown(requireUnconsumed = false)
                                var accumulatedY = 0f
                                var accumulatedX = 0f
                                var draggingVertically = false
                                do {
                                    val event = awaitPointerEvent()
                                    val pressedCount = event.changes.count { it.pressed }
                                    if (pressedCount == 0) break

                                    val zoom = event.calculateZoom()
                                    val pan = event.calculatePan()

                                    if (pressedCount >= 2 || targetScale > 1.02f) {
                                        isPinching = true
                                        if (draggingVertically) {
                                            draggingVertically = false
                                            isVerticalDragging = false
                                            rawDragY = 0f
                                        }
                                        val newScale = (targetScale * zoom).coerceIn(1f, 5f)
                                        if (newScale <= 1.02f) {
                                            targetScale = 1f
                                            offset = Offset.Zero
                                        } else {
                                            val maxOffsetX = (viewportWidthPx * (newScale - 1f)) / 2f
                                            val maxOffsetY = (viewportHeightPx * (newScale - 1f)) / 2f
                                            targetScale = newScale
                                            offset = Offset(
                                                x = (offset.x + pan.x).coerceIn(-maxOffsetX, maxOffsetX),
                                                y = (offset.y + pan.y).coerceIn(-maxOffsetY, maxOffsetY)
                                            )
                                        }
                                        event.changes.forEach { change ->
                                            if (change.positionChanged()) change.consume()
                                        }
                                    } else {
                                        accumulatedX += pan.x
                                        accumulatedY += pan.y
                                        if (!draggingVertically &&
                                            abs(accumulatedY) > viewConfiguration.touchSlop &&
                                            abs(accumulatedY) > abs(accumulatedX)
                                        ) {
                                            draggingVertically = true
                                            isVerticalDragging = true
                                        }
                                        if (draggingVertically) {
                                            val nextY = rawDragY + pan.y
                                            rawDragY = if (nextY < 0f) rawDragY + pan.y * 0.28f else nextY
                                            event.changes.forEach { change ->
                                                if (change.positionChanged()) change.consume()
                                            }
                                        }
                                    }
                                } while (true)

                                isPinching = false
                                if (draggingVertically) {
                                    isVerticalDragging = false
                                    if (rawDragY > dismissThresholdPx) {
                                        onDismiss()
                                    } else {
                                        rawDragY = 0f
                                    }
                                }
                            }
                        }
                        .pointerInput(state) {
                            detectTapGestures(
                                onTap = { showChrome = !showChrome },
                                onDoubleTap = {
                                    if (targetScale > 1.2f) {
                                        targetScale = 1f
                                        offset = Offset.Zero
                                    } else {
                                        targetScale = 2.5f
                                        offset = Offset.Zero
                                    }
                                }
                            )
                        },
                    contentAlignment = Alignment.Center
                ) {
                    AsyncImage(
                        model = ImageRequest.Builder(context)
                            .data(imageData)
                            .crossfade(true)
                            .build(),
                        contentDescription = state.filename,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                scaleX = effectiveScale
                                scaleY = effectiveScale
                                translationX = offset.x
                                translationY = offset.y + effectiveDragY
                            }
                    )
                }

                // Subtle top gradient scrim with translucent circular glass buttons
                AnimatedVisibility(
                    visible = showChrome && !isVerticalDragging,
                    enter = fadeIn(animationSpec = tween(160)),
                    exit = fadeOut(animationSpec = tween(140)),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(
                                Brush.verticalGradient(
                                    colors = listOf(Color(0x88000000), Color.Transparent)
                                )
                            )
                            .statusBarsPadding()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        ViewerGlassIconButton(
                            icon = Icons.Filled.Close,
                            contentDescription = "关闭预览",
                            onClick = onDismiss
                        )

                        if (state.filePath.isNotBlank()) {
                            ViewerGlassIconButton(
                                icon = Icons.AutoMirrored.Filled.OpenInNew,
                                contentDescription = "外部打开",
                                onClick = {
                                    launchExternalViewer(
                                        context = context,
                                        filePath = state.filePath,
                                        mimeType = state.mimeType.ifBlank { "image/*" },
                                        onCreateShareableUri = onCreateShareableUri,
                                        onError = { externalError = it }
                                    )
                                }
                            )
                        }
                    }
                }

                // Subtle bottom gradient scrim with clean filename + human-readable size (+ zoom badge ONLY when zoomed)
                AnimatedVisibility(
                    visible = showChrome && !isVerticalDragging,
                    enter = fadeIn(animationSpec = tween(160)),
                    exit = fadeOut(animationSpec = tween(140)),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(
                                Brush.verticalGradient(
                                    colors = listOf(Color.Transparent, Color(0x88000000))
                                )
                            )
                            .navigationBarsPadding()
                            .padding(horizontal = 20.dp, vertical = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = state.filename.ifBlank { "图片" },
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                color = Color(0xFFF5F5F7),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (state.sizeBytes > 0L) {
                                Text(
                                    text = formatPreviewBytes(state.sizeBytes),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xB8F5F5F7),
                                    maxLines = 1
                                )
                            }
                        }

                        if (effectiveScale > 1.05f) {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = Color(0x4D1C1C1E),
                                border = BorderStroke(1.dp, Color(0x2EFFFFFF))
                            ) {
                                Text(
                                    text = String.format(Locale.US, "%.1f×", effectiveScale),
                                    style = AgyTheme.codeTypography.badgeMono,
                                    color = Color(0xFFF5F5F7),
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                                )
                            }
                        }
                    }
                }

                if (!externalError.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = Color(0xEB222226),
                        border = BorderStroke(1.dp, Color(0x33FFFFFF)),
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .statusBarsPadding()
                            .padding(top = 64.dp, start = 24.dp, end = 24.dp)
                    ) {
                        Text(
                            text = externalError.orEmpty(),
                            style = MaterialTheme.typography.labelMedium,
                            color = Color(0xFFF5F5F7),
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ViewerGlassIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit
) {
    Surface(
        shape = CircleShape,
        color = Color(0x4D1C1C1E),
        border = BorderStroke(1.dp, Color(0x2EFFFFFF)),
        modifier = Modifier
            .size(40.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = Color(0xFFF5F5F7),
                modifier = Modifier.size(19.dp)
            )
        }
    }
}

@Composable
private fun TextAttachmentDialog(
    state: AttachmentPreviewState.TextReady,
    onCreateShareableUri: (String) -> Uri?,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val agyColors = AgyTheme.colors
    val codeTypo = AgyTheme.codeTypography

    var wrapLines by rememberSaveable(state.filename) { mutableStateOf(true) }
    var copied by remember(state.content) { mutableStateOf(false) }
    var externalError by remember(state) { mutableStateOf<String?>(null) }

    if (copied) {
        LaunchedEffect(Unit) {
            delay(1600)
            copied = false
        }
    }

    val detectedLang = remember(state.filename, state.mimeType) {
        SyntaxHighlighter.detectLanguageFromPath(state.filename).ifBlank {
            when {
                state.mimeType.contains("json", ignoreCase = true) -> "json"
                state.mimeType.contains("xml", ignoreCase = true) -> "xml"
                state.mimeType.contains("yaml", ignoreCase = true) -> "yaml"
                state.mimeType.contains("markdown", ignoreCase = true) -> "markdown"
                else -> ""
            }
        }
    }

    val defaultColor = MaterialTheme.colorScheme.onSurface
    val rawLines = remember(state.content) {
        state.content.replace("\r\n", "\n").lines()
    }
    val maxLineChars = remember(rawLines) {
        rawLines.maxOfOrNull { it.length }?.coerceIn(40, 260) ?: 60
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            shadowElevation = 12.dp,
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .fillMaxHeight(0.84f)
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // Header
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = state.filename.ifBlank { "文本预览" },
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val meta = buildList {
                            if (state.sizeBytes > 0L) add(formatPreviewBytes(state.sizeBytes))
                            if (detectedLang.isNotBlank()) add(detectedLang)
                            else if (state.mimeType.isNotBlank()) add(state.mimeType)
                        }.joinToString(" · ")
                        if (meta.isNotBlank()) {
                            Text(
                                text = meta,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    IconButton(
                        onClick = { wrapLines = !wrapLines },
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            imageVector = if (wrapLines) {
                                Icons.AutoMirrored.Filled.WrapText
                            } else {
                                Icons.Filled.SwapHoriz
                            },
                            contentDescription = if (wrapLines) "切换横向滚动" else "切换自动换行",
                            modifier = Modifier.size(18.dp),
                            tint = if (wrapLines) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }

                    IconButton(
                        onClick = {
                            val textToCopy = if (state.content.length > MAX_CLIPBOARD_PREVIEW_CHARS) {
                                state.content.take(MAX_CLIPBOARD_PREVIEW_CHARS)
                            } else {
                                state.content
                            }
                            runCatching {
                                clipboard.setText(AnnotatedString(textToCopy))
                                copied = true
                                if (state.content.length > MAX_CLIPBOARD_PREVIEW_CHARS) {
                                    externalError = "文本较长，已复制前 ${MAX_CLIPBOARD_PREVIEW_CHARS / 1000}K 字符（完整内容请点击外部打开）"
                                }
                            }.onFailure {
                                externalError = "剪贴板容量不足，请点击右上角「外部打开」查看完整内容"
                            }
                        },
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            imageVector = if (copied) Icons.Filled.Check else Icons.Filled.ContentCopy,
                            contentDescription = "复制文本",
                            modifier = Modifier.size(17.dp),
                            tint = if (copied) agyColors.online else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    if (!state.filePath.isNullOrBlank()) {
                        IconButton(
                            onClick = {
                                launchExternalViewer(
                                    context = context,
                                    filePath = state.filePath,
                                    mimeType = state.mimeType.ifBlank { "text/plain" },
                                    onCreateShareableUri = onCreateShareableUri,
                                    onError = { externalError = it }
                                )
                            },
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                contentDescription = "外部打开",
                                modifier = Modifier.size(17.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = "关闭预览",
                            modifier = Modifier.size(19.dp),
                            tint = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }

                HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)

                if (state.truncated) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(agyColors.warningContainer)
                            .padding(horizontal = 14.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.WarningAmber,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp),
                            tint = agyColors.warning
                        )
                        Text(
                            text = "文件体积较大，已截断展示前 1MB 内容。",
                            style = MaterialTheme.typography.labelSmall,
                            color = agyColors.onWarningContainer
                        )
                    }
                    HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
                }

                if (!externalError.isNullOrBlank()) {
                    Text(
                        text = externalError.orEmpty(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 6.dp)
                    )
                }

                // Syntax-highlighted line-numbered viewer
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .background(agyColors.codeBackground)
                ) {
                    if (wrapLines) {
                        SelectionContainer(modifier = Modifier.fillMaxSize()) {
                            LazyColumn(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(vertical = 8.dp)
                            ) {
                                itemsIndexed(
                                    items = rawLines,
                                    key = { index, _ -> index },
                                    contentType = { _, _ -> "text_preview_line" }
                                ) { index, rawLine ->
                                    val lineText = remember(rawLine, detectedLang, agyColors, defaultColor) {
                                        SyntaxHighlighter.highlight(
                                            code = rawLine,
                                            language = detectedLang,
                                            colors = agyColors,
                                            defaultTextColor = defaultColor
                                        )
                                    }
                                    PreviewCodeLineRow(
                                        lineNumber = index + 1,
                                        content = lineText,
                                        wrapLines = true,
                                        codeTypo = codeTypo
                                    )
                                }
                            }
                        }
                    } else {
                        val hScroll = rememberScrollState()
                        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                            val estimatedWidth = 68.dp + (maxLineChars * 7.8f).dp
                            val contentWidth = if (estimatedWidth > maxWidth) estimatedWidth else maxWidth
                            SelectionContainer(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .horizontalScroll(hScroll)
                            ) {
                                LazyColumn(
                                    modifier = Modifier
                                        .width(contentWidth)
                                        .fillMaxHeight()
                                        .padding(vertical = 8.dp)
                                ) {
                                    itemsIndexed(
                                        items = rawLines,
                                        key = { index, _ -> index },
                                        contentType = { _, _ -> "text_preview_line" }
                                    ) { index, rawLine ->
                                        val lineText = remember(rawLine, detectedLang, agyColors, defaultColor) {
                                            SyntaxHighlighter.highlight(
                                                code = rawLine,
                                                language = detectedLang,
                                                colors = agyColors,
                                                defaultTextColor = defaultColor
                                            )
                                        }
                                        PreviewCodeLineRow(
                                            lineNumber = index + 1,
                                            content = lineText,
                                            wrapLines = false,
                                            codeTypo = codeTypo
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
}

@Composable
private fun PreviewCodeLineRow(
    lineNumber: Int,
    content: AnnotatedString,
    wrapLines: Boolean,
    codeTypo: com.agymobile.ui.theme.AgyCodeTypography
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 1.dp),
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = lineNumber.toString(),
            style = codeTypo.lineNumber,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
            textAlign = TextAlign.End,
            maxLines = 1,
            modifier = Modifier.width(38.dp)
        )
        Spacer(modifier = Modifier.width(10.dp))
        Text(
            text = content,
            style = codeTypo.codeBlock,
            color = MaterialTheme.colorScheme.onSurface,
            softWrap = wrapLines,
            maxLines = if (wrapLines) Int.MAX_VALUE else 1,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun BinaryAttachmentDialog(
    state: AttachmentPreviewState.BinaryReady,
    onCreateShareableUri: (String) -> Uri?,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val agyColors = AgyTheme.colors
    var openError by remember(state) { mutableStateOf<String?>(null) }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            shadowElevation = 10.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 22.dp, vertical = 22.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(56.dp)
                        .clip(CircleShape)
                        .background(agyColors.popoverIconBadge),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.InsertDriveFile,
                        contentDescription = null,
                        modifier = Modifier.size(26.dp),
                        tint = MaterialTheme.colorScheme.onSurface
                    )
                }

                Text(
                    text = state.filename.ifBlank { "附件文件" },
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )

                val meta = buildList {
                    if (state.mimeType.isNotBlank()) add(state.mimeType)
                    if (state.sizeBytes > 0L) add(formatPreviewBytes(state.sizeBytes))
                }.joinToString(" · ")
                if (meta.isNotBlank()) {
                    Text(
                        text = meta,
                        style = AgyTheme.codeTypography.badgeMono,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                }

                Text(
                    text = "该文件为二进制格式，可调用系统已安装的对应应用打开查看。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )

                if (!openError.isNullOrBlank()) {
                    Text(
                        text = openError.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center
                    )
                }

                Spacer(modifier = Modifier.height(4.dp))

                Button(
                    onClick = {
                        launchExternalViewer(
                            context = context,
                            filePath = state.filePath,
                            mimeType = state.mimeType.ifBlank { "*/*" },
                            onCreateShareableUri = onCreateShareableUri,
                            onError = { openError = it }
                        )
                    },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("用其他应用打开")
                }

                OutlinedButton(
                    onClick = onDismiss,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("关闭")
                }
            }
        }
    }
}

@Composable
private fun LoadingAttachmentDialog(
    state: AttachmentPreviewState.Loading,
    onDismiss: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            shadowElevation = 12.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(AgyTheme.colors.popoverIconBadge),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(22.dp),
                        strokeWidth = 2.2.dp,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                Text(
                    text = state.filename.ifBlank { "正在加载附件…" },
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = if (state.sizeBytes > 0L) {
                        "正在获取内容 · ${formatPreviewBytes(state.sizeBytes)}"
                    } else {
                        "正在获取附件内容…"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedButton(
                    onClick = onDismiss,
                    shape = RoundedCornerShape(999.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Text("取消")
                }
            }
        }
    }
}

@Composable
private fun ErrorAttachmentDialog(
    state: AttachmentPreviewState.Error,
    onDismiss: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            shadowElevation = 12.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.errorContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Filled.ErrorOutline,
                        contentDescription = null,
                        modifier = Modifier.size(24.dp),
                        tint = MaterialTheme.colorScheme.error
                    )
                }
                Text(
                    text = state.filename.ifBlank { "无法预览附件" },
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = state.message.ifBlank { "附件加载失败或已超过服务端保留期限。" },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(2.dp))
                OutlinedButton(
                    onClick = onDismiss,
                    shape = RoundedCornerShape(999.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("关闭")
                }
            }
        }
    }
}

private fun launchExternalViewer(
    context: Context,
    filePath: String,
    mimeType: String,
    onCreateShareableUri: (String) -> Uri?,
    onError: (String) -> Unit
) {
    val uri = onCreateShareableUri(filePath)
    if (uri == null) {
        onError("无法生成文件共享链接，请稍后重试。")
        return
    }
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, mimeType.ifBlank { "*/*" })
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        onError("设备上未找到可打开此类型文件的应用。")
    } catch (err: Exception) {
        onError(err.message ?: "无法调用外部应用打开文件。")
    }
}

private const val MAX_CLIPBOARD_PREVIEW_CHARS = 250_000

private fun formatPreviewBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = 1024.0
    val mb = kb * 1024.0
    return when {
        bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
        bytes >= kb -> String.format(Locale.US, "%.1f KB", bytes / kb)
        else -> "$bytes B"
    }
}
