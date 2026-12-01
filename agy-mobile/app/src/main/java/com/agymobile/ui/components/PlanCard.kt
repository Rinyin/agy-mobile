package com.agymobile.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.agymobile.model.ChatItem
import com.agymobile.model.PlanStep
import com.agymobile.ui.theme.AgyTheme

/**
 * Minimalist execution plan checklist card for [ChatItem.PlanCard].
 */
@Composable
fun PlanCard(
    item: ChatItem.PlanCard,
    modifier: Modifier = Modifier
) {
    val agyColors = AgyTheme.colors
    val total = item.steps.size
    val completedCount = item.steps.count { isStepCompleted(it.status) }
    val progress = if (total > 0) completedCount.toFloat() / total.toFloat() else 0f

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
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
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Checklist,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = "执行计划",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }

                if (total > 0) {
                    Text(
                        text = "$completedCount/$total",
                        style = AgyTheme.codeTypography.badgeMono,
                        color = if (completedCount == total) agyColors.online else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (total > 0) {
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.5.dp)
                        .clip(RoundedCornerShape(2.dp)),
                    color = if (completedCount == total) agyColors.online else MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHigh
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                item.steps.forEach { step ->
                    PlanStepRow(step = step)
                }
            }
        }
    }
}

@Composable
private fun PlanStepRow(step: PlanStep) {
    val agyColors = AgyTheme.colors
    val normalized = step.status.trim().lowercase()
    val completed = isStepCompleted(normalized)
    val inProgress = normalized == "in_progress" || normalized == "running" || normalized == "active"
    val failed = normalized == "failed" || normalized == "error" || normalized == "cancelled"

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        when {
            completed -> Icon(
                imageVector = Icons.Filled.CheckCircle,
                contentDescription = "已完成",
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(15.dp),
                tint = agyColors.online
            )
            inProgress -> CircularProgressIndicator(
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(14.dp),
                strokeWidth = 1.8.dp,
                color = MaterialTheme.colorScheme.primary
            )
            failed -> Icon(
                imageVector = Icons.Filled.Cancel,
                contentDescription = "失败",
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(15.dp),
                tint = MaterialTheme.colorScheme.error
            )
            else -> Icon(
                imageVector = Icons.Filled.RadioButtonUnchecked,
                contentDescription = "待执行",
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(15.dp),
                tint = MaterialTheme.colorScheme.outline
            )
        }

        Text(
            text = step.title.ifBlank { step.id },
            style = MaterialTheme.typography.bodyMedium.copy(
                fontWeight = if (inProgress) FontWeight.Medium else FontWeight.Normal,
                textDecoration = if (completed) TextDecoration.LineThrough else TextDecoration.None
            ),
            color = when {
                completed -> MaterialTheme.colorScheme.onSurfaceVariant
                failed -> MaterialTheme.colorScheme.error
                else -> MaterialTheme.colorScheme.onSurface
            },
            modifier = Modifier.weight(1f)
        )
    }
}

private fun isStepCompleted(status: String): Boolean {
    val s = status.trim().lowercase()
    return s == "completed" || s == "done" || s == "finished" || s == "success"
}
