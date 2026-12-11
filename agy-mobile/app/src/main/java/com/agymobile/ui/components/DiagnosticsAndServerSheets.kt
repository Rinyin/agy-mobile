package com.agymobile.ui.components

import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.MonitorHeart
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agymobile.model.AgyJson
import com.agymobile.model.DiagnosticsSnapshot
import com.agymobile.model.PairingInfoResponse
import com.agymobile.model.PairingRotateResponse
import com.agymobile.model.ProjectSummary
import com.agymobile.ui.theme.AgyTheme
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.delay
import java.util.Locale

/**
 * Redacted operational Diagnostics BottomSheet (`GET /api/v1/diagnostics`).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticsSheet(
    serverName: String,
    snapshot: DiagnosticsSnapshot?,
    isLoading: Boolean,
    error: String?,
    unsupported: Boolean,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val agyColors = AgyTheme.colors
    val clipboard = LocalClipboardManager.current
    val haptics = LocalHapticFeedback.current
    var copied by remember { mutableStateOf(false) }

    if (copied) {
        LaunchedEffect(Unit) {
            delay(1600)
            copied = false
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.MonitorHeart,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.onSurface
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "系统诊断",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    if (serverName.isNotBlank()) {
                        Text(
                            text = serverName,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                IconButton(
                    onClick = onRefresh,
                    enabled = !isLoading,
                    modifier = Modifier.size(36.dp)
                ) {
                    if (isLoading) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 1.8.dp)
                    } else {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = "刷新诊断信息",
                            modifier = Modifier.size(19.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            when {
                unsupported -> {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "当前服务端 agy-bridge 版本暂不支持系统诊断接口（需要 v0.8.0+）。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(14.dp)
                        )
                    }
                }
                !error.isNullOrBlank() && snapshot == null -> {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.errorContainer,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.35f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = error,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(14.dp)
                        )
                    }
                }
                isLoading && snapshot == null -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(140.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                    }
                }
                snapshot != null -> {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            DiagnosticRow("Bridge 版本", snapshot.bridgeVersion.ifBlank { "未知" })
                            DiagnosticRow(
                                label = "agy 运行时",
                                value = if (snapshot.agyReady) "已就绪" else "正在初始化",
                                valueColor = if (snapshot.agyReady) agyColors.online else agyColors.warning
                            )
                            DiagnosticRow("运行时长", formatUptimeSeconds(snapshot.uptimeSec))
                            val platformInfo = listOf(snapshot.os, snapshot.arch, snapshot.goVersion)
                                .filter { it.isNotBlank() }
                                .joinToString(" · ")
                            if (platformInfo.isNotBlank()) {
                                DiagnosticRow("运行环境", platformInfo)
                            }
                            if (snapshot.dbEpoch.isNotBlank()) {
                                DiagnosticRow("db_epoch", snapshot.dbEpoch)
                            }
                            val warm = snapshot.warmPool
                            DiagnosticRow(
                                label = "Warm Pool",
                                value = when {
                                    warm == null -> "未启用"
                                    !warm.enabled -> "已关闭"
                                    warm.pausedReason.isNotBlank() -> "暂停 (${warm.pausedReason})"
                                    else -> "就绪 ${warm.readyCount} · 预热 ${warm.warmingCount} · 命中 ${warm.hits + warm.inflightHits}"
                                }
                            )
                            val proxy = snapshot.proxy
                            val effectiveProxyUrl = proxy?.let { p ->
                                p.effectiveUrl.ifBlank {
                                    p.httpsProxy.ifBlank { p.httpProxy.ifBlank { p.allProxy } }
                                }
                            }.orEmpty()
                            DiagnosticRow(
                                label = "代理模式（已脱敏）",
                                value = when {
                                    proxy == null -> "未知"
                                    effectiveProxyUrl.isNotBlank() -> "${proxy.mode.ifBlank { "proxy" }} ($effectiveProxyUrl)"
                                    else -> proxy.mode.ifBlank { "direct" }
                                }
                            )
                            val sqlite = snapshot.sqlite
                            if (sqlite != null) {
                                DiagnosticRow(
                                    label = "SQLite / WAL",
                                    value = "${formatDiagBytes(sqlite.dbBytes)} / ${formatDiagBytes(sqlite.walBytes)}"
                                )
                                DiagnosticRow(
                                    label = "会话 / 事件 / 待审批",
                                    value = "${sqlite.sessionCount} / ${sqlite.eventCount} / ${sqlite.pendingPermissions}"
                                )
                            }
                            DiagnosticRow("WebSocket 连接数", snapshot.wsClients.toString())
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Shield,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                            tint = agyColors.online
                        )
                        Text(
                            text = "已自动脱敏，不含令牌、代理密码或凭据信息",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    Button(
                        onClick = {
                            val jsonText = runCatching {
                                AgyJson.encodeToString(DiagnosticsSnapshot.serializer(), snapshot)
                            }.getOrDefault(snapshot.toString())
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            clipboard.setText(AnnotatedString(jsonText))
                            copied = true
                        },
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(
                            imageVector = if (copied) Icons.Filled.Check else Icons.Filled.ContentCopy,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(if (copied) "已复制诊断 JSON" else "复制诊断信息")
                    }
                }
            }
        }
    }
}

@Composable
private fun DiagnosticRow(
    label: String,
    value: String,
    valueColor: Color = MaterialTheme.colorScheme.onSurface
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(0.45f)
        )
        Text(
            text = value,
            style = AgyTheme.codeTypography.badgeMono,
            color = valueColor,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(0.55f)
        )
    }
}

/**
 * Project Whitelist Manager Sheet (`POST /api/v1/projects`, `DELETE /api/v1/projects/{pid}`).
 * Blocks `.gemini` segments client-side before sending any request and confirms removal with AlertDialog.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProjectManagerSheet(
    projects: List<ProjectSummary>,
    isMutating: Boolean,
    error: String?,
    onClearError: () -> Unit,
    onAddProject: (path: String, name: String, onSuccess: () -> Unit) -> Unit,
    onRemoveProject: (projectId: String) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var pathDraft by rememberSaveable { mutableStateOf("") }
    var nameDraft by rememberSaveable { mutableStateOf("") }
    var localValidationError by remember { mutableStateOf<String?>(null) }
    var projectPendingRemoval by remember { mutableStateOf<ProjectSummary?>(null) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.Folder,
                    contentDescription = null,
                    modifier = Modifier.size(19.dp),
                    tint = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "项目管理（白名单工作区）",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "添加项目",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    OutlinedTextField(
                        value = pathDraft,
                        onValueChange = {
                            pathDraft = it
                            localValidationError = null
                            onClearError()
                        },
                        label = { Text("服务器绝对目录路径") },
                        placeholder = { Text("例如 /home/dev/repo 或 D:\\code\\repo") },
                        singleLine = true,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = nameDraft,
                        onValueChange = {
                            if (it.length <= 80) nameDraft = it
                        },
                        label = { Text("显示名称（可选）") },
                        placeholder = { Text("留空默认取目录名") },
                        singleLine = true,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    val shownError = localValidationError ?: error
                    if (!shownError.isNullOrBlank()) {
                        Text(
                            text = shownError,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        Button(
                            onClick = {
                                val blocked = FileLinkResolver.validateProjectRegistrationPath(pathDraft)
                                if (blocked != null) {
                                    localValidationError = blocked
                                } else {
                                    onAddProject(pathDraft.trim(), nameDraft.trim()) {
                                        pathDraft = ""
                                        nameDraft = ""
                                        localValidationError = null
                                    }
                                }
                            },
                            enabled = pathDraft.trim().isNotEmpty() && !isMutating,
                            shape = RoundedCornerShape(999.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Add,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("添加项目")
                        }
                    }
                }
            }

            HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)

            if (projects.isEmpty()) {
                Text(
                    text = "当前服务器尚未配置白名单项目。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp)
                ) {
                    itemsIndexed(
                        items = projects,
                        key = { idx, p -> "proj_${idx}_${p.id}" },
                        contentType = { _, _ -> "project_manage_row" }
                    ) { _, proj ->
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 12.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Text(
                                        text = proj.name.ifBlank { proj.id },
                                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (proj.path.isNotBlank()) {
                                        Text(
                                            text = proj.path,
                                            style = AgyTheme.codeTypography.badgeMono,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                IconButton(
                                    onClick = { projectPendingRemoval = proj },
                                    enabled = !isMutating,
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.DeleteOutline,
                                        contentDescription = "移除项目",
                                        modifier = Modifier.size(17.dp),
                                        tint = MaterialTheme.colorScheme.error
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    val removing = projectPendingRemoval
    if (removing != null) {
        AlertDialog(
            onDismissRequest = { projectPendingRemoval = null },
            title = { Text("移除白名单项目？") },
            text = {
                Text("确认将「${removing.name.ifBlank { removing.id }}」从 Bridge 白名单中移除吗？此操作仅修改配置，不会删除服务器上的任何文件。")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        projectPendingRemoval = null
                        onRemoveProject(removing.id)
                    }
                ) {
                    Text("移除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { projectPendingRemoval = null }) {
                    Text("取消")
                }
            }
        )
    }
}

/**
 * Pairing info & Access Token Rotation Sheet (`GET /api/v1/pairing`, `POST /api/v1/pairing/rotate`).
 * Renders QR bitmap via ZXing when a fresh `pairing_uri` is returned after rotation.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ServerPairingAndRotateSheet(
    serverName: String,
    pairingInfo: PairingInfoResponse?,
    rotatedResult: PairingRotateResponse?,
    isLoading: Boolean,
    isRotating: Boolean,
    error: String?,
    unsupported: Boolean,
    onRefresh: () -> Unit,
    onRotateToken: () -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val agyColors = AgyTheme.colors
    val clipboard = LocalClipboardManager.current
    val haptics = LocalHapticFeedback.current
    var showRotateConfirm by remember { mutableStateOf(false) }
    var copiedLabel by remember { mutableStateOf<String?>(null) }

    if (copiedLabel != null) {
        LaunchedEffect(copiedLabel) {
            delay(1600)
            copiedLabel = null
        }
    }

    val qrBitmap = remember(rotatedResult?.pairingUri) {
        val uri = rotatedResult?.pairingUri?.trim().orEmpty()
        if (uri.isEmpty()) null else generateQrCodeBitmap(uri, sizePx = 420)
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.QrCode2,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.onSurface
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "配对与令牌轮换",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    if (serverName.isNotBlank()) {
                        Text(
                            text = serverName,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                IconButton(
                    onClick = onRefresh,
                    enabled = !isLoading && !isRotating,
                    modifier = Modifier.size(34.dp)
                ) {
                    if (isLoading) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 1.8.dp)
                    } else {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = "刷新配对信息",
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            if (unsupported) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "当前 Bridge 版本暂不支持远程配对信息与令牌轮换接口。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(14.dp)
                    )
                }
            } else {
                if (!error.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.errorContainer,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.35f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = error,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(12.dp)
                        )
                    }
                }

                if (pairingInfo != null) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (pairingInfo.url.isNotBlank()) {
                                DiagnosticRow("默认访问地址", pairingInfo.url)
                            }
                            if (pairingInfo.listen.isNotBlank()) {
                                DiagnosticRow("远程监听", pairingInfo.listen)
                            }
                            if (pairingInfo.localListen.isNotBlank()) {
                                DiagnosticRow("本地监听", pairingInfo.localListen)
                            }
                            if (pairingInfo.tailscaleIp.isNotBlank()) {
                                DiagnosticRow("Tailscale IP", pairingInfo.tailscaleIp)
                            }
                            if (pairingInfo.privateIp.isNotBlank()) {
                                DiagnosticRow("内网 IP", pairingInfo.privateIp)
                            }
                            if (pairingInfo.urls.isNotEmpty()) {
                                HorizontalDivider(
                                    thickness = 0.5.dp,
                                    color = MaterialTheme.colorScheme.outlineVariant,
                                    modifier = Modifier.padding(vertical = 2.dp)
                                )
                                Text(
                                    text = "可用私网地址（点击复制）",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                pairingInfo.urls.forEach { urlItem ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(8.dp))
                                            .clickable {
                                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                clipboard.setText(AnnotatedString(urlItem))
                                                copiedLabel = urlItem
                                            }
                                            .padding(horizontal = 8.dp, vertical = 5.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(
                                            text = urlItem,
                                            style = AgyTheme.codeTypography.badgeMono,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Icon(
                                            imageVector = if (copiedLabel == urlItem) Icons.Filled.Check else Icons.Filled.ContentCopy,
                                            contentDescription = "复制地址",
                                            modifier = Modifier.size(14.dp),
                                            tint = if (copiedLabel == urlItem) agyColors.online else MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (rotatedResult != null) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(1.dp, agyColors.online.copy(alpha = 0.45f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = if (rotatedResult.rawToken.isNotBlank()) {
                                    "新令牌已生效，本机已自动更新并重连"
                                } else {
                                    "令牌已轮换，请使用新配对码重新配对本机"
                                },
                                style = MaterialTheme.typography.labelLarge,
                                color = agyColors.online
                            )
                            if (qrBitmap != null) {
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(Color.White)
                                        .padding(10.dp)
                                ) {
                                    Image(
                                        bitmap = qrBitmap.asImageBitmap(),
                                        contentDescription = "新配对二维码",
                                        modifier = Modifier.size(188.dp)
                                    )
                                }
                            }
                            if (rotatedResult.pairingUri.isNotBlank()) {
                                OutlinedButton(
                                    onClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        clipboard.setText(AnnotatedString(rotatedResult.pairingUri))
                                        copiedLabel = "pairing_uri"
                                    },
                                    shape = RoundedCornerShape(999.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Icon(
                                        imageVector = if (copiedLabel == "pairing_uri") Icons.Filled.Check else Icons.Filled.ContentCopy,
                                        contentDescription = null,
                                        modifier = Modifier.size(15.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(if (copiedLabel == "pairing_uri") "已复制配对 URI" else "复制新配对 URI（供其他设备导入）")
                                }
                            }
                        }
                    }
                }

                Button(
                    onClick = { showRotateConfirm = true },
                    enabled = !isRotating,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer
                    ),
                    shape = RoundedCornerShape(999.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    if (isRotating) {
                        CircularProgressIndicator(modifier = Modifier.size(15.dp), strokeWidth = 1.8.dp)
                        Spacer(modifier = Modifier.width(6.dp))
                    } else {
                        Icon(
                            imageVector = Icons.Filled.Key,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                    }
                    Text("轮换访问令牌")
                }
            }
        }
    }

    if (showRotateConfirm) {
        AlertDialog(
            onDismissRequest = { showRotateConfirm = false },
            title = { Text("确认轮换访问令牌？") },
            text = {
                Text(
                    "轮换后旧令牌会立即失效，其他已配对设备需要重新扫码配对。\n" +
                        "本机在收到服务端新令牌后将自动保存到 Keystore 并平滑重连 WebSocket。"
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showRotateConfirm = false
                        onRotateToken()
                    }
                ) {
                    Text("确认轮换", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showRotateConfirm = false }) {
                    Text("取消")
                }
            }
        )
    }
}

private fun generateQrCodeBitmap(content: String, sizePx: Int): Bitmap? = runCatching {
    val hints = mapOf(EncodeHintType.MARGIN to 1)
    val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
    val width = matrix.width
    val height = matrix.height
    val pixels = IntArray(width * height)
    for (y in 0 until height) {
        val rowOffset = y * width
        for (x in 0 until width) {
            pixels[rowOffset + x] = if (matrix.get(x, y)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        }
    }
    Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
}.getOrNull()

private fun formatUptimeSeconds(totalSeconds: Long): String {
    val safe = totalSeconds.coerceAtLeast(0L)
    val days = safe / 86_400L
    val hours = (safe % 86_400L) / 3_600L
    val minutes = (safe % 3_600L) / 60L
    val secs = safe % 60L
    return when {
        days > 0L -> "${days}d ${hours}h ${minutes}m"
        hours > 0L -> "${hours}h ${minutes}m"
        minutes > 0L -> "${minutes}m ${secs}s"
        else -> "${secs}s"
    }
}

private fun formatDiagBytes(bytes: Long): String {
    val safe = bytes.coerceAtLeast(0L)
    val kb = 1024.0
    val mb = kb * 1024.0
    return when {
        safe >= mb -> String.format(Locale.US, "%.2f MB", safe / mb)
        safe >= kb -> String.format(Locale.US, "%.1f KB", safe / kb)
        else -> "$safe B"
    }
}
