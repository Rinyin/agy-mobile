package com.agymobile.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.UnfoldLess
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.agymobile.model.ContextUsage
import com.agymobile.model.SessionMetrics
import com.agymobile.model.TurnMetrics
import com.agymobile.ui.theme.AgyTheme

/**
 * Compact minimalist context-occupancy pill placed in ChatScreen's
 * thumb-reachable micro-strip above the floating pill composer.
 */
@Composable
fun ContextUsageChip(
    usage: ContextUsage?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false
) {
    val hasWindow = usage?.hasWindowData == true
    val percent = usage?.computedPercent ?: 0.0
    val fraction = if (hasWindow) usage?.fraction ?: 0f else 0f
    val accent = resolveContextAccentColor(usage)
    val isElevatedWarning = hasWindow && percent >= 70.0

    val labelText = when {
        usage != null && hasWindow -> {
            val pct = ContextUsage.formatPercent(percent)
            if (compact) {
                pct
            } else {
                val usedShort = ContextUsage.formatTokenCount(usage.effectiveUsedTokens)
                "$pct · $usedShort"
            }
        }
        usage != null && usage.effectiveUsedTokens > 0L -> {
            val usedShort = ContextUsage.formatTokenCount(usage.effectiveUsedTokens)
            if (compact) usedShort else "上下文 $usedShort"
        }
        else -> if (compact) "--" else "上下文 --"
    }

    val borderColor = when {
        hasWindow && percent >= 90.0 -> MaterialTheme.colorScheme.error.copy(alpha = 0.45f)
        hasWindow && percent >= 70.0 -> AgyTheme.colors.warning.copy(alpha = 0.45f)
        else -> MaterialTheme.colorScheme.outlineVariant
    }

    Surface(
        shape = RoundedCornerShape(999.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, borderColor),
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(
                horizontal = if (compact) 7.dp else 8.dp,
                vertical = if (compact) 2.5.dp else 3.dp
            ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 5.dp)
        ) {
            ContextProgressRing(
                fraction = fraction,
                hasValue = hasWindow && (usage?.effectiveUsedTokens ?: 0L) > 0L,
                progressColor = accent,
                trackColor = MaterialTheme.colorScheme.outlineVariant,
                size = if (compact) 12.dp else 14.dp,
                strokeWidth = 1.7.dp
            )
            Text(
                text = labelText,
                style = AgyTheme.codeTypography.badgeMono.copy(
                    fontWeight = if (isElevatedWarning) FontWeight.SemiBold else FontWeight.Medium
                ),
                color = if (isElevatedWarning) accent else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * Compact read-only context occupancy row for [ModelAndSessionConfigSheet];
 * tapping opens the full [ContextUsageSheet].
 */
@Composable
fun ContextUsageSummaryRow(
    usage: ContextUsage?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val hasWindow = usage?.hasWindowData == true
    val percent = usage?.computedPercent ?: 0.0
    val accent = resolveContextAccentColor(usage)

    val valueSummary = when {
        usage != null && hasWindow -> {
            val used = ContextUsage.formatTokenCount(usage.effectiveUsedTokens)
            val total = ContextUsage.formatTokenCount(usage.effectiveContextWindowSize)
            "${ContextUsage.formatPercent(percent)} · $used / $total"
        }
        usage != null && usage.effectiveUsedTokens > 0L -> {
            "${ContextUsage.formatTokenCount(usage.effectiveUsedTokens)} tokens"
        }
        else -> "暂无统计"
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            ContextProgressRing(
                fraction = if (hasWindow) usage?.fraction ?: 0f else 0f,
                hasValue = hasWindow && (usage?.effectiveUsedTokens ?: 0L) > 0L,
                progressColor = accent,
                trackColor = MaterialTheme.colorScheme.outlineVariant,
                size = 16.dp,
                strokeWidth = 2.dp
            )
            Text(
                text = "上下文占用",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = valueSummary,
                style = AgyTheme.codeTypography.badgeMono,
                color = if (hasWindow && percent >= 70.0) {
                    accent
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
            Icon(
                imageVector = Icons.Filled.ChevronRight,
                contentDescription = "查看上下文占用详情",
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**
 * Minimalist ModalBottomSheet displaying session context window occupancy,
 * linear usage bar, exact used/limit/remaining counts, token breakdown table,
 * high-usage advisory, and quick `/compact` & New Session actions.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ContextUsageSheet(
    usage: ContextUsage?,
    sessionMetrics: SessionMetrics? = null,
    isSessionRunning: Boolean,
    isSendingPrompt: Boolean,
    onCompactContext: () -> Unit,
    onNewSession: () -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val agyColors = AgyTheme.colors
    val hasWindow = usage?.hasWindowData == true
    val hasBreakdown = usage?.hasBreakdownData == true
    val percent = usage?.computedPercent ?: 0.0
    val fraction = if (hasWindow) usage?.fraction ?: 0f else 0f
    val accent = resolveContextAccentColor(usage)
    val canCompact = !isSessionRunning && !isSendingPrompt

    val badgeContainerColor = when {
        hasWindow && percent >= 90.0 -> MaterialTheme.colorScheme.errorContainer
        hasWindow && percent >= 70.0 -> agyColors.warningContainer
        else -> MaterialTheme.colorScheme.surfaceContainer
    }
    val badgeContentColor = when {
        hasWindow && percent >= 90.0 -> MaterialTheme.colorScheme.onErrorContainer
        hasWindow && percent >= 70.0 -> agyColors.onWarningContainer
        else -> MaterialTheme.colorScheme.onSurface
    }
    val progressBarColor = when {
        hasWindow && percent >= 90.0 -> MaterialTheme.colorScheme.error
        hasWindow && percent >= 70.0 -> agyColors.warning
        else -> MaterialTheme.colorScheme.onSurface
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
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Clean header: title + exact percentage badge
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    ContextProgressRing(
                        fraction = fraction,
                        hasValue = hasWindow && (usage?.effectiveUsedTokens ?: 0L) > 0L,
                        progressColor = accent,
                        trackColor = MaterialTheme.colorScheme.outlineVariant,
                        size = 20.dp,
                        strokeWidth = 2.2.dp
                    )
                    Text(
                        text = "上下文占用",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }

                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = badgeContainerColor,
                    border = BorderStroke(
                        width = 1.dp,
                        color = when {
                            hasWindow && percent >= 90.0 -> MaterialTheme.colorScheme.error.copy(alpha = 0.4f)
                            hasWindow && percent >= 70.0 -> agyColors.warning.copy(alpha = 0.4f)
                            else -> MaterialTheme.colorScheme.outlineVariant
                        }
                    )
                ) {
                    Text(
                        text = if (hasWindow) ContextUsage.formatPercent(percent) else "暂无数据",
                        style = AgyTheme.codeTypography.badgeMono,
                        color = badgeContentColor,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }

            // Linear progress bar & window occupancy metrics
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    // Hairline-bordered linear progress bar
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    ) {
                        val visualFraction = if (hasWindow && (usage?.effectiveUsedTokens ?: 0L) > 0L) {
                            fraction.coerceAtLeast(0.015f)
                        } else {
                            0f
                        }
                        if (visualFraction > 0f) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(visualFraction)
                                    .fillMaxHeight()
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(progressBarColor)
                            )
                        }
                    }

                    if (usage?.isCappedFromLargerWindow == true) {
                        Text(
                            text = "实际有效上下文上限 512K（达到 512K 触发强制压缩）",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "已用 / 窗口上限",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = when {
                                usage != null && hasWindow -> {
                                    "${ContextUsage.formatExactTokenCount(usage.effectiveUsedTokens)} / " +
                                        "${ContextUsage.formatExactTokenCount(usage.effectiveContextWindowSize)} tokens"
                                }
                                usage != null && usage.effectiveUsedTokens > 0L -> {
                                    "${ContextUsage.formatExactTokenCount(usage.effectiveUsedTokens)} / --"
                                }
                                else -> "--"
                            },
                            style = AgyTheme.codeTypography.filePath,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "剩余可用",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = if (usage != null && hasWindow) {
                                "${ContextUsage.formatExactTokenCount(usage.remainingTokens)} tokens " +
                                    "(${ContextUsage.formatTokenCount(usage.remainingTokens)})"
                            } else {
                                "--"
                            },
                            style = AgyTheme.codeTypography.filePath,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // Hairline-separated token breakdown table
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Token 明细",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                val rows = listOf(
                    "输入 (Input)" to usage?.inputTokens,
                    "输出 (Output)" to usage?.outputTokens,
                    "缓存命中 (Cached Read)" to usage?.cachedReadTokens,
                    "缓存写入 (Cached Write)" to usage?.cachedWriteTokens,
                    "思考消耗 (Thought)" to usage?.thoughtTokens,
                    "本轮总计 (Total)" to usage?.totalTokens
                )

                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        rows.forEachIndexed { idx, (label, rawValue) ->
                            val isTotalRow = idx == rows.lastIndex
                            val formattedValue = if (hasBreakdown && rawValue != null) {
                                ContextUsage.formatExactTokenCount(rawValue)
                            } else {
                                "--"
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.bodySmall.copy(
                                        fontWeight = if (isTotalRow) FontWeight.Medium else FontWeight.Normal
                                    ),
                                    color = if (isTotalRow) {
                                        MaterialTheme.colorScheme.onSurface
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                )
                                Text(
                                    text = formattedValue,
                                    style = AgyTheme.codeTypography.filePath.copy(
                                        fontWeight = if (isTotalRow) FontWeight.SemiBold else FontWeight.Medium
                                    ),
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                            if (idx < rows.lastIndex) {
                                HorizontalDivider(
                                    thickness = 1.dp,
                                    color = MaterialTheme.colorScheme.outlineVariant
                                )
                            }
                        }
                    }
                }
            }

            // Performance & Cache Analytics section (TPS, TTFT, cache hit progress bar, cumulative totals)
            PerformanceAndCacheSection(
                usage = usage,
                sessionMetrics = sessionMetrics
            )

            // Subtle advisory tip banner when occupancy >= 75%
            if (hasWindow && percent >= 75.0) {
                val isCritical = percent >= 90.0
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = if (isCritical) {
                        MaterialTheme.colorScheme.errorContainer
                    } else {
                        agyColors.warningContainer
                    },
                    border = BorderStroke(
                        width = 1.dp,
                        color = if (isCritical) {
                            MaterialTheme.colorScheme.error.copy(alpha = 0.4f)
                        } else {
                            agyColors.warning.copy(alpha = 0.4f)
                        }
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Info,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = if (isCritical) MaterialTheme.colorScheme.error else agyColors.warning
                        )
                        Text(
                            text = if (usage?.isCappedFromLargerWindow == true) {
                                "上下文占用已达 ${ContextUsage.formatPercent(percent)}，接近 512K 强制压缩上限，建议执行 /compact 压缩历史上下文或新建会话，以保持准确度与响应速度。"
                            } else {
                                "上下文占用已达 ${ContextUsage.formatPercent(percent)}，建议执行 /compact 压缩历史上下文或新建会话，以保持准确度与响应速度。"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isCritical) {
                                MaterialTheme.colorScheme.onErrorContainer
                            } else {
                                agyColors.onWarningContainer
                            }
                        )
                    }
                }
            }

            if (!usage?.updatedAt.isNullOrBlank()) {
                Text(
                    text = "最近更新：${usage?.updatedAt}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)

            // Bottom action buttons: Outlined /compact + Solid monochrome New Session
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = onCompactContext,
                    enabled = canCompact,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(
                        width = 1.dp,
                        color = if (canCompact) {
                            MaterialTheme.colorScheme.outline
                        } else {
                            MaterialTheme.colorScheme.outlineVariant
                        }
                    ),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Filled.UnfoldLess,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = "压缩上下文 (/compact)",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Button(
                    onClick = onNewSession,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Add,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("新建会话")
                }
            }
        }
    }
}

@Composable
private fun PerformanceAndCacheSection(
    usage: ContextUsage?,
    sessionMetrics: SessionMetrics?
) {
    val agyColors = AgyTheme.colors
    val hasMetrics = sessionMetrics?.hasAnyData == true
    val hasUsageBreakdown = usage?.hasBreakdownData == true
    if (!hasMetrics && !hasUsageBreakdown) return

    val fallbackCache = usage?.let {
        TurnMetrics.computeCacheStats(
            inputTokens = it.inputTokens,
            outputTokens = it.outputTokens,
            cachedReadTokens = it.cachedReadTokens,
            cachedWriteTokens = it.cachedWriteTokens,
            totalTokens = it.totalTokens
        )
    }

    val cacheHitPercent = when {
        hasMetrics -> sessionMetrics!!.effectiveCacheHitPercent
        fallbackCache != null -> fallbackCache.cacheHitPercent
        else -> 0.0
    }
    val cachedReadTotal = when {
        hasMetrics -> sessionMetrics!!.totalCachedReadTokens
        usage != null -> usage.cachedReadTokens
        else -> 0L
    }
    val cachedWriteTotal = when {
        hasMetrics -> sessionMetrics!!.totalCachedWriteTokens
        usage != null -> usage.cachedWriteTokens
        else -> 0L
    }
    val uncachedInputTotal = when {
        hasMetrics -> sessionMetrics!!.totalUncachedInputTokens
        fallbackCache != null -> fallbackCache.uncachedInputTokens
        else -> 0L
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = "性能与缓存统计",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Surface(
            shape = RoundedCornerShape(12.dp),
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
                // TPS & TTFT metric tiles
                if (hasMetrics) {
                    val m = sessionMetrics!!
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        PerfStatTile(
                            label = "最近 TPS",
                            value = TurnMetrics.formatTps(m.effectiveLastTps),
                            modifier = Modifier.weight(1f)
                        )
                        PerfStatTile(
                            label = "平均 TPS",
                            value = TurnMetrics.formatTps(m.effectiveAvgTps),
                            modifier = Modifier.weight(1f)
                        )
                        PerfStatTile(
                            label = "首字 TTFT",
                            value = if (m.lastTtftMs > 0L) TurnMetrics.formatDurationMs(m.lastTtftMs) else "--",
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                // Cache hit rate progress bar
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "缓存命中率",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = buildString {
                                append(TurnMetrics.formatCacheHitPercent(cacheHitPercent))
                                if (cachedReadTotal > 0L) {
                                    append(" · 已省 ")
                                    append(ContextUsage.formatTokenCount(cachedReadTotal))
                                }
                            },
                            style = AgyTheme.codeTypography.filePath.copy(fontWeight = FontWeight.SemiBold),
                            color = if (cacheHitPercent >= 50.0) {
                                agyColors.online
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            }
                        )
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(5.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    ) {
                        val frac = (cacheHitPercent / 100.0).toFloat().coerceIn(0f, 1f)
                        if (frac > 0f) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(frac.coerceAtLeast(0.02f))
                                    .fillMaxHeight()
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(
                                        if (cacheHitPercent >= 50.0) {
                                            agyColors.online
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        }
                                    )
                            )
                        }
                    }
                }

                HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant)

                val detailRows = buildList {
                    add("缓存读取 (Cached Read)" to ContextUsage.formatExactTokenCount(cachedReadTotal))
                    add("缓存写入 (Cached Write)" to ContextUsage.formatExactTokenCount(cachedWriteTotal))
                    add("未缓存输入 (Uncached)" to ContextUsage.formatExactTokenCount(uncachedInputTotal))
                    if (hasMetrics) {
                        val m = sessionMetrics!!
                        if (m.turnCount > 0) {
                            add("统计轮次" to "${m.turnCount} 轮")
                        }
                        if (m.totalOutputTokens > 0L || m.totalThoughtTokens > 0L) {
                            add(
                                "累计输出 / 思考" to "${ContextUsage.formatExactTokenCount(m.totalOutputTokens)} / ${
                                    ContextUsage.formatExactTokenCount(m.totalThoughtTokens)
                                }"
                            )
                        }
                        if (m.totalTokens > 0L) {
                            add("会话累计总 Token" to ContextUsage.formatExactTokenCount(m.totalTokens))
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    detailRows.forEach { (label, value) ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = value,
                                style = AgyTheme.codeTypography.filePath,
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
private fun PerfStatTile(
    label: String,
    value: String,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = value,
                style = AgyTheme.codeTypography.badgeMono.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ContextProgressRing(
    fraction: Float,
    hasValue: Boolean,
    progressColor: Color,
    trackColor: Color,
    size: Dp,
    strokeWidth: Dp,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val strokePx = strokeWidth.toPx()
        val inset = strokePx / 2f
        val arcSize = Size(
            width = (this.size.width - strokePx).coerceAtLeast(0f),
            height = (this.size.height - strokePx).coerceAtLeast(0f)
        )
        val topLeft = Offset(inset, inset)

        drawArc(
            color = trackColor,
            startAngle = 0f,
            sweepAngle = 360f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = Stroke(width = strokePx, cap = StrokeCap.Round)
        )

        if (hasValue) {
            val sweep = (fraction.coerceIn(0f, 1f) * 360f).coerceAtLeast(10f)
            drawArc(
                color = progressColor,
                startAngle = -90f,
                sweepAngle = sweep,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokePx, cap = StrokeCap.Round)
            )
        }
    }
}

@Composable
private fun resolveContextAccentColor(usage: ContextUsage?): Color {
    if (usage == null || !usage.hasWindowData) {
        return MaterialTheme.colorScheme.onSurfaceVariant
    }
    val percent = usage.computedPercent
    return when {
        percent >= 90.0 -> MaterialTheme.colorScheme.error
        percent >= 70.0 -> AgyTheme.colors.warning
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
}
