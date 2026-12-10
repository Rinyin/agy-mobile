package com.agymobile.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material3.Button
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agymobile.model.ProxyMode
import com.agymobile.model.ProxyStatus
import com.agymobile.ui.theme.AgyTheme

/**
 * Compact live summary shown in the Side Drawer & Settings proxy status card
 * (e.g. "系统代理 · 127.0.0.1:7897", "直连", or "待重载 · 127.0.0.1:7897").
 */
fun buildProxyDrawerSummary(status: ProxyStatus?): String? {
    if (status == null) return null
    val modeLabel = formatProxyModeLabel(status.normalizedMode)
    val shortHost = status.displayProxyUrl
        .removePrefix("https://")
        .removePrefix("http://")
        .trimEnd('/')
    return buildList {
        if (status.reloadPending) add("待重载")
        add(modeLabel)
        if (shortHost.isNotBlank() && status.normalizedMode != ProxyMode.DIRECT) {
            add(shortHost)
        }
    }.joinToString(" · ")
}

fun formatProxyModeLabel(mode: String): String = when (mode.trim().lowercase()) {
    ProxyMode.SYSTEM, "auto" -> "系统代理"
    ProxyMode.ENV, "environment" -> "环境变量"
    ProxyMode.MANUAL -> "手动代理"
    ProxyMode.DIRECT, "none", "off" -> "直连"
    else -> mode.ifBlank { "系统代理" }
}

fun formatProxySourceLabel(source: String): String = when (source.trim().lowercase()) {
    "windows_registry", "wininet", "registry" -> "Windows 系统代理 (WinINET)"
    "windows_pac", "pac", "wpad" -> "Windows 自动配置脚本 (PAC)"
    "env", "environment" -> "环境变量 (HTTP_PROXY / HTTPS_PROXY)"
    "manual" -> "手动配置"
    "direct", "none", "" -> "直连（未启用代理）"
    else -> source
}

/**
 * Compact inline status card embedded inside Settings sheet so users can inspect remote bridge
 * proxy state and jump directly to [ProxyStatusSheet] or trigger a quick reload.
 */
