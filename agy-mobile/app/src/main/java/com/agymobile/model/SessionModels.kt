@file:OptIn(ExperimentalSerializationApi::class)

package com.agymobile.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNames
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonPrimitive
import java.util.Locale
import kotlin.math.round

/**
 * Whitelisted server project summary returned by GET /api/v1/projects.
 */
@Immutable
@Serializable
data class ProjectSummary(
    @SerialName("id")
    val id: String,
    @SerialName("name")
    val name: String,
    @SerialName("path")
    val path: String = "",
    @SerialName("git_branch")
    @JsonNames("gitBranch", "branch")
    val gitBranch: String = "",
    @SerialName("dirty_count")
    @JsonNames("dirtyCount")
    val dirtyCount: Int = 0,
    @SerialName("active_sessions")
    @JsonNames("activeSessions")
    val activeSessions: Int = 0
)

@Serializable
data class ProjectsListResponse(
    @SerialName("projects")
    val projects: List<ProjectSummary> = emptyList()
)

enum class SessionAttentionState(
    val wireValue: String,
    val priority: Int,
    val needsAttention: Boolean
) {
    PERMISSION_PENDING("permission_pending", priority = 0, needsAttention = true),
    ERROR("error", priority = 1, needsAttention = true),
    RUNNING("running", priority = 2, needsAttention = false),
    UNREAD_DONE("unread_done", priority = 3, needsAttention = true),
    IDLE("idle", priority = 4, needsAttention = false);

    companion object {
        fun fromWire(value: String?): SessionAttentionState? = when (value?.trim()?.lowercase()) {
            "permission_pending" -> PERMISSION_PENDING
            "error" -> ERROR
            "running" -> RUNNING
            "unread_done" -> UNREAD_DONE
            "idle" -> IDLE
            else -> null
        }

        fun compute(
            pendingPermissionCount: Int,
            status: SessionStatus,
            hasUnread: Boolean
        ): SessionAttentionState = when {
            pendingPermissionCount > 0 || status == SessionStatus.WAITING_PERMISSION -> PERMISSION_PENDING
            status == SessionStatus.ERROR -> ERROR
            status == SessionStatus.RUNNING -> RUNNING
            hasUnread -> UNREAD_DONE
            else -> IDLE
        }
    }
}

enum class DrawerSortMode(
    val storageValue: String,
    val displayLabel: String
) {
    ACTIVITY("activity", "按活跃"),
    RECENT("recent", "按最近");

    companion object {
        fun fromStorage(raw: String?): DrawerSortMode = when (raw?.trim()?.lowercase()) {
            "recent" -> RECENT
            else -> ACTIVITY
        }
    }
}

@Immutable
data class DrawerProjectGroup(
    val groupKey: String,
    val title: String,
    val project: ProjectSummary?,
    val sessions: List<SessionSummary>,
    val isCollapsed: Boolean,
    val highestAttention: SessionAttentionState
)

fun groupRegularDrawerSessions(
    regularSessions: List<SessionSummary>,
    projectsById: Map<String, ProjectSummary>,
    collapsedProjectKeys: Set<String>,
    autoExpand: Boolean,
    pendingCountBySessionId: Map<String, Int> = emptyMap(),
    projectlessKey: String = "__none__"
): List<DrawerProjectGroup> {
    if (regularSessions.isEmpty()) return emptyList()
    val grouped = LinkedHashMap<String, MutableList<SessionSummary>>()
    for (session in regularSessions) {
        val key = session.projectId.trim().ifBlank { projectlessKey }
        grouped.getOrPut(key) { mutableListOf() }.add(session)
    }
    return grouped.entries.map { (key, list) ->
        val project = if (key == projectlessKey) null else projectsById[key]
        val title = when {
            key == projectlessKey -> "无项目"
            project != null && project.name.isNotBlank() -> project.name
            else -> key
        }
        val highest = list.minOfOrNull { s ->
            s.effectiveAttentionState(pendingCountBySessionId[s.sessionId]).priority
        }?.let { prio ->
            SessionAttentionState.entries.firstOrNull { it.priority == prio }
        } ?: SessionAttentionState.IDLE
        DrawerProjectGroup(
            groupKey = key,
            title = title,
            project = project,
            sessions = list,
            isCollapsed = !autoExpand && key in collapsedProjectKeys,
            highestAttention = highest
        )
    }
}

enum class SessionStatus(val wireValue: String) {
    IDLE("idle"),
    RUNNING("running"),
    WAITING_PERMISSION("waiting_permission"),
    ERROR("error");

    val isActiveTask: Boolean
        get() = this == RUNNING || this == WAITING_PERMISSION

    val isActive: Boolean
        get() = isActiveTask

    companion object {
        fun fromWire(value: String?): SessionStatus = when (value?.lowercase()) {
            "running" -> RUNNING
            "waiting_permission", "waiting-permission" -> WAITING_PERMISSION
            "error", "failed" -> ERROR
            else -> IDLE
        }
    }
}

/**
 * Session context window occupancy & token breakdown (synced from ACP `usage_update`
 * and `session/prompt` result `usage`).
 */
