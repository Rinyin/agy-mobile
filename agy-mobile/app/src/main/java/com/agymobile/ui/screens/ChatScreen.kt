package com.agymobile.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.agymobile.model.AttachmentSummary
import com.agymobile.model.AttachmentUploadState
import com.agymobile.model.ChatItem
import com.agymobile.model.PendingAttachment
import com.agymobile.model.PendingPermission
import com.agymobile.model.SessionStatus
import com.agymobile.model.SessionSummary
import com.agymobile.state.AgyUiState
import com.agymobile.ui.components.ContextUsageChip
import com.agymobile.ui.components.MarkdownRenderer
import com.agymobile.ui.components.PermissionApprovalBanner
import com.agymobile.ui.components.PlanCard
import com.agymobile.ui.components.ThoughtCard
import com.agymobile.ui.components.ToolCallCard
import com.agymobile.ui.components.UnifiedDiffPreview
import com.agymobile.ui.theme.AgyTheme
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun ChatScreen(
    uiState: AgyUiState,
    onOpenModelConfigSheet: () -> Unit,
    onOpenContextUsageSheet: () -> Unit,
    onComposerTextChange: (String) -> Unit,
    onStageAttachmentUri: (String) -> Unit,
    onRemoveStagedAttachment: (String) -> Unit,
    onSendPrompt: () -> Unit,
    onCancelTurn: () -> Unit,
    onOpenPermissionSheet: (PendingPermission) -> Unit,
    onQuickRespondPermission: (reqId: String, optionId: String) -> Unit,
    onInspectDiffPath: (String) -> Unit,
    onOpenNewSessionDialog: () -> Unit,
    onOpenDrawer: () -> Unit,
    modifier: Modifier = Modifier
) {
    val activeSession = uiState.activeSession
    val listState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()

    val isNearBottom by remember {
        derivedStateOf {
            val total = listState.layoutInfo.totalItemsCount
            if (total == 0) return@derivedStateOf true
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            lastVisible >= total - 2
        }
    }

    val lastItemSignature = uiState.chatItems.lastOrNull()?.let { item ->
        when (item) {
            is ChatItem.AgentMessage -> "${item.id}:${item.text.length}"
            is ChatItem.ThoughtBlock -> "${item.id}:${item.text.length}"
            is ChatItem.ToolCallCard -> "${item.id}:${item.status}:${item.output.length}"
            else -> item.id
        }
    }

    LaunchedEffect(uiState.chatItems.size, lastItemSignature) {
        if (uiState.chatItems.isNotEmpty() && isNearBottom) {
            listState.scrollToItem(uiState.chatItems.lastIndex)
        }
    }

    val imagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            onStageAttachmentUri(uri.toString())
        }
    }

    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            onStageAttachmentUri(uri.toString())
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        if (uiState.isLoadingHistory) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.dp),
                color = MaterialTheme.colorScheme.onSurface,
                trackColor = MaterialTheme.colorScheme.outlineVariant
            )
        }

        // Subtle one-line session parameter strip + context occupancy pill
        if (activeSession != null) {
            QuietSessionMetaStrip(
                session = activeSession,
                uiState = uiState,
                onOpenModelConfig = onOpenModelConfigSheet,
                onOpenContextUsage = onOpenContextUsageSheet
            )
        }

        // Clean full-bleed chat canvas
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            if (activeSession == null) {
                EmptySessionPlaceholder(
                    hasProjects = uiState.projects.isNotEmpty(),
                    onCreateSession = onOpenNewSessionDialog,
                    onOpenDrawer = onOpenDrawer
                )
            } else if (uiState.chatItems.isEmpty() && !uiState.isLoadingHistory) {
                EmptyConversationPlaceholder(
                    session = activeSession,
                    projectName = uiState.activeProject?.name
                )
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 18.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    items(
                        items = uiState.chatItems,
                        key = { it.id }
                    ) { item ->
                        ChatTimelineItem(
                            item = item,
                            onInspectDiffPath = onInspectDiffPath
                        )
                    }
                    item(key = "bottom_spacer") {
                        Spacer(modifier = Modifier.height(6.dp))
                    }
                }

                if (!isNearBottom && uiState.chatItems.size > 2) {
                    SmallFloatingActionButton(
                        onClick = {
                            coroutineScope.launch {
                                listState.animateScrollToItem(uiState.chatItems.lastIndex)
                            }
                        },
                        containerColor = MaterialTheme.colorScheme.surface,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                        shape = CircleShape,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(end = 16.dp, bottom = 12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.KeyboardArrowDown,
                            contentDescription = "回到底部",
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }

        // Floating permission approval banner for active session
        if (uiState.activeSessionPendingPermissions.isNotEmpty()) {
            PermissionApprovalBanner(
                permissions = uiState.activeSessionPendingPermissions,
                respondingIds = uiState.respondingPermissionIds,
                onOpenSheet = onOpenPermissionSheet,
                onQuickRespond = onQuickRespondPermission,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
            )
        }

        // Signature ChatGPT-style floating pill composer
        ChatComposerBar(
            text = uiState.composerText,
            stagedAttachments = uiState.stagedAttachments,
            isSending = uiState.isSendingPrompt,
            isRunning = activeSession?.parsedStatus == SessionStatus.RUNNING,
            hasSession = activeSession != null,
            onTextChange = onComposerTextChange,
            onPickImage = {
                imagePickerLauncher.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                )
            },
            onPickFile = {
                filePickerLauncher.launch(arrayOf("*/*"))
            },
            onRemoveAttachment = onRemoveStagedAttachment,
            onSend = onSendPrompt,
            onCancel = onCancelTurn
        )
    }
}

