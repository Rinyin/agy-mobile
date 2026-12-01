package com.agymobile.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agymobile.model.QuotaBucket
import com.agymobile.model.QuotaCredits
import com.agymobile.model.QuotaGroup
import com.agymobile.model.QuotaSnapshot
import com.agymobile.ui.theme.AgyTheme
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

private val QUOTA_TIME_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)

/**
 * Compact live summary shown in the Side Drawer's "账户额度" row once loaded
 * (e.g. "Gemini 91% · Claude 100%"). Returns null when unavailable or empty.
 */
fun buildQuotaDrawerSummary(snapshot: QuotaSnapshot?): String? {
    if (snapshot == null || !snapshot.available || snapshot.groups.isEmpty()) return null
    val parts = snapshot.groups.take(2).mapNotNull { group ->
        val minPercent = group.buckets.minOfOrNull { it.effectivePercent } ?: return@mapNotNull null
        val shortName = shortenQuotaGroupName(group.name)
        "$shortName ${minPercent.roundToInt()}%"
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

/**
 * Calm monochrome ModalBottomSheet displaying official Antigravity model quotas,
 * subscription tier, and AI credits returned by `GET /api/v1/quota`.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QuotaSheet(
    snapshot: QuotaSnapshot?,
    isLoading: Boolean,
    error: String?,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val tierName = snapshot?.tier?.name?.trim().orEmpty()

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
            // Header: title + optional subscription tier pill + Refresh button
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "账户额度",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1
                    )
                    if (tierName.isNotBlank()) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                        ) {
                            Text(
                                text = tierName,
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp)
                            )
                        }
                    }
                }

                IconButton(
                    onClick = onRefresh,
                    enabled = !isLoading,
                    modifier = Modifier.size(36.dp)
                ) {
                    if (isLoading) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 1.8.dp
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = "刷新额度",
                            modifier = Modifier.size(19.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            when {
                isLoading && snapshot == null -> {
                    QuotaLoadingCard()
                }
                !error.isNullOrBlank() && snapshot == null -> {
                    QuotaStatusCard(
                        isError = true,
                        title = "无法获取账户额度",
                        message = error,
                        actionLabel = "重试",
                        onAction = onRefresh
                    )
                }
                snapshot != null && !snapshot.available -> {
                    if (snapshot.credits.available) {
                        QuotaCreditsRow(credits = snapshot.credits)
                    }
                    QuotaStatusCard(
                        isError = false,
                        title = "当前账户暂无额度统计",
                        message = snapshot.unavailableReason.ifBlank {
                            "当前服务器可能以 API Key 模式运行，或尚未通过 Google 账户登录 agy。"
                        },
                        actionLabel = "重试",
                        onAction = onRefresh
                    )
                }
                snapshot != null -> {
                    if (!error.isNullOrBlank()) {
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

                    if (snapshot.credits.available) {
                        QuotaCreditsRow(credits = snapshot.credits)
                    }

                    if (snapshot.groups.isEmpty() && !snapshot.credits.available) {
                        QuotaStatusCard(
                            isError = false,
                            title = "暂无可展示的模型额度分组",
                            message = "服务端未返回模型额度数据，点击下方按钮可尝试重新拉取。",
                            actionLabel = "刷新",
                            onAction = onRefresh
                        )
                    } else {
                        snapshot.groups.forEach { group ->
                            QuotaGroupCard(group = group)
                        }
                    }
                }
                else -> {
                    QuotaLoadingCard()
                }
            }

            // Quiet footer timestamp & note
            val fetchedLabel = formatQuotaFetchedAt(snapshot?.fetchedAt.orEmpty())
            if (fetchedLabel != null || (snapshot != null && snapshot.available)) {
                HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = if (fetchedLabel != null) "更新于 $fetchedLabel" else "来自官方 agy /usage",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (snapshot?.available == true) {
                        Text(
                            text = "同组模型共享 5h / 每周额度",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun QuotaCreditsRow(credits: QuotaCredits) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.AutoAwesome,
                    contentDescription = null,
                    modifier = Modifier.size(17.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = "AI 积分余额",
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            Text(
                text = formatCreditsValue(credits.remainingCredits),
                style = AgyTheme.codeTypography.filePath.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

@Composable
private fun QuotaGroupCard(group: QuotaGroup) {
    val cleanDescription = group.description
        .trim()
        .removePrefix("Models within this group:")
        .trim()

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = group.name.ifBlank { "模型额度组" },
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (cleanDescription.isNotBlank()) {
                    Text(
                        text = cleanDescription,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            group.buckets.forEachIndexed { idx, bucket ->
                if (idx > 0) {
                    HorizontalDivider(
                        thickness = 0.5.dp,
                        color = MaterialTheme.colorScheme.outlineVariant
                    )
                }
                QuotaBucketRow(bucket = bucket)
            }
        }
    }
}

@Composable
private fun QuotaBucketRow(bucket: QuotaBucket) {
    val percent = bucket.effectivePercent
    val accent = resolveQuotaColor(percent)
    val label = when (bucket.window.trim().lowercase(Locale.US)) {
        "5h" -> "5 小时额度"
        "weekly" -> "每周额度"
        else -> bucket.name.ifBlank { bucket.id.ifBlank { "额度" } }
    }
    val resetCaption = formatQuotaResetCaption(bucket)

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = formatQuotaPercent(percent),
                style = AgyTheme.codeTypography.filePath.copy(fontWeight = FontWeight.SemiBold),
                color = accent
            )
        }

        // Clean 6dp rounded progress bar
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(bucket.fraction.coerceIn(0f, 1f))
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(999.dp))
                    .background(accent)
            )
        }

        if (!resetCaption.isNullOrBlank()) {
            Text(
                text = resetCaption,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun QuotaLoadingCard() {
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
                text = "正在获取账户额度…",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = "正在查询官方模型配额与 AI 积分，不消耗对话 Token",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun QuotaStatusCard(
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

@Composable
private fun resolveQuotaColor(percent: Double): Color {
    val agyColors = AgyTheme.colors
    return when {
        percent < 10.0 -> MaterialTheme.colorScheme.error
        percent < 30.0 -> agyColors.warning
        else -> agyColors.online
    }
}

private fun formatQuotaPercent(percent: Double): String {
    val clamped = percent.coerceIn(0.0, 100.0)
    return when {
        clamped >= 99.95 -> "100%"
        clamped <= 0.05 -> "0%"
        abs(clamped - clamped.roundToInt()) < 0.05 -> "${clamped.roundToInt()}%"
        else -> String.format(Locale.US, "%.1f%%", clamped)
    }
}

private fun formatCreditsValue(value: Double): String {
    if (value.isNaN() || value.isInfinite()) return "0"
    val rounded = value.roundToLong()
    return if (abs(value - rounded.toDouble()) < 1e-6) {
        rounded.toString()
    } else {
        String.format(Locale.US, "%.2f", value).trimEnd('0').trimEnd('.')
    }
}

private fun parseIsoInstant(raw: String): Instant? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    return runCatching { OffsetDateTime.parse(trimmed).toInstant() }.getOrNull()
        ?: runCatching { Instant.parse(trimmed) }.getOrNull()
}

private fun formatQuotaResetCaption(bucket: QuotaBucket): String? {
    val parsed = parseIsoInstant(bucket.resetTime)
    if (parsed != null && parsed.epochSecond > 0L) {
        val seconds = Duration.between(Instant.now(), parsed).seconds
        return when {
            seconds <= 60L -> "即将重置"
            seconds < 3600L -> "约 ${seconds / 60} 分钟后重置"
            seconds < 86400L -> {
                val hours = seconds / 3600
                val mins = (seconds % 3600) / 60
                if (mins > 0L) "约 ${hours} 小时 ${mins} 分后重置" else "约 ${hours} 小时后重置"
            }
            else -> {
                val days = seconds / 86400
                val hours = (seconds % 86400) / 3600
                if (hours > 0L) "约 ${days} 天 ${hours} 小时后重置" else "约 ${days} 天后重置"
            }
        }
    }
    if (bucket.remainingFraction >= 0.999 || bucket.effectivePercent >= 99.9) {
        return "满额未消耗"
    }
    return bucket.description.trim().ifBlank { null }
}

private fun formatQuotaFetchedAt(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val parsed = parseIsoInstant(trimmed) ?: return trimmed
    if (parsed.epochSecond <= 0L) return null
    return parsed.atZone(ZoneId.systemDefault()).format(QUOTA_TIME_FORMATTER)
}

private fun shortenQuotaGroupName(name: String): String {
    val trimmed = name.trim()
    return when {
        trimmed.startsWith("Gemini", ignoreCase = true) -> "Gemini"
        trimmed.contains("Claude", ignoreCase = true) -> "Claude"
        trimmed.isNotEmpty() -> trimmed.substringBefore(' ').take(10)
        else -> "模型"
    }
}