@Immutable
@Serializable
data class ContextUsage(
    @SerialName("used_tokens")
    @JsonNames("usedTokens", "used")
    val usedTokens: Long = 0L,
    @SerialName("context_window_size")
    @JsonNames("contextWindowSize", "size")
    val contextWindowSize: Long = 0L,
    @SerialName("raw_context_window_size")
    @JsonNames("rawContextWindowSize")
    val rawContextWindowSize: Long = 0L,
    @SerialName("usage_percent")
    @JsonNames("usagePercent")
    val usagePercent: Double = 0.0,
    @SerialName("input_tokens")
    @JsonNames("inputTokens")
    val inputTokens: Long = 0L,
    @SerialName("output_tokens")
    @JsonNames("outputTokens")
    val outputTokens: Long = 0L,
    @SerialName("cached_read_tokens")
    @JsonNames("cachedReadTokens")
    val cachedReadTokens: Long = 0L,
    @SerialName("cached_write_tokens")
    @JsonNames("cachedWriteTokens")
    val cachedWriteTokens: Long = 0L,
    @SerialName("thought_tokens")
    @JsonNames("thoughtTokens")
    val thoughtTokens: Long = 0L,
    @SerialName("total_tokens")
    @JsonNames("totalTokens")
    val totalTokens: Long = 0L,
    @SerialName("updated_at")
    @JsonNames("updatedAt")
    val updatedAt: String = ""
) {
    val effectiveContextWindowSize: Long
        get() = if (contextWindowSize > EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS) {
            EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS
        } else {
            contextWindowSize
        }

    val isCappedFromLargerWindow: Boolean
        get() = rawContextWindowSize > EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS ||
            contextWindowSize > EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS

    val hasWindowData: Boolean
        get() = effectiveContextWindowSize > 0L

    val hasBreakdownData: Boolean
        get() = inputTokens > 0L || outputTokens > 0L || cachedReadTokens > 0L ||
            cachedWriteTokens > 0L || thoughtTokens > 0L || totalTokens > 0L

    val effectiveUsedTokens: Long
        get() = when {
            usedTokens > 0L -> usedTokens
            totalTokens > 0L -> totalTokens
            else -> 0L
        }

    val computedPercent: Double
        get() = when {
            effectiveContextWindowSize > 0L -> {
                val raw = (effectiveUsedTokens.toDouble() / effectiveContextWindowSize.toDouble()) * 100.0
                (round(raw * 100.0) / 100.0).coerceIn(0.0, 100.0)
            }
            usagePercent > 0.0 -> usagePercent.coerceIn(0.0, 100.0)
            else -> 0.0
        }

    val fraction: Float
        get() = (computedPercent / 100.0).toFloat().coerceIn(0f, 1f)

    val remainingTokens: Long
        get() = if (effectiveContextWindowSize > 0L) {
            (effectiveContextWindowSize - effectiveUsedTokens).coerceAtLeast(0L)
        } else {
            0L
        }

    /**
     * Normalizes windows larger than [EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS] (512K) down to 512K,
     * preserving the original reported window in [rawContextWindowSize] and recomputing [usagePercent].
     */
    fun normalized(): ContextUsage {
        val resolvedRaw = when {
            rawContextWindowSize > 0L -> rawContextWindowSize
            contextWindowSize > EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS -> contextWindowSize
            else -> 0L
        }
        val cappedWindow = effectiveContextWindowSize
        val recomputedPercent = if (cappedWindow > 0L) {
            val raw = (effectiveUsedTokens.toDouble() / cappedWindow.toDouble()) * 100.0
            (round(raw * 100.0) / 100.0).coerceIn(0.0, 100.0)
        } else {
            usagePercent.coerceIn(0.0, 100.0)
        }
        return if (
            contextWindowSize == cappedWindow &&
            rawContextWindowSize == resolvedRaw &&
            usagePercent == recomputedPercent
        ) {
            this
        } else {
            copy(
                contextWindowSize = cappedWindow,
                rawContextWindowSize = resolvedRaw,
                usagePercent = recomputedPercent
            )
        }
    }

    /**
     * Merges partial updates (`usage_update` window metrics and `turn.completed` token breakdown)
     * without clearing previously populated fields. When `incoming` carries token breakdown data,
     * all 6 breakdown fields are replaced atomically so zero values in a newer turn clear stale
     * values from an earlier turn. Always computes percentage against [effectiveContextWindowSize]
     * (capped at 512K where Antigravity enforces compaction).
     */
    fun mergeWith(incoming: ContextUsage): ContextUsage {
        val candidateWindow = if (incoming.contextWindowSize > 0L) incoming.contextWindowSize else contextWindowSize
        val nextEffectiveWindow = if (candidateWindow > EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS) {
            EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS
        } else {
            candidateWindow
        }
        val rawFromIncoming = when {
            incoming.rawContextWindowSize > 0L -> incoming.rawContextWindowSize
            incoming.contextWindowSize > EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS -> incoming.contextWindowSize
            else -> 0L
        }
        val rawFromCurrent = when {
            rawContextWindowSize > 0L -> rawContextWindowSize
            contextWindowSize > EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS -> contextWindowSize
            else -> 0L
        }
        val nextRawWindow = if (rawFromIncoming > 0L) rawFromIncoming else rawFromCurrent

        val replaceBreakdown = incoming.hasBreakdownData
        val nextInput = if (replaceBreakdown) incoming.inputTokens else inputTokens
        val nextOutput = if (replaceBreakdown) incoming.outputTokens else outputTokens
        val nextCachedRead = if (replaceBreakdown) incoming.cachedReadTokens else cachedReadTokens
        val nextCachedWrite = if (replaceBreakdown) incoming.cachedWriteTokens else cachedWriteTokens
        val nextThought = if (replaceBreakdown) incoming.thoughtTokens else thoughtTokens
        val nextTotal = if (replaceBreakdown) incoming.totalTokens else totalTokens
        val nextUsed = when {
            incoming.usedTokens > 0L -> incoming.usedTokens
            usedTokens > 0L -> usedTokens
            nextTotal > 0L -> nextTotal
            else -> 0L
        }
        val nextPercent = when {
            nextEffectiveWindow > 0L -> {
                val raw = (nextUsed.toDouble() / nextEffectiveWindow.toDouble()) * 100.0
                (round(raw * 100.0) / 100.0).coerceIn(0.0, 100.0)
            }
            incoming.usagePercent > 0.0 -> incoming.usagePercent.coerceIn(0.0, 100.0)
            else -> usagePercent.coerceIn(0.0, 100.0)
        }
        return ContextUsage(
            usedTokens = nextUsed,
            contextWindowSize = nextEffectiveWindow,
            rawContextWindowSize = nextRawWindow,
            usagePercent = nextPercent,
            inputTokens = nextInput,
            outputTokens = nextOutput,
            cachedReadTokens = nextCachedRead,
            cachedWriteTokens = nextCachedWrite,
            thoughtTokens = nextThought,
            totalTokens = nextTotal,
            updatedAt = incoming.updatedAt.ifBlank { updatedAt }
        )
    }

    companion object {
        /**
         * Antigravity models enforce forced context compaction at 512K (524,288) tokens even when
         * `agy` CLI advertises a 1M nominal window.
         */
        const val EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS: Long = 512L * 1024L

        fun formatTokenCount(tokens: Long): String {
            val safe = tokens.coerceAtLeast(0L)
            return when {
                safe >= 1_000_000L -> {
                    val v = safe / 1_000_000.0
                    val num = if (v >= 10.0) {
                        String.format(Locale.US, "%.1f", v)
                    } else {
                        String.format(Locale.US, "%.2f", v)
                    }.trimEnd('0').trimEnd('.')
                    "${num}M"
                }
                safe >= 1_000L -> {
                    val v = safe / 1_000.0
                    val num = if (v >= 100.0) {
                        String.format(Locale.US, "%.0f", v)
                    } else {
                        String.format(Locale.US, "%.1f", v).trimEnd('0').trimEnd('.')
                    }
                    "${num}K"
                }
                else -> safe.toString()
            }
        }

        fun formatExactTokenCount(tokens: Long): String =
            String.format(Locale.US, "%,d", tokens.coerceAtLeast(0L))

        fun formatPercent(percent: Double): String {
            val clamped = percent.coerceIn(0.0, 100.0)
            return when {
                clamped <= 0.0 -> "0%"
                clamped < 10.0 -> String.format(Locale.US, "%.1f%%", clamped)
                else -> String.format(Locale.US, "%.0f%%", clamped)
            }
        }
    }
}

/**
 * Per-turn TPS, TTFT, and cache calculation metrics emitted on `turn.completed`
 * (`turn_metrics`) and fallback-computable from raw token usage.
 */