/**
 * Quiet, understated single-line metadata strip showing current Thinking / Mode / Sandbox state
 * on the left (opens Model / Thinking / Execution Mode BottomSheet) and the compact
 * [ContextUsageChip] on the right (opens ContextUsageSheet).
 */
@Composable
private fun QuietSessionMetaStrip(
    session: SessionSummary,
    uiState: AgyUiState,
    onOpenModelConfig: () -> Unit,
    onOpenContextUsage: () -> Unit
) {
    val cfg = uiState.activeSessionConfig
    val thinkingVal = cfg.thinkingOption?.currentValue?.ifBlank { null }
        ?: session.thinkingLevel.ifBlank { null }
    val thinkingLabel = cfg.thinkingOption?.options?.firstOrNull { it.value == thinkingVal }?.label
        ?: thinkingVal

    val modeId = cfg.resolvedCurrentModeId ?: session.mode.ifBlank { null }
    val modeLabel = cfg.resolvedModes.firstOrNull { it.id == modeId }?.name ?: modeId

    val parts = buildList {
        if (!thinkingLabel.isNullOrBlank()) add("思考 $thinkingLabel")
        if (!modeLabel.isNullOrBlank()) add(modeLabel)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(8.dp))
                .clickable(onClick = onOpenModelConfig)
                .padding(horizontal = 2.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.Tune,
                contentDescription = "调整运行参数",
                modifier = Modifier.size(13.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = if (parts.isNotEmpty()) parts.joinToString(" · ") else "运行参数",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            if (session.isSandbox) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = AgyTheme.colors.sandboxContainer
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Shield,
                            contentDescription = "沙箱模式",
                            modifier = Modifier.size(11.dp),
                            tint = AgyTheme.colors.sandbox
                        )
                        Text(
                            text = "Sandbox",
                            style = MaterialTheme.typography.labelSmall,
                            color = AgyTheme.colors.sandbox
                        )
                    }
                }
            }
        }

        ContextUsageChip(
            usage = uiState.activeContextUsage,
            onClick = onOpenContextUsage
        )
    }
}

@Composable
private fun ChatTimelineItem(
    item: ChatItem,
    onInspectDiffPath: (String) -> Unit
) {
    when (item) {
        is ChatItem.UserMessage -> UserMessageBubble(item = item)
        is ChatItem.AgentMessage -> AgentMessageView(item = item)
        is ChatItem.ThoughtBlock -> ThoughtCard(item = item)
        is ChatItem.PlanCard -> PlanCard(item = item)
        is ChatItem.ToolCallCard -> ToolCallCard(item = item)
        is ChatItem.DiffSnippet -> ChatDiffSnippetCard(
            item = item,
            onInspectDiffPath = onInspectDiffPath
        )
        is ChatItem.ErrorNotice -> ErrorNoticeCard(item = item)
        is ChatItem.SystemNotice -> SystemNoticeRow(item = item)
    }
}

/**
 * ChatGPT-style right-aligned soft neutral pill bubble (20dp corners, max ~82% width, no shadow/border).
 */
