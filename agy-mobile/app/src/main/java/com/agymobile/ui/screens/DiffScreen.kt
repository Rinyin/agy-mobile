package com.agymobile.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.FormatListBulleted
import androidx.compose.material.icons.automirrored.filled.WrapText
import androidx.compose.material.icons.filled.CompareArrows
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import com.agymobile.model.GitDiffFile
import com.agymobile.state.AgyUiState
import com.agymobile.ui.components.DiffStatsText
import com.agymobile.ui.components.DiffStatusBadge
import com.agymobile.ui.components.UnifiedDiffLazyList
import com.agymobile.ui.theme.AgyTheme

@Composable
fun DiffScreen(
    uiState: AgyUiState,
    onToggleStaged: (Boolean) -> Unit,
    onSelectDiffFile: (String?) -> Unit,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier
) {
    var wrapLines by rememberSaveable { mutableStateOf(false) }
    var showFileListOverlay by rememberSaveable { mutableStateOf(false) }

    val files = uiState.diffFiles
    val totalAdditions = remember(files) { files.sumOf { it.additions } }
    val totalDeletions = remember(files) { files.sumOf { it.deletions } }

    val displayedFiles = remember(files, uiState.selectedDiffFilePath) {
        val target = uiState.selectedDiffFilePath
        if (target == null) {
            files
        } else {
            files.filter { it.path == target }.ifEmpty { files }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(top = 56.dp)
    ) {
        // Minimalist toolbar: staged/unstaged toggle + wrap/scroll toggle + file-list toggle + refresh
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface)
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            // Compact 2-pill Staged / Unstaged switcher
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Row(
                    modifier = Modifier.padding(2.dp),
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    MinimalSegmentPill(
                        label = "未暂存",
                        selected = !uiState.diffStaged,
                        onClick = { if (uiState.diffStaged) onToggleStaged(false) }
                    )
                    MinimalSegmentPill(
                        label = "已暂存",
                        selected = uiState.diffStaged,
                        onClick = { if (!uiState.diffStaged) onToggleStaged(true) }
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                if (files.isNotEmpty()) {
                    IconButton(
                        onClick = { showFileListOverlay = !showFileListOverlay },
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.FormatListBulleted,
                            contentDescription = if (showFileListOverlay) "返回 Diff 视图" else "展开变更文件列表",
                            modifier = Modifier.size(19.dp),
                            tint = if (showFileListOverlay) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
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
                        contentDescription = if (wrapLines) "当前自动换行，点击切换横向滚动" else "当前横向滚动，点击切换自动换行",
                        modifier = Modifier.size(19.dp),
                        tint = if (wrapLines) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }

                IconButton(
                    onClick = onRefresh,
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = "刷新 Diff",
                        modifier = Modifier.size(19.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)

        // Summary + changed-files horizontal selector strip
        if (files.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surface)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = buildString {
                            uiState.activeProject?.name?.takeIf { it.isNotBlank() }?.let {
                                append(it)
                                append(" · ")
                            }
                            append("${files.size} 个变更文件")
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    DiffStatsText(additions = totalAdditions, deletions = totalDeletions)
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(start = 14.dp, end = 14.dp, bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    DiffFileChip(
                        label = "全部 (${files.size})",
                        status = null,
                        additions = null,
                        deletions = null,
                        selected = uiState.selectedDiffFilePath == null && !showFileListOverlay,
                        onClick = {
                            showFileListOverlay = false
                            onSelectDiffFile(null)
                        }
                    )

                    files.forEach { file ->
                        val shortName = file.path.substringAfterLast('/')
                        DiffFileChip(
                            label = shortName,
                            status = file.status,
                            additions = file.additions,
                            deletions = file.deletions,
                            selected = uiState.selectedDiffFilePath == file.path && !showFileListOverlay,
                            onClick = {
                                showFileListOverlay = false
                                onSelectDiffFile(file.path)
                            }
                        )
                    }
                }
                HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
            }
        }

        // Body
        val isProjectlessSession = uiState.activeSession != null && uiState.activeSession?.projectId.isNullOrBlank()
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            when {
                isProjectlessSession -> {
                    DiffEmptyState(
                        title = "当前为无项目会话",
                        subtitle = "未绑定代码仓库；如需查看 Diff 与文件树，请在新建会话时选择项目。",
                        onRefresh = null
                    )
                }
                uiState.activeProject == null -> {
                    DiffEmptyState(
                        title = "未选择项目",
                        subtitle = "请先在侧边抽屉中选择一个白名单项目。",
                        onRefresh = null
                    )
                }
                uiState.isLoadingDiff && files.isEmpty() -> {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(26.dp))
                    }
                }
                !uiState.diffError.isNullOrBlank() && files.isEmpty() -> {
                    DiffEmptyState(
                        title = "加载 Diff 失败",
                        subtitle = uiState.diffError,
                        onRefresh = onRefresh
                    )
                }
                files.isEmpty() -> {
                    DiffEmptyState(
                        title = if (uiState.diffStaged) "暂无已暂存变更" else "工作区干净",
                        subtitle = if (uiState.diffStaged) {
                            "当前没有 staged 变更，可切换至“未暂存”查看工作区修改。"
                        } else {
                            "当前项目暂无未暂存的修改。"
                        },
                        onRefresh = onRefresh
                    )
                }
                showFileListOverlay -> {
                    ChangedFilesFullList(
                        files = files,
                        selectedPath = uiState.selectedDiffFilePath,
                        onSelectFile = { path ->
                            showFileListOverlay = false
                            onSelectDiffFile(path)
                        }
                    )
                }
                else -> {
                    UnifiedDiffLazyList(
                        files = displayedFiles,
                        wrapLines = wrapLines,
                        showFileHeaders = true,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }
    }
}

@Composable
private fun MinimalSegmentPill(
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
            style = MaterialTheme.typography.labelMedium.copy(
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
            ),
            color = if (selected) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
        )
    }
}

@Composable
private fun DiffFileChip(
    label: String,
    status: String?,
    additions: Int?,
    deletions: Int?,
    selected: Boolean,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (selected) {
            MaterialTheme.colorScheme.surfaceContainer
        } else {
            MaterialTheme.colorScheme.surface
        },
        border = BorderStroke(
            width = 1.dp,
            color = if (selected) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.outlineVariant
            }
        ),
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (status != null) {
                DiffStatusBadge(status = status)
            }
            Text(
                text = label,
                style = AgyTheme.codeTypography.filePath,
                color = if (selected) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 160.dp)
            )
            if (additions != null && deletions != null) {
                DiffStatsText(additions = additions, deletions = deletions)
            }
        }
    }
}

