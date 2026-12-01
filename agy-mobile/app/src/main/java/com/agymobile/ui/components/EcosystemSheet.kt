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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material3.AlertDialog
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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agymobile.model.AddMcpServerRequest
import com.agymobile.model.AgentItem
import com.agymobile.model.AgentListResponse
import com.agymobile.model.McpListResponse
import com.agymobile.model.McpServerItem
import com.agymobile.model.PluginItem
import com.agymobile.model.PluginListResponse
import com.agymobile.ui.theme.AgyTheme

enum class EcosystemTab {
    MCP,
    PLUGINS,
    AGENTS
}

/**
 * Compact live summary shown in the Side Drawer's "Antigravity 生态" row once loaded
 * (e.g. "2 MCP · 3 插件 · 4 代理"). Returns null before first load or when unsupported.
 */
fun buildEcosystemDrawerSummary(
    mcpResponse: McpListResponse?,
    pluginsResponse: PluginListResponse?,
    agentsResponse: AgentListResponse?
): String? {
    val parts = buildList {
        if (mcpResponse != null && mcpResponse.available) {
            add("${mcpResponse.servers.size} MCP")
        }
        if (pluginsResponse != null && pluginsResponse.available) {
            add("${pluginsResponse.plugins.size} 插件")
        }
        if (agentsResponse != null && agentsResponse.available) {
            add("${agentsResponse.agents.size} 代理")
        }
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

/**
 * Splits a user-entered command argument string into tokens, respecting simple double/single quotes.
 */
internal fun parseMcpArgsInput(raw: String): List<String> {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return emptyList()
    val result = ArrayList<String>()
    val current = StringBuilder()
    var inQuotes: Char? = null
    for (ch in trimmed) {
        when {
            inQuotes != null -> {
                if (ch == inQuotes) {
                    inQuotes = null
                } else {
                    current.append(ch)
                }
            }
            ch == '"' || ch == '\'' -> {
                inQuotes = ch
            }
            ch.isWhitespace() -> {
                if (current.isNotEmpty()) {
                    result.add(current.toString())
                    current.clear()
                }
            }
            else -> current.append(ch)
        }
    }
    if (current.isNotEmpty()) {
        result.add(current.toString())
    }
    return result
}

/**
 * Calm monochrome ModalBottomSheet for managing official `agy` CLI ecosystem resources:
 * - MCP servers (`agy mcp list/add/enable/disable/remove`)
 * - Plugins (`agy plugin list/install/enable/disable/uninstall`)
 * - Agents (`agy agents`)
 * Gracefully degrades to a friendly "Unsupported on older bridge" state when connected to legacy bridges.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EcosystemSheet(
    mcpResponse: McpListResponse?,
    isLoadingMcp: Boolean,
    mcpError: String?,
    mcpUnsupported: Boolean,
    mutatingMcpNames: Set<String>,
    isAddingMcp: Boolean,
    pluginsResponse: PluginListResponse?,
    isLoadingPlugins: Boolean,
    pluginsError: String?,
    pluginsUnsupported: Boolean,
    mutatingPluginNames: Set<String>,
    isInstallingPlugin: Boolean,
    agentsResponse: AgentListResponse?,
    isLoadingAgents: Boolean,
    agentsError: String?,
    agentsUnsupported: Boolean,
    onRefreshMcp: () -> Unit,
    onAddMcp: (request: AddMcpServerRequest, onSuccess: () -> Unit) -> Unit,
    onToggleMcp: (name: String, enabled: Boolean) -> Unit,
    onRemoveMcp: (name: String) -> Unit,
    onRefreshPlugins: () -> Unit,
    onInstallPlugin: (target: String, onSuccess: () -> Unit) -> Unit,
    onTogglePlugin: (name: String, enabled: Boolean) -> Unit,
    onUninstallPlugin: (name: String) -> Unit,
    onRefreshAgents: () -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var selectedTab by rememberSaveable { mutableStateOf(EcosystemTab.MCP) }
    var showAddMcpDialog by rememberSaveable { mutableStateOf(false) }
    var showInstallPluginDialog by rememberSaveable { mutableStateOf(false) }
    var mcpPendingRemoval by remember { mutableStateOf<McpServerItem?>(null) }
    var pluginPendingUninstall by remember { mutableStateOf<PluginItem?>(null) }

    val isCurrentTabLoading = when (selectedTab) {
        EcosystemTab.MCP -> isLoadingMcp
        EcosystemTab.PLUGINS -> isLoadingPlugins
        EcosystemTab.AGENTS -> isLoadingAgents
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
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Antigravity 生态",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1
                )
                IconButton(
                    onClick = {
                        when (selectedTab) {
                            EcosystemTab.MCP -> onRefreshMcp()
                            EcosystemTab.PLUGINS -> onRefreshPlugins()
                            EcosystemTab.AGENTS -> onRefreshAgents()
                        }
                    },
                    enabled = !isCurrentTabLoading,
                    modifier = Modifier.size(36.dp)
                ) {
                    if (isCurrentTabLoading) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 1.8.dp
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = "刷新",
                            modifier = Modifier.size(19.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // 3-tab monochrome pill bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                EcosystemTabPill(
                    label = mcpResponse?.takeIf { it.available }?.let { "MCP (${it.servers.size})" } ?: "MCP",
                    selected = selectedTab == EcosystemTab.MCP,
                    onClick = { selectedTab = EcosystemTab.MCP },
                    modifier = Modifier.weight(1f)
                )
                EcosystemTabPill(
                    label = pluginsResponse?.takeIf { it.available }?.let { "插件 (${it.plugins.size})" } ?: "插件",
                    selected = selectedTab == EcosystemTab.PLUGINS,
                    onClick = { selectedTab = EcosystemTab.PLUGINS },
                    modifier = Modifier.weight(1f)
                )
                EcosystemTabPill(
                    label = agentsResponse?.takeIf { it.available }?.let { "代理 (${it.agents.size})" } ?: "代理",
                    selected = selectedTab == EcosystemTab.AGENTS,
                    onClick = { selectedTab = EcosystemTab.AGENTS },
                    modifier = Modifier.weight(1f)
                )
            }

            // Scrollable tab content
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                when (selectedTab) {
                    EcosystemTab.MCP -> McpTabContent(
                        response = mcpResponse,
                        isLoading = isLoadingMcp,
                        error = mcpError,
                        unsupported = mcpUnsupported,
                        mutatingNames = mutatingMcpNames,
                        onRefresh = onRefreshMcp,
                        onOpenAdd = { showAddMcpDialog = true },
                        onToggle = onToggleMcp,
                        onRequestRemove = { mcpPendingRemoval = it }
                    )

                    EcosystemTab.PLUGINS -> PluginsTabContent(
                        response = pluginsResponse,
                        isLoading = isLoadingPlugins,
                        error = pluginsError,
                        unsupported = pluginsUnsupported,
                        mutatingNames = mutatingPluginNames,
                        onRefresh = onRefreshPlugins,
                        onOpenInstall = { showInstallPluginDialog = true },
                        onToggle = onTogglePlugin,
                        onRequestUninstall = { pluginPendingUninstall = it }
                    )

                    EcosystemTab.AGENTS -> AgentsTabContent(
                        response = agentsResponse,
                        isLoading = isLoadingAgents,
                        error = agentsError,
                        unsupported = agentsUnsupported,
                        onRefresh = onRefreshAgents
                    )
                }
            }
        }
    }

    // Add MCP Server dialog
    if (showAddMcpDialog) {
        AddMcpServerDialog(
            isSubmitting = isAddingMcp,
            onConfirm = { request ->
                onAddMcp(request) {
                    showAddMcpDialog = false
                }
            },
            onDismiss = { if (!isAddingMcp) showAddMcpDialog = false }
        )
    }

    // Install Plugin dialog
    if (showInstallPluginDialog) {
        InstallPluginDialog(
            isSubmitting = isInstallingPlugin,
            onConfirm = { target ->
                onInstallPlugin(target) {
                    showInstallPluginDialog = false
                }
            },
            onDismiss = { if (!isInstallingPlugin) showInstallPluginDialog = false }
        )
    }

    // Confirm remove MCP
    val removingMcp = mcpPendingRemoval
    if (removingMcp != null) {
        AlertDialog(
            onDismissRequest = { mcpPendingRemoval = null },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("移除 MCP 服务器") },
            text = { Text("确认从服务器 agy 配置中移除「${removingMcp.name}」吗？") },
            confirmButton = {
                TextButton(
                    onClick = {
                        mcpPendingRemoval = null
                        onRemoveMcp(removingMcp.name)
                    }
                ) {
                    Text("移除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { mcpPendingRemoval = null }) {
                    Text("取消")
                }
            }
        )
    }

    // Confirm uninstall Plugin
    val uninstallingPlugin = pluginPendingUninstall
    if (uninstallingPlugin != null) {
        AlertDialog(
            onDismissRequest = { pluginPendingUninstall = null },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("卸载插件") },
            text = { Text("确认卸载插件「${uninstallingPlugin.name}」吗？") },
            confirmButton = {
                TextButton(
                    onClick = {
                        pluginPendingUninstall = null
                        onUninstallPlugin(uninstallingPlugin.name)
                    }
                ) {
                    Text("卸载", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pluginPendingUninstall = null }) {
                    Text("取消")
                }
            }
        )
    }
}

@Composable
private fun McpTabContent(
    response: McpListResponse?,
    isLoading: Boolean,
    error: String?,
    unsupported: Boolean,
    mutatingNames: Set<String>,
    onRefresh: () -> Unit,
    onOpenAdd: () -> Unit,
    onToggle: (name: String, enabled: Boolean) -> Unit,
    onRequestRemove: (McpServerItem) -> Unit
) {
    when {
        unsupported -> EcosystemUnsupportedCard(
            title = "旧版 Bridge 暂不支持 MCP 管理",
            onRetry = onRefresh
        )
        isLoading && response == null -> EcosystemLoadingCard("正在加载 MCP 服务器列表…")
        !error.isNullOrBlank() && response == null -> EcosystemStatusCard(
            isError = true,
            title = "加载 MCP 列表失败",
            message = error,
            actionLabel = "重试",
            onAction = onRefresh
        )
        response != null && !response.available -> EcosystemStatusCard(
            isError = false,
            title = "MCP 管理当前不可用",
            message = response.unavailableReason.ifBlank { "服务端 agy CLI 暂未返回可用 MCP 列表。" },
            actionLabel = "刷新",
            onAction = onRefresh
        )
        else -> {
            if (!error.isNullOrBlank()) {
                EcosystemInlineErrorBanner(error)
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "通过官方 agy mcp CLI 管理",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Button(
                    onClick = onOpenAdd,
                    shape = RoundedCornerShape(999.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Add,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("添加 MCP", style = MaterialTheme.typography.labelMedium)
                }
            }

            val servers = response?.servers.orEmpty()
            if (servers.isEmpty()) {
                EcosystemEmptyCard(
                    icon = Icons.Outlined.Hub,
                    title = "尚未配置 MCP 服务器",
                    subtitle = "点击右上角「添加 MCP」配置 stdio 命令或 HTTP/SSE 工具服务。"
                )
            } else {
                servers.forEach { server ->
                    McpServerRowCard(
                        server = server,
                        isMutating = server.name in mutatingNames,
                        onToggle = { enabled -> onToggle(server.name, enabled) },
                        onRemove = { onRequestRemove(server) }
                    )
                }
            }
        }
    }
}

@Composable
private fun McpServerRowCard(
    server: McpServerItem,
    isMutating: Boolean,
    onToggle: (Boolean) -> Unit,
    onRemove: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 8.dp, top = 11.dp, bottom = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(if (server.enabled) AgyTheme.colors.online else AgyTheme.colors.offline)
                    )
                    Text(
                        text = server.name.ifBlank { "未命名 MCP" },
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (server.transport.isNotBlank()) {
                        EcosystemMetaBadge(server.transport)
                    }
                    if (server.status.isNotBlank()) {
                        EcosystemMetaBadge(server.status)
                    }
                }
                val detail = server.commandOrUrl.ifBlank { server.rawLine }
                if (detail.isNotBlank()) {
                    Text(
                        text = detail,
                        style = AgyTheme.codeTypography.filePath,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            if (isMutating) {
                CircularProgressIndicator(
                    modifier = Modifier
                        .padding(horizontal = 8.dp)
                        .size(18.dp),
                    strokeWidth = 2.dp
                )
            } else {
                Switch(
                    checked = server.enabled,
                    onCheckedChange = onToggle
                )
                IconButton(
                    onClick = onRemove,
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.DeleteOutline,
                        contentDescription = "移除 MCP",
                        modifier = Modifier.size(17.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun PluginsTabContent(
    response: PluginListResponse?,
    isLoading: Boolean,
    error: String?,
    unsupported: Boolean,
    mutatingNames: Set<String>,
    onRefresh: () -> Unit,
    onOpenInstall: () -> Unit,
    onToggle: (name: String, enabled: Boolean) -> Unit,
    onRequestUninstall: (PluginItem) -> Unit
) {
    when {
        unsupported -> EcosystemUnsupportedCard(
            title = "旧版 Bridge 暂不支持插件管理",
            onRetry = onRefresh
        )
        isLoading && response == null -> EcosystemLoadingCard("正在加载已安装插件…")
        !error.isNullOrBlank() && response == null -> EcosystemStatusCard(
            isError = true,
            title = "加载插件列表失败",
            message = error,
            actionLabel = "重试",
            onAction = onRefresh
        )
        response != null && !response.available -> EcosystemStatusCard(
            isError = false,
            title = "插件管理当前不可用",
            message = response.unavailableReason.ifBlank { "服务端 agy CLI 暂未返回插件列表。" },
            actionLabel = "刷新",
            onAction = onRefresh
        )
        else -> {
            if (!error.isNullOrBlank()) {
                EcosystemInlineErrorBanner(error)
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "通过官方 agy plugin CLI 管理",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Button(
                    onClick = onOpenInstall,
                    shape = RoundedCornerShape(999.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Add,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("安装插件", style = MaterialTheme.typography.labelMedium)
                }
            }

            val plugins = response?.plugins.orEmpty()
            if (plugins.isEmpty()) {
                EcosystemEmptyCard(
                    icon = Icons.Outlined.Extension,
                    title = "暂未安装插件",
                    subtitle = "点击右上角「安装插件」从官方市场或插件标识安装。"
                )
            } else {
                plugins.forEach { plugin ->
                    PluginRowCard(
                        plugin = plugin,
                        isMutating = plugin.name in mutatingNames,
                        onToggle = { enabled -> onToggle(plugin.name, enabled) },
                        onUninstall = { onRequestUninstall(plugin) }
                    )
                }
            }
        }
    }
}

@Composable
private fun PluginRowCard(
    plugin: PluginItem,
    isMutating: Boolean,
    onToggle: (Boolean) -> Unit,
    onUninstall: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 8.dp, top = 11.dp, bottom = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(if (plugin.enabled) AgyTheme.colors.online else AgyTheme.colors.offline)
                    )
                    Text(
                        text = plugin.name.ifBlank { "未命名插件" },
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (plugin.version.isNotBlank()) {
                        EcosystemMetaBadge(
                            if (plugin.version.startsWith("v", ignoreCase = true)) {
                                plugin.version
                            } else {
                                "v${plugin.version}"
                            }
                        )
                    }
                }
                if (plugin.description.isNotBlank()) {
                    Text(
                        text = plugin.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                val origin = plugin.marketplace.ifBlank { plugin.source }
                if (origin.isNotBlank()) {
                    Text(
                        text = origin,
                        style = AgyTheme.codeTypography.badgeMono,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            if (isMutating) {
                CircularProgressIndicator(
                    modifier = Modifier
                        .padding(horizontal = 8.dp)
                        .size(18.dp),
                    strokeWidth = 2.dp
                )
            } else {
                Switch(
                    checked = plugin.enabled,
                    onCheckedChange = onToggle
                )
                IconButton(
                    onClick = onUninstall,
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.DeleteOutline,
                        contentDescription = "卸载插件",
                        modifier = Modifier.size(17.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun AgentsTabContent(
    response: AgentListResponse?,
    isLoading: Boolean,
    error: String?,
    unsupported: Boolean,
    onRefresh: () -> Unit
) {
    when {
        unsupported -> EcosystemUnsupportedCard(
            title = "旧版 Bridge 暂不支持代理列表",
            onRetry = onRefresh
        )
        isLoading && response == null -> EcosystemLoadingCard("正在加载官方代理列表…")
        !error.isNullOrBlank() && response == null -> EcosystemStatusCard(
            isError = true,
            title = "加载代理列表失败",
            message = error,
            actionLabel = "重试",
            onAction = onRefresh
        )
        response != null && !response.available -> EcosystemStatusCard(
            isError = false,
            title = "代理列表当前不可用",
            message = response.unavailableReason.ifBlank { "服务端 agy CLI 暂未返回可用代理。" },
            actionLabel = "刷新",
            onAction = onRefresh
        )
        else -> {
            if (!error.isNullOrBlank()) {
                EcosystemInlineErrorBanner(error)
            }
            val agents = response?.agents.orEmpty()
            if (agents.isEmpty()) {
                EcosystemEmptyCard(
                    icon = Icons.Outlined.SmartToy,
                    title = "暂无可用代理",
                    subtitle = "当前服务端官方 agy agents 未返回自定义或内置代理。"
                )
            } else {
                agents.forEach { agent ->
                    AgentRowCard(agent = agent)
                }
            }
        }
    }
}

@Composable
private fun AgentRowCard(agent: AgentItem) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.SmartToy,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = agent.name.ifBlank { "未命名代理" },
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (agent.source.isNotBlank()) {
                    EcosystemMetaBadge(agent.source)
                }
            }
            if (agent.description.isNotBlank()) {
                Text(
                    text = agent.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun AddMcpServerDialog(
    isSubmitting: Boolean,
    onConfirm: (AddMcpServerRequest) -> Unit,
    onDismiss: () -> Unit
) {
    var name by rememberSaveable { mutableStateOf("") }
    var transport by rememberSaveable { mutableStateOf("stdio") }
    var command by rememberSaveable { mutableStateOf("") }
    var argsText by rememberSaveable { mutableStateOf("") }
    var url by rememberSaveable { mutableStateOf("") }

    val cleanName = name.trim()
    val isStdio = transport == "stdio"
    val validName = cleanName.isNotEmpty() && !cleanName.startsWith("-")
    val isValid = validName && if (isStdio) {
        command.trim().isNotEmpty()
    } else {
        url.trim().startsWith("http://", ignoreCase = true) ||
            url.trim().startsWith("https://", ignoreCase = true)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text("添加 MCP 服务器") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("名称") },
                    placeholder = { Text("例如 filesystem") },
                    singleLine = true,
                    enabled = !isSubmitting,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                )

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "传输协议",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf("stdio", "http", "sse").forEach { option ->
                            EcosystemTabPill(
                                label = option.uppercase(),
                                selected = transport == option,
                                onClick = { if (!isSubmitting) transport = option },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }

                if (isStdio) {
                    OutlinedTextField(
                        value = command,
                        onValueChange = { command = it },
                        label = { Text("启动命令 (command)") },
                        placeholder = { Text("例如 npx 或 uvx") },
                        singleLine = true,
                        enabled = !isSubmitting,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = argsText,
                        onValueChange = { argsText = it },
                        label = { Text("参数（空格分隔，可选）") },
                        placeholder = { Text("-y @modelcontextprotocol/server-filesystem /path") },
                        maxLines = 3,
                        enabled = !isSubmitting,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    OutlinedTextField(
                        value = url,
                        onValueChange = { url = it },
                        label = { Text("服务地址 (URL)") },
                        placeholder = { Text("https://example.com/mcp") },
                        singleLine = true,
                        enabled = !isSubmitting,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val req = if (isStdio) {
                        AddMcpServerRequest(
                            name = cleanName,
                            transport = "stdio",
                            command = command.trim(),
                            args = parseMcpArgsInput(argsText)
                        )
                    } else {
                        AddMcpServerRequest(
                            name = cleanName,
                            transport = transport,
                            url = url.trim()
                        )
                    }
                    onConfirm(req)
                },
                enabled = isValid && !isSubmitting,
                shape = RoundedCornerShape(999.dp)
            ) {
                if (isSubmitting) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(15.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                }
                Text("添加")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !isSubmitting) {
                Text("取消")
            }
        }
    )
}

@Composable
private fun InstallPluginDialog(
    isSubmitting: Boolean,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var target by rememberSaveable { mutableStateOf("") }
    val cleanTarget = target.trim()
    val valid = cleanTarget.isNotEmpty() && !cleanTarget.startsWith("-")

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text("安装官方插件") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "输入插件名称、市场标识或仓库路径，服务端将通过官方 agy plugin install 执行安装。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = target,
                    onValueChange = { target = it },
                    label = { Text("插件标识") },
                    placeholder = { Text("例如 plugin-name 或 org/plugin") },
                    singleLine = true,
                    enabled = !isSubmitting,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(cleanTarget) },
                enabled = valid && !isSubmitting,
                shape = RoundedCornerShape(999.dp)
            ) {
                if (isSubmitting) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(15.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                }
                Text("安装")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !isSubmitting) {
                Text("取消")
            }
        }
    )
}

@Composable
private fun EcosystemTabPill(
    label: String,
    selected: Boolean,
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
            .clickable(onClick = onClick)
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(vertical = 8.dp, horizontal = 8.dp)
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
private fun EcosystemMetaBadge(text: String) {
    Surface(
        shape = RoundedCornerShape(5.dp),
        color = MaterialTheme.colorScheme.surfaceContainer
    ) {
        Text(
            text = text,
            style = AgyTheme.codeTypography.badgeMono,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.5.dp)
        )
    }
}

@Composable
private fun EcosystemInlineErrorBanner(error: String) {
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

@Composable
private fun EcosystemLoadingCard(message: String) {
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
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

@Composable
private fun EcosystemUnsupportedCard(
    title: String,
    onRetry: () -> Unit
) {
    EcosystemStatusCard(
        isError = false,
        title = title,
        message = "当前连接的 agy-bridge 版本较旧（返回 404），请将服务端 agy-bridge 升级至最新版本后使用。",
        actionLabel = "重新检测",
        onAction = onRetry
    )
}

@Composable
private fun EcosystemEmptyCard(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String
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
                .padding(horizontal = 20.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(26.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun EcosystemStatusCard(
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