@Immutable
@Serializable
data class TurnMetrics(
    @SerialName("duration_ms")
    @JsonNames("durationMs")
    val durationMs: Long = 0L,
    @SerialName("ttft_ms")
    @JsonNames("ttftMs")
    val ttftMs: Long = 0L,
    @SerialName("generation_ms")
    @JsonNames("generationMs")
    val generationMs: Long = 0L,
    @SerialName("input_tokens")
    @JsonNames("inputTokens")
    val inputTokens: Long = 0L,
    @SerialName("output_tokens")
    @JsonNames("outputTokens")
    val outputTokens: Long = 0L,
    @SerialName("thought_tokens")
    @JsonNames("thoughtTokens")
    val thoughtTokens: Long = 0L,
    @SerialName("cached_read_tokens")
    @JsonNames("cachedReadTokens")
    val cachedReadTokens: Long = 0L,
    @SerialName("cached_write_tokens")
    @JsonNames("cachedWriteTokens")
    val cachedWriteTokens: Long = 0L,
    @SerialName("uncached_input_tokens")
    @JsonNames("uncachedInputTokens")
    val uncachedInputTokens: Long = 0L,
    @SerialName("total_tokens")
    @JsonNames("totalTokens")
    val totalTokens: Long = 0L,
    @SerialName("tps")
    val tps: Double = 0.0,
    @SerialName("generation_tps")
    @JsonNames("generationTps")
    val generationTps: Double = 0.0,
    @SerialName("cache_hit_percent")
    @JsonNames("cacheHitPercent")
    val cacheHitPercent: Double = 0.0,
    @SerialName("cache_saved_tokens")
    @JsonNames("cacheSavedTokens")
    val cacheSavedTokens: Long = 0L,
    @SerialName("has_usage")
    @JsonNames("hasUsage")
    val hasUsage: Boolean? = null
) {
    val generatedTokens: Long
        get() = computeGeneratedTokens(
            inputTokens = inputTokens,
            outputTokens = outputTokens,
            thoughtTokens = thoughtTokens,
            cachedReadTokens = cachedReadTokens,
            cachedWriteTokens = cachedWriteTokens,
            totalTokens = totalTokens
        )

    val effectiveTps: Double
        get() = if (generationMs >= MIN_GENERATION_MS_FOR_TPS && generationTps > 0.0) {
            generationTps
        } else {
            0.0
        }

    internal val hasUsageSample: Boolean
        get() = hasUsage ?: (
            inputTokens > 0L || outputTokens > 0L || thoughtTokens > 0L ||
                cachedReadTokens > 0L || cachedWriteTokens > 0L || totalTokens > 0L
            )

    val effectiveCacheHitPercent: Double
        get() = if (cacheHitPercent > 0.0) {
            cacheHitPercent.coerceIn(0.0, 100.0)
        } else {
            computeCacheStats(
                inputTokens = inputTokens,
                outputTokens = outputTokens,
                cachedReadTokens = cachedReadTokens,
                cachedWriteTokens = cachedWriteTokens,
                totalTokens = totalTokens
            ).cacheHitPercent
        }

    val effectiveCacheSavedTokens: Long
        get() = if (cacheSavedTokens > 0L) cacheSavedTokens else cachedReadTokens.coerceAtLeast(0L)

    val effectiveUncachedInputTokens: Long
        get() = if (uncachedInputTokens > 0L || inputTokens == 0L) {
            uncachedInputTokens.coerceAtLeast(0L)
        } else {
            computeCacheStats(
                inputTokens = inputTokens,
                outputTokens = outputTokens,
                cachedReadTokens = cachedReadTokens,
                cachedWriteTokens = cachedWriteTokens,
                totalTokens = totalTokens
            ).uncachedInputTokens
        }

    val hasDisplayableMetrics: Boolean
        get() = effectiveTps > 0.0 ||
            durationMs > 0L ||
            generatedTokens > 0L ||
            cachedReadTokens > 0L ||
            effectiveCacheHitPercent > 0.0

    fun formatCompactSummary(): String = buildList {
        if (effectiveTps > 0.0) {
            add(formatTps(effectiveTps))
        }
        val saved = effectiveCacheSavedTokens
        val hitPct = effectiveCacheHitPercent
        if (saved > 0L || hitPct > 0.0) {
            val readPart = if (saved > 0L) " (${ContextUsage.formatTokenCount(saved)})" else ""
            add("缓存 ${formatCacheHitPercent(hitPct)}$readPart")
        }
        if (durationMs > 0L) {
            add(formatDurationMs(durationMs))
        }
    }.joinToString(" · ")

    fun formatDetailBreakdown(): String = buildList {
        if (ttftMs > 0L) add("首字 ${formatDurationMs(ttftMs)}")
        if (outputTokens > 0L) add("输出 ${ContextUsage.formatTokenCount(outputTokens)}")
        if (thoughtTokens > 0L) add("思考 ${ContextUsage.formatTokenCount(thoughtTokens)}")
        if (cachedReadTokens > 0L) add("缓存读 ${ContextUsage.formatTokenCount(cachedReadTokens)}")
        if (cachedWriteTokens > 0L) add("缓存写 ${ContextUsage.formatTokenCount(cachedWriteTokens)}")
        if (effectiveUncachedInputTokens > 0L) add("未命中 ${ContextUsage.formatTokenCount(effectiveUncachedInputTokens)}")
    }.joinToString(" · ")

    data class CacheStats(
        val promptTotal: Long,
        val uncachedInputTokens: Long,
        val cacheHitPercent: Double,
        val cacheSavedTokens: Long
    )

    companion object {
        /**
         * Exact cross-provider cache calculation (handles BOTH Gemini-style where `input_tokens`
         * includes `cached_read_tokens`, and Anthropic-style where `input_tokens` excludes cached tokens).
         */
        fun computeCacheStats(
            inputTokens: Long,
            outputTokens: Long,
            cachedReadTokens: Long,
            cachedWriteTokens: Long,
            totalTokens: Long
        ): CacheStats {
            val safeIn = inputTokens.coerceAtLeast(0L)
            val safeOut = outputTokens.coerceAtLeast(0L)
            val safeRead = cachedReadTokens.coerceAtLeast(0L)
            val safeWrite = cachedWriteTokens.coerceAtLeast(0L)
            val safeTotal = totalTokens.coerceAtLeast(0L)

            val isGeminiStyle = safeRead <= safeIn &&
                if (safeTotal > 0L) safeIn + safeOut >= safeTotal - 4L else safeRead > 0L

            val promptTotal: Long
            val uncached: Long
            if (isGeminiStyle) {
                promptTotal = safeIn
                uncached = (safeIn - safeRead).coerceAtLeast(0L)
            } else {
                promptTotal = safeIn + safeRead + safeWrite
                uncached = safeIn
            }

            val hitPercent = if (promptTotal > 0L) {
                val raw = (safeRead.toDouble() / promptTotal.toDouble()) * 100.0
                (round(raw * 10.0) / 10.0).coerceIn(0.0, 100.0)
            } else {
                0.0
            }

            return CacheStats(
                promptTotal = promptTotal,
                uncachedInputTokens = uncached,
                cacheHitPercent = hitPercent,
                cacheSavedTokens = safeRead
            )
        }

        const val MIN_GENERATION_MS_FOR_TPS: Long = 150L
        const val MAX_LIVE_STREAM_IDLE_GAP_MS: Long = 2_000L

        fun computeGeneratedTokens(
            inputTokens: Long,
            outputTokens: Long,
            thoughtTokens: Long,
            cachedReadTokens: Long = 0L,
            cachedWriteTokens: Long = 0L,
            totalTokens: Long = 0L
        ): Long {
            val safeOut = outputTokens.coerceAtLeast(0L)
            val safeThought = thoughtTokens.coerceAtLeast(0L)
            val safeTotal = totalTokens.coerceAtLeast(0L)
            if (safeTotal > 0L && safeOut > 0L && safeThought > 0L) {
                val promptTotal = computeCacheStats(
                    inputTokens = inputTokens,
                    outputTokens = safeOut,
                    cachedReadTokens = cachedReadTokens,
                    cachedWriteTokens = cachedWriteTokens,
                    totalTokens = safeTotal
                ).promptTotal
                if (safeTotal >= promptTotal + safeOut + safeThought - 4L) {
                    return safeOut + safeThought
                }
            }
            return maxOf(safeOut, safeThought)
        }

        fun computeTps(generatedTokens: Long, durationMs: Long): Double {
            if (generatedTokens <= 0L || durationMs <= 0L) return 0.0
            val raw = generatedTokens.toDouble() / (durationMs.toDouble() / 1000.0)
            return round(raw * 100.0) / 100.0
        }

        fun fromUsageFallback(
            usage: ContextUsage,
            durationMs: Long = 0L,
            ttftMs: Long = 0L
        ): TurnMetrics {
            val cache = computeCacheStats(
                inputTokens = usage.inputTokens,
                outputTokens = usage.outputTokens,
                cachedReadTokens = usage.cachedReadTokens,
                cachedWriteTokens = usage.cachedWriteTokens,
                totalTokens = usage.totalTokens
            )
            val genMs = if (durationMs > 0L && ttftMs in 1 until durationMs) {
                durationMs - ttftMs
            } else {
                durationMs
            }
            val effectiveGenMs = if (genMs >= MIN_GENERATION_MS_FOR_TPS) genMs else 0L
            val genTokens = computeGeneratedTokens(
                inputTokens = usage.inputTokens,
                outputTokens = usage.outputTokens,
                thoughtTokens = usage.thoughtTokens,
                cachedReadTokens = usage.cachedReadTokens,
                cachedWriteTokens = usage.cachedWriteTokens,
                totalTokens = usage.totalTokens
            )
            val overallTps = computeTps(genTokens, durationMs)
            val genTps = if (effectiveGenMs >= MIN_GENERATION_MS_FOR_TPS) {
                computeTps(genTokens, effectiveGenMs)
            } else {
                0.0
            }
            return TurnMetrics(
                durationMs = durationMs.coerceAtLeast(0L),
                ttftMs = ttftMs.coerceAtLeast(0L),
                generationMs = effectiveGenMs,
                inputTokens = usage.inputTokens.coerceAtLeast(0L),
                outputTokens = usage.outputTokens.coerceAtLeast(0L),
                thoughtTokens = usage.thoughtTokens.coerceAtLeast(0L),
                cachedReadTokens = usage.cachedReadTokens.coerceAtLeast(0L),
                cachedWriteTokens = usage.cachedWriteTokens.coerceAtLeast(0L),
                uncachedInputTokens = cache.uncachedInputTokens,
                totalTokens = usage.totalTokens.coerceAtLeast(0L),
                tps = overallTps,
                generationTps = genTps,
                cacheHitPercent = cache.cacheHitPercent,
                cacheSavedTokens = cache.cacheSavedTokens,
                hasUsage = true
            )
        }

        fun formatTps(tps: Double): String {
            if (tps <= 0.0 || tps.isNaN() || tps.isInfinite()) return "--"
            return String.format(Locale.US, "%.1f tok/s", tps)
        }

        fun formatDurationMs(durationMs: Long): String {
            val safe = durationMs.coerceAtLeast(0L)
            return when {
                safe < 1_000L -> "${safe}ms"
                safe < 60_000L -> String.format(Locale.US, "%.1fs", safe / 1000.0)
                else -> {
                    val mins = safe / 60_000L
                    val secs = (safe % 60_000L) / 1_000L
                    "${mins}m ${secs}s"
                }
            }
        }

        fun formatCacheHitPercent(percent: Double): String {
            val clamped = percent.coerceIn(0.0, 100.0)
            return String.format(Locale.US, "%.1f%%", clamped)
        }

        private fun isCjkOrHangul(code: Int): Boolean =
            code in 0x3040..0x30FF ||
                code in 0x3400..0x4DBF ||
                code in 0x4E00..0x9FFF ||
                code in 0xAC00..0xD7AF ||
                code in 0xF900..0xFAFF

        /**
         * Lightweight heuristic token estimator used solely for live streaming speed (`~tok/s`)
         * before the authoritative `turn_metrics` arrives on `turn.completed`.
         */
        fun estimateTokensFromText(text: String): Long {
            if (text.isBlank()) return 0L
            var cjkCount = 0
            var otherCount = 0
            for (ch in text) {
                if (isCjkOrHangul(ch.code)) cjkCount++ else otherCount++
            }
            val est = (cjkCount * 0.65) + (otherCount * 0.25)
            return est.toLong().coerceAtLeast(1L)
        }

        /**
         * Accumulates active streaming decode duration across chunk timestamps, ignoring
         * idle gaps longer than [maxIdleGapMs] so live `~tok/s` stays anchored to decode bursts.
         */
        fun accumulateActiveStreamMs(
            prevActiveMs: Long,
            prevChunkAtMs: Long?,
            nextChunkAtMs: Long?,
            maxIdleGapMs: Long = MAX_LIVE_STREAM_IDLE_GAP_MS
        ): Pair<Long, Long?> {
            val safePrevActive = prevActiveMs.coerceAtLeast(0L)
            if (nextChunkAtMs == null) return safePrevActive to prevChunkAtMs
            if (prevChunkAtMs == null) return safePrevActive to nextChunkAtMs
            val delta = nextChunkAtMs - prevChunkAtMs
            if (delta <= 0L) return safePrevActive to prevChunkAtMs
            val nextActive = if (delta <= maxIdleGapMs) safePrevActive + delta else safePrevActive
            return nextActive to nextChunkAtMs
        }

        fun computeLiveTps(text: String, activeElapsedMs: Long): Double {
            if (text.isBlank() || activeElapsedMs < MIN_GENERATION_MS_FOR_TPS) return 0.0
            return computeTps(estimateTokensFromText(text), activeElapsedMs)
        }
    }
}

