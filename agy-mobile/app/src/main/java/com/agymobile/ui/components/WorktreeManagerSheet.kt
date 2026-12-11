package com.agymobile.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountTree
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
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
import com.agymobile.model.WorktreeInfo
import com.agymobile.model.WorktreePathHelper
import com.agymobile.ui.theme.AgyTheme

/**
 * Git Worktree management sheet wired to `GET/POST/DELETE /api/v1/projects/{pid}/worktrees`.
 * Lets the user inspect, create, delete secondary worktrees (with explicit AlertDialog confirmation),
 * start a new session bound to a worktree, or scope Files/Git views to that worktree.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun WorktreeManagerSheet(
    projectName: String,
    worktrees: List<WorktreeInfo>,
    activeWorktreePath: String?,
    isLoading: Boolean,
    isMutating: Boolean,
    error: String?,
    unsupported: Boolean,
    showApplyToFilesGit: Boolean = true,
    onRefresh: () -> Unit,
    onCreateWorktree: (branch: String, baseRef: String, createBranch: Boolean) -> Unit,
    onDeleteWorktree: (worktree: WorktreeInfo, force: Boolean, deleteBranch: Boolean) -> Unit,
    onStartSessionInWorktree: (WorktreeInfo) -> Unit,
    onApplyToFilesGit: (WorktreeInfo) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val agyColors = AgyTheme.colors

    var showCreateForm by rememberSaveable { mutableStateOf(false) }
    var branchDraft by rememberSaveable { mutableStateOf("") }
    var baseRefDraft by rememberSaveable { mutableStateOf("") }
    var createBranchFlag by rememberSaveable { mutableStateOf(true) }
    var pendingDelete by remember { mutableStateOf<WorktreeInfo?>(null) }
    var forceDelete by remember { mutableStateOf(false) }
    var deleteBranchOnRemove by remember { mutableStateOf(false) }

    val normActivePath = remember(activeWorktreePath) {
        WorktreePathHelper.normalizeSlashPath(activeWorktreePath.orEmpty())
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
                .imePadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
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
                        text = "Git Worktree",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    if (projectName.isNotBlank()) {
                        Text(
                            text = projectName,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                if (!unsupported) {
                    OutlinedButton(
                        onClick = { showCreateForm = !showCreateForm },
                        enabled = !isMutating,
                        shape = RoundedCornerShape(999.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Add,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(if (showCreateForm) "收起" else "新建")
                    }
                }
                IconButton(
                    onClick = onRefresh,
                    enabled = !isLoading && !isMutating,
                    modifier = Modifier.size(34.dp)
                ) {
                    if (isLoading) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 1.8.dp)
                    } else {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = "刷新 Worktree 列表",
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
                        text = "当前 Bridge 版本暂不支持 Git Worktree 管理，请升级 agy-bridge。",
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
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)
                        )
                    }
                }

                if (showCreateForm) {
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
                                text = "创建新 Worktree",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            OutlinedTextField(
                                value = branchDraft,
                                onValueChange = { if (it.length <= 120) branchDraft = it },
                                label = { Text("分支名称") },
                                placeholder = { Text("例如 feat/login-polish") },
                                singleLine = true,
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = baseRefDraft,
                                onValueChange = { if (it.length <= 120) baseRefDraft = it },
                                label = { Text("基准引用（可选）") },
                                placeholder = { Text("留空默认当前 HEAD，如 main 或 dev") },
                                singleLine = true,
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { createBranchFlag = !createBranchFlag }
                            ) {
                                Checkbox(
                                    checked = createBranchFlag,
                                    onCheckedChange = { createBranchFlag = it }
                                )
                                Text(
                                    text = "同时创建新分支（若分支已存在可取消勾选）",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End
                            ) {
                                Button(
                                    onClick = {
                                        val cleanBranch = branchDraft.trim()
                                        if (cleanBranch.isNotEmpty()) {
                                            onCreateWorktree(cleanBranch, baseRefDraft.trim(), createBranchFlag)
                                            branchDraft = ""
                                            baseRefDraft = ""
                                            showCreateForm = false
                                        }
                                    },
                                    enabled = branchDraft.trim().isNotEmpty() && !isMutating,
                                    shape = RoundedCornerShape(999.dp)
                                ) {
                                    if (isMutating) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(14.dp),
                                            strokeWidth = 1.8.dp,
                                            color = MaterialTheme.colorScheme.onPrimary
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                    }
                                    Text("创建 Worktree")
                                }
                            }
                        }
                    }
                }

                HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)

                when {
                    isLoading && worktrees.isEmpty() -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(120.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                        }
                    }
                    worktrees.isEmpty() -> {
                        Text(
                            text = "当前项目暂无可显示的 Git Worktree，可点击右上角「新建」创建独立工作目录。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 12.dp)
                        )
                    }
                    else -> {
                        LazyColumn(
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 380.dp)
                        ) {
                            itemsIndexed(
                                items = worktrees,
                                key = { idx, wt -> "wt_${idx}_${wt.path.ifBlank { wt.slug }}" },
                                contentType = { _, _ -> "worktree_row" }
                            ) { _, wt ->
                                val normPath = WorktreePathHelper.normalizeSlashPath(wt.path)
                                val isCurrent = (normActivePath.isNotEmpty() && normPath.equals(normActivePath, ignoreCase = true)) ||
                                    (normActivePath.isEmpty() && wt.isMain)
                                val displaySlug = wt.slug.ifBlank {
                                    WorktreePathHelper.slugFromWorktreePath(wt.path) ?: wt.branch.ifBlank { "main" }
                                }
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = if (isCurrent) {
                                        MaterialTheme.colorScheme.surfaceContainerHigh
                                    } else {
                                        MaterialTheme.colorScheme.surfaceContainerLow
                                    },
                                    border = BorderStroke(
                                        width = if (isCurrent) 1.2.dp else 1.dp,
                                        color = if (isCurrent) {
                                            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f)
                                        } else {
                                            MaterialTheme.colorScheme.outlineVariant
                                        }
                                    ),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(
                                        modifier = Modifier.padding(12.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            Text(
                                                text = wt.branch.ifBlank { displaySlug },
                                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                                                color = MaterialTheme.colorScheme.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false)
                                            )
                                            if (wt.isMain) {
                                                WorktreeBadgePill(
                                                    text = "主工作区",
                                                    containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                                                    contentColor = MaterialTheme.colorScheme.onSurface
                                                )
                                            }
                                            if (isCurrent) {
                                                WorktreeBadgePill(
                                                    text = "当前",
                                                    containerColor = MaterialTheme.colorScheme.onSurface,
                                                    contentColor = MaterialTheme.colorScheme.surface
                                                )
                                            }
                                            WorktreeBadgePill(
                                                text = if (wt.dirty || wt.dirtyCount > 0) {
                                                    if (wt.dirtyCount > 0) "有改动 ${wt.dirtyCount}" else "有改动"
                                                } else {
                                                    "干净"
                                                },
                                                containerColor = if (wt.dirty || wt.dirtyCount > 0) {
                                                    agyColors.warningContainer
                                                } else {
                                                    MaterialTheme.colorScheme.surface
                                                },
                                                contentColor = if (wt.dirty || wt.dirtyCount > 0) {
                                                    agyColors.onWarningContainer
                                                } else {
                                                    agyColors.online
                                                }
                                            )
                                            Spacer(modifier = Modifier.weight(1f))
                                            if (!wt.isMain) {
                                                IconButton(
                                                    onClick = {
                                                        forceDelete = wt.dirty || wt.dirtyCount > 0
                                                        deleteBranchOnRemove = false
                                                        pendingDelete = wt
                                                    },
                                                    enabled = !isMutating,
                                                    modifier = Modifier.size(28.dp)
                                                ) {
                                                    Icon(
                                                        imageVector = Icons.Filled.DeleteOutline,
                                                        contentDescription = "删除 Worktree",
                                                        modifier = Modifier.size(16.dp),
                                                        tint = MaterialTheme.colorScheme.error
                                                    )
                                                }
                                            }
                                        }

                                        if (wt.path.isNotBlank()) {
                                            Text(
                                                text = wt.path,
                                                style = AgyTheme.codeTypography.badgeMono,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }

                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            Surface(
                                                shape = RoundedCornerShape(999.dp),
                                                color = MaterialTheme.colorScheme.surface,
                                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(999.dp))
                                                    .clickable(enabled = !isMutating) {
                                                        onStartSessionInWorktree(wt)
                                                        onDismiss()
                                                    }
                                            ) {
                                                Text(
                                                    text = "在此新建会话",
                                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                                                    color = MaterialTheme.colorScheme.onSurface,
                                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                                                )
                                            }
                                            if (showApplyToFilesGit) {
                                                Surface(
                                                    shape = RoundedCornerShape(999.dp),
                                                    color = MaterialTheme.colorScheme.surface,
                                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                                    modifier = Modifier
                                                        .clip(RoundedCornerShape(999.dp))
                                                        .clickable(enabled = !isMutating) {
                                                            onApplyToFilesGit(wt)
                                                            onDismiss()
                                                        }
                                                ) {
                                                    Text(
                                                        text = "切换 Git / Diff 视图",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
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

    val deleting = pendingDelete
    if (deleting != null) {
        val label = deleting.slug.ifBlank { deleting.branch.ifBlank { deleting.path } }
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("确认删除 Worktree？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "将移除附属工作树「$label」（${deleting.path}）。若存在正在运行的会话，将先安全中止。",
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (deleting.dirty || deleting.dirtyCount > 0) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { forceDelete = !forceDelete }
                        ) {
                            Checkbox(checked = forceDelete, onCheckedChange = { forceDelete = it })
                            Text(
                                text = "强制删除（丢弃该 Worktree 未提交改动）",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                    if (deleting.branch.isNotBlank()) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { deleteBranchOnRemove = !deleteBranchOnRemove }
                        ) {
                            Checkbox(
                                checked = deleteBranchOnRemove,
                                onCheckedChange = { deleteBranchOnRemove = it }
                            )
                            Text(
                                text = "同时删除本地分支 ${deleting.branch}",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDelete = null
                        onDeleteWorktree(deleting, forceDelete, deleteBranchOnRemove)
                    }
                ) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) {
                    Text("取消")
                }
            }
        )
    }
}

@Composable
private fun WorktreeBadgePill(
    text: String,
    containerColor: androidx.compose.ui.graphics.Color,
    contentColor: androidx.compose.ui.graphics.Color
) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = containerColor
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = contentColor,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}