@Composable
private fun UserMessageBubble(item: ChatItem.UserMessage) {
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val bubbleMaxWidth = maxWidth * 0.82f
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End
        ) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = AgyTheme.colors.userBubble,
                modifier = Modifier.widthIn(max = bubbleMaxWidth)
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 15.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (item.attachments.isNotEmpty()) {
                        UserAttachmentsStrip(attachments = item.attachments)
                    }
                    if (item.text.isNotBlank()) {
                        SelectionContainer {
                            Text(
                                text = item.text,
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun UserAttachmentsStrip(attachments: List<AttachmentSummary>) {
    val context = LocalContext.current
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        attachments.forEach { att ->
            if (att.isImage && !att.localPreviewUri.isNullOrBlank()) {
                AsyncImage(
                    model = ImageRequest.Builder(context)
                        .data(att.localPreviewUri)
                        .crossfade(true)
                        .build(),
                    contentDescription = att.filename.ifBlank { "图片附件" },
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(84.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.surface)
                )
            } else {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = if (att.isImage) {
                                Icons.Filled.Image
                            } else {
                                Icons.Filled.InsertDriveFile
                            },
                            contentDescription = null,
                            modifier = Modifier.size(15.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Column {
                            Text(
                                text = att.filename.ifBlank { "附件" },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.widthIn(max = 140.dp)
                            )
                            if (att.size > 0L) {
                                Text(
                                    text = formatFileSize(att.size),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Full-width editorial Markdown directly on the clean canvas (NO card/bubble),
 * with a quiet copy button when streaming completes.
 */
@Composable
private fun AgentMessageView(item: ChatItem.AgentMessage) {
    val clipboard = LocalClipboardManager.current
    var copied by remember(item.id) { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(1600)
            copied = false
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        MarkdownRenderer(
            markdown = item.text,
            isStreaming = item.isStreaming
        )

        if (!item.isStreaming && item.text.isNotBlank()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                IconButton(
                    onClick = {
                        clipboard.setText(AnnotatedString(item.text))
                        copied = true
                    },
                    modifier = Modifier.size(26.dp)
                ) {
                    Icon(
                        imageVector = if (copied) Icons.Filled.Check else Icons.Filled.ContentCopy,
                        contentDescription = "复制回复",
                        modifier = Modifier.size(14.dp),
                        tint = if (copied) {
                            AgyTheme.colors.online
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f)
                        }
                    )
                }
                if (copied) {
                    Text(
                        text = "已复制",
                        style = MaterialTheme.typography.labelSmall,
                        color = AgyTheme.colors.online
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatDiffSnippetCard(
    item: ChatItem.DiffSnippet,
    onInspectDiffPath: (String) -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = item.path.ifBlank { "变更 Diff" },
                    style = AgyTheme.codeTypography.filePath,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = { onInspectDiffPath(item.path) }) {
                    Text(
                        text = "查看 Diff",
                        style = MaterialTheme.typography.labelSmall
                    )
                }
            }
            UnifiedDiffPreview(
                unifiedDiff = item.unifiedDiff,
                maxHeight = 200.dp,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
            )
        }
    }
}

@Composable
private fun ErrorNoticeCard(item: ChatItem.ErrorNotice) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.4f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.ErrorOutline,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.error
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (item.errorCode.isNotBlank()) {
                    Text(
                        text = item.errorCode,
                        style = AgyTheme.codeTypography.badgeMono,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                }
                Text(
                    text = item.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
        }
    }
}

@Composable
private fun SystemNoticeRow(item: ChatItem.SystemNotice) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = item.message,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/**
 * Signature ChatGPT-style floating pill composer:
 * Rounded 26dp pill (#F4F4F4 / #2F2F2F), leading `+` attachment menu (Image / File),
 * borderless input, and high-contrast monochrome circular Send (↑) / Stop (■) button.
 */
@Composable
private fun ChatComposerBar(
    text: String,
    stagedAttachments: List<PendingAttachment>,
    isSending: Boolean,
    isRunning: Boolean,
    hasSession: Boolean,
    onTextChange: (String) -> Unit,
    onPickImage: () -> Unit,
    onPickFile: () -> Unit,
    onRemoveAttachment: (String) -> Unit,
    onSend: () -> Unit,
    onCancel: () -> Unit
) {
    val agyColors = AgyTheme.colors
    val canSend = hasSession && !isSending && (text.isNotBlank() || stagedAttachments.isNotEmpty())
    var showAttachMenu by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
            .navigationBarsPadding()
            .imePadding()
            .padding(start = 14.dp, end = 14.dp, top = 6.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (stagedAttachments.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                stagedAttachments.forEach { att ->
                    StagedAttachmentChip(
                        attachment = att,
                        onRemove = { onRemoveAttachment(att.localId) }
                    )
                }
            }
        }

        Surface(
            shape = RoundedCornerShape(26.dp),
            color = agyColors.composerBackground,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 6.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                // Leading `+` button opening Image / File attachment menu
                Box {
                    IconButton(
                        onClick = { showAttachMenu = true },
                        enabled = hasSession && !isSending,
                        modifier = Modifier.size(38.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Add,
                            contentDescription = "添加附件",
                            modifier = Modifier.size(22.dp),
                            tint = MaterialTheme.colorScheme.onSurface
                        )
                    }

                    DropdownMenu(
                        expanded = showAttachMenu,
                        onDismissRequest = { showAttachMenu = false },
                        containerColor = MaterialTheme.colorScheme.surface
                    ) {
                        DropdownMenuItem(
                            text = { Text("上传图片 / 截图") },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Filled.Image,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                            },
                            onClick = {
                                showAttachMenu = false
                                onPickImage()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("上传文件") },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Filled.AttachFile,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                            },
                            onClick = {
                                showAttachMenu = false
                                onPickFile()
                            }
                        )
                    }
                }

                // Borderless input
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 4.dp, vertical = 9.dp)
                ) {
                    if (text.isEmpty()) {
                        Text(
                            text = if (hasSession) "向 Agent 发送指令…" else "请先选择或新建会话",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    BasicTextField(
                        value = text,
                        onValueChange = onTextChange,
                        enabled = hasSession,
                        maxLines = 5,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(
                            color = MaterialTheme.colorScheme.onSurface
                        ),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.onSurface),
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                // High-contrast monochrome circular Send (↑) / Stop (■) button
                if (isRunning) {
                    Surface(
                        shape = CircleShape,
                        color = agyColors.sendButtonBackground,
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .clickable(onClick = onCancel)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Filled.Stop,
                                contentDescription = "停止生成",
                                tint = agyColors.sendButtonContent,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                } else {
                    Surface(
                        shape = CircleShape,
                        color = if (canSend) {
                            agyColors.sendButtonBackground
                        } else {
                            MaterialTheme.colorScheme.outlineVariant
                        },
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .clickable(enabled = canSend, onClick = onSend)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            if (isSending) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = agyColors.sendButtonContent
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Filled.ArrowUpward,
                                    contentDescription = "发送",
                                    tint = if (canSend) {
                                        agyColors.sendButtonContent
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                                    },
                                    modifier = Modifier.size(19.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StagedAttachmentChip(
    attachment: PendingAttachment,
    onRemove: () -> Unit
) {
    val context = LocalContext.current
    val isFailed = attachment.uploadState == AttachmentUploadState.FAILED
    val borderColor = if (isFailed) {
        MaterialTheme.colorScheme.error.copy(alpha = 0.5f)
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, borderColor)
    ) {
        Row(
            modifier = Modifier.padding(start = 6.dp, end = 4.dp, top = 5.dp, bottom = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (attachment.isImage) {
                AsyncImage(
                    model = ImageRequest.Builder(context)
                        .data(attachment.uriString)
                        .crossfade(true)
                        .build(),
                    contentDescription = attachment.filename,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(28.dp)
                        .clip(RoundedCornerShape(6.dp))
                )
            } else {
                Icon(
                    imageVector = Icons.Filled.InsertDriveFile,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Column(modifier = Modifier.widthIn(max = 120.dp)) {
                Text(
                    text = attachment.filename,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = when (attachment.uploadState) {
                        AttachmentUploadState.UPLOADING -> "上传中…"
                        AttachmentUploadState.UPLOADED -> "已上传"
                        AttachmentUploadState.FAILED -> "上传失败"
                        AttachmentUploadState.STAGED -> formatFileSize(attachment.sizeBytes)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = when (attachment.uploadState) {
                        AttachmentUploadState.UPLOADED -> AgyTheme.colors.online
                        AttachmentUploadState.FAILED -> MaterialTheme.colorScheme.error
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }

            if (attachment.uploadState == AttachmentUploadState.UPLOADING) {
                CircularProgressIndicator(
                    modifier = Modifier
                        .padding(horizontal = 4.dp)
                        .size(14.dp),
                    strokeWidth = 1.8.dp
                )
            } else {
                IconButton(
                    onClick = onRemove,
                    modifier = Modifier.size(22.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = "移除附件",
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun EmptySessionPlaceholder(
    hasProjects: Boolean,
    onCreateSession: () -> Unit,
    onOpenDrawer: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = "有什么我可以帮你？",
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = if (hasProjects) {
                "新建会话开始编码，或从侧边栏切换历史会话。"
            } else {
                "当前服务器暂无白名单项目，请检查 agy-bridge 配置。"
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(22.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (hasProjects) {
                Button(
                    onClick = onCreateSession,
                    shape = RoundedCornerShape(999.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Add,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("新建会话")
                }
            }
            OutlinedButton(
                onClick = onOpenDrawer,
                shape = RoundedCornerShape(999.dp)
            ) {
                Text("会话列表")
            }
        }
    }
}

@Composable
private fun EmptyConversationPlaceholder(
    session: SessionSummary,
    projectName: String?
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = "有什么我可以帮你？",
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(modifier = Modifier.height(8.dp))
        val subtitle = buildList {
            if (!projectName.isNullOrBlank()) add(projectName)
            if (session.cwd.isNotBlank()) add(session.cwd)
        }.joinToString(" · ")
        if (subtitle.isNotBlank()) {
            Text(
                text = subtitle,
                style = AgyTheme.codeTypography.filePath,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

internal fun formatFileSize(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = 1024.0
    val mb = kb * 1024.0
    return when {
        bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
        bytes >= kb -> String.format(Locale.US, "%.1f KB", bytes / kb)
        else -> "$bytes B"
    }
}