@Immutable
@Serializable
data class SessionMetricSamples(
    @SerialName("overall_tokens")
    val overallTokens: Long = 0L,
    @SerialName("overall_ms")
    val overallMs: Long = 0L,
    @SerialName("generation_tokens")
    val generationTokens: Long = 0L,
    @SerialName("generation_ms")
    val generationMs: Long = 0L,
    @SerialName("prompt_tokens")
    val promptTokens: Long = 0L
)

/**
 * Cumulative session TPS, TTFT, and cache analytics persisted by `agy-bridge`
 * and exposed via `SessionSummary.metrics` and `turn.completed` `session_metrics`.
 */
@Immutable
@Serializable
data class SessionMetrics(
    @SerialName("turn_count")
    @JsonNames("turnCount")
    val turnCount: Int = 0,
    @SerialName("total_input_tokens")
    @JsonNames("totalInputTokens")
    val totalInputTokens: Long = 0L,
    @SerialName("total_output_tokens")
    @JsonNames("totalOutputTokens")
    val totalOutputTokens: Long = 0L,
    @SerialName("total_thought_tokens")
    @JsonNames("totalThoughtTokens")
    val totalThoughtTokens: Long = 0L,
    @SerialName("total_cached_read_tokens")
    @JsonNames("totalCachedReadTokens")
    val totalCachedReadTokens: Long = 0L,
    @SerialName("total_cached_write_tokens")
    @JsonNames("totalCachedWriteTokens")
    val totalCachedWriteTokens: Long = 0L,
    @SerialName("total_uncached_input_tokens")
    @JsonNames("totalUncachedInputTokens")
    val totalUncachedInputTokens: Long = 0L,
    @SerialName("total_tokens")
    @JsonNames("totalTokens")
    val totalTokens: Long = 0L,
    @SerialName("total_duration_ms")
    @JsonNames("totalDurationMs")
    val totalDurationMs: Long = 0L,
    @SerialName("total_generation_ms")
    @JsonNames("totalGenerationMs")
    val totalGenerationMs: Long = 0L,
    @SerialName("last_tps")
    @JsonNames("lastTps")
    val lastTps: Double = 0.0,
    @SerialName("last_generation_tps")
    @JsonNames("lastGenerationTps")
    val lastGenerationTps: Double = 0.0,
    @SerialName("avg_tps")
    @JsonNames("avgTps")
    val avgTps: Double = 0.0,
    @SerialName("avg_generation_tps")
    @JsonNames("avgGenerationTps")
    val avgGenerationTps: Double = 0.0,
    @SerialName("last_ttft_ms")
    @JsonNames("lastTtftMs")
    val lastTtftMs: Long = 0L,
    @SerialName("last_cache_hit_percent")
    @JsonNames("lastCacheHitPercent")
    val lastCacheHitPercent: Double = 0.0,
    @SerialName("cache_hit_percent")
    @JsonNames("cacheHitPercent")
    val cacheHitPercent: Double = 0.0,
    val samples: SessionMetricSamples? = null
) {
    val hasAnyData: Boolean
        get() = turnCount > 0 ||
            totalTokens > 0L ||
            totalOutputTokens > 0L ||
            totalCachedReadTokens > 0L ||
            lastTps > 0.0 ||
            lastGenerationTps > 0.0

    val effectiveLastTps: Double
        get() = lastGenerationTps.coerceAtLeast(0.0)

    val effectiveAvgTps: Double
        get() = avgGenerationTps.coerceAtLeast(0.0)

    val effectiveCacheHitPercent: Double
        get() = if (cacheHitPercent > 0.0) {
            cacheHitPercent.coerceIn(0.0, 100.0)
        } else {
            val denom = samples?.promptTokens ?: (totalUncachedInputTokens + totalCachedReadTokens + totalCachedWriteTokens)
            if (denom > 0L) {
                (round((totalCachedReadTokens.toDouble() / denom.toDouble()) * 1000.0) / 10.0).coerceIn(0.0, 100.0)
            } else {
                lastCacheHitPercent.coerceIn(0.0, 100.0)
            }
        }

    fun accumulateTurn(turn: TurnMetrics): SessionMetrics {
        val nextTurns = turnCount + 1
        val nextIn = totalInputTokens + turn.inputTokens.coerceAtLeast(0L)
        val nextOut = totalOutputTokens + turn.outputTokens.coerceAtLeast(0L)
        val nextThought = totalThoughtTokens + turn.thoughtTokens.coerceAtLeast(0L)
        val nextCachedRead = totalCachedReadTokens + turn.cachedReadTokens.coerceAtLeast(0L)
        val nextCachedWrite = totalCachedWriteTokens + turn.cachedWriteTokens.coerceAtLeast(0L)
        val nextUncached = totalUncachedInputTokens + turn.effectiveUncachedInputTokens
        val nextTotal = totalTokens + turn.totalTokens.coerceAtLeast(0L)
        val nextDur = totalDurationMs + turn.durationMs.coerceAtLeast(0L)
        val nextGenDur = totalGenerationMs + turn.generationMs.coerceAtLeast(0L)
        val previous = samples ?: legacySamples()
        val sampledDuration = if (turn.hasUsageSample) turn.durationMs.coerceAtLeast(0L) else 0L
        val sampledGeneration = when {
            !turn.hasUsageSample -> 0L
            turn.generationMs > 0L -> turn.generationMs
            turn.hasUsage == null && turn.generationTps > 0.0 -> sampledDuration
            else -> 0L
        }
        val turnPrompt = if (turn.hasUsageSample) TurnMetrics.computeCacheStats(
            turn.inputTokens, turn.outputTokens, turn.cachedReadTokens, turn.cachedWriteTokens, turn.totalTokens
        ).promptTotal else 0L
        val updatedSamples = SessionMetricSamples(
            overallTokens = previous.overallTokens + if (sampledDuration > 0L) turn.generatedTokens else 0L,
            overallMs = previous.overallMs + sampledDuration,
            generationTokens = previous.generationTokens + if (sampledGeneration > 0L) turn.generatedTokens else 0L,
            generationMs = previous.generationMs + sampledGeneration,
            promptTokens = previous.promptTokens + turnPrompt
        )
        val cacheDenom = updatedSamples.promptTokens
        val nextCachePct = if (cacheDenom > 0L) {
            (round((nextCachedRead.toDouble() / cacheDenom.toDouble()) * 1000.0) / 10.0).coerceIn(0.0, 100.0)
        } else {
            0.0
        }
        return SessionMetrics(
            turnCount = nextTurns,
            totalInputTokens = nextIn,
            totalOutputTokens = nextOut,
            totalThoughtTokens = nextThought,
            totalCachedReadTokens = nextCachedRead,
            totalCachedWriteTokens = nextCachedWrite,
            totalUncachedInputTokens = nextUncached,
            totalTokens = nextTotal,
            totalDurationMs = nextDur,
            totalGenerationMs = nextGenDur,
            lastTps = if (sampledDuration > 0L) TurnMetrics.computeTps(turn.generatedTokens, sampledDuration) else lastTps,
            lastGenerationTps = if (sampledDuration > 0L) TurnMetrics.computeTps(turn.generatedTokens, sampledGeneration) else lastGenerationTps,
            avgTps = TurnMetrics.computeTps(updatedSamples.overallTokens, updatedSamples.overallMs),
            avgGenerationTps = TurnMetrics.computeTps(updatedSamples.generationTokens, updatedSamples.generationMs),
            lastTtftMs = if (sampledDuration > 0L) turn.ttftMs.coerceAtLeast(0L) else lastTtftMs,
            lastCacheHitPercent = if (turn.hasUsageSample) turn.effectiveCacheHitPercent else lastCacheHitPercent,
            cacheHitPercent = nextCachePct,
            samples = updatedSamples
        )
    }

    private fun legacySamples(): SessionMetricSamples {
        val generated = TurnMetrics.computeGeneratedTokens(
            inputTokens = totalInputTokens,
            outputTokens = totalOutputTokens,
            thoughtTokens = totalThoughtTokens,
            cachedReadTokens = totalCachedReadTokens,
            cachedWriteTokens = totalCachedWriteTokens,
            totalTokens = totalTokens
        )
        val prompt = TurnMetrics.computeCacheStats(
            totalInputTokens, totalOutputTokens, totalCachedReadTokens, totalCachedWriteTokens, totalTokens
        ).promptTotal
        return SessionMetricSamples(
            overallTokens = generated,
            overallMs = totalDurationMs,
            generationTokens = generated,
            generationMs = if (totalGenerationMs > 0L) totalGenerationMs else if (avgGenerationTps > 0.0) totalDurationMs else 0L,
            promptTokens = prompt
        )
    }
}