@Composable
fun ProxyStatusInlineCard(
    platform: String,
    status: ProxyStatus?,
    isUpdating: Boolean,
    onOpenSheet: () -> Unit,
    onReload: () -> Unit,
    modifier: Modifier = Modifier
) {
    val agyColors = AgyTheme.colors
    val summary = buildProxyDrawerSummary(status) ?: when {
        platform.startsWith("windows", ignoreCase = true) -> "Windows 系统代理（点击查看）"
        else -> "点击查看或管理远程代理"
    }
    val dotColor = when {
        status == null -> agyColors.offline
        status.error.isNotBlank() -> MaterialTheme.colorScheme.error
        status.reloadPending -> agyColors.warning
        status.isUsingProxy || status.normalizedMode == ProxyMode.DIRECT -> agyColors.online
        else -> agyColors.offline
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onOpenSheet)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                imageVector = Icons.Outlined.Language,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = dotColor
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "服务端代理",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    if (status?.reloadPending == true) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = agyColors.warningContainer
                        ) {
                            Text(
                                text = "待重载",
                                style = MaterialTheme.typography.labelSmall,
                                color = agyColors.onWarningContainer,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                            )
                        }
                    }
                }
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (status != null) {
                IconButton(
                    onClick = onReload,
                    enabled = !isUpdating,
                    modifier = Modifier.size(32.dp)
                ) {
                    if (isUpdating) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 1.8.dp
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Filled.Sync,
                            contentDescription = "重载代理",
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            Icon(
                imageVector = Icons.Filled.ChevronRight,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**
 * Calm monochrome ModalBottomSheet displaying the connected `agy-bridge` proxy mode
 * (`system`/`manual`/`direct`), effective proxy URL, NO_PROXY list, pending reload badge,
 * one-tap mode switch, and one-tap Reload Proxy action.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProxyStatusSheet(
    platform: String,
    status: ProxyStatus?,
    isLoading: Boolean,
    isUpdating: Boolean,
    error: String?,
    unsupported: Boolean,
    onRefresh: () -> Unit,
    onUpdateProxy: (mode: String, manualUrl: String?, manualNoProxy: String?) -> Unit,
    onReloadProxy: (force: Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val agyColors = AgyTheme.colors

    var editingManual by rememberSaveable { mutableStateOf(false) }
    var manualUrlInput by rememberSaveable { mutableStateOf("") }
    var manualNoProxyInput by rememberSaveable { mutableStateOf("") }

    LaunchedEffect(status?.manualUrl, status?.manualNoProxy, status?.displayProxyUrl, status?.normalizedMode) {
        if (status != null) {
            if (manualUrlInput.isBlank()) {
                manualUrlInput = status.manualUrl.ifBlank { status.displayProxyUrl }
            }
            if (manualNoProxyInput.isBlank()) {
                manualNoProxyInput = status.manualNoProxy.ifBlank { status.effectiveNoProxy }
            }
            if (status.normalizedMode == ProxyMode.MANUAL) {
                editingManual = true
            }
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
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Header: title + optional platform badge + Refresh icon
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "服务端代理",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1
                    )
                    if (platform.isNotBlank()) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                        ) {
                            Text(
                                text = platform,
                                style = AgyTheme.codeTypography.badgeMono,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }
                    }
                }

                IconButton(
                    onClick = onRefresh,
                    enabled = !isLoading && !isUpdating,
                    modifier = Modifier.size(36.dp)
                ) {
                    if (isLoading) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 1.8.dp
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = "刷新代理状态",
                            modifier = Modifier.size(19.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            when {
                unsupported -> ProxyInfoCard(
                    isError = false,
                    title = "旧版 Bridge 暂不支持代理管理",
                    message = "当前连接的 agy-bridge 未提供 /api/v1/system/proxy 接口，请升级服务端至支持系统代理自动注入的最新版本。",
                    actionLabel = "重新检测",
                    onAction = onRefresh
                )

                isLoading && status == null -> {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 20.dp, vertical = 28.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(24.dp),
                                strokeWidth = 2.2.dp
                            )
                            Text(
                                text = "正在获取服务端代理状态…",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }

                !error.isNullOrBlank() && status == null -> ProxyInfoCard(
                    isError = true,
                    title = "无法获取代理状态",
                    message = error,
                    actionLabel = "重试",
                    onAction = onRefresh
                )

                status != null -> {
                    if (!error.isNullOrBlank()) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.errorContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.ErrorOutline,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                    tint = MaterialTheme.colorScheme.error
                                )
                                Text(
                                    text = error,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }

                    // Pending reload amber notice
                    if (status.reloadPending) {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = agyColors.warningContainer,
                            border = BorderStroke(1.dp, agyColors.warning.copy(alpha = 0.4f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.WarningAmber,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                    tint = agyColors.warning
                                )
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Text(
                                        text = "代理变更待重载",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = agyColors.onWarningContainer
                                    )
                                    Text(
                                        text = if (status.activeTurns > 0) {
                                            "当前有 ${status.activeTurns} 个任务运行中，空闲后将自动重载。"
                                        } else {
                                            "点击右侧立即重载，将最新代理注入 agy 进程。"
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = agyColors.onWarningContainer
                                    )
                                }
                                TextButton(
                                    onClick = { onReloadProxy(true) },
                                    enabled = !isUpdating
                                ) {
                                    Text(
                                        text = "立即重载",
                                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                        color = agyColors.onWarningContainer
                                    )
                                }
                            }
                        }
                    }

                    // Current effective proxy summary card
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(8.dp)
                                            .clip(CircleShape)
                                            .background(
                                                when {
                                                    status.error.isNotBlank() -> MaterialTheme.colorScheme.error
                                                    status.reloadPending -> agyColors.warning
                                                    else -> agyColors.online
                                                }
                                            )
                                    )
                                    Text(
                                        text = formatProxyModeLabel(status.normalizedMode),
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                                Text(
                                    text = if (status.isUsingProxy) "代理已生效" else "直连模式",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            ProxyDetailRow(
                                label = "生效代理地址",
                                value = if (status.normalizedMode == ProxyMode.DIRECT) {
                                    "直连（已清除代理环境变量）"
                                } else {
                                    status.displayProxyUrl.ifBlank { "未检测到代理（直连）" }
                                },
                                mono = status.displayProxyUrl.isNotBlank() && status.normalizedMode != ProxyMode.DIRECT
                            )

                            ProxyDetailRow(
                                label = "代理来源",
                                value = formatProxySourceLabel(status.effectiveSource),
                                mono = false
                            )

                            if (status.effectiveAutoConfigUrl.isNotBlank()) {
                                ProxyDetailRow(
                                    label = "PAC 地址",
                                    value = status.effectiveAutoConfigUrl,
                                    mono = true
                                )
                            }

                            if (status.effectiveNoProxy.isNotBlank()) {
                                ProxyDetailRow(
                                    label = "绕过列表 (NO_PROXY)",
                                    value = status.effectiveNoProxy,
                                    mono = true
                                )
                            }

                            if (status.error.isNotBlank()) {
                                Text(
                                    text = "异常：${status.error}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }

                    // Mode toggle pills (2x2 clean grid supporting system / env / manual / direct)
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "代理模式切换",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            ProxyModePill(
                                label = "跟随系统",
                                selected = !editingManual && status.normalizedMode == ProxyMode.SYSTEM,
                                enabled = !isUpdating,
                                onClick = {
                                    editingManual = false
                                    if (status.normalizedMode != ProxyMode.SYSTEM) {
                                        onUpdateProxy(ProxyMode.SYSTEM, null, null)
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            )
                            ProxyModePill(
                                label = "环境变量",
                                selected = !editingManual && status.normalizedMode == ProxyMode.ENV,
                                enabled = !isUpdating,
                                onClick = {
                                    editingManual = false
                                    if (status.normalizedMode != ProxyMode.ENV) {
                                        onUpdateProxy(ProxyMode.ENV, null, null)
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            ProxyModePill(
                                label = "手动配置",
                                selected = editingManual || status.normalizedMode == ProxyMode.MANUAL,
                                enabled = !isUpdating,
                                onClick = {
                                    editingManual = true
                                    if (manualUrlInput.isBlank()) {
                                        manualUrlInput = status.manualUrl.ifBlank { status.displayProxyUrl }
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            )
                            ProxyModePill(
                                label = "直连",
                                selected = !editingManual && status.normalizedMode == ProxyMode.DIRECT,
                                enabled = !isUpdating,
                                onClick = {
                                    editingManual = false
                                    if (status.normalizedMode != ProxyMode.DIRECT) {
                                        onUpdateProxy(ProxyMode.DIRECT, null, null)
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }

                    // Manual proxy configuration fields when manual mode is active/selected
                    if (editingManual) {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                OutlinedTextField(
                                    value = manualUrlInput,
                                    onValueChange = { manualUrlInput = it },
                                    label = { Text("手动代理地址") },
                                    placeholder = { Text("http://127.0.0.1:7897") },
                                    singleLine = true,
                                    enabled = !isUpdating,
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.fillMaxWidth()
                                )
                                OutlinedTextField(
                                    value = manualNoProxyInput,
                                    onValueChange = { manualNoProxyInput = it },
                                    label = { Text("绕过列表 NO_PROXY（可选）") },
                                    placeholder = { Text("localhost,127.0.0.1,::1") },
                                    singleLine = true,
                                    enabled = !isUpdating,
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Button(
                                    onClick = {
                                        onUpdateProxy(
                                            ProxyMode.MANUAL,
                                            manualUrlInput.trim(),
                                            manualNoProxyInput.trim().ifBlank { null }
                                        )
                                    },
                                    enabled = !isUpdating && manualUrlInput.trim().isNotEmpty(),
                                    shape = RoundedCornerShape(999.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text("保存并应用手动代理")
                                }
                            }
                        }
                    }

                    // One-tap Reload Proxy action
                    HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
                    OutlinedButton(
                        onClick = { onReloadProxy(false) },
                        enabled = !isUpdating,
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        if (isUpdating) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                        } else {
                            Icon(
                                imageVector = Icons.Filled.Sync,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                        }
                        Text("重新检测并重载服务端代理")
                    }

                    Text(
                        text = "agy-bridge 会将生效代理自动注入官方 agy acp 及 CLI 子进程，Windows 下无需开启全局 TUN。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun ProxyDetailRow(
    label: String,
    value: String,
    mono: Boolean
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = if (mono) AgyTheme.codeTypography.filePath else MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

@Composable
private fun ProxyModePill(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(
            width = 1.dp,
            color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outlineVariant
        ),
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(enabled = enabled, onClick = onClick)
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(vertical = 9.dp, horizontal = 6.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                ),
                color = if (selected) {
                    MaterialTheme.colorScheme.surface
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ProxyInfoCard(
    isError: Boolean,
    title: String,
    message: String,
    actionLabel: String,
    onAction: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = if (isError) Icons.Filled.ErrorOutline else Icons.Filled.Info,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = if (isError) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(2.dp))
            OutlinedButton(
                onClick = onAction,
                shape = RoundedCornerShape(10.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Refresh,
                    contentDescription = null,
                    modifier = Modifier.size(15.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(actionLabel)
            }
        }
    }
}
