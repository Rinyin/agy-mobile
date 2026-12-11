package com.agymobile.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.WrapText
import androidx.compose.material.icons.filled.AccountTree
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material.icons.outlined.Bolt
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agymobile.model.CheckpointDiffResponse
import com.agymobile.model.CheckpointInfo
import com.agymobile.model.GitBranchesResponse
import com.agymobile.model.WarmPoolStatus
import com.agymobile.state.CommitDiffSheetState
import com.agymobile.ui.theme.AgyTheme
import kotlinx.coroutines.delay

/**
 * Quiet read-only ACP Warm Pool telemetry card embedded in server settings/status sheet.
 */
@Composable
fun WarmPoolStatusCard(
    warmPool: WarmPoolStatus,
    modifier: Modifier = Modifier
) {
    val agyColors = AgyTheme.colors
    val hasPause = warmPool.pausedReason.isNotBlank()
    val dotColor = when {
        !warmPool.enabled -> agyColors.offline
        hasPause -> agyColors.warning
        warmPool.readyCount > 0 -> agyColors.online
        else -> agyColors.offline
    }
    val statusBadge = when {
        !warmPool.enabled -> "未启用"
        hasPause -> "已暂停"
        else -> "就绪 ${warmPool.readyCount}/${warmPool.hardCap}"
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.Bolt,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = dotColor
                )
                Text(
                    text = "ACP 预热池 (Warm Pool)",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = if (hasPause) agyColors.warningContainer else MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Text(
                        text = statusBadge,
                        style = AgyTheme.codeTypography.badgeMono,
                        color = if (hasPause) agyColors.onWarningContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                    )
                }
            }
            if (hasPause) {
                Text(
                    text = "已暂停：${warmPool.pausedReason}",
                    style = MaterialTheme.typography.bodySmall,
                    color = agyColors.warning
                )
            } else if (warmPool.enabled) {
                val hitCount = warmPool.hits + warmPool.inflightHits
                Text(
                    text = "预热中 ${warmPool.warmingCount} · 命中 $hitCount · 未命中 ${warmPool.misses}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * Material 3 modal bottom sheet inspecting a commit's metadata, `--stat`, and unified diff
 * fetched from `GET /api/v1/projects/{pid}/git/show`.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CommitDiffSheet(
    state: CommitDiffSheetState,
    onRetry: () -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val agyColors = AgyTheme.colors
    val clipboard = LocalClipboardManager.current
    var wrapLines by rememberSaveable(state.hash) { mutableStateOf(false) }
    var copiedHash by remember(state.hash) { mutableStateOf(false) }

    if (copiedHash) {
        LaunchedEffect(Unit) {
            delay(1500)
            copiedHash = false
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
                .padding(horizontal = 16.dp)
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Header bar: short hash + copy + wrap toggle + close
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable {
                            clipboard.setText(AnnotatedString(state.data?.hash?.ifBlank { state.hash } ?: state.hash))
                            copiedHash = true
                        }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Text(
                            text = state.data?.effectiveShortHash?.ifBlank { state.shortHash } ?: state.shortHash,
                            style = AgyTheme.codeTypography.badgeMono.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Icon(
                            imageVector = if (copiedHash) Icons.Filled.Check else Icons.Filled.ContentCopy,
                            contentDescription = "复制提交哈希",
                            modifier = Modifier.size(13.dp),
                            tint = if (copiedHash) agyColors.online else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Text(
                    text = "提交详情",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                if (state.data != null && state.data.diff.isNotBlank()) {
                    IconButton(
                        onClick = { wrapLines = !wrapLines },
                        modifier = Modifier.size(34.dp)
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
                }
                IconButton(onClick = onDismiss, modifier = Modifier.size(34.dp)) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = "关闭",
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            when {
                state.isLoading -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(200.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(26.dp))
                    }
                }
                state.unsupported -> {
                    SheetStatusCard(
                        isError = false,
                        title = "旧版 Bridge 暂不支持提交 Diff 查看",
                        message = "当前 agy-bridge 未提供 /git/show 接口，请升级服务端后再试。",
                        actionLabel = "重试",
                        onAction = onRetry
                    )
                }
                !state.error.isNullOrBlank() && state.data == null -> {
                    SheetStatusCard(
                        isError = true,
                        title = "加载提交详情失败",
                        message = state.error,
                        actionLabel = "重试",
                        onAction = onRetry
                    )
                }
                state.data != null -> {
                    val data = state.data
                    val parsedFiles = remember(data.diff) { data.parsedFiles() }

                    Text(
                        text = data.effectiveMessage.ifBlank { "（无提交说明）" },
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    val authorLine = buildList {
                        if (data.author.isNotBlank()) {
                            add(if (data.email.isNotBlank()) "${data.author} <${data.email}>" else data.author)
                        }
                        if (data.date.isNotBlank()) add(data.date)
                    }.joinToString(" · ")
                    if (authorLine.isNotBlank()) {
                        Text(
                            text = authorLine,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (data.body.isNotBlank()) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = data.body.trim(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .heightIn(max = 100.dp)
                                    .verticalScroll(rememberScrollState())
                                    .padding(10.dp)
                            )
                        }
                    }
                    if (data.stat.isNotBlank()) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = agyColors.codeBackground,
                            border = BorderStroke(0.5.dp, agyColors.codeBorder),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = data.stat.trimEnd(),
                                style = AgyTheme.codeTypography.badgeMono,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .heightIn(max = 110.dp)
                                    .horizontalScroll(rememberScrollState())
                                    .verticalScroll(rememberScrollState())
                                    .padding(horizontal = 10.dp, vertical = 8.dp)
                            )
                        }
                    }
                    if (data.truncated) {
                        TruncatedDiffNotice(text = "提交 Diff 体积较大，服务端已按 2 MiB 上限截断显示。")
                    }

                    HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)

                    when {
                        parsedFiles.isNotEmpty() -> {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 180.dp, max = 440.dp)
                            ) {
                                UnifiedDiffLazyList(
                                    files = parsedFiles,
                                    wrapLines = wrapLines,
                                    showFileHeaders = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                        data.diff.isNotBlank() -> {
                            UnifiedDiffPreview(
                                unifiedDiff = data.diff,
                                wrapLines = wrapLines,
                                maxHeight = 400.dp,
                                maxLines = 400
                            )
                        }
                        else -> {
                            Text(
                                text = "该提交没有文本文件行级改动。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 12.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Material 3 modal bottom sheet for searching, switching, and creating Git branches.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GitBranchSwitcherSheet(
    branchesResponse: GitBranchesResponse?,
    fallbackBranchName: String?,
    worktreeSlug: String?,
    isLoading: Boolean,
    isCheckingOut: Boolean,
    error: String?,
    unsupported: Boolean,
    onRefresh: () -> Unit,
    onCheckout: (branch: String, create: Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val agyColors = AgyTheme.colors
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var showCreateField by rememberSaveable { mutableStateOf(false) }
    var newBranchInput by rememberSaveable { mutableStateOf("") }

    val branches = branchesResponse?.branches.orEmpty()
    val trimmedQuery = searchQuery.trim()
    val filteredBranches = remember(branches, trimmedQuery) {
        if (trimmedQuery.isEmpty()) {
            branches
        } else {
            branches.filter {
                it.name.contains(trimmedQuery, ignoreCase = true) ||
                    it.upstream.contains(trimmedQuery, ignoreCase = true)
            }
        }
    }
    val queryMatchesExact = remember(branches, trimmedQuery) {
        trimmedQuery.isNotEmpty() && branches.any { it.name == trimmedQuery }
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
                .padding(horizontal = 16.dp)
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.AccountTree,
                    contentDescription = null,
                    modifier = Modifier.size(19.dp),
                    tint = MaterialTheme.colorScheme.onSurface
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "切换 Git 分支",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    val subtitle = buildList {
                        val current = branchesResponse?.current?.ifBlank { null } ?: fallbackBranchName
                        if (!current.isNullOrBlank()) add("当前：$current")
                        if (branchesResponse?.detached == true) add("HEAD 游离")
                        if (!worktreeSlug.isNullOrBlank()) add("wt: $worktreeSlug")
                    }.joinToString(" · ")
                    if (subtitle.isNotBlank()) {
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                if (!unsupported) {
                    IconButton(
                        onClick = { showCreateField = !showCreateField },
                        enabled = !isCheckingOut,
                        modifier = Modifier.size(34.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Add,
                            contentDescription = "新建分支",
                            modifier = Modifier.size(19.dp),
                            tint = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
                IconButton(
                    onClick = onRefresh,
                    enabled = !isLoading && !isCheckingOut,
                    modifier = Modifier.size(34.dp)
                ) {
                    if (isLoading || isCheckingOut) {
                        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(16.dp))
                    } else {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = "刷新分支列表",
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            if (unsupported) {
                SheetStatusCard(
                    isError = false,
                    title = "当前服务端暂不支持分支切换",
                    message = "该 agy-bridge 版本未提供 /git/branches 接口；升级后即可在此直接搜索、切换或新建分支。",
                    actionLabel = "重新检测",
                    onAction = onRefresh
                )
                return@Column
            }

            if (!error.isNullOrBlank()) {
                SheetStatusCard(
                    isError = true,
                    title = "分支操作失败",
                    message = error,
                    actionLabel = "重试",
                    onAction = onRefresh
                )
            }

            if (showCreateField) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = newBranchInput,
                        onValueChange = { newBranchInput = it },
                        singleLine = true,
                        enabled = !isCheckingOut,
                        label = { Text("基于当前分支新建") },
                        placeholder = { Text("例如 feat/mobile-diff") },
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = {
                            val candidate = newBranchInput.trim()
                            if (candidate.isNotEmpty()) {
                                onCheckout(candidate, true)
                                showCreateField = false
                                newBranchInput = ""
                            }
                        },
                        enabled = newBranchInput.trim().isNotEmpty() && !isCheckingOut
                    ) {
                        Text("创建")
                    }
                }
            }

            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                singleLine = true,
                placeholder = { Text("搜索分支名或上游分支…") },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Filled.Search,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                },
                trailingIcon = if (searchQuery.isNotEmpty()) {
                    {
                        IconButton(onClick = { searchQuery = "" }) {
                            Icon(
                                imageVector = Icons.Filled.Close,
                                contentDescription = "清除搜索",
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                } else {
                    null
                },
                modifier = Modifier.fillMaxWidth()
            )

            if (trimmedQuery.isNotEmpty() && !queryMatchesExact) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(enabled = !isCheckingOut) {
                            onCheckout(trimmedQuery, true)
                        }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Add,
                            contentDescription = null,
                            modifier = Modifier.size(17.dp),
                            tint = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "新建并切换到分支「$trimmedQuery」",
                            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            when {
                isLoading && branches.isEmpty() -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(160.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(24.dp))
                    }
                }
                filteredBranches.isEmpty() -> {
                    Text(
                        text = if (trimmedQuery.isEmpty()) "暂无本地分支。" else "未找到匹配「$trimmedQuery」的分支。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 12.dp)
                    )
                }
                else -> {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 360.dp)
                    ) {
                        items(
                            items = filteredBranches,
                            key = { it.name },
                            contentType = { "git_branch" }
                        ) { branch ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable(enabled = !branch.current && !isCheckingOut) {
                                        onCheckout(branch.name, false)
                                    }
                                    .padding(horizontal = 10.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = if (branch.current) Icons.Filled.Check else Icons.Filled.AccountTree,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                    tint = if (branch.current) agyColors.online else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = branch.name,
                                        style = MaterialTheme.typography.bodyMedium.copy(
                                            fontWeight = if (branch.current) FontWeight.SemiBold else FontWeight.Normal
                                        ),
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (branch.upstream.isNotBlank()) {
                                        Text(
                                            text = "↑ ${branch.upstream}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                if (branch.shortHash.isNotBlank()) {
                                    Surface(
                                        shape = RoundedCornerShape(4.dp),
                                        color = MaterialTheme.colorScheme.surfaceContainer
                                    ) {
                                        Text(
                                            text = branch.shortHash,
                                            style = AgyTheme.codeTypography.badgeMono,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                            }
                            HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)
                        }
                    }
                }
            }
        }
    }
}

/**
 * Material 3 modal bottom sheet listing per-turn private git-ref checkpoints, expandable inline
 * diffs (`GET /api/v1/sessions/{id}/checkpoints/{turn}/diff`), and guarded `AlertDialog` restore.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CheckpointsSheet(
    checkpoints: List<CheckpointInfo>,
    isLoading: Boolean,
    error: String?,
    unsupported: Boolean,
    isTurnActive: Boolean,
    selectedTurnId: String?,
    checkpointDiff: CheckpointDiffResponse?,
    isLoadingDiff: Boolean,
    diffError: String?,
    isRestoring: Boolean,
    onRefresh: () -> Unit,
    onInspectDiff: (turnId: String) -> Unit,
    onRestoreCheckpoint: (turnId: String) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val agyColors = AgyTheme.colors
    var pendingRestore by remember { mutableStateOf<CheckpointInfo?>(null) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.History,
                    contentDescription = null,
                    modifier = Modifier.size(19.dp),
                    tint = MaterialTheme.colorScheme.onSurface
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "回合检查点 (Checkpoints)",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "恢复文件前会自动生成 pre_restore 安全备份，对话历史不受影响",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(
                    onClick = onRefresh,
                    enabled = !isLoading && !isRestoring,
                    modifier = Modifier.size(34.dp)
                ) {
                    if (isLoading || isRestoring) {
                        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(16.dp))
                    } else {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = "刷新检查点",
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            if (isTurnActive) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = agyColors.warningContainer,
                    border = BorderStroke(1.dp, agyColors.warning.copy(alpha = 0.4f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.WarningAmber,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = agyColors.warning
                        )
                        Text(
                            text = "当前回合正在运行中，为防止文件竞争已禁用“恢复文件”。",
                            style = MaterialTheme.typography.bodySmall,
                            color = agyColors.onWarningContainer
                        )
                    }
                }
            }

            if (unsupported) {
                SheetStatusCard(
                    isError = false,
                    title = "当前服务端暂不支持检查点",
                    message = "该 agy-bridge 版本未提供回合检查点接口，升级后即可查看和恢复每次回合的文件快照。",
                    actionLabel = "重新检测",
                    onAction = onRefresh
                )
                return@Column
            }

            if (!error.isNullOrBlank()) {
                SheetStatusCard(
                    isError = true,
                    title = "检查点操作失败",
                    message = error,
                    actionLabel = "重试",
                    onAction = onRefresh
                )
            }

            when {
                isLoading && checkpoints.isEmpty() -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(160.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(24.dp))
                    }
                }
                checkpoints.isEmpty() -> {
                    Text(
                        text = "当前会话暂无可用的回合检查点。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 12.dp)
                    )
                }
                else -> {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 440.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(
                            items = checkpoints,
                            key = { "${it.turnId}_${it.ref}" },
                            contentType = { "checkpoint_row" }
                        ) { cp ->
                            val isSelected = selectedTurnId == cp.turnId
                            val isPreRestore = cp.phase.equals("pre_restore", ignoreCase = true) ||
                                cp.turnId.startsWith("pre_restore_", ignoreCase = true)
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                border = BorderStroke(
                                    1.dp,
                                    if (isSelected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outlineVariant
                                ),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(
                                            text = cp.turnId,
                                            style = AgyTheme.codeTypography.badgeMono.copy(fontWeight = FontWeight.SemiBold),
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false)
                                        )
                                        if (isPreRestore) {
                                            Surface(
                                                shape = RoundedCornerShape(4.dp),
                                                color = agyColors.warningContainer
                                            ) {
                                                Text(
                                                    text = "pre_restore 备份",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = agyColors.onWarningContainer,
                                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                                )
                                            }
                                        }
                                        Spacer(modifier = Modifier.weight(1f))
                                        DiffStatsText(additions = cp.additions, deletions = cp.deletions)
                                        Text(
                                            text = "· ${cp.filesChanged} 个文件",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }

                                    val metaLine = buildList {
                                        if (cp.effectiveShortCommit.isNotBlank()) add(cp.effectiveShortCommit)
                                        if (cp.createdAt.isNotBlank()) add(cp.createdAt)
                                    }.joinToString(" · ")
                                    if (metaLine.isNotBlank()) {
                                        Text(
                                            text = metaLine,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }

                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        OutlinedButton(
                                            onClick = { onInspectDiff(cp.turnId) },
                                            shape = RoundedCornerShape(8.dp),
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                            modifier = Modifier.height(32.dp)
                                        ) {
                                            Text(
                                                text = if (isSelected) "收起 Diff" else "查看 Diff",
                                                style = MaterialTheme.typography.labelSmall
                                            )
                                        }
                                        Spacer(modifier = Modifier.weight(1f))
                                        OutlinedButton(
                                            onClick = { pendingRestore = cp },
                                            enabled = !isTurnActive && !isRestoring,
                                            shape = RoundedCornerShape(8.dp),
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                            modifier = Modifier.height(32.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Filled.Restore,
                                                contentDescription = null,
                                                modifier = Modifier.size(14.dp)
                                            )
                                            Spacer(modifier = Modifier.width(4.dp))
                                            Text(
                                                text = "恢复文件",
                                                style = MaterialTheme.typography.labelSmall
                                            )
                                        }
                                    }

                                    if (isSelected) {
                                        HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)
                                        when {
                                            isLoadingDiff -> {
                                                Box(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .padding(vertical = 16.dp),
                                                    contentAlignment = Alignment.Center
                                                ) {
                                                    CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(20.dp))
                                                }
                                            }
                                            !diffError.isNullOrBlank() -> {
                                                Text(
                                                    text = diffError,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.error
                                                )
                                            }
                                            checkpointDiff != null -> {
                                                if (checkpointDiff.truncated) {
                                                    TruncatedDiffNotice(text = "检查点 Diff 较大，已按 2 MiB 上限截断。")
                                                }
                                                if (checkpointDiff.diff.isBlank()) {
                                                    Text(
                                                        text = "该检查点相对基准无文本改动。",
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                } else {
                                                    UnifiedDiffPreview(
                                                        unifiedDiff = checkpointDiff.diff,
                                                        wrapLines = false,
                                                        maxHeight = 260.dp,
                                                        maxLines = 250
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
        }
    }

    val confirmTarget = pendingRestore
    if (confirmTarget != null) {
        AlertDialog(
            onDismissRequest = { pendingRestore = null },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("恢复工作区文件") },
            text = {
                Text(
                    "确认将工作区文件恢复到检查点「${confirmTarget.turnId}」（${confirmTarget.effectiveShortCommit}）吗？\n\n" +
                        "恢复前系统会自动创建一个 pre_restore 安全备份，随时可撤销；当前对话消息记录将保持不变。"
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        pendingRestore = null
                        onRestoreCheckpoint(confirmTarget.turnId)
                    }
                ) {
                    Text("恢复文件")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingRestore = null }) {
                    Text("取消")
                }
            }
        )
    }
}

@Composable
private fun TruncatedDiffNotice(text: String) {
    val agyColors = AgyTheme.colors
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = agyColors.warningContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.WarningAmber,
                contentDescription = null,
                modifier = Modifier.size(15.dp),
                tint = agyColors.warning
            )
            Text(
                text = text,
                style = MaterialTheme.typography.labelSmall,
                color = agyColors.onWarningContainer
            )
        }
    }
}

@Composable
private fun SheetStatusCard(
    isError: Boolean,
    title: String,
    message: String,
    actionLabel: String,
    onAction: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(
            1.dp,
            if (isError) MaterialTheme.colorScheme.error.copy(alpha = 0.4f) else MaterialTheme.colorScheme.outlineVariant
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = if (isError) Icons.Filled.ErrorOutline else Icons.Filled.WarningAmber,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = if (isError) MaterialTheme.colorScheme.error else AgyTheme.colors.warning
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurface
                )
            }
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = if (isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurfaceVariant
            )
            OutlinedButton(
                onClick = onAction,
                shape = RoundedCornerShape(999.dp)
            ) {
                Text(actionLabel)
            }
        }
    }
}
