package com.agymobile.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.GppMaybe
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agymobile.model.PendingPermission
import com.agymobile.model.PermissionOption
import com.agymobile.ui.theme.AgyTheme
import kotlinx.coroutines.delay

/**
 * Minimalist floating approval banner pinned above the chat composer when the active session
 * has pending permissions.
 * - Low risk: quiet amber hairline + quick Reject / Allow Once buttons.
 * - High risk: restrained red warning badge + tap to review full command/diff before confirming.
 */
@Composable
fun PermissionApprovalBanner(
    permissions: List<PendingPermission>,
    respondingIds: Set<String>,
    onOpenSheet: (PendingPermission) -> Unit,
    onQuickRespond: (reqId: String, optionId: String) -> Unit,
    onAllowAllInSession: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val perm = permissions.firstOrNull() ?: return
    val isHighRisk = perm.isHighRisk
    val isResponding = perm.reqId in respondingIds
    val agyColors = AgyTheme.colors
    val haptics = LocalHapticFeedback.current

    val containerColor = if (isHighRisk) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        agyColors.warningContainer
    }
    val contentColor = if (isHighRisk) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        agyColors.onWarningContainer
    }
    val borderColor = if (isHighRisk) {
        MaterialTheme.colorScheme.error.copy(alpha = 0.45f)
    } else {
        agyColors.warning.copy(alpha = 0.4f)
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clickable { onOpenSheet(perm) },
        shape = RoundedCornerShape(12.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = if (isHighRisk) Icons.Filled.GppMaybe else Icons.Filled.VerifiedUser,
                    contentDescription = null,
                    tint = if (isHighRisk) MaterialTheme.colorScheme.error else agyColors.warning,
                    modifier = Modifier.size(18.dp)
                )

                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = if (isHighRisk) "高危权限待确认" else "低风险权限审批",
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = contentColor
                        )
                        if (permissions.size > 1) {
                            Text(
                                text = "· 共 ${permissions.size} 项",
                                style = MaterialTheme.typography.labelSmall,
                                color = contentColor.copy(alpha = 0.8f)
                            )
                        }
                    }
                    Text(
                        text = perm.commandOrPath.ifBlank { perm.summary.ifBlank { perm.title } },
                        style = AgyTheme.codeTypography.filePath,
                        color = contentColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Icon(
                    imageVector = Icons.Filled.ChevronRight,
                    contentDescription = "查看详情",
                    tint = contentColor,
                    modifier = Modifier.size(18.dp)
                )
            }

            if (isHighRisk) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = { onOpenSheet(perm) },
                        enabled = !isResponding,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError
                        ),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            text = "审阅并确认",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (onAllowAllInSession != null) {
                        OutlinedButton(
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                onAllowAllInSession()
                            },
                            enabled = !isResponding,
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f))
                        ) {
                            Text(
                                text = "本会话全部允许",
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                maxLines = 1
                            )
                        }
                    }
                }
            } else {
                val allowOpt = perm.findAllowOnceOption()
                val rejectOpt = perm.findRejectOption()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (rejectOpt != null) {
                        OutlinedButton(
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                onQuickRespond(perm.reqId, rejectOpt.optionId)
                            },
                            enabled = !isResponding,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(rejectOpt.label)
                        }
                    }
                    if (allowOpt != null) {
                        Button(
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                onQuickRespond(perm.reqId, allowOpt.optionId)
                            },
                            enabled = !isResponding,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            if (isResponding) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(15.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onPrimary
                                )
                            } else {
                                Text(allowOpt.label)
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Minimalist full-detail graded permission approval ModalBottomSheet (DESIGN_SPEC Section 5).
 * Displays subtle red high-risk badge, full `commandOrPath`, Unified Diff preview,
 * and explicit option buttons. Handles deep-linked `req_id` from high-risk notifications.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PermissionApprovalSheet(
    permission: PendingPermission,
    isResponding: Boolean,
    serverName: String?,
    onRespond: (reqId: String, optionId: String) -> Unit,
    onAllowAllInSession: (() -> Unit)? = null,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val agyColors = AgyTheme.colors
    val clipboard = LocalClipboardManager.current
    val haptics = LocalHapticFeedback.current
    var copiedCommand by remember(permission.reqId) { mutableStateOf(false) }

    if (copiedCommand) {
        LaunchedEffect(Unit) {
            delay(1600)
            copiedCommand = false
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
            // Minimalist risk badge + title
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = if (permission.isHighRisk) {
                        MaterialTheme.colorScheme.errorContainer
                    } else {
                        agyColors.warningContainer
                    },
                    border = BorderStroke(
                        width = 1.dp,
                        color = if (permission.isHighRisk) {
                            MaterialTheme.colorScheme.error.copy(alpha = 0.4f)
                        } else {
                            agyColors.warning.copy(alpha = 0.35f)
                        }
                    )
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Icon(
                            imageVector = if (permission.isHighRisk) Icons.Filled.GppMaybe else Icons.Filled.VerifiedUser,
                            contentDescription = null,
                            tint = if (permission.isHighRisk) MaterialTheme.colorScheme.error else agyColors.warning,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = if (permission.isHighRisk) "高危操作 · 需手动确认" else "低风险审批",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (permission.isHighRisk) {
                                MaterialTheme.colorScheme.onErrorContainer
                            } else {
                                agyColors.onWarningContainer
                            }
                        )
                    }
                }

                Text(
                    text = permission.title,
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )

                val metaParts = buildList {
                    if (!serverName.isNullOrBlank()) add(serverName)
                    if (permission.toolName.isNotBlank()) add(permission.toolName)
                    if (permission.sessionId.isNotBlank()) add("会话 ${permission.sessionId.take(8)}")
                }
                if (metaParts.isNotEmpty()) {
                    Text(
                        text = metaParts.joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                if (permission.summary.isNotBlank() && permission.summary != permission.title) {
                    Text(
                        text = permission.summary,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // Full command_or_path block
            if (permission.commandOrPath.isNotBlank()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "完整命令 / 目标路径",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        IconButton(
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                clipboard.setText(AnnotatedString(permission.commandOrPath))
                                copiedCommand = true
                            },
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(
                                imageVector = if (copiedCommand) Icons.Filled.Check else Icons.Filled.ContentCopy,
                                contentDescription = "复制命令",
                                modifier = Modifier.size(15.dp),
                                tint = if (copiedCommand) agyColors.online else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    SelectionContainer {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(agyColors.codeBackground)
                                .border(
                                    width = 1.dp,
                                    color = if (permission.isHighRisk) {
                                        MaterialTheme.colorScheme.error.copy(alpha = 0.45f)
                                    } else {
                                        agyColors.codeBorder
                                    },
                                    shape = RoundedCornerShape(10.dp)
                                )
                                .padding(12.dp)
                        ) {
                            Text(
                                text = permission.commandOrPath,
                                style = AgyTheme.codeTypography.codeBlock,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            }

            // Optional Unified Diff preview
            if (!permission.diffPreview.isNullOrBlank()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "变更 Diff 预览",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    UnifiedDiffPreview(
                        unifiedDiff = permission.diffPreview,
                        wrapLines = false,
                        maxHeight = 250.dp
                    )
                }
            }

            HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)

            // Explicit ACP option buttons
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                permission.options.forEach { option ->
                    PermissionOptionButton(
                        option = option,
                        isHighRisk = permission.isHighRisk,
                        isResponding = isResponding,
                        onClick = { onRespond(permission.reqId, option.optionId) }
                    )
                }

                if (onAllowAllInSession != null) {
                    OutlinedButton(
                        onClick = onAllowAllInSession,
                        enabled = !isResponding,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(
                            imageVector = Icons.Filled.VerifiedUser,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "本会话全部允许",
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }

            Text(
                text = "审批默认持续等待不自动超时，处理完成后服务端立即继续执行。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(2.dp))
        }
    }
}

@Composable
private fun PermissionOptionButton(
    option: PermissionOption,
    isHighRisk: Boolean,
    isResponding: Boolean,
    onClick: () -> Unit
) {
    val haptics = LocalHapticFeedback.current
    val onClickWithHaptic = {
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        onClick()
    }
    val kindLower = option.kind.lowercase()
    val idLower = option.optionId.lowercase()

    val isReject = kindLower.contains("reject") || kindLower.contains("deny") ||
        idLower.contains("reject") || idLower.contains("deny") || idLower.contains("cancel")
    val isAllowAlways = kindLower.contains("always") || idLower.contains("always")

    when {
        isReject -> {
            OutlinedButton(
                onClick = onClickWithHaptic,
                enabled = !isResponding,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = option.label,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
        isAllowAlways -> {
            FilledTonalButton(
                onClick = onClickWithHaptic,
                enabled = !isResponding,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(option.label)
            }
        }
        else -> {
            Button(
                onClick = onClickWithHaptic,
                enabled = !isResponding,
                shape = RoundedCornerShape(10.dp),
                colors = if (isHighRisk) {
                    ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    )
                } else {
                    ButtonDefaults.buttonColors()
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                if (isResponding) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = if (isHighRisk) {
                            MaterialTheme.colorScheme.onError
                        } else {
                            MaterialTheme.colorScheme.onPrimary
                        }
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                }
                Text(option.label)
            }
        }
    }
}
