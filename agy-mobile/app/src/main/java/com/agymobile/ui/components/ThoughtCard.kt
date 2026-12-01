package com.agymobile.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.agymobile.model.ChatItem

/**
 * ChatGPT-style quiet single-line thinking disclosure ("已思考 ▸" / "正在思考…").
 * Optimized for 60fps streaming: avoids height animation overhead on live-streaming text
 * and uses snappy tween expand/collapse on explicit user tap.
 */
@Composable
fun ThoughtCard(
    item: ChatItem.ThoughtBlock,
    forceSettled: Boolean = false,
    modifier: Modifier = Modifier
) {
    val effectiveStreaming = item.isStreaming && !forceSettled
    var userToggled by rememberSaveable(item.id) { mutableStateOf(false) }
    var expanded by rememberSaveable(item.id) { mutableStateOf(effectiveStreaming) }

    LaunchedEffect(effectiveStreaming) {
        if (!userToggled) {
            expanded = effectiveStreaming
        }
    }

    val guideLineColor = MaterialTheme.colorScheme.outlineVariant

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable {
                    userToggled = true
                    expanded = !expanded
                }
                .padding(vertical = 4.dp, horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (effectiveStreaming) {
                CircularProgressIndicator(
                    modifier = Modifier.size(12.dp),
                    strokeWidth = 1.6.dp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Text(
                text = if (effectiveStreaming) {
                    "正在思考…"
                } else {
                    "已思考（${item.text.length} 字）"
                },
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Icon(
                imageVector = if (expanded) Icons.Filled.KeyboardArrowDown else Icons.Filled.ChevronRight,
                contentDescription = if (expanded) "收起思考过程" else "展开思考过程",
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        if (effectiveStreaming) {
            if (expanded && item.text.isNotBlank()) {
                ThoughtBodyText(
                    text = "${item.text.trimEnd()} ▍",
                    guideLineColor = guideLineColor,
                    selectable = false
                )
            }
        } else {
            AnimatedVisibility(
                visible = expanded && item.text.isNotBlank(),
                enter = expandVertically(animationSpec = tween(durationMillis = 150)),
                exit = shrinkVertically(animationSpec = tween(durationMillis = 120))
            ) {
                ThoughtBodyText(
                    text = item.text.trimEnd(),
                    guideLineColor = guideLineColor,
                    selectable = true
                )
            }
        }
    }
}

@Composable
private fun ThoughtBodyText(
    text: String,
    guideLineColor: Color,
    selectable: Boolean
) {
    val body: @Composable () -> Unit = {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp, bottom = 4.dp, start = 4.dp)
                .drawBehind {
                    drawLine(
                        color = guideLineColor,
                        start = Offset(0f, 2.dp.toPx()),
                        end = Offset(0f, size.height - 2.dp.toPx()),
                        strokeWidth = 2.dp.toPx()
                    )
                }
                .padding(start = 12.dp)
        )
    }

    if (selectable) {
        SelectionContainer { body() }
    } else {
        body()
    }
}
