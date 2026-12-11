package com.agymobile.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.DataUsage
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Difference
import androidx.compose.material.icons.outlined.DonutLarge
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.agymobile.data.repository.RecentSessionConfigHelper
import com.agymobile.model.ConfigOptionChoice
import com.agymobile.model.SessionConfigOptions
import com.agymobile.model.SessionSummary
import com.agymobile.ui.theme.AgyTheme

enum class ComposerPlusMenuPage {
    ROOT,
    MODEL,
    THINKING,
    MODE
}

/**
 * Resolved, display-ready model + thinking labels for the active (or draft) session.
 * Pure presentation helper shared by the composer's inline model chip and the `+` popover.
 */
data class ComposerModelSummary(
    val modelValue: String?,
    val modelLabel: String?,
    val thinkingValue: String?,
    val thinkingLabel: String?
)

fun resolveComposerModelSummary(
    sessionConfig: SessionConfigOptions,
    activeSession: SessionSummary?
): ComposerModelSummary {
    val modelOpt = sessionConfig.modelOption
    val thinkingOpt = RecentSessionConfigHelper.resolveThinkingOption(sessionConfig)
    val modelValue = modelOpt?.currentValue?.ifBlank { null }
        ?: activeSession?.model?.ifBlank { null }
    val modelLabel = modelOpt?.options?.firstOrNull { it.value == modelValue }?.label
        ?: modelValue
    val thinkingValue = thinkingOpt?.currentValue?.ifBlank { null }
        ?: activeSession?.thinkingLevel?.ifBlank { null }
    val thinkingLabel = thinkingOpt?.options?.firstOrNull { it.value == thinkingValue }?.label
        ?: thinkingValue
    return ComposerModelSummary(
        modelValue = modelValue,
        modelLabel = modelLabel,
        thinkingValue = thinkingValue,
        thinkingLabel = thinkingLabel
    )
}

data class ComposerModeSummary(
    val modeId: String?,
    val modeLabel: String?,
    val isAutoApproveAll: Boolean
)

fun resolveComposerModeSummary(
    hasSession: Boolean,
    sessionConfig: SessionConfigOptions,
    activeSession: SessionSummary?,
    draftMode: String? = null,
    draftAutoApproveAll: Boolean = false
): ComposerModeSummary {
    val isAutoApproveAll = if (hasSession) {
        activeSession?.autoApproveAll == true
    } else {
        draftAutoApproveAll
    }
    val rawModeId = if (hasSession) {
        sessionConfig.resolvedCurrentModeId ?: activeSession?.mode?.ifBlank { null }
    } else {
        draftMode?.trim()?.ifBlank { null } ?: sessionConfig.resolvedCurrentModeId
    }
    val currentModeId = if (isAutoApproveAll) "bypass" else rawModeId
    val currentModeLabel = if (isAutoApproveAll) {
        "全部允许"
    } else {
        sessionConfig.resolvedModes.firstOrNull { it.id == currentModeId }?.name ?: currentModeId
    }
    return ComposerModeSummary(
        modeId = currentModeId,
        modeLabel = currentModeLabel,
        isAutoApproveAll = isAutoApproveAll
    )
}

internal const val COLD_DRAFT_EMPTY_HINT = "暂无可用运行参数，请点击右上角刷新或发送首条消息同步。"

internal fun resolveSubPageEmptyHint(
    page: ComposerPlusMenuPage,
    hasSession: Boolean,
    hasAnyTemplateData: Boolean
): String = when (page) {
    ComposerPlusMenuPage.MODEL -> if (!hasSession) {
        COLD_DRAFT_EMPTY_HINT
    } else {
        "正在同步服务端可用模型列表…"
    }
    ComposerPlusMenuPage.THINKING -> if (!hasSession && !hasAnyTemplateData) {
        COLD_DRAFT_EMPTY_HINT
    } else {
        "当前模型暂无可调思考强度选项"
    }
    ComposerPlusMenuPage.MODE -> if (!hasSession) {
        COLD_DRAFT_EMPTY_HINT
    } else {
        "正在同步服务端可用执行模式…"
    }
    ComposerPlusMenuPage.ROOT -> ""
}