/**
 * Global Bridge permission setting (`GET/PUT /api/v1/system/permissions`).
 */
@Immutable
@Serializable
data class SystemPermissionsStatus(
    @SerialName("auto_approve_all")
    @JsonNames("autoApproveAll")
    val autoApproveAll: Boolean = false
)

/**
 * Session summary returned by GET /api/v1/sessions and sync.snapshot.
 */
@Immutable
@Serializable
data class SessionSummary(
    @SerialName("session_id")
    @JsonNames("id", "sessionId")
    val sessionId: String,
    @SerialName("project_id")
    @JsonNames("projectId")
    val projectId: String = "",
    @SerialName("cwd")
    val cwd: String = "",
    @SerialName("worktree_path")
    @JsonNames("worktreePath")
    val worktreePath: String = "",
    @SerialName("pool")
    val pool: String = "standard",
    @SerialName("title")
    val title: String = "",
    @SerialName("status")
    val status: String = "idle",
    @SerialName("model")
    val model: String = "",
    @SerialName("thinking_level")
    @JsonNames("thinkingLevel")
    val thinkingLevel: String = "",
    @SerialName("mode")
    val mode: String = "",
    @SerialName("auto_approve_all")
    @JsonNames("autoApproveAll")
    val autoApproveAll: Boolean = false,
    @SerialName("context_usage")
    @JsonNames("contextUsage")
    val contextUsage: ContextUsage? = null,
    @SerialName("metrics")
    @JsonNames("session_metrics", "sessionMetrics")
    val metrics: SessionMetrics? = null,
    @SerialName("subagent_count")
    @JsonNames("subagentCount")
    val subagentCount: Int = 0,
    @SerialName("running_subagent_count")
    @JsonNames("runningSubagentCount")
    val runningSubagentCount: Int = 0,
    @SerialName("has_swarm")
    @JsonNames("hasSwarm")
    val hasSwarm: Boolean = false,
    @SerialName("swarm_working_count")
    @JsonNames("swarmWorkingCount")
    val swarmWorkingCount: Int = 0,
    @SerialName("swarm_member_count")
    @JsonNames("swarmMemberCount")
    val swarmMemberCount: Int = 0,
    @SerialName("agent_activity")
    @JsonNames("agentActivity")
    val agentActivity: AgentActivity? = null,
    @SerialName("parent_session_id")
    @JsonNames("parentSessionId")
    val parentSessionId: String = "",
    @SerialName("branch_from_seq")
    @JsonNames("branchFromSeq")
    val branchFromSeq: Long = 0L,
    @SerialName("branch_label")
    @JsonNames("branchLabel")
    val branchLabel: String = "",
    @SerialName("pinned")
    val pinned: Boolean = false,
    @SerialName("pinned_at")
    @JsonNames("pinnedAt")
    val pinnedAt: String = "",
    @SerialName("archived")
    val archived: Boolean = false,
    @SerialName("archived_at")
    @JsonNames("archivedAt")
    val archivedAt: String = "",
    @SerialName("created_at")
    @JsonNames("createdAt")
    val createdAt: String = "",
    @SerialName("updated_at")
    @JsonNames("updatedAt")
    val updatedAt: String = "",
    @SerialName("last_read_seq")
    @JsonNames("lastReadSeq")
    val lastReadSeq: Long = 0L,
    @SerialName("latest_seq")
    @JsonNames("latestSeq")
    val latestSeq: Long = 0L,
    @SerialName("has_unread")
    @JsonNames("hasUnread")
    val hasUnread: Boolean = false,
    @SerialName("pending_permission_count")
    @JsonNames("pendingPermissionCount")
    val pendingPermissionCount: Int = 0,
    @SerialName("attention_state")
    @JsonNames("attentionState")
    val attentionState: String = ""
) {
    val parsedStatus: SessionStatus
        get() = SessionStatus.fromWire(status)

    val isActive: Boolean
        get() = parsedStatus.isActive

    val isBranch: Boolean
        get() = parentSessionId.isNotBlank() || branchFromSeq > 0L || branchLabel.isNotBlank()

    val effectiveRunningSubagentCount: Int
        get() = if (parsedStatus.isActive) runningSubagentCount else 0

    val effectiveSwarmWorkingCount: Int
        get() = if (parsedStatus.isActive) swarmWorkingCount else 0

    val effectiveAgentActivity: AgentActivity?
        get() = agentActivity?.reconciledForSessionStatus(parsedStatus)

    val isSandbox: Boolean
        get() = pool.equals("sandbox", ignoreCase = true)

    val isProjectless: Boolean
        get() = projectId.isBlank()

    val displayTitle: String
        get() = title.ifBlank { "会话 ${sessionId.take(8)}" }

    /** Normalizes Go zero-time ("0001-01-01T00:00:00Z") to empty string for safe sorting/UI display. */
    val safeUpdatedAt: String
        get() = if (updatedAt.startsWith("0001-")) "" else updatedAt

    /**
     * Effective cross-device unread status respecting server `has_unread` and `attention_state`
     * while staying reactive to local read-cursor updates.
     */
    val effectiveHasUnread: Boolean
        get() = when {
            hasUnread -> true
            attentionState.equals("unread_done", ignoreCase = true) -> true
            attentionState.isNotBlank() -> false
            else -> latestSeq > 0L && latestSeq > lastReadSeq
        }

    /** True when opening or finishing a turn on this session should sync the read cursor to the bridge. */
    val needsReadCursorSync: Boolean
        get() = effectiveHasUnread || (latestSeq > 0L && latestSeq > lastReadSeq)

    /**
     * Canonical attention state adhering strictly to precedence:
     * `permission_pending` > `error` > `running` > `unread_done` > `idle`.
     */
    fun effectiveAttentionState(pendingCountOverride: Int? = null): SessionAttentionState {
        val effectivePending = pendingCountOverride ?: pendingPermissionCount
        val st = parsedStatus
        return when {
            effectivePending > 0 || st == SessionStatus.WAITING_PERMISSION ->
                SessionAttentionState.PERMISSION_PENDING
            pendingCountOverride == null && attentionState.equals("permission_pending", ignoreCase = true) ->
                SessionAttentionState.PERMISSION_PENDING
            st == SessionStatus.ERROR ->
                SessionAttentionState.ERROR
            st == SessionStatus.IDLE && attentionState.equals("error", ignoreCase = true) ->
                SessionAttentionState.ERROR
            st == SessionStatus.RUNNING ->
                SessionAttentionState.RUNNING
            effectiveHasUnread ->
                SessionAttentionState.UNREAD_DONE
            else ->
                SessionAttentionState.IDLE
        }
    }
}

