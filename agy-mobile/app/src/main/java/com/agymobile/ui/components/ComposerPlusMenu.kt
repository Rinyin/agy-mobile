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
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.DataUsage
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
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
 * Tactile floating rounded popover card anchored directly above the composer's `+` button.
 * Houses attachments (照片 / 文件) and inline dynamic selectors for Model (模型),
 * Thinking Level (思考深度), and Execution Mode (执行模式) inside one cohesive monochrome card.
 */
@Composable
fun ComposerPlusMenuPopup(
    initialPage: ComposerPlusMenuPage = ComposerPlusMenuPage.ROOT,
    hasSession: Boolean,
    canAttach: Boolean = hasSession,
    activeSession: SessionSummary?,
    sessionConfig: SessionConfigOptions,
    onPickImage: () -> Unit,
    onPickFile: () -> Unit,
    onSelectModel: (String) -> Unit,
    onSelectThinking: (String) -> Unit,
    onSelectMode: (String) -> Unit,
    onRefreshOptions: () -> Unit,
    onOpenQuota: () -> Unit = {},
    onDismiss: () -> Unit
) {
    val density = LocalDensity.current
    val yOffsetPx = remember(density) { with(density) { 52.dp.roundToPx() } }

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
    val thinkingOpt = sessionConfig.thinkingOption
    val modeOptions = sessionConfig.resolvedModes

    val currentModelValue = modelOpt?.currentValue?.ifBlank { null }
        ?: activeSession?.model?.ifBlank { null }
    val currentModelLabel = modelOpt?.options?.firstOrNull { it.value == currentModelValue }?.label
        ?: currentModelValue

    val currentThinkingValue = thinkingOpt?.currentValue?.ifBlank { null }
        ?: activeSession?.thinkingLevel?.ifBlank { null }
    val currentThinkingLabel = thinkingOpt?.options?.firstOrNull { it.value == currentThinkingValue }?.label
        ?: currentThinkingValue

    val isAutoApproveAll = activeSession?.autoApproveAll == true
    val rawModeId = sessionConfig.resolvedCurrentModeId
        ?: activeSession?.mode?.ifBlank { null }
    val currentModeId = if (isAutoApproveAll) "bypass" else rawModeId
    val currentModeLabel = if (isAutoApproveAll) {
        "全部允许"
    } else {
        modeOptions.firstOrNull { it.id == currentModeId }?.name ?: currentModeId
    }

    Popup(
        alignment = Alignment.BottomStart,
        offset = IntOffset(x = 0, y = -yOffsetPx),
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
                                .padding(horizontal = 10.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            PlusMenuRootRow(
                                icon = Icons.Outlined.Image,
                                label = "照片",
                                trailingValue = null,
                                showChevron = false,
                                enabled = canAttach,
                                onClick = {
                                    onDismiss()
                                    onPickImage()
                                }
                            )
                            PlusMenuRootRow(
                                icon = Icons.Outlined.AttachFile,
                                label = "文件",
                                trailingValue = null,
                                showChevron = false,
                                enabled = canAttach,
                                onClick = {
                                    onDismiss()
                                    onPickFile()
                                }
                            )
                            PlusMenuRootRow(
                                icon = Icons.Outlined.AutoAwesome,
                                label = "模型",
                                trailingValue = currentModelLabel ?: if (!hasSession) "未选会话" else null,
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
                        }
                    }

                    ComposerPlusMenuPage.MODEL -> {
                        PlusMenuOptionSubPage(
                            title = modelOpt?.name?.ifBlank { "选择模型" } ?: "选择模型",
                            hasSession = hasSession,
                            emptyHint = "正在同步服务端可用模型列表…",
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
                            emptyHint = "当前模型暂无可调思考强度选项",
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
                            emptyHint = "正在同步服务端可用执行模式…",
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

            if (hasSession && choices.isEmpty()) {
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

        if (!hasSession) {
            Text(
                text = "请先新建或选择一个会话，再调整运行参数。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 14.dp)
            )
        } else if (choices.isEmpty()) {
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
