package com.agymobile.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountTree
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agymobile.model.ProjectSummary
import com.agymobile.model.SessionSummary
import com.agymobile.state.PROJECT_FILTER_NONE
import com.agymobile.ui.theme.AgyTheme

const val NO_PROJECT_DISPLAY_LABEL = "无项目"

/**
 * Resolved workspace target displayed on the composer project selector pill and matched
 * against options inside [ProjectSelectorBottomSheet].
 */
@Immutable
data class ResolvedProjectTarget(
    val selectionId: String,
    val displayName: String,
    val isProjectless: Boolean,
    val isActiveSession: Boolean,
    val gitBranch: String? = null
)

/**
 * Result of tapping an option inside [ProjectSelectorBottomSheet].
 */
sealed interface ProjectSelectionAction {
    data object DismissOnly : ProjectSelectionAction
    data class SelectDraftProject(val projectId: String) : ProjectSelectionAction
    data class SwitchActiveSessionToNewDraft(val projectId: String) : ProjectSelectionAction
}

/**
 * Resolves the current workspace label and selection ID for both active sessions
 * and zero-session draft mode.
 */
fun resolveProjectSelectorTarget(
    activeSession: SessionSummary?,
    projects: List<ProjectSummary>,
    effectiveDraftProjectId: String
): ResolvedProjectTarget {
    if (activeSession != null) {
        if (activeSession.isProjectless) {
            return ResolvedProjectTarget(
                selectionId = PROJECT_FILTER_NONE,
                displayName = NO_PROJECT_DISPLAY_LABEL,
                isProjectless = true,
                isActiveSession = true,
                gitBranch = null
            )
        }
        val matched = projects.firstOrNull { it.id == activeSession.projectId }
        val label = matched?.name?.trim()?.ifBlank { null }
            ?: extractPathLeafName(activeSession.cwd)
            ?: activeSession.projectId
        return ResolvedProjectTarget(
            selectionId = activeSession.projectId,
            displayName = label,
            isProjectless = false,
            isActiveSession = true,
            gitBranch = matched?.gitBranch?.trim()?.ifBlank { null }
        )
    }

    val normalizedDraft = effectiveDraftProjectId.trim().ifBlank { PROJECT_FILTER_NONE }
    if (normalizedDraft == PROJECT_FILTER_NONE) {
        return ResolvedProjectTarget(
            selectionId = PROJECT_FILTER_NONE,
            displayName = NO_PROJECT_DISPLAY_LABEL,
            isProjectless = true,
            isActiveSession = false,
            gitBranch = null
        )
    }

    val matched = projects.firstOrNull { it.id == normalizedDraft }
    return if (matched != null) {
        ResolvedProjectTarget(
            selectionId = matched.id,
            displayName = matched.name.trim().ifBlank { matched.id },
            isProjectless = false,
            isActiveSession = false,
            gitBranch = matched.gitBranch.trim().ifBlank { null }
        )
    } else {
        ResolvedProjectTarget(
            selectionId = PROJECT_FILTER_NONE,
            displayName = NO_PROJECT_DISPLAY_LABEL,
            isProjectless = true,
            isActiveSession = false,
            gitBranch = null
        )
    }
}

/**
 * Determines how tapping [pickedProjectId] should mutate UI state:
 * - Draft mode: update draft target project directly.
 * - Active session mode: picking the already-active workspace simply dismisses the sheet;
 *   picking a different workspace starts a clean new draft targeting that workspace.
 */
fun resolveProjectSelectionAction(
    currentTarget: ResolvedProjectTarget,
    pickedProjectId: String?
): ProjectSelectionAction {
    val normalizedTarget = pickedProjectId?.trim()?.ifBlank { PROJECT_FILTER_NONE }
        ?: PROJECT_FILTER_NONE
    return if (currentTarget.isActiveSession) {
        if (normalizedTarget == currentTarget.selectionId) {
            ProjectSelectionAction.DismissOnly
        } else {
            ProjectSelectionAction.SwitchActiveSessionToNewDraft(normalizedTarget)
        }
    } else {
        ProjectSelectionAction.SelectDraftProject(normalizedTarget)
    }
}