/**
 * Resolves linked `.worktrees/<slug>` paths and concise slugs consistently with desktop
 * (normalizing Windows backslashes and matching `<projectPath>/.worktrees/` case-insensitively).
 */
object WorktreePathHelper {
    private const val WORKTREES_DIR_MARKER = "/.worktrees/"

    fun normalizeSlashPath(raw: String): String {
        val replaced = raw.trim().replace('\\', '/')
        if (replaced.isEmpty()) return ""
        val trimmed = replaced.trimEnd('/')
        if (trimmed.isEmpty()) return "/"
        if (trimmed.length == 2 && trimmed[1] == ':') return "$trimmed/"
        return trimmed
    }

    fun deriveSessionWorktreePath(
        session: SessionSummary?,
        projectPath: String?
    ): String? {
        if (session == null) return null
        val explicit = session.worktreePath.trim()
        if (explicit.isNotEmpty()) return explicit

        val rawCwd = session.cwd.trim()
        val rawRoot = projectPath?.trim().orEmpty()
        if (rawCwd.isEmpty() || rawRoot.isEmpty()) return null

        val normRoot = normalizeSlashPath(rawRoot).trimEnd('/')
        val normCwd = normalizeSlashPath(rawCwd)
        if (normRoot.isEmpty() || normCwd.isEmpty()) return null

        val prefix = "$normRoot$WORKTREES_DIR_MARKER"
        return if (normCwd.length > prefix.length && normCwd.startsWith(prefix, ignoreCase = true)) {
            rawCwd
        } else {
            null
        }
    }

    fun deriveWorktreeSlug(
        session: SessionSummary?,
        projectPath: String?
    ): String? {
        val wtPath = deriveSessionWorktreePath(session, projectPath) ?: return null
        return slugFromWorktreePath(wtPath)
    }

    fun slugFromWorktreePath(worktreePath: String?): String? {
        val norm = normalizeSlashPath(worktreePath.orEmpty())
        if (norm.isEmpty()) return null
        val idx = norm.indexOf(WORKTREES_DIR_MARKER, ignoreCase = true)
        if (idx >= 0) {
            val after = norm.substring(idx + WORKTREES_DIR_MARKER.length)
            return after.substringBefore('/').trim().ifBlank { null }
        }
        return norm.trimEnd('/').substringAfterLast('/').trim().ifBlank { null }
    }
}

@Serializable
data class SessionsListResponse(
    @SerialName("sessions")
    val sessions: List<SessionSummary> = emptyList()
)

@Immutable
@Serializable
data class ConfigOptionChoice(
    @SerialName("value")
    @JsonNames("id")
    val value: String,
    @SerialName("label")
    @JsonNames("name")
    val label: String = value,
    @SerialName("description")
    val description: String = ""
)

/**
 * Dynamic ACP session configuration option (model, thinking_level, etc.).
 * Values are driven dynamically from session/new or session/activate rather than hardcoded enums.
 */
@Immutable
@Serializable
data class ConfigOption(
    @SerialName("id")
    @JsonNames("config_id", "configId")
    val id: String,
    @SerialName("name")
    @JsonNames("label")
    val name: String = id,
    @SerialName("category")
    val category: String = "",
    @SerialName("current_value")
    @JsonNames("currentValue", "value")
    val currentValue: String = "",
    @SerialName("options")
    @JsonNames("values", "choices")
    val options: List<ConfigOptionChoice> = emptyList()
)