@Composable
private fun ChangedFilesFullList(
    files: List<GitDiffFile>,
    selectedPath: String?,
    onSelectFile: (String) -> Unit
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
    ) {
        itemsIndexed(
            items = files,
            key = { idx, it -> "${idx}_${it.path}" },
            contentType = { _, _ -> "diff_file_row" }
        ) { _, file ->
            val selected = file.path == selectedPath
            val fileName = file.path.substringAfterLast('/')
            val parentDir = file.path.substringBeforeLast('/', "")
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        if (selected) {
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                        } else {
                            MaterialTheme.colorScheme.surface
                        }
                    )
                    .clickable { onSelectFile(file.path) }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                DiffStatusBadge(status = file.status)
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = fileName,
                        style = AgyTheme.codeTypography.filePath,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (parentDir.isNotBlank()) {
                        Text(
                            text = parentDir,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                DiffStatsText(additions = file.additions, deletions = file.deletions)
            }
            HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

@Composable
private fun DiffEmptyState(
    title: String,
    subtitle: String,
    onRefresh: (() -> Unit)?
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = Icons.Filled.CompareArrows,
            contentDescription = null,
            modifier = Modifier.size(32.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
        )
        Spacer(modifier = Modifier.height(10.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (onRefresh != null) {
            Spacer(modifier = Modifier.height(16.dp))
            OutlinedButton(
                onClick = onRefresh,
                shape = RoundedCornerShape(10.dp)
            ) {
                Text("重新加载")
            }
        }
    }
}