internal fun extractPathLeafName(path: String): String? {
    val trimmed = path.trim().trimEnd('/', '\\')
    if (trimmed.isEmpty()) return null
    val lastSep = maxOf(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'))
    if (lastSep < 0 && trimmed.endsWith(":")) return null
    return (if (lastSep >= 0) trimmed.substring(lastSep + 1) else trimmed)
        .trim()
        .ifBlank { null }
}

/**
 * Compact monochrome Material 3 project selector pill anchored directly above
 * the top-left corner of the chat composer card.
 */
@Composable
fun ComposerProjectSelectorPill(
    target: ResolvedProjectTarget,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val screenWidthDp = LocalConfiguration.current.screenWidthDp
    val maxPillWidth = remember(screenWidthDp) {
        (screenWidthDp * 0.72f).dp.coerceIn(180.dp, 260.dp)
    }

    Surface(
        shape = RoundedCornerShape(999.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier
            .widthIn(max = maxPillWidth)
            .clip(RoundedCornerShape(999.dp))
            .clickable(
                role = Role.Button,
                onClickLabel = "切换工作区或项目",
                onClick = onClick
            )
    ) {
        Row(
            modifier = Modifier.padding(start = 10.dp, end = 7.dp, top = 5.dp, bottom = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Icon(
                imageVector = if (target.isProjectless) {
                    Icons.Outlined.ChatBubbleOutline
                } else {
                    Icons.Outlined.Folder
                },
                contentDescription = null,
                modifier = Modifier.size(14.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = target.displayName,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            Icon(
                imageVector = Icons.Filled.ExpandMore,
                contentDescription = "选择项目",
                modifier = Modifier.size(15.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**
 * Monochrome Material 3 bottom sheet listing `无项目 / No Project` and all whitelisted server
 * projects with active checkmark, optional git branch pill, and path subtitle.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProjectSelectorBottomSheet(
    projects: List<ProjectSummary>,
    currentTarget: ResolvedProjectTarget,
    onSelectProjectId: (String) -> Unit,
    onOpenWorktrees: ((projectId: String) -> Unit)? = null,
    worktreeSlug: String? = null,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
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
                    Icon(
                        imageVector = Icons.Outlined.Folder,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "选择工作区 / 项目",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                if (projects.isNotEmpty()) {
                    Text(
                        text = "${projects.size} 个项目",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (currentTarget.isActiveSession) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "切换项目将开启该工作区的新对话，当前对话仍保留在会话列表中。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                    )
                }
            } else {
                Text(
                    text = "选择新对话的目标工作区，或以无项目模式直接开始通用对话。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
            ) {
                item(key = PROJECT_FILTER_NONE) {
                    ProjectSelectorOptionRow(
                        title = NO_PROJECT_DISPLAY_LABEL,
                        subtitle = "通用对话 · 不绑定代码仓库",
                        subtitleIsMonospace = false,
                        gitBranch = null,
                        isProjectless = true,
                        isSelected = currentTarget.selectionId == PROJECT_FILTER_NONE,
                        onClick = { onSelectProjectId(PROJECT_FILTER_NONE) }
                    )
                }

                items(
                    items = projects,
                    key = { it.id },
                    contentType = { "project_option" }
                ) { project ->
                    ProjectSelectorOptionRow(
                        title = project.name.ifBlank { project.id },
                        subtitle = project.path.ifBlank { null },
                        subtitleIsMonospace = true,
                        gitBranch = project.gitBranch.ifBlank { null },
                        isProjectless = false,
                        isSelected = currentTarget.selectionId == project.id,
                        onClick = { onSelectProjectId(project.id) }
                    )
                }

                if (projects.isEmpty()) {
                    item(key = "empty_projects_hint", contentType = "empty_hint") {
                        Text(
                            text = "当前服务器尚未配置白名单项目，可直接以「无项目」开始对话。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp)
                        )
                    }
                }
            }

            if (!currentTarget.isProjectless && onOpenWorktrees != null) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable {
                            onDismiss()
                            onOpenWorktrees(currentTarget.selectionId)
                        }
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.AccountTree,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = if (!worktreeSlug.isNullOrBlank()) {
                                "管理 Git Worktree（当前 wt:$worktreeSlug）"
                            } else {
                                "在 Git Worktree 中新建会话…"
                            },
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))
        }
    }
}

@Composable
private fun ProjectSelectorOptionRow(
    title: String,
    subtitle: String?,
    subtitleIsMonospace: Boolean,
    gitBranch: String?,
    isProjectless: Boolean,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = if (isSelected) {
            MaterialTheme.colorScheme.surfaceContainerHigh
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        border = BorderStroke(
            width = if (isSelected) 1.2.dp else 1.dp,
            color = if (isSelected) {
                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f)
            } else {
                MaterialTheme.colorScheme.outlineVariant
            }
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = when {
                    isProjectless -> Icons.Outlined.ChatBubbleOutline
                    isSelected -> Icons.Outlined.FolderOpen
                    else -> Icons.Outlined.Folder
                },
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = if (isSelected) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium
                        ),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (!gitBranch.isNullOrBlank()) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.surface
                        ) {
                            Text(
                                text = gitBranch,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .widthIn(max = 96.dp)
                                    .padding(horizontal = 7.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = if (subtitleIsMonospace) {
                            AgyTheme.codeTypography.badgeMono
                        } else {
                            MaterialTheme.typography.bodySmall
                        },
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            if (isSelected) {
                Icon(
                    imageVector = Icons.Filled.Check,
                    contentDescription = "当前已选",
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}
