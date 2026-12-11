package com.agymobile.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.automirrored.filled.WrapText
import androidx.compose.material.icons.filled.AccountTree
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.SubdirectoryArrowLeft
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agymobile.model.FileContentResponse
import com.agymobile.model.FileTreeEntry
import com.agymobile.model.GitLogEntry
import com.agymobile.model.GitStatusEntry
import com.agymobile.model.GitStatusResponse
import com.agymobile.state.AgyUiState
import com.agymobile.ui.components.DiffStatsText
import com.agymobile.ui.components.DiffStatusBadge
import com.agymobile.ui.components.SyntaxHighlighter
import com.agymobile.ui.theme.AgyTheme
import kotlinx.coroutines.delay

private enum class FilesSubTab {
    BROWSER,
    GIT
}

@Composable
fun FilesGitScreen(
    uiState: AgyUiState,
    onLoadTree: (String) -> Unit,
    onOpenFile: (String) -> Unit,
    onCloseFile: () -> Unit,
    onRefreshGit: () -> Unit,
    onInspectDiffEntry: (path: String, staged: Boolean) -> Unit,
    onInspectCommit: (GitLogEntry) -> Unit = {},
    onOpenBranchSwitcher: () -> Unit = {},
    onOpenWorktrees: (() -> Unit)? = null,
    onOpenCheckpoints: () -> Unit = {},
    onStageGitFiles: (paths: List<String>, all: Boolean) -> Unit = { _, _ -> },
    onUnstageGitFiles: (paths: List<String>, all: Boolean) -> Unit = { _, _ -> },
    onDiscardGitFiles: (paths: List<String>) -> Unit = {},
    onCommitGitChanges: (message: String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    var subTab by rememberSaveable { mutableStateOf(FilesSubTab.BROWSER) }

    // If a file is open in Browser subtab, show full-height read-only code viewer
    if (subTab == FilesSubTab.BROWSER && (uiState.openedFile != null || uiState.isLoadingFile)) {
        BackHandler { onCloseFile() }
        SourceFileViewer(
            file = uiState.openedFile,
            isLoading = uiState.isLoadingFile,
            error = uiState.filesError,
            onBack = onCloseFile,
            modifier = modifier
        )
        return
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(top = 56.dp)
    ) {
        // Minimalist sub-tab toolbar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface)
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Row(
                    modifier = Modifier.padding(2.dp),
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    FilesSubPill(
                        label = "目录树",
                        selected = subTab == FilesSubTab.BROWSER,
                        onClick = { subTab = FilesSubTab.BROWSER }
                    )
                    FilesSubPill(
                        label = "Git 面板",
                        selected = subTab == FilesSubTab.GIT,
                        onClick = {
                            subTab = FilesSubTab.GIT
                            if (uiState.gitStatus == null && !uiState.isLoadingGit) {
                                onRefreshGit()
                            }
                        }
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                if (uiState.activeProject != null && onOpenWorktrees != null) {
                    IconButton(
                        onClick = onOpenWorktrees,
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.AccountTree,
                            contentDescription = "管理 Git Worktree",
                            modifier = Modifier.size(18.dp),
                            tint = if (uiState.activeSessionWorktreeSlug != null) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }
                }
                IconButton(
                    onClick = {
                        if (subTab == FilesSubTab.BROWSER) {
                            onLoadTree(uiState.currentTreePath)
                        } else {
                            onRefreshGit()
                        }
                    },
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = "刷新",
                        modifier = Modifier.size(19.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)

        val isProjectlessSession = uiState.activeSession != null && uiState.activeSession?.projectId.isNullOrBlank()
        if (isProjectlessSession) {
            FilesEmptyState(
                title = "当前为无项目会话",
                subtitle = "未绑定代码仓库；如需查看 Diff 与文件树，请在新建会话时选择项目。",
                onRetry = null
            )
            return
        }

        if (uiState.activeProject == null) {
            FilesEmptyState(
                title = "未选择项目",
                subtitle = "请先在侧边栏选择一个服务器白名单项目。",
                onRetry = null
            )
            return
        }

        when (subTab) {
            FilesSubTab.BROWSER -> DirectoryTreePane(
                projectName = uiState.activeProject?.name ?: "项目根目录",
                currentPath = uiState.currentTreePath,
                entries = uiState.treeEntries,
                isLoading = uiState.isLoadingTree,
                error = uiState.filesError,
                onNavigate = onLoadTree,
                onOpenFile = onOpenFile
            )
            FilesSubTab.GIT -> GitOverviewPane(
                gitStatus = uiState.gitStatus,
                gitLog = uiState.gitLog,
                fallbackBranchName = uiState.activeBranchName,
                worktreeSlug = uiState.activeSessionWorktreeSlug,
                gitBranchesUnsupported = uiState.gitBranchesUnsupported,
                gitWriteUnsupported = uiState.gitWriteUnsupported,
                isMutatingGitWrite = uiState.isMutatingGitWrite,
                gitWriteError = uiState.gitWriteError,
                gitCommitSuccessCount = uiState.gitCommitSuccessCount,
                hasActiveSession = uiState.activeSession != null,
                checkpointsCount = uiState.checkpoints.size,
                checkpointsUnsupported = uiState.checkpointsUnsupported,
                isLoading = uiState.isLoadingGit,
                error = uiState.filesError,
                onRefresh = onRefreshGit,
                onInspectDiffEntry = onInspectDiffEntry,
                onInspectCommit = onInspectCommit,
                onOpenBranchSwitcher = onOpenBranchSwitcher,
                onOpenCheckpoints = onOpenCheckpoints,
                onStageGitFiles = onStageGitFiles,
                onUnstageGitFiles = onUnstageGitFiles,
                onDiscardGitFiles = onDiscardGitFiles,
                onCommitGitChanges = onCommitGitChanges
            )
        }
    }
}

@Composable
private fun FilesSubPill(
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
private fun DirectoryTreePane(
    projectName: String,
    currentPath: String,
    entries: List<FileTreeEntry>,
    isLoading: Boolean,
    error: String?,
    onNavigate: (String) -> Unit,
    onOpenFile: (String) -> Unit
) {
    val segments = remember(currentPath) {
        currentPath.split('/').filter { it.isNotBlank() }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Breadcrumb bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface)
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            BreadcrumbSegment(
                label = projectName,
                isCurrent = segments.isEmpty(),
                onClick = { onNavigate("") }
            )
            var accumulated = ""
            segments.forEachIndexed { idx, seg ->
                accumulated = if (accumulated.isEmpty()) seg else "$accumulated/$seg"
                val targetPath = accumulated
                Icon(
                    imageVector = Icons.Filled.ChevronRight,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                BreadcrumbSegment(
                    label = seg,
                    isCurrent = idx == segments.lastIndex,
                    onClick = { onNavigate(targetPath) }
                )
            }
        }
        HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)

        if (!error.isNullOrBlank()) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.errorContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.4f))
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.ErrorOutline,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(18.dp)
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

        when {
            isLoading && entries.isEmpty() -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(26.dp))
                }
            }
            entries.isEmpty() && error.isNullOrBlank() -> {
                FilesEmptyState(
                    title = "目录为空",
                    subtitle = "当前路径下没有可浏览的文件或子目录。",
                    onRetry = { onNavigate(currentPath) }
                )
            }
            else -> {
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    if (segments.isNotEmpty()) {
                        item(key = "parent_dir", contentType = "parent_dir") {
                            val parentPath = segments.dropLast(1).joinToString("/")
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onNavigate(parentPath) }
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.SubdirectoryArrowLeft,
                                    contentDescription = "返回上级",
                                    modifier = Modifier.size(18.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = "..（返回上级目录）",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            HorizontalDivider(
                                thickness = 1.dp,
                                color = MaterialTheme.colorScheme.outlineVariant
                            )
                        }
                    }

                    items(
                        items = entries,
                        key = { it.path },
                        contentType = { if (it.isDir) "tree_dir" else "tree_file" }
                    ) { entry ->
                        FileTreeEntryRow(
                            entry = entry,
                            onClick = {
                                if (entry.isDir) {
                                    onNavigate(entry.path)
                                } else {
                                    onOpenFile(entry.path)
                                }
                            }
                        )
                        HorizontalDivider(
                            thickness = 1.dp,
                            color = MaterialTheme.colorScheme.outlineVariant
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BreadcrumbSegment(
    label: String,
    isCurrent: Boolean,
    onClick: () -> Unit
) {
    Text(
        text = label,
        style = AgyTheme.codeTypography.filePath.copy(
            fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal
        ),
        color = if (isCurrent) {
            MaterialTheme.colorScheme.onSurface
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .clickable(enabled = !isCurrent, onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 3.dp)
    )
}

@Composable
private fun FileTreeEntryRow(
    entry: FileTreeEntry,
    onClick: () -> Unit
) {
    val isCodeFile = remember(entry.name) {
        SyntaxHighlighter.detectLanguageFromPath(entry.name).isNotEmpty()
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(
            imageVector = when {
                entry.isDir -> Icons.Filled.Folder
                isCodeFile -> Icons.Filled.Code
                else -> Icons.AutoMirrored.Filled.InsertDriveFile
            },
            contentDescription = null,
            modifier = Modifier.size(19.dp),
            tint = if (entry.isDir) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            }
        )

        Text(
            text = entry.name,
            style = MaterialTheme.typography.bodyMedium.copy(
                fontWeight = if (entry.isDir) FontWeight.Medium else FontWeight.Normal
            ),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )

        if (entry.isDir) {
            Icon(
                imageVector = Icons.Filled.ChevronRight,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else if (entry.size > 0L) {
            Text(
                text = formatFileSize(entry.size),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**
 * Read-only syntax-highlighted source file viewer with line numbers,
 * wrap vs horizontal scroll toggle, and clean binary/oversized/error handling.
 */
@Composable
private fun SourceFileViewer(
    file: FileContentResponse?,
    isLoading: Boolean,
    error: String?,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    var wrapLines by rememberSaveable { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    var copied by remember(file?.path) { mutableStateOf(false) }

    if (copied) {
        LaunchedEffect(Unit) {
            delay(1600)
            copied = false
        }
    }

    val agyColors = AgyTheme.colors
    val codeTypo = AgyTheme.codeTypography
    val detectedLang = remember(file?.path, file?.language) {
        file?.language?.ifBlank { null } ?: file?.path?.let { SyntaxHighlighter.detectLanguageFromPath(it) }.orEmpty()
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(top = 56.dp)
    ) {
        // File viewer top bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface)
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            IconButton(onClick = onBack, modifier = Modifier.size(36.dp)) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "返回目录",
                    modifier = Modifier.size(20.dp)
                )
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = file?.path?.substringAfterLast('/') ?: "文件查看器",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (file != null) {
                    val subtitle = buildList {
                        if (file.path.contains('/')) add(file.path.substringBeforeLast('/'))
                        if (detectedLang.isNotBlank()) add(detectedLang)
                        if (file.size > 0L) add(formatFileSize(file.size))
                        add("只读")
                    }.joinToString(" · ")
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            if (file != null && !file.isBinary) {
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
                        clipboard.setText(AnnotatedString(file.content))
                        copied = true
                    },
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        imageVector = if (copied) Icons.Filled.Check else Icons.Filled.ContentCopy,
                        contentDescription = "复制文件内容",
                        modifier = Modifier.size(17.dp),
                        tint = if (copied) agyColors.online else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)

        when {
            isLoading -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(26.dp))
                }
            }
            !error.isNullOrBlank() && file == null -> {
                FilesEmptyState(
                    title = "无法预览文件",
                    subtitle = error,
                    onRetry = null
                )
            }
            file == null -> {
                FilesEmptyState(
                    title = "文件为空",
                    subtitle = "未获取到文件内容。",
                    onRetry = null
                )
            }
            file.isBinary -> {
                FilesEmptyState(
                    title = "不支持预览二进制文件",
                    subtitle = file.message.ifBlank {
                        "该文件为二进制格式（${formatFileSize(file.size)}），为防止乱码已拒绝纯文本预览。"
                    },
                    onRetry = null
                )
            }
            else -> {
                if (file.truncated) {
                    Surface(
                        color = agyColors.warningContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 8.dp),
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
                                text = file.message.ifBlank { "文件体积超过 1MB 上限，仅展示截断内容。" },
                                style = MaterialTheme.typography.labelSmall,
                                color = agyColors.onWarningContainer
                            )
                        }
                    }
                    HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
                }

                val defaultColor = MaterialTheme.colorScheme.onSurface
                val rawLines = remember(file.content) {
                    file.content.replace("\r\n", "\n").lines()
                }
                val highlightedLines = remember(rawLines, detectedLang, agyColors, defaultColor) {
                    rawLines.map { line ->
                        SyntaxHighlighter.highlight(
                            code = line,
                            language = detectedLang,
                            colors = agyColors,
                            defaultTextColor = defaultColor
                        )
                    }
                }
                val maxLineChars = remember(rawLines) {
                    rawLines.maxOfOrNull { it.length }?.coerceIn(40, 260) ?: 60
                }

                if (wrapLines) {
                    SelectionContainer(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(agyColors.codeBackground)
                    ) {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(vertical = 8.dp)
                        ) {
                            itemsIndexed(
                                items = highlightedLines,
                                key = { index, _ -> index },
                                contentType = { _, _ -> "code_line" }
                            ) { index, lineText ->
                                SourceCodeLineRow(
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
                    BoxWithConstraints(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(agyColors.codeBackground)
                    ) {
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
                                    items = highlightedLines,
                                    key = { index, _ -> index },
                                    contentType = { _, _ -> "code_line" }
                                ) { index, lineText ->
                                    SourceCodeLineRow(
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

@Composable
private fun SourceCodeLineRow(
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
private fun GitOverviewPane(
    gitStatus: GitStatusResponse?,
    gitLog: List<GitLogEntry>,
    fallbackBranchName: String?,
    worktreeSlug: String?,
    gitBranchesUnsupported: Boolean,
    gitWriteUnsupported: Boolean,
    isMutatingGitWrite: Boolean,
    gitWriteError: String?,
    gitCommitSuccessCount: Int,
    hasActiveSession: Boolean,
    checkpointsCount: Int,
    checkpointsUnsupported: Boolean,
    isLoading: Boolean,
    error: String?,
    onRefresh: () -> Unit,
    onInspectDiffEntry: (path: String, staged: Boolean) -> Unit,
    onInspectCommit: (GitLogEntry) -> Unit,
    onOpenBranchSwitcher: () -> Unit,
    onOpenCheckpoints: () -> Unit,
    onStageGitFiles: (paths: List<String>, all: Boolean) -> Unit,
    onUnstageGitFiles: (paths: List<String>, all: Boolean) -> Unit,
    onDiscardGitFiles: (paths: List<String>) -> Unit,
    onCommitGitChanges: (message: String) -> Unit
) {
    var commitMessage by rememberSaveable { mutableStateOf("") }
    var lastClearedCommitCount by rememberSaveable { mutableStateOf(gitCommitSuccessCount) }
    var pendingDiscardPath by rememberSaveable { mutableStateOf<String?>(null) }

    LaunchedEffect(gitCommitSuccessCount) {
        if (gitCommitSuccessCount > lastClearedCommitCount) {
            commitMessage = ""
            lastClearedCommitCount = gitCommitSuccessCount
        }
    }

    if (isLoading && gitStatus == null && gitLog.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(26.dp))
        }
        return
    }

    val targetDiscard = pendingDiscardPath
    if (targetDiscard != null) {
        AlertDialog(
            onDismissRequest = { pendingDiscardPath = null },
            title = { Text("确认放弃本地修改？") },
            text = {
                Text(
                    "将还原 $targetDiscard 的本地未暂存修改（如果是未跟踪文件则直接删除）。此操作仅作用于工作区，无法恢复。",
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDiscardPath = null
                        onDiscardGitFiles(listOf(targetDiscard))
                    }
                ) {
                    Text("确认放弃", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDiscardPath = null }) {
                    Text("取消")
                }
            }
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize()
    ) {
        val visibleError = gitWriteError?.takeIf { it.isNotBlank() } ?: error?.takeIf { it.isNotBlank() }
        if (visibleError != null) {
            item(key = "git_error", contentType = "git_error") {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.4f))
                ) {
                    Text(
                        text = visibleError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }
        }

        if (gitStatus != null) {
            item(key = "git_branch_card", contentType = "git_branch") {
                GitBranchHeader(
                    status = gitStatus,
                    fallbackBranchName = fallbackBranchName,
                    worktreeSlug = worktreeSlug,
                    branchSwitcherSupported = !gitBranchesUnsupported,
                    onOpenBranchSwitcher = onOpenBranchSwitcher,
                    showCheckpointsAction = hasActiveSession && !checkpointsUnsupported,
                    checkpointsCount = checkpointsCount,
                    onOpenCheckpoints = onOpenCheckpoints
                )
                HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
            }

            if (gitStatus.dirtyCount == 0) {
                item(key = "git_clean", contentType = "git_clean") {
                    Text(
                        text = "工作区干净，暂无未提交改动。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)
                    )
                    HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
                }
            } else {
                if (!gitWriteUnsupported) {
                    item(key = "git_quick_actions", contentType = "git_quick_actions") {
                        GitQuickActionsBar(
                            hasStaged = gitStatus.staged.isNotEmpty(),
                            hasUnstagedOrUntracked = gitStatus.unstaged.isNotEmpty() || gitStatus.untracked.isNotEmpty(),
                            isMutating = isMutatingGitWrite,
                            onStageAll = { onStageGitFiles(emptyList(), true) },
                            onUnstageAll = { onUnstageGitFiles(emptyList(), true) }
                        )
                        HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }

                if (gitStatus.staged.isNotEmpty()) {
                    item(key = "hdr_staged", contentType = "git_section_header") {
                        GitSectionHeader(
                            title = "已暂存（${gitStatus.staged.size}）",
                            actionLabel = if (!gitWriteUnsupported) "全部取消暂存" else null,
                            actionEnabled = !isMutatingGitWrite,
                            onActionClick = { onUnstageGitFiles(emptyList(), true) }
                        )
                    }
                    items(
                        items = gitStatus.staged,
                        key = { "staged_${it.path}" },
                        contentType = { "git_status_entry" }
                    ) { entry ->
                        GitStatusEntryRow(
                            entry = entry,
                            onClick = { onInspectDiffEntry(entry.path, true) },
                            onUnstage = if (!gitWriteUnsupported && !isMutatingGitWrite) {
                                { onUnstageGitFiles(listOf(entry.path), false) }
                            } else null
                        )
                        HorizontalDivider(
                            thickness = 1.dp,
                            color = MaterialTheme.colorScheme.outlineVariant
                        )
                    }
                }

                if (gitStatus.unstaged.isNotEmpty()) {
                    item(key = "hdr_unstaged", contentType = "git_section_header") {
                        GitSectionHeader(
                            title = "未暂存（${gitStatus.unstaged.size}）",
                            actionLabel = if (!gitWriteUnsupported) "暂存此组" else null,
                            actionEnabled = !isMutatingGitWrite,
                            onActionClick = {
                                onStageGitFiles(gitStatus.unstaged.map { it.path }, false)
                            }
                        )
                    }
                    items(
                        items = gitStatus.unstaged,
                        key = { "unstaged_${it.path}" },
                        contentType = { "git_status_entry" }
                    ) { entry ->
                        GitStatusEntryRow(
                            entry = entry,
                            onClick = { onInspectDiffEntry(entry.path, false) },
                            onStage = if (!gitWriteUnsupported && !isMutatingGitWrite) {
                                { onStageGitFiles(listOf(entry.path), false) }
                            } else null,
                            onDiscard = if (!gitWriteUnsupported && !isMutatingGitWrite) {
                                { pendingDiscardPath = entry.path }
                            } else null
                        )
                        HorizontalDivider(
                            thickness = 1.dp,
                            color = MaterialTheme.colorScheme.outlineVariant
                        )
                    }
                }

                if (gitStatus.untracked.isNotEmpty()) {
                    item(key = "hdr_untracked", contentType = "git_section_header") {
                        GitSectionHeader(
                            title = "未跟踪（${gitStatus.untracked.size}）",
                            actionLabel = if (!gitWriteUnsupported) "全部暂存" else null,
                            actionEnabled = !isMutatingGitWrite,
                            onActionClick = {
                                onStageGitFiles(gitStatus.untracked.map { it.path }, false)
                            }
                        )
                    }
                    items(
                        items = gitStatus.untracked,
                        key = { "untracked_${it.path}" },
                        contentType = { "git_status_entry" }
                    ) { entry ->
                        GitStatusEntryRow(
                            entry = entry.copy(status = "?"),
                            onClick = null,
                            onStage = if (!gitWriteUnsupported && !isMutatingGitWrite) {
                                { onStageGitFiles(listOf(entry.path), false) }
                            } else null,
                            onDiscard = if (!gitWriteUnsupported && !isMutatingGitWrite) {
                                { pendingDiscardPath = entry.path }
                            } else null
                        )
                        HorizontalDivider(
                            thickness = 1.dp,
                            color = MaterialTheme.colorScheme.outlineVariant
                        )
                    }
                }

                if (!gitWriteUnsupported) {
                    item(key = "git_local_commit", contentType = "git_local_commit") {
                        GitLocalCommitCard(
                            stagedCount = gitStatus.staged.size,
                            message = commitMessage,
                            isMutating = isMutatingGitWrite,
                            onMessageChange = { commitMessage = it },
                            onCommit = { onCommitGitChanges(commitMessage) }
                        )
                        HorizontalDivider(
                            thickness = 1.dp,
                            color = MaterialTheme.colorScheme.outlineVariant
                        )
                    }
                }
            }
        }

        // Recent commits
        item(key = "hdr_log", contentType = "git_section_header") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.History,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = "最近提交记录（${gitLog.size}）",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
        }

        if (gitLog.isEmpty()) {
            item(key = "empty_log", contentType = "git_empty") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    OutlinedButton(onClick = onRefresh, shape = RoundedCornerShape(999.dp)) {
                        Text("刷新 Git 状态")
                    }
                }
            }
        } else {
            items(
                items = gitLog,
                key = { it.hash },
                contentType = { "git_commit" }
            ) { commit ->
                GitCommitRow(
                    commit = commit,
                    onClick = { onInspectCommit(commit) }
                )
                HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
            }
        }

        item(key = "git_bottom_pad", contentType = "git_spacer") {
            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

@Composable
private fun GitBranchHeader(
    status: GitStatusResponse,
    fallbackBranchName: String?,
    worktreeSlug: String?,
    branchSwitcherSupported: Boolean,
    onOpenBranchSwitcher: () -> Unit,
    showCheckpointsAction: Boolean,
    checkpointsCount: Int,
    onOpenCheckpoints: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface)
            .let { base ->
                if (branchSwitcherSupported) base.clickable(onClick = onOpenBranchSwitcher) else base
            }
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Icon(
            imageVector = Icons.Filled.AccountTree,
            contentDescription = "当前分支",
            modifier = Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.onSurface
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = status.branch.ifBlank { fallbackBranchName ?: "HEAD" },
                    style = AgyTheme.codeTypography.filePath.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (branchSwitcherSupported) {
                    Icon(
                        imageVector = Icons.Filled.ExpandMore,
                        contentDescription = "切换分支",
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (status.ahead > 0) {
                    Text(
                        text = "↑${status.ahead}",
                        style = AgyTheme.codeTypography.badgeMono,
                        color = AgyTheme.colors.diffAddText
                    )
                }
                if (status.behind > 0) {
                    Text(
                        text = "↓${status.behind}",
                        style = AgyTheme.codeTypography.badgeMono,
                        color = AgyTheme.colors.warning
                    )
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = "${status.dirtyCount} 项变更",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (!worktreeSlug.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(4.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer
                    ) {
                        Text(
                            text = "wt: $worktreeSlug",
                            style = AgyTheme.codeTypography.badgeMono,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                        )
                    }
                }
            }
        }
        if (status.totalAdditions > 0 || status.totalDeletions > 0) {
            DiffStatsText(additions = status.totalAdditions, deletions = status.totalDeletions)
        }
        if (showCheckpointsAction) {
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .clickable(onClick = onOpenCheckpoints)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.History,
                        contentDescription = null,
                        modifier = Modifier.size(13.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = if (checkpointsCount > 0) "检查点 $checkpointsCount" else "检查点",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
    }
}

@Composable
private fun GitSectionHeader(
    title: String,
    actionLabel: String? = null,
    actionEnabled: Boolean = true,
    onActionClick: (() -> Unit)? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .padding(horizontal = 16.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (actionLabel != null && onActionClick != null) {
            Text(
                text = actionLabel,
                style = MaterialTheme.typography.labelSmall,
                color = if (actionEnabled) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                },
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(enabled = actionEnabled, onClick = onActionClick)
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            )
        }
    }
    HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
private fun GitQuickActionsBar(
    hasStaged: Boolean,
    hasUnstagedOrUntracked: Boolean,
    isMutating: Boolean,
    onStageAll: () -> Unit,
    onUnstageAll: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (hasUnstagedOrUntracked) {
            OutlinedButton(
                onClick = onStageAll,
                enabled = !isMutating,
                shape = RoundedCornerShape(999.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                modifier = Modifier.height(32.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Add,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text("暂存全部", style = MaterialTheme.typography.labelSmall)
            }
        }
        if (hasStaged) {
            OutlinedButton(
                onClick = onUnstageAll,
                enabled = !isMutating,
                shape = RoundedCornerShape(999.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                modifier = Modifier.height(32.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Remove,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text("全部取消暂存", style = MaterialTheme.typography.labelSmall)
            }
        }
        Spacer(modifier = Modifier.weight(1f))
        if (isMutating) {
            CircularProgressIndicator(strokeWidth = 1.8.dp, modifier = Modifier.size(16.dp))
        }
    }
}

@Composable
private fun GitLocalCommitCard(
    stagedCount: Int,
    message: String,
    isMutating: Boolean,
    onMessageChange: (String) -> Unit,
    onCommit: () -> Unit
) {
    val canCommit = stagedCount > 0 && message.trim().isNotEmpty() && !isMutating
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.55f))
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = "本地提交（仅本地创建 Commit，不会推送远端）",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        OutlinedTextField(
            value = message,
            onValueChange = onMessageChange,
            enabled = !isMutating,
            placeholder = {
                Text(
                    text = if (stagedCount > 0) "输入提交说明…" else "请先暂存至少一项改动后再提交",
                    style = MaterialTheme.typography.bodySmall
                )
            },
            maxLines = 3,
            textStyle = MaterialTheme.typography.bodySmall,
            modifier = Modifier.fillMaxWidth()
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "当前已暂存 $stagedCount 项",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Button(
                onClick = onCommit,
                enabled = canCommit,
                shape = RoundedCornerShape(999.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                modifier = Modifier.height(34.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Check,
                    contentDescription = null,
                    modifier = Modifier.size(15.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text("提交", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
private fun GitStatusEntryRow(
    entry: GitStatusEntry,
    onClick: (() -> Unit)?,
    onStage: (() -> Unit)? = null,
    onUnstage: (() -> Unit)? = null,
    onDiscard: (() -> Unit)? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .let { base -> if (onClick != null) base.clickable(onClick = onClick) else base }
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        DiffStatusBadge(status = entry.status)
        Text(
            text = entry.path,
            style = AgyTheme.codeTypography.filePath,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (entry.additions > 0 || entry.deletions > 0) {
            DiffStatsText(additions = entry.additions, deletions = entry.deletions)
        }
        if (onStage != null) {
            GitEntryActionChip(
                icon = Icons.Filled.Add,
                contentDescription = "暂存 ${entry.path}",
                tint = AgyTheme.colors.diffAddText,
                onClick = onStage
            )
        }
        if (onUnstage != null) {
            GitEntryActionChip(
                icon = Icons.Filled.Remove,
                contentDescription = "取消暂存 ${entry.path}",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                onClick = onUnstage
            )
        }
        if (onDiscard != null) {
            GitEntryActionChip(
                icon = Icons.AutoMirrored.Filled.Undo,
                contentDescription = "放弃修改 ${entry.path}",
                tint = MaterialTheme.colorScheme.error,
                onClick = onDiscard
            )
        }
    }
}

@Composable
private fun GitEntryActionChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    tint: androidx.compose.ui.graphics.Color,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .size(28.dp)
            .clip(RoundedCornerShape(6.dp))
            .clickable(onClick = onClick)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                modifier = Modifier.size(15.dp),
                tint = tint
            )
        }
    }
}

@Composable
private fun GitCommitRow(
    commit: GitLogEntry,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(4.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer
                ) {
                    Text(
                        text = commit.shortHash.ifBlank { commit.hash.take(7) },
                        style = AgyTheme.codeTypography.badgeMono,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
                Text(
                    text = commit.message.ifBlank { "（无提交说明）" },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
            }
            val meta = listOf(commit.author, commit.date).filter { it.isNotBlank() }.joinToString(" · ")
            if (meta.isNotBlank()) {
                Text(
                    text = meta,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Icon(
            imageVector = Icons.Filled.ChevronRight,
            contentDescription = "查看提交变更",
            modifier = Modifier.size(16.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun FilesEmptyState(
    title: String,
    subtitle: String,
    onRetry: (() -> Unit)?
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = Icons.Filled.FolderOpen,
            contentDescription = null,
            modifier = Modifier.size(32.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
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
        if (onRetry != null) {
            Spacer(modifier = Modifier.height(16.dp))
            OutlinedButton(onClick = onRetry, shape = RoundedCornerShape(999.dp)) {
                Text("重试")
            }
        }
    }
}