internal fun computeComposerPopupOffset(
    anchorBounds: IntRect,
    windowSize: IntSize,
    layoutDirection: LayoutDirection,
    popupContentSize: IntSize,
    gapPx: Int
): IntOffset {
    val maxX = (windowSize.width - popupContentSize.width).coerceAtLeast(0)
    val x = if (layoutDirection == LayoutDirection.Rtl) {
        (anchorBounds.right - popupContentSize.width).coerceIn(0, maxX)
    } else {
        anchorBounds.left.coerceIn(0, maxX)
    }
    val maxY = (windowSize.height - popupContentSize.height).coerceAtLeast(0)
    val y = (anchorBounds.top - popupContentSize.height - gapPx).coerceIn(0, maxY)
    return IntOffset(x = x, y = y)
}

/**
 * Tactile floating rounded popover card anchored directly above the composer's `+` button.
 * Codex-style layout:
 * - Top: attachment tiles (照片 / 文件)
 * - Middle: inline dynamic selectors for Model (模型), Thinking Level (思考深度) and Execution Mode (执行模式)
 * - Bottom (secondary, only when applicable): session & workspace utilities that used to clutter
 *   the strip above the composer — code changes, file browser, session branches, context usage.
 */
@Composable
fun ComposerPlusMenuPopup(
    initialPage: ComposerPlusMenuPage = ComposerPlusMenuPage.ROOT,
    hasSession: Boolean,
    canAttach: Boolean = hasSession,
    canInsertSlashCommand: Boolean = canAttach,
    activeSession: SessionSummary?,
    sessionConfig: SessionConfigOptions,
    draftMode: String? = null,
    draftAutoApproveAll: Boolean = false,
    onPickImage: () -> Unit,
    onPickFile: () -> Unit,
    onSelectModel: (String) -> Unit,
    onSelectThinking: (String) -> Unit,
    onSelectMode: (String) -> Unit,
    onRefreshOptions: () -> Unit,
    onOpenQuota: () -> Unit = {},
    onInsertSlashCommand: (() -> Unit)? = null,
    onOpenSnippets: (() -> Unit)? = null,
    snippetCount: Int = 0,
    hasProject: Boolean = false,
    hasWorktreeProject: Boolean = hasProject,
    worktreeSlug: String? = null,
    dirtyCount: Int = 0,
    hasBranches: Boolean = false,
    branchCount: Int = 0,
    checkpointsCount: Int = 0,
    contextLabel: String? = null,
    onOpenDiff: (() -> Unit)? = null,
    onOpenFiles: (() -> Unit)? = null,
    onOpenWorktrees: (() -> Unit)? = null,
    onOpenBranches: (() -> Unit)? = null,
    onOpenCheckpoints: (() -> Unit)? = null,
    onOpenContextUsage: (() -> Unit)? = null,
    onDismiss: () -> Unit
) {
    val density = LocalDensity.current
    val gapPx = remember(density) { with(density) { 8.dp.roundToPx() } }
    val positionProvider = remember(gapPx) {
        object : PopupPositionProvider {
            override fun calculatePosition(
                anchorBounds: IntRect,
                windowSize: IntSize,
                layoutDirection: LayoutDirection,
                popupContentSize: IntSize
            ): IntOffset = computeComposerPopupOffset(
                anchorBounds = anchorBounds,
                windowSize = windowSize,
                layoutDirection = layoutDirection,
                popupContentSize = popupContentSize,
                gapPx = gapPx
            )
        }
    }

    var page by remember(initialPage) { mutableStateOf(initialPage) }
    var entered by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        entered = true
    }

    val animAlpha by animateFloatAsState(
        targetValue = if (entered) 1f else 0f,
        animationSpec = tween(durationMillis = 150),
        label = "plus_menu_alpha"
    )
    val animScale by animateFloatAsState(
        targetValue = if (entered) 1f else 0.92f,
        animationSpec = tween(durationMillis = 150),
        label = "plus_menu_scale"
    )

    val agyColors = AgyTheme.colors

    val modelOpt = sessionConfig.modelOption
    val thinkingOpt = RecentSessionConfigHelper.resolveThinkingOption(sessionConfig)
    val modeOptions = sessionConfig.resolvedModes
    val hasAnyTemplateData = sessionConfig.configOptions.isNotEmpty() || modeOptions.isNotEmpty()

    val modelSummary = resolveComposerModelSummary(sessionConfig, activeSession)
    val currentModelValue = modelSummary.modelValue
    val currentModelLabel = modelSummary.modelLabel
    val currentThinkingValue = modelSummary.thinkingValue
    val currentThinkingLabel = modelSummary.thinkingLabel

    val modeSummary = resolveComposerModeSummary(
        hasSession = hasSession,
        sessionConfig = sessionConfig,
        activeSession = activeSession,
        draftMode = draftMode,
        draftAutoApproveAll = draftAutoApproveAll
    )
    val currentModeId = modeSummary.modeId
    val currentModeLabel = modeSummary.modeLabel

    Popup(
        popupPositionProvider = positionProvider,
        onDismissRequest = onDismiss,
        properties = PopupProperties(
            focusable = true,
            dismissOnBackPress = true,
            dismissOnClickOutside = true
        )
    ) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = agyColors.popoverBackground,
            shadowElevation = 14.dp,
            border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier
                .widthIn(min = 256.dp, max = 304.dp)
                .graphicsLayer {
                    alpha = animAlpha
                    scaleX = animScale
                    scaleY = animScale
                    transformOrigin = TransformOrigin(0.08f, 1f)
                }
        ) {
            AnimatedContent(
                targetState = page,
                transitionSpec = {
                    fadeIn(animationSpec = tween(150)) togetherWith fadeOut(animationSpec = tween(100))
                },
                label = "plus_menu_page_transition"
            ) { activePage ->
                when (activePage) {
                    ComposerPlusMenuPage.ROOT -> {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 480.dp)
                                .verticalScroll(rememberScrollState())
                                .padding(horizontal = 10.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            // Attachments as two compact side-by-side tiles (most frequent action first)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(bottom = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                PlusMenuAttachTile(
                                    icon = Icons.Outlined.Image,
                                    label = "照片",
                                    enabled = canAttach,
                                    onClick = {
                                        onDismiss()
                                        onPickImage()
                                    },
                                    modifier = Modifier.weight(1f)
                                )
                                PlusMenuAttachTile(
                                    icon = Icons.Outlined.AttachFile,
                                    label = "文件",
                                    enabled = canAttach,
                                    onClick = {
                                        onDismiss()
                                        onPickFile()
                                    },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            PlusMenuRootRow(
                                icon = Icons.Outlined.AutoAwesome,
                                label = "模型",
                                trailingValue = currentModelLabel ?: "默认模型",
                                showChevron = true,
                                enabled = true,
                                onClick = { page = ComposerPlusMenuPage.MODEL }
                            )
                            PlusMenuRootRow(
                                icon = Icons.Outlined.Speed,
                                label = "思考深度",
                                trailingValue = currentThinkingLabel,
                                showChevron = true,
                                enabled = true,
                                onClick = { page = ComposerPlusMenuPage.THINKING }
                            )
                            PlusMenuRootRow(
                                icon = Icons.Outlined.Tune,
                                label = "执行模式",
                                trailingValue = currentModeLabel,
                                showChevron = true,
                                enabled = true,
                                onClick = { page = ComposerPlusMenuPage.MODE }
                            )
                            if (onInsertSlashCommand != null) {
                                PlusMenuRootRow(
                                    icon = Icons.Filled.Terminal,
                                    label = "斜杠命令",
                                    trailingValue = "/",
                                    showChevron = false,
                                    enabled = canInsertSlashCommand,
                                    onClick = {
                                        onDismiss()
                                        onInsertSlashCommand()
                                    }
                                )
                            }

                            if (onOpenSnippets != null) {
                                PlusMenuRootRow(
                                    icon = Icons.Outlined.Description,
                                    label = "常用片段",
                                    trailingValue = if (snippetCount > 0) "$snippetCount 条" else null,
                                    showChevron = true,
                                    enabled = canInsertSlashCommand,
                                    onClick = {
                                        onDismiss()
                                        onOpenSnippets()
                                    }
                                )
                            }

                            // Secondary session & workspace utilities (only rendered when applicable)
                            val showDiff = hasProject && onOpenDiff != null
                            val showFiles = hasProject && onOpenFiles != null
                            val showWorktrees = hasWorktreeProject && onOpenWorktrees != null
                            val showBranches = hasBranches && onOpenBranches != null
                            val showCheckpoints = hasSession && hasProject && onOpenCheckpoints != null
                            val showContext = hasSession && onOpenContextUsage != null
                            if (showDiff || showFiles || showWorktrees || showBranches || showCheckpoints || showContext) {
                                HorizontalDivider(
                                    thickness = 0.5.dp,
                                    color = MaterialTheme.colorScheme.outlineVariant,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
                                )
                                Text(
                                    text = "会话与工作区",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp)
                                )
                                if (showDiff) {
                                    PlusMenuCompactRow(
                                        icon = Icons.Outlined.Difference,
                                        label = "代码变更",
                                        trailingValue = if (dirtyCount > 0) "$dirtyCount 个文件" else null,
                                        onClick = {
                                            onDismiss()
                                            onOpenDiff?.invoke()
                                        }
                                    )
                                }
                                if (showFiles) {
                                    PlusMenuCompactRow(
                                        icon = Icons.Outlined.FolderOpen,
                                        label = "浏览文件",
                                        trailingValue = null,
                                        onClick = {
                                            onDismiss()
                                            onOpenFiles?.invoke()
                                        }
                                    )
                                }
                                if (showWorktrees) {
                                    PlusMenuCompactRow(
                                        icon = Icons.Outlined.AccountTree,
                                        label = "Git Worktree",
                                        trailingValue = worktreeSlug?.let { "wt:$it" },
                                        onClick = {
                                            onDismiss()
                                            onOpenWorktrees?.invoke()
                                        }
                                    )
                                }
                                if (showBranches) {
                                    PlusMenuCompactRow(
                                        icon = Icons.Outlined.AccountTree,
                                        label = "会话分支",
                                        trailingValue = if (branchCount > 1) "$branchCount 个" else null,
                                        onClick = {
                                            onDismiss()
                                            onOpenBranches?.invoke()
                                        }
                                    )
                                }
                                if (showCheckpoints) {
                                    PlusMenuCompactRow(
                                        icon = Icons.Outlined.History,
                                        label = "检查点",
                                        trailingValue = if (checkpointsCount > 0) "$checkpointsCount 个" else null,
                                        onClick = {
                                            onDismiss()
                                            onOpenCheckpoints?.invoke()
                                        }
                                    )
                                }
                                if (showContext) {
                                    PlusMenuCompactRow(
                                        icon = Icons.Outlined.DonutLarge,
                                        label = "上下文用量",
                                        trailingValue = contextLabel,
                                        onClick = {
                                            onDismiss()
                                            onOpenContextUsage?.invoke()
                                        }
                                    )
                                }
                            }
                        }
                    }

                    ComposerPlusMenuPage.MODEL -> {
                        PlusMenuOptionSubPage(
                            title = modelOpt?.name?.ifBlank { "选择模型" } ?: "选择模型",
                            hasSession = hasSession,
                            emptyHint = resolveSubPageEmptyHint(
                                page = ComposerPlusMenuPage.MODEL,
                                hasSession = hasSession,
                                hasAnyTemplateData = hasAnyTemplateData
                            ),
                            currentValue = currentModelValue,
                            choices = modelOpt?.options.orEmpty(),
                            onBack = { page = ComposerPlusMenuPage.ROOT },
                            onRefresh = onRefreshOptions,
                            onSelect = { value ->
                                if (value != currentModelValue) {
                                    onSelectModel(value)
                                }
                                onDismiss()
                            },
                            footerActionLabel = "查看模型额度",
                            onFooterAction = {
                                onDismiss()
                                onOpenQuota()
                            }
                        )
                    }

                    ComposerPlusMenuPage.THINKING -> {
                        PlusMenuOptionSubPage(
                            title = thinkingOpt?.name?.ifBlank { "思考深度" } ?: "思考深度",
                            hasSession = hasSession,
                            emptyHint = resolveSubPageEmptyHint(
                                page = ComposerPlusMenuPage.THINKING,
                                hasSession = hasSession,
                                hasAnyTemplateData = hasAnyTemplateData
                            ),
                            currentValue = currentThinkingValue,
                            choices = thinkingOpt?.options.orEmpty(),
                            onBack = { page = ComposerPlusMenuPage.ROOT },
                            onRefresh = onRefreshOptions,
                            onSelect = { value ->
                                if (value != currentThinkingValue) {
                                    onSelectThinking(value)
                                }
                                onDismiss()
                            }
                        )
                    }

                    ComposerPlusMenuPage.MODE -> {
                        val modeChoices = remember(modeOptions) {
                            val bypassChoice = ConfigOptionChoice(
                                value = "bypass",
                                label = "全部允许 (Bypass)",
                                description = "自动放行所有文件编辑与终端命令，不再逐条弹窗审批"
                            )
                            val serverChoices = modeOptions
                                .filterNot {
                                    it.id.equals("bypass", ignoreCase = true) ||
                                        it.id.equals("allow-all", ignoreCase = true) ||
                                        it.id.equals("auto_approve_all", ignoreCase = true)
                                }
                                .map {
                                    ConfigOptionChoice(
                                        value = it.id,
                                        label = it.name,
                                        description = it.description
                                    )
                                }
                            listOf(bypassChoice) + serverChoices
                        }
                        PlusMenuOptionSubPage(
                            title = "执行模式",
                            hasSession = hasSession,
                            emptyHint = resolveSubPageEmptyHint(
                                page = ComposerPlusMenuPage.MODE,
                                hasSession = hasSession,
                                hasAnyTemplateData = hasAnyTemplateData
                            ),
                            currentValue = currentModeId,
                            choices = modeChoices,
                            onBack = { page = ComposerPlusMenuPage.ROOT },
                            onRefresh = onRefreshOptions,
                            onSelect = { value ->
                                if (value != currentModeId) {
                                    onSelectMode(value)
                                }
                                onDismiss()
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PlusMenuRootRow(
    icon: ImageVector,
    label: String,
    trailingValue: String?,
    showChevron: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val agyColors = AgyTheme.colors
    val contentAlpha = if (enabled) 1f else 0.45f

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 54.dp)
            .clip(RoundedCornerShape(18.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(42.dp)
                .clip(CircleShape)
                .background(agyColors.popoverIconBadge),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurface.copy(alpha = contentAlpha)
            )
        }

        Spacer(modifier = Modifier.width(14.dp))

        Text(
            text = label,
            fontSize = 15.5.sp,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = contentAlpha),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )

        if (!trailingValue.isNullOrBlank()) {
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = trailingValue,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 104.dp)
            )
        }

        if (showChevron) {
            Spacer(modifier = Modifier.width(2.dp))
            Icon(
                imageVector = Icons.Filled.ChevronRight,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun PlusMenuAttachTile(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val agyColors = AgyTheme.colors
    val contentAlpha = if (enabled) 1f else 0.45f
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(18.dp))
            .background(agyColors.popoverIconBadge)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint = MaterialTheme.colorScheme.onSurface.copy(alpha = contentAlpha)
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = contentAlpha),
            maxLines = 1
        )
    }
}