@Immutable
@Serializable
data class ModeOption(
    @SerialName("id")
    @JsonNames("mode_id", "modeId")
    val id: String,
    @SerialName("name")
    @JsonNames("label")
    val name: String = id,
    @SerialName("description")
    val description: String = ""
)

@Immutable
@Serializable
data class SessionConfigOptions(
    @SerialName("config_options")
    @JsonNames("configOptions")
    val configOptions: List<ConfigOption> = emptyList(),
    @SerialName("modes")
    @JsonNames("availableModes", "available_modes")
    val modes: List<ModeOption> = emptyList(),
    @SerialName("current_mode_id")
    @JsonNames("currentModeId", "current_mode")
    val currentModeId: String? = null
) {
    fun findOptionByCategoryOrId(vararg keys: String): ConfigOption? {
        val lowered = keys.map { it.lowercase() }.toSet()
        return configOptions.firstOrNull { opt ->
            opt.category.lowercase() in lowered || opt.id.lowercase() in lowered
        }
    }

    val modelOption: ConfigOption?
        get() = findOptionByCategoryOrId("model")

    val thinkingOption: ConfigOption?
        get() = findOptionByCategoryOrId("thought_level", "thinking_level", "thinking", "reasoning_effort")

    val modeOption: ConfigOption?
        get() = findOptionByCategoryOrId("mode")

    val resolvedModes: List<ModeOption>
        get() = modes.ifEmpty {
            modeOption?.options?.map { choice ->
                ModeOption(id = choice.value, name = choice.label, description = choice.description)
            }.orEmpty()
        }

    val resolvedCurrentModeId: String?
        get() = currentModeId?.ifBlank { null } ?: modeOption?.currentValue?.ifBlank { null }
}

/**
 * Dynamic ACP configuration template advertised by `GET /api/v1/info` (`config_template`)
 * and cached per server so zero-session draft pickers work on cold app start.
 */
@Immutable
@Serializable
data class SessionConfigTemplate(
    @SerialName("config_options")
    @JsonNames("configOptions")
    val configOptions: List<ConfigOption> = emptyList(),
    @SerialName("modes")
    @JsonNames("availableModes", "available_modes")
    val modes: List<ModeOption> = emptyList(),
    @SerialName("current_mode_id")
    @JsonNames("currentModeId", "current_mode")
    val currentModeId: String? = null
) {
    val hasAnyOptions: Boolean
        get() = configOptions.isNotEmpty() || modes.isNotEmpty()

    fun toSessionConfigOptions(): SessionConfigOptions {
        val modeCfg = configOptions.firstOrNull {
            it.category.equals("mode", ignoreCase = true) || it.id.equals("mode", ignoreCase = true)
        }
        val resolvedModesList = modes.ifEmpty {
            modeCfg?.options?.map { choice ->
                ModeOption(id = choice.value, name = choice.label, description = choice.description)
            }.orEmpty()
        }
        val resolvedModeId = currentModeId?.trim()?.ifBlank { null }
            ?: modeCfg?.currentValue?.trim()?.ifBlank { null }
        return SessionConfigOptions(
            configOptions = configOptions,
            modes = resolvedModesList,
            currentModeId = resolvedModeId
        )
    }

    companion object {
        fun fromSessionConfigOptions(cfg: SessionConfigOptions): SessionConfigTemplate =
            SessionConfigTemplate(
                configOptions = cfg.configOptions,
                modes = cfg.modes,
                currentModeId = cfg.currentModeId?.trim()?.ifBlank { null }
            )
    }
}

internal fun parseModesElement(
    modesElement: JsonElement?,
    explicitCurrentModeId: String?,
    configOptions: List<ConfigOption>
): Pair<List<ModeOption>, String?> {
    var parsedModes: List<ModeOption> = emptyList()
    var parsedCurrentModeId: String? = explicitCurrentModeId?.ifBlank { null }

    when (modesElement) {
        is JsonArray -> {
            parsedModes = runCatching {
                AgyJson.decodeFromJsonElement<List<ModeOption>>(modesElement)
            }.getOrDefault(emptyList())
        }
        is JsonObject -> {
            val avail = modesElement["availableModes"] ?: modesElement["available_modes"] ?: modesElement["modes"]
            if (avail is JsonArray) {
                parsedModes = runCatching {
                    AgyJson.decodeFromJsonElement<List<ModeOption>>(avail)
                }.getOrDefault(emptyList())
            }
            if (parsedCurrentModeId == null) {
                parsedCurrentModeId = (modesElement["currentModeId"] ?: modesElement["current_mode_id"])
                    ?.jsonPrimitive?.contentOrNull?.ifBlank { null }
            }
        }
        else -> Unit
    }

    val modeCfg = configOptions.firstOrNull {
        it.category.equals("mode", ignoreCase = true) || it.id.equals("mode", ignoreCase = true)
    }
    if (parsedModes.isEmpty() && modeCfg != null) {
        parsedModes = modeCfg.options.map { choice ->
            ModeOption(id = choice.value, name = choice.label, description = choice.description)
        }
    }
    if (parsedCurrentModeId == null) {
        parsedCurrentModeId = modeCfg?.currentValue?.ifBlank { null }
    }
    return parsedModes to parsedCurrentModeId
}

@Serializable
data class CreateSessionRequest(
    @SerialName("project_id")
    val projectId: String = "",
    @SerialName("sandbox")
    val sandbox: Boolean = false,
    @SerialName("title")
    val title: String? = null,
    @SerialName("model")
    val model: String? = null,
    @SerialName("thinking_level")
    val thinkingLevel: String? = null,
    @SerialName("worktree_path")
    @JsonNames("worktreePath")
    val worktreePath: String? = null
)

@Serializable
data class PrewarmSessionRequest(
    @SerialName("project_id")
    val projectId: String = "",
    @SerialName("sandbox")
    val sandbox: Boolean = false
)

@Serializable
data class PrewarmSessionResponse(
    @SerialName("available_commands")
    @JsonNames("availableCommands", "commands")
    val availableCommands: List<SlashCommandItem> = emptyList()
)

@Serializable
data class CreateSessionResponse(
    @SerialName("session")
    val session: SessionSummary? = null,
    @SerialName("session_id")
    @JsonNames("sessionId", "id")
    val sessionId: String = "",
    @SerialName("config_options")
    @JsonNames("configOptions")
    val configOptions: List<ConfigOption> = emptyList(),
    @SerialName("modes")
    @JsonNames("availableModes", "available_modes")
    val modesRaw: JsonElement? = null,
    @SerialName("current_mode_id")
    @JsonNames("currentModeId")
    val currentModeId: String? = null,
    @SerialName("available_commands")
    @JsonNames("availableCommands", "commands")
    val availableCommands: List<SlashCommandItem> = emptyList(),
    @SerialName("auto_approve_all")
    @JsonNames("autoApproveAll")
    val autoApproveAll: Boolean? = null
) {
    fun resolvedSessionId(): String = session?.sessionId ?: sessionId

    fun toSessionConfigOptions(): SessionConfigOptions {
        val (modes, currentMode) = parseModesElement(
            modesElement = modesRaw,
            explicitCurrentModeId = currentModeId ?: session?.mode?.ifBlank { null },
            configOptions = configOptions
        )
        return SessionConfigOptions(
            configOptions = configOptions,
            modes = modes,
            currentModeId = currentMode
        )
    }
}

@Serializable
data class ActivateSessionRequest(
    @SerialName("parent_session_id")
    val parentSessionId: String? = null,
    @SerialName("title")
    val title: String? = null,
    @SerialName("role")
    val role: String? = null
)