@Composable
private fun PlusMenuCompactRow(
    icon: ImageVector,
    label: String,
    trailingValue: String?,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 42.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (!trailingValue.isNullOrBlank()) {
            Text(
                text = trailingValue,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 104.dp)
            )
        }
        Icon(
            imageVector = Icons.Filled.ChevronRight,
            contentDescription = null,
            modifier = Modifier.size(15.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun PlusMenuOptionSubPage(
    title: String,
    hasSession: Boolean,
    emptyHint: String,
    currentValue: String?,
    choices: List<ConfigOptionChoice>,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onSelect: (String) -> Unit,
    footerActionLabel: String? = null,
    onFooterAction: (() -> Unit)? = null
) {
    val agyColors = AgyTheme.colors

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Inline sub-page header: ← Back + Title + optional Refresh
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(agyColors.popoverIconBadge)
                    .clickable(onClick = onBack),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "返回菜单",
                    modifier = Modifier.size(17.dp),
                    tint = MaterialTheme.colorScheme.onSurface
                )
            }

            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )

            if (!hasSession || choices.isEmpty()) {
                IconButton(
                    onClick = onRefresh,
                    modifier = Modifier.size(30.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = "刷新选项",
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        HorizontalDivider(
            thickness = 0.5.dp,
            color = MaterialTheme.colorScheme.outlineVariant
        )

        if (choices.isEmpty()) {
            Text(
                text = emptyHint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 14.dp)
            )
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 320.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                choices.forEach { choice ->
                    val selected = choice.value == currentValue
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(
                                if (selected) {
                                    MaterialTheme.colorScheme.surfaceContainer
                                } else {
                                    Color.Transparent
                                }
                            )
                            .clickable { onSelect(choice.value) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = choice.label,
                                style = MaterialTheme.typography.bodyMedium.copy(
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                                ),
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (choice.description.isNotBlank()) {
                                Text(
                                    text = choice.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }

                        if (selected) {
                            Icon(
                                imageVector = Icons.Filled.Check,
                                contentDescription = "已选中",
                                modifier = Modifier.size(17.dp),
                                tint = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            }
        }

        if (!footerActionLabel.isNullOrBlank() && onFooterAction != null) {
            HorizontalDivider(
                thickness = 0.5.dp,
                color = MaterialTheme.colorScheme.outlineVariant
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(onClick = onFooterAction)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.DataUsage,
                    contentDescription = null,
                    modifier = Modifier.size(15.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = footerActionLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                Icon(
                    imageVector = Icons.Filled.ChevronRight,
                    contentDescription = null,
                    modifier = Modifier.size(15.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