@Serializable
data class ActivateSessionResponse(
    @SerialName("session")
    val session: SessionSummary? = null,
    @SerialName("session_id")
    @JsonNames("sessionId")
    val sessionId: String = "",
    @SerialName("config_options")
    @JsonNames("configOptions")
    val configOptions: List<ConfigOption> = emptyList(),
    @SerialName("modes")
    @JsonNames("availableModes", "available_modes")
    val modesRaw: JsonElement? = null,
    @SerialName("current_mode_id")
    @JsonNames("currentModeId")
    val currentModeId: String? = null,
    @SerialName("available_commands")
    @JsonNames("availableCommands", "commands")
    val availableCommands: List<SlashCommandItem> = emptyList(),
    @SerialName("auto_approve_all")
    @JsonNames("autoApproveAll")
    val autoApproveAll: Boolean? = null
) {
    fun toSessionConfigOptions(): SessionConfigOptions {
        val (modes, currentMode) = parseModesElement(
            modesElement = modesRaw,
            explicitCurrentModeId = currentModeId ?: session?.mode?.ifBlank { null },
            configOptions = configOptions
        )
        return SessionConfigOptions(
            configOptions = configOptions,
            modes = modes,
            currentModeId = currentMode
        )
    }
}

@Serializable
data class PromptRequest(
    @SerialName("text")
    val text: String,
    @SerialName("attachment_ids")
    val attachmentIds: List<String> = emptyList(),
    @SerialName("mode")
    val mode: String = PromptMode.AUTO
)

@Immutable
@Serializable
data class PromptResponse(
    @SerialName("turn_id")
    @JsonNames("turnId")
    val turnId: String = "",
    @SerialName("queue_id")
    @JsonNames("queueId")
    val queueId: String = "",
    @SerialName("accepted")
    val accepted: Boolean = true,
    @SerialName("queued")
    val queued: Boolean = false,
    @SerialName("position")
    val position: Int = 0
)

typealias PromptAcceptedResponse = PromptResponse

@Serializable
data class PatchSessionConfigRequest(
    @SerialName("model")
    val model: String? = null,
    @SerialName("thinking_level")
    val thinkingLevel: String? = null,
    @SerialName("mode")
    val mode: String? = null,
    @SerialName("auto_approve_all")
    val autoApproveAll: Boolean? = null
)

@Serializable
data class PatchSessionMetaRequest(
    @SerialName("title")
    val title: String? = null,
    @SerialName("pinned")
    val pinned: Boolean? = null,
    @SerialName("archived")
    val archived: Boolean? = null
)

@Immutable
@Serializable
data class PatchSessionMetaResponse(
    @SerialName("session")
    val session: SessionSummary? = null
)

@Immutable
@Serializable
data class SessionSearchHit(
    @SerialName("session_id")
    @JsonNames("sessionId")
    val sessionId: String = "",
    @SerialName("project_id")
    @JsonNames("projectId")
    val projectId: String = "",
    @SerialName("title")
    val title: String = "",
    @SerialName("archived")
    val archived: Boolean = false,
    @SerialName("pinned")
    val pinned: Boolean = false,
    @SerialName("match_source")
    @JsonNames("matchSource")
    val matchSource: String = "message",
    @SerialName("seq")
    val seq: Long = 0L,
    @SerialName("snippet")
    val snippet: String = "",
    @SerialName("updated_at")
    @JsonNames("updatedAt")
    val updatedAt: String = ""
) {
    val displayTitle: String
        get() = title.ifBlank { "会话 ${sessionId.take(8)}" }
}

@Immutable
@Serializable
data class SessionSearchResponse(
    @SerialName("query")
    val query: String = "",
    @SerialName("results")
    val results: List<SessionSearchHit> = emptyList(),
    @SerialName("truncated")
    val truncated: Boolean = false
)

@Serializable
data class AttachmentUploadResult(
    @SerialName("attachment_id")
    @JsonNames("attachmentId", "id")
    val attachmentId: String,
    @SerialName("kind")
    val kind: String = "file",
    @SerialName("filename")
    val filename: String = "",
    @SerialName("mime_type")
    @JsonNames("mimeType")
    val mimeType: String = "application/octet-stream",
    @SerialName("size")
    @JsonNames("size_bytes", "sizeBytes")
    val size: Long = 0L
)

@Serializable
data class CancelSessionRequest(
    @SerialName("clear_queue")
    val clearQueue: Boolean? = null,
    @SerialName("dispatch_queued")
    val dispatchQueued: Boolean? = null
)

@Immutable
@Serializable
data class CancelSessionResponse(
    @SerialName("cancelled")
    @JsonNames("canceled", "ok")
    val cancelled: Boolean = true,
    @SerialName("last_user_message")
    @JsonNames("lastUserMessage")
    val lastUserMessage: String = ""
)

@Serializable
data class RewindSessionRequest(
    @SerialName("target_seq")
    val targetSeq: Long,
    @SerialName("edit_text")
    val editText: String? = null,
    @SerialName("attachment_ids")
    val attachmentIds: List<String> = emptyList()
)

@Immutable
@Serializable
data class RewindSessionResponse(
    @SerialName("session")
    val session: SessionSummary? = null,
    @SerialName("rewound_to_seq")
    @JsonNames("rewoundToSeq", "target_seq")
    val rewoundToSeq: Long = 0L,
    @SerialName("restored_text")
    @JsonNames("restoredText")
    val restoredText: String = "",
    @SerialName("turn_id")
    @JsonNames("turnId")
    val turnId: String = "",
    @SerialName("rewind_event_seq")
    @JsonNames("rewindEventSeq")
    val rewindEventSeq: Long = 0L
)

@Serializable
data class ForkSessionRequest(
    @SerialName("up_to_seq")
    val upToSeq: Long? = null,
    @SerialName("title")
    val title: String? = null,
    @SerialName("branch_label")
    val branchLabel: String? = null,
    @SerialName("initial_prompt")
    val initialPrompt: String? = null
)

@Immutable
@Serializable
data class ForkSessionResponse(
    @SerialName("session")
    val session: SessionSummary,
    @SerialName("branch_from_seq")
    @JsonNames("branchFromSeq")
    val branchFromSeq: Long = 0L
)

@Immutable
@Serializable
data class SessionBranchesResponse(
    @SerialName("root_session_id")
    @JsonNames("rootSessionId")
    val rootSessionId: String = "",
    @SerialName("current_session_id")
    @JsonNames("currentSessionId")
    val currentSessionId: String = "",
    @SerialName("branches")
    val branches: List<SessionSummary> = emptyList()
)

@Serializable
data class BtwRequest(
    @SerialName("question")
    val question: String
)

@Immutable
@Serializable
data class BtwResponse(
    @SerialName("question")
    val question: String = "",
    @SerialName("answer")
    val answer: String = "",
    @SerialName("duration_ms")
    @JsonNames("durationMs")
    val durationMs: Long = 0L,
    @SerialName("usage")
    val usage: ContextUsage? = null
)

@Serializable
data class MarkSessionReadRequest(
    @SerialName("seq")
    val seq: Long? = null
)

@Immutable
@Serializable
data class MarkSessionReadResponse(
    @SerialName("session_id")
    @JsonNames("sessionId")
    val sessionId: String = "",
    @SerialName("last_read_seq")
    @JsonNames("lastReadSeq")
    val lastReadSeq: Long = 0L,
    @SerialName("latest_seq")
    @JsonNames("latestSeq")
    val latestSeq: Long = 0L,
    @SerialName("has_unread")
    @JsonNames("hasUnread")
    val hasUnread: Boolean = false,
    @SerialName("pending_permission_count")
    @JsonNames("pendingPermissionCount")
    val pendingPermissionCount: Int = 0,
    @SerialName("attention_state")
    @JsonNames("attentionState")
    val attentionState: String = ""
)

@Immutable
data class SessionExportResponse(
    val sessionId: String,
    val format: String,
    val content: String,
    val contentType: String = "",
    val filename: String = ""
)
