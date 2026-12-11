package com.agymobile.data.repository

import com.agymobile.model.AgentActivity
import com.agymobile.model.AgyJson
import com.agymobile.model.AttachmentSummary
import com.agymobile.model.ChatItem
import com.agymobile.model.ConfigOption
import com.agymobile.model.ContextUsage
import com.agymobile.model.EventEnvelope
import com.agymobile.model.EventType
import com.agymobile.model.ModeOption
import com.agymobile.model.PlanStep
import com.agymobile.model.SessionConfigOptions
import com.agymobile.model.SessionMetrics
import com.agymobile.model.SessionUpdateKind
import com.agymobile.model.SlashCommandItem
import com.agymobile.model.ToolCallStatus
import com.agymobile.model.ToolDurationFormatter
import com.agymobile.model.TurnMetrics
import com.agymobile.model.parseModesElement
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement

data class SessionStatusUpdate(
    val status: String,
    val parkedWaitingSubagents: Boolean = false
)

internal fun EventEnvelope.rewoundSequenceRange(): LongRange? {
    if (type != EventType.SESSION_REWOUND || seq <= 0L) return null
    val target = (payload["target_seq"] ?: payload["targetSeq"] ?: payload["rewound_to_seq"])
        ?.let { (it as? JsonPrimitive)?.contentOrNull?.toLongOrNull() }
        ?: return null
    return if (target in 1L..seq) target until seq else null
}

data class OptimisticUserMessage(
    val localId: String,
    val turnId: String = "",
    val text: String,
    val attachments: List<AttachmentSummary> = emptyList(),
    val baselineMaxSeq: Long = 0L,
    val timestamp: String = ""
)

data class AccumulatedSessionTimeline(
    val items: List<ChatItem>,
    val latestConfig: SessionConfigOptions? = null,
    val latestTitle: String? = null,
    val latestContextUsage: ContextUsage? = null,
    val latestSessionMetrics: SessionMetrics? = null,
    val latestAgentActivity: AgentActivity? = null,
    val latestAvailableCommands: List<SlashCommandItem>? = null,
    val latestStatusOverride: String? = null,
    val parkedWaitingSubagents: Boolean = false
)

/**
 * Incremental O(1)-per-chunk chat event accumulator for smooth 60fps streaming.
 * Fast-paths in-order WebSocket chunks in O(1) while automatically re-sorting & deduplicating
 * if an out-of-order replay event arrives.
 */
class IncrementalChatAccumulator(
    initialConfig: SessionConfigOptions? = null
) {
    private val rawBySeq = LinkedHashMap<Long, EventEnvelope>()
    private val zeroSeqEvents = ArrayList<EventEnvelope>()
    private var maxSeq: Long = 0L

    private val items = ArrayList<ChatItem>()
    private val toolIndexById = HashMap<String, Int>()
    private val unsettledToolIndices = LinkedHashSet<Int>()
    private var currentTurnPlanIndex: Int? = null
    private var initialConfigSnapshot: SessionConfigOptions? = initialConfig

    var latestConfig: SessionConfigOptions? = initialConfig
        private set
    var latestTitle: String? = null
        private set
    var latestContextUsage: ContextUsage? = null
        private set
    var latestSessionMetrics: SessionMetrics? = null
        private set
    var latestAgentActivity: AgentActivity? = null
        private set
    var latestAvailableCommands: List<SlashCommandItem>? = null
        private set
    var latestStatusOverride: String? = null
        private set
    var parkedWaitingSubagents: Boolean = false
        private set

    fun currentMaxSeq(): Long = maxSeq

    fun reset(
        events: List<EventEnvelope>,
        initialConfig: SessionConfigOptions? = this.initialConfigSnapshot
    ) {
        initialConfigSnapshot = initialConfig
        rawBySeq.clear()
        zeroSeqEvents.clear()
        maxSeq = 0L
        for (ev in events) {
            if (ev.seq > 0L) {
                rawBySeq[ev.seq] = ev
                if (ev.seq > maxSeq) maxSeq = ev.seq
            } else {
                zeroSeqEvents.add(ev)
            }
        }
        for (marker in events) {
            val discarded = marker.rewoundSequenceRange() ?: continue
            rawBySeq.keys.removeAll { it in discarded }
        }
        rebuildFromRaw()
    }

    /**
     * Appends a single event in O(1) when arriving in monotonic `seq` order.
     * Returns `true` if state changed, `false` if duplicate `seq` was ignored.
     */
    fun append(envelope: EventEnvelope): Boolean {
        if (envelope.seq > 0L) {
            if (rawBySeq.containsKey(envelope.seq)) {
                return false
            }
            rawBySeq[envelope.seq] = envelope
            if (envelope.seq > maxSeq) {
                maxSeq = envelope.seq
                applySingleEvent(envelope)
            } else {
                rebuildFromRaw()
            }
            return true
        }
        zeroSeqEvents.add(envelope)
        applySingleEvent(envelope)
        return true
    }

    fun appendAll(events: List<EventEnvelope>): Boolean {
        if (events.isEmpty()) return false
        var changed = false
        var needsRebuild = false
        for (ev in events) {
            if (ev.seq > 0L) {
                if (rawBySeq.containsKey(ev.seq)) continue
                rawBySeq[ev.seq] = ev
                changed = true
                if (ev.seq > maxSeq && !needsRebuild) {
                    maxSeq = ev.seq
                    applySingleEvent(ev)
                } else {
                    if (ev.seq > maxSeq) maxSeq = ev.seq
                    needsRebuild = true
                }
            } else {
                zeroSeqEvents.add(ev)
                changed = true
                if (!needsRebuild) {
                    applySingleEvent(ev)
                }
            }
        }
        if (needsRebuild) {
            rebuildFromRaw()
        }
        return changed
    }

    fun snapshot(
        optimisticMessages: List<OptimisticUserMessage> = emptyList(),
        settleNonTerminal: Boolean = false
    ): AccumulatedSessionTimeline {
        val rawBase = if (settleNonTerminal) {
            ChatEventAccumulator.reconcileItemsForIdle(items)
        } else {
            items
        }
        val baseItems = if (optimisticMessages.isEmpty()) {
            if (rawBase === items) items.toList() else rawBase
        } else {
            val out = ArrayList<ChatItem>(rawBase.size + optimisticMessages.size)
            out.addAll(rawBase)
            for ((idx, opt) in optimisticMessages.withIndex()) {
                if (!isConfirmedByServer(opt)) {
                    out.add(
                        ChatItem.UserMessage(
                            id = "opt_${opt.localId}",
                            seq = Long.MAX_VALUE - (optimisticMessages.size - idx),
                            timestamp = opt.timestamp,
                            turnId = opt.turnId,
                            text = opt.text,
                            attachments = opt.attachments
                        )
                    )
                }
            }
            out
        }
        return AccumulatedSessionTimeline(
            items = baseItems,
            latestConfig = latestConfig,
            latestTitle = latestTitle,
            latestContextUsage = latestContextUsage,
            latestSessionMetrics = latestSessionMetrics,
            latestAgentActivity = latestAgentActivity,
            latestAvailableCommands = latestAvailableCommands,
            latestStatusOverride = latestStatusOverride,
            parkedWaitingSubagents = parkedWaitingSubagents
        )
    }

    fun isConfirmedByServer(opt: OptimisticUserMessage): Boolean {
        val optNorm = opt.text.trim()
        for (i in items.indices.reversed()) {
            val item = items[i] as? ChatItem.UserMessage ?: continue
            if (opt.turnId.isNotBlank() && item.turnId == opt.turnId) {
                return true
            }
            if (item.seq > opt.baselineMaxSeq && item.text.trim() == optNorm) {
                return true
            }
        }
        return false
    }

    private fun rebuildFromRaw() {
        items.clear()
        toolIndexById.clear()
        unsettledToolIndices.clear()
        currentTurnPlanIndex = null
        latestConfig = initialConfigSnapshot
        latestTitle = null
        latestContextUsage = null
        latestSessionMetrics = null
        latestAgentActivity = null
        latestAvailableCommands = null
        latestStatusOverride = null
        parkedWaitingSubagents = false

        val ordered = rawBySeq.values.sortedBy { it.seq }
        for (ev in ordered) {
            applySingleEvent(ev)
        }
        for (ev in zeroSeqEvents) {
            applySingleEvent(ev)
        }
    }

    private fun finalizeStreamingItems() {
        for (i in items.indices) {
            when (val item = items[i]) {
                is ChatItem.AgentMessage -> if (item.isStreaming) {
                    items[i] = item.copy(isStreaming = false)
                }
                is ChatItem.ThoughtBlock -> if (item.isStreaming) {
                    items[i] = item.copy(isStreaming = false)
                }
                else -> Unit
            }
        }
    }

    private fun attachTurnMetricsToLatestAgentMessage(metrics: TurnMetrics) {
        for (i in items.indices.reversed()) {
            when (val item = items[i]) {
                is ChatItem.AgentMessage -> {
                    if (item.turnMetrics == null) {
                        items[i] = item.copy(turnMetrics = metrics)
                    }
                    return
                }
                is ChatItem.UserMessage -> return
                else -> Unit
            }
        }
    }

    /**
     * Settles all currently non-terminal [ChatItem.ToolCallCard] entries to [targetStatus] in O(k)
     * (where k is the count of unsettled tool calls). Preserves already terminal (`completed`/`failed`/`cancelled`) cards.
     */
    private fun settleNonTerminalToolCalls(targetStatus: String, settledAtMs: Long? = null) {
        if (unsettledToolIndices.isEmpty()) return
        for (idx in unsettledToolIndices) {
            val item = items.getOrNull(idx)
            if (item is ChatItem.ToolCallCard && !item.isTerminal) {
                items[idx] = item.copy(
                    status = targetStatus,
                    completedAtMs = item.completedAtMs ?: settledAtMs
                )
            }
        }
        unsettledToolIndices.clear()
    }

    private fun applySingleEvent(env: EventEnvelope) {
        when (env.type) {
            EventType.TURN_STARTED -> {
                finalizeStreamingItems()
                settleNonTerminalToolCalls(ToolCallStatus.COMPLETED)
                currentTurnPlanIndex = null
                val turnId = env.payload.stringField("turn_id", "turnId").orEmpty()
                val (text, attachments) = ChatEventAccumulator.extractUserMessage(env.payload)
                if (text.isNotBlank() || attachments.isNotEmpty()) {
                    items.add(
                        ChatItem.UserMessage(
                            id = "user_${turnId.ifBlank { env.seq.toString() }}",
                            seq = env.seq,
                            timestamp = env.ts,
                            turnId = turnId,
                            text = text,
                            attachments = attachments
                        )
                    )
                }
            }

            EventType.SESSION_UPDATE -> {
                val body = (env.payload["update"] as? JsonObject) ?: env.payload
                val rawKind = (
                    env.payload.stringField("kind", "sessionUpdate", "session_update")
                        ?: body.stringField("kind", "sessionUpdate", "session_update")
                        ?: ""
                    ).lowercase()

                when (rawKind) {
                    SessionUpdateKind.USER_MESSAGE_CHUNK -> {
                        val delta = ChatEventAccumulator.extractChunkText(body)
                            ?: ChatEventAccumulator.extractChunkText(env.payload)
                            ?: ""
                        if (delta.isNotEmpty()) {
                            val last = items.lastOrNull()
                            if (last is ChatItem.UserMessage && last.turnId.isEmpty()) {
                                // Merge consecutive user_message_chunk frames from ACP session/load replay
                                items[items.lastIndex] = last.copy(text = last.text + delta)
                            } else if (last is ChatItem.UserMessage && last.turnId.isNotEmpty()) {
                                // Avoid duplicate user bubble if live ACP echoes user_message_chunk after turn.started
                                val trimmedDelta = delta.trim()
                                if (trimmedDelta.isNotEmpty() && !last.text.contains(trimmedDelta)) {
                                    items.add(
                                        ChatItem.UserMessage(
                                            id = "user_chunk_${env.seq}",
                                            seq = env.seq,
                                            timestamp = env.ts,
                                            turnId = "",
                                            text = delta
                                        )
                                    )
                                }
                            } else {
                                finalizeStreamingItems()
                                settleNonTerminalToolCalls(ToolCallStatus.COMPLETED)
                                currentTurnPlanIndex = null
                                items.add(
                                    ChatItem.UserMessage(
                                        id = "user_chunk_${env.seq}",
                                        seq = env.seq,
                                        timestamp = env.ts,
                                        turnId = "",
                                        text = delta
                                    )
                                )
                            }
                        }
                    }

                    SessionUpdateKind.MESSAGE_CHUNK, "agent_message_chunk" -> {
                        val delta = ChatEventAccumulator.extractChunkText(body)
                            ?: ChatEventAccumulator.extractChunkText(env.payload)
                            ?: ""
                        if (delta.isNotEmpty()) {
                            parkedWaitingSubagents = false
                            latestStatusOverride = "running"
                            val chunkAtMs = ToolDurationFormatter.parseEpochMillis(env.ts)
                            val last = items.lastOrNull()
                            if (last is ChatItem.AgentMessage && last.isStreaming) {
                                val (nextActiveMs, nextLastChunkAtMs) = TurnMetrics.accumulateActiveStreamMs(
                                    prevActiveMs = last.activeStreamMs,
                                    prevChunkAtMs = last.lastChunkAtMs,
                                    nextChunkAtMs = chunkAtMs
                                )
                                items[items.lastIndex] = last.copy(
                                    text = last.text + delta,
                                    activeStreamMs = nextActiveMs,
                                    lastChunkAtMs = nextLastChunkAtMs
                                )
                            } else {
                                finalizeStreamingItems()
                                settleNonTerminalToolCalls(
                                    ToolCallStatus.COMPLETED,
                                    settledAtMs = chunkAtMs
                                )
                                items.add(
                                    ChatItem.AgentMessage(
                                        id = "msg_${env.seq}",
                                        seq = env.seq,
                                        timestamp = env.ts,
                                        text = delta,
                                        isStreaming = true,
                                        activeStreamMs = 0L,
                                        lastChunkAtMs = chunkAtMs
                                    )
                                )
                            }
                        }
                    }

                    SessionUpdateKind.THOUGHT_CHUNK, "agent_thought_chunk" -> {
                        val delta = ChatEventAccumulator.extractChunkText(body)
                            ?: ChatEventAccumulator.extractChunkText(env.payload)
                            ?: ""
                        if (delta.isNotEmpty()) {
                            parkedWaitingSubagents = false
                            latestStatusOverride = "running"
                            val last = items.lastOrNull()
                            if (last is ChatItem.ThoughtBlock && last.isStreaming) {
                                items[items.lastIndex] = last.copy(text = last.text + delta)
                            } else {
                                finalizeStreamingItems()
                                // A new thinking block starts a new generation step after prior tools returned
                                settleNonTerminalToolCalls(
                                    ToolCallStatus.COMPLETED,
                                    settledAtMs = ToolDurationFormatter.parseEpochMillis(env.ts)
                                )
                                items.add(
                                    ChatItem.ThoughtBlock(
                                        id = "thought_${env.seq}",
                                        seq = env.seq,
                                        timestamp = env.ts,
                                        text = delta,
                                        isStreaming = true
                                    )
                                )
                            }
                        }
                    }

                    SessionUpdateKind.TOOL_CALL, SessionUpdateKind.TOOL_CALL_UPDATE -> {
                        val toolId = body.stringField("tool_call_id", "toolCallId", "call_id", "callId", "id")
                            ?: env.payload.stringField("tool_call_id", "toolCallId", "call_id", "callId", "id")
                            ?: "tool_${env.seq}"
                        val toolName = body.stringField("tool_name", "toolName", "name", "tool")
                            ?: env.payload.stringField("tool_name", "toolName", "name", "tool")
                            ?: body.stringField("kind")?.takeUnless {
                                it.equals(SessionUpdateKind.TOOL_CALL, ignoreCase = true) ||
                                    it.equals(SessionUpdateKind.TOOL_CALL_UPDATE, ignoreCase = true)
                            }
                            ?: ""
                        val title = body.stringField("title")
                            ?: env.payload.stringField("title")
                            ?: ""
                        val inputSummary = ChatEventAccumulator.extractTextOrJson(
                            body["input_summary"] ?: body["inputSummary"] ?: body["rawInput"]
                                ?: body["arguments"] ?: body["input"]
                                ?: env.payload["input_summary"] ?: env.payload["inputSummary"]
                        )
                        val output = ChatEventAccumulator.extractToolOutput(body)
                            .ifBlank { ChatEventAccumulator.extractToolOutput(env.payload) }
                        val rawStatus = body.stringField("status")
                            ?: env.payload.stringField("status")
                            ?: ""
                        val normalizedIncoming = ToolCallStatus.normalize(rawStatus)
                        val meaningfulOutput = ChatEventAccumulator.hasMeaningfulToolOutput(output)
                        val resolvedIncomingStatus = when {
                            ToolCallStatus.isTerminal(normalizedIncoming) -> normalizedIncoming
                            rawKind == SessionUpdateKind.TOOL_CALL_UPDATE && meaningfulOutput ->
                                ToolCallStatus.COMPLETED
                            rawStatus.isBlank() && meaningfulOutput -> ToolCallStatus.COMPLETED
                            normalizedIncoming.isNotBlank() -> normalizedIncoming
                            rawKind == SessionUpdateKind.TOOL_CALL -> ToolCallStatus.RUNNING
                            else -> ""
                        }
                        val diffPreview = body.stringField("diff_preview", "diffPreview", "diff")
                            ?: env.payload.stringField("diff_preview", "diffPreview")
                        val eventEpochMs = ToolDurationFormatter.parseEpochMillis(env.ts)

                        val existingIdx = toolIndexById[toolId]
                        if (existingIdx != null && existingIdx in items.indices) {
                            val existing = items[existingIdx] as? ChatItem.ToolCallCard
                            if (existing != null) {
                                val nextStatus = when {
                                    ToolCallStatus.isTerminal(resolvedIncomingStatus) -> resolvedIncomingStatus
                                    existing.isTerminal -> existing.normalizedStatus
                                    resolvedIncomingStatus.isNotBlank() -> resolvedIncomingStatus
                                    else -> existing.normalizedStatus
                                }
                                val nextStartedAtMs = existing.startedAtMs ?: eventEpochMs
                                val nextCompletedAtMs = when {
                                    existing.completedAtMs != null -> existing.completedAtMs
                                    !existing.isTerminal && ToolCallStatus.isTerminal(nextStatus) -> eventEpochMs
                                    else -> null
                                }
                                val updated = existing.copy(
                                    toolName = toolName.ifBlank { existing.toolName },
                                    title = title.ifBlank { existing.title },
                                    status = nextStatus,
                                    inputSummary = inputSummary.ifBlank { existing.inputSummary },
                                    output = ChatEventAccumulator.mergeToolOutput(existing.output, output),
                                    diffPreview = diffPreview?.ifBlank { null } ?: existing.diffPreview,
                                    startedAtMs = nextStartedAtMs,
                                    completedAtMs = nextCompletedAtMs
                                )
                                items[existingIdx] = updated
                                if (updated.isTerminal) {
                                    unsettledToolIndices.remove(existingIdx)
                                } else {
                                    unsettledToolIndices.add(existingIdx)
                                }
                                if (updated.toolName.contains("swarm_wait", ignoreCase = true) &&
                                    updated.output.contains("Waiting for a message", ignoreCase = true)
                                ) {
                                    parkedWaitingSubagents = true
                                    latestStatusOverride = "idle"
                                    finalizeStreamingItems()
                                    settleNonTerminalToolCalls(
                                        ToolCallStatus.COMPLETED,
                                        settledAtMs = eventEpochMs
                                    )
                                }
                            }
                        } else {
                            if (!toolName.contains("swarm_wait", ignoreCase = true)) {
                                parkedWaitingSubagents = false
                                latestStatusOverride = "running"
                            }
                            finalizeStreamingItems()
                            val initialStatus = resolvedIncomingStatus.ifBlank { ToolCallStatus.RUNNING }
                            val card = ChatItem.ToolCallCard(
                                id = "tool_$toolId",
                                seq = env.seq,
                                timestamp = env.ts,
                                toolCallId = toolId,
                                toolName = toolName.ifBlank { title.ifBlank { "Tool" } },
                                title = title.ifBlank { toolName },
                                status = initialStatus,
                                inputSummary = inputSummary,
                                output = output,
                                diffPreview = diffPreview?.ifBlank { null },
                                startedAtMs = eventEpochMs,
                                completedAtMs = null
                            )
                            val newIdx = items.size
                            toolIndexById[toolId] = newIdx
                            items.add(card)
                            if (!card.isTerminal) {
                                unsettledToolIndices.add(newIdx)
                            }
                        }
                    }

                    SessionUpdateKind.PLAN -> {
                        val steps = ChatEventAccumulator.extractPlanSteps(body)
                            .ifEmpty { ChatEventAccumulator.extractPlanSteps(env.payload) }
                        if (steps.isNotEmpty()) {
                            val idx = currentTurnPlanIndex
                            if (idx != null && idx in items.indices && items[idx] is ChatItem.PlanCard) {
                                val prev = items[idx] as ChatItem.PlanCard
                                items[idx] = prev.copy(steps = steps, timestamp = env.ts)
                            } else {
                                finalizeStreamingItems()
                                currentTurnPlanIndex = items.size
                                items.add(
                                    ChatItem.PlanCard(
                                        id = "plan_${env.seq}",
                                        seq = env.seq,
                                        timestamp = env.ts,
                                        steps = steps
                                    )
                                )
                            }
                        }
                    }

                    SessionUpdateKind.DIFF -> {
                        val path = body.stringField("path", "file", "filename")
                            ?: env.payload.stringField("path", "file")
                            ?: ""
                        val diff = body.stringField("unified_diff", "unifiedDiff", "diff", "patch")
                            ?: env.payload.stringField("unified_diff", "unifiedDiff", "diff", "patch")
                            ?: ""
                        if (diff.isNotBlank()) {
                            finalizeStreamingItems()
                            items.add(
                                ChatItem.DiffSnippet(
                                    id = "diff_${env.seq}",
                                    seq = env.seq,
                                    timestamp = env.ts,
                                    path = path,
                                    unifiedDiff = diff
                                )
                            )
                        }
                    }

                    SessionUpdateKind.CONFIG_UPDATE,
                    "config_option_update",
                    "current_mode_update" -> {
                        latestConfig = ChatEventAccumulator.mergeConfigUpdate(
                            current = latestConfig,
                            payload = body,
                            outerPayload = env.payload
                        )
                    }

                    "session_info_update" -> {
                        val title = body.stringField("title") ?: env.payload.stringField("title")
                        if (!title.isNullOrBlank()) {
                            latestTitle = title
                        }
                    }

                    SessionUpdateKind.USAGE_UPDATE -> {
                        val parsed = ChatEventAccumulator.extractContextUsage(body, env.ts)
                            ?: ChatEventAccumulator.extractContextUsage(env.payload, env.ts)
                        if (parsed != null) {
                            latestContextUsage = latestContextUsage?.mergeWith(parsed) ?: parsed
                        }
                    }

                    SessionUpdateKind.AGENT_ACTIVITY_UPDATE -> {
                        val parsed = ChatEventAccumulator.extractAgentActivity(body)
                            ?: ChatEventAccumulator.extractAgentActivity(env.payload)
                        if (parsed != null) {
                            latestAgentActivity = parsed
                        }
                    }

                    SessionUpdateKind.AVAILABLE_COMMANDS,
                    "available_commands_update" -> {
                        val parsed = ChatEventAccumulator.extractAvailableCommands(body)
                            ?: ChatEventAccumulator.extractAvailableCommands(env.payload)
                        if (parsed != null) {
                            latestAvailableCommands = parsed
                        }
                    }

                    SessionUpdateKind.SESSION_STATUS -> {
                        val statusUpdate = ChatEventAccumulator.extractSessionStatusUpdate(body, env.payload)
                        if (statusUpdate != null) {
                            latestStatusOverride = statusUpdate.status
                            parkedWaitingSubagents = statusUpdate.parkedWaitingSubagents
                            if (statusUpdate.status.equals("idle", ignoreCase = true) ||
                                statusUpdate.parkedWaitingSubagents
                            ) {
                                finalizeStreamingItems()
                                settleNonTerminalToolCalls(
                                    ToolCallStatus.COMPLETED,
                                    settledAtMs = ToolDurationFormatter.parseEpochMillis(env.ts)
                                )
                            }
                        }
                    }
                }
            }

            EventType.TURN_COMPLETED -> {
                finalizeStreamingItems()
                val stopReason = env.payload.stringField("stop_reason", "stopReason").orEmpty()
                val isCancelled = stopReason.equals("cancelled", ignoreCase = true) ||
                    stopReason.equals("canceled", ignoreCase = true)
                settleNonTerminalToolCalls(
                    if (isCancelled) ToolCallStatus.CANCELLED else ToolCallStatus.COMPLETED,
                    settledAtMs = ToolDurationFormatter.parseEpochMillis(env.ts)
                )
                val parsedUsage = ChatEventAccumulator.extractContextUsage(env.payload, env.ts)
                if (parsedUsage != null) {
                    latestContextUsage = latestContextUsage?.mergeWith(parsedUsage) ?: parsedUsage
                }
                val parsedTurnMetrics = ChatEventAccumulator.extractTurnMetrics(env.payload)
                    ?: parsedUsage?.takeIf { it.hasBreakdownData }?.let { TurnMetrics.fromUsageFallback(it) }
                if (parsedTurnMetrics != null && parsedTurnMetrics.hasDisplayableMetrics) {
                    attachTurnMetricsToLatestAgentMessage(parsedTurnMetrics)
                }
                val parsedSessionMetrics = ChatEventAccumulator.extractSessionMetrics(env.payload)
                if (parsedSessionMetrics != null) {
                    latestSessionMetrics = parsedSessionMetrics
                } else if (parsedTurnMetrics != null && parsedTurnMetrics.hasDisplayableMetrics) {
                    latestSessionMetrics = (latestSessionMetrics ?: SessionMetrics()).accumulateTurn(parsedTurnMetrics)
                }
                if (isCancelled) {
                    items.add(
                        ChatItem.SystemNotice(
                            id = "cancel_${env.seq}",
                            seq = env.seq,
                            timestamp = env.ts,
                            message = "已中断当前生成"
                        )
                    )
                }
            }

            EventType.SESSION_REWOUND -> {
                if (env.rewoundSequenceRange() != null) {
                    finalizeStreamingItems()
                    settleNonTerminalToolCalls(ToolCallStatus.CANCELLED)
                    currentTurnPlanIndex = null
                    parkedWaitingSubagents = false
                    latestStatusOverride = null
                    // Context belongs to the current ACP binding. Metrics can
                    // still describe the retained turns on older Bridges.
                    latestContextUsage = ChatEventAccumulator.extractContextUsage(env.payload, env.ts)
                    if ("session_metrics" in env.payload || "sessionMetrics" in env.payload) {
                        latestSessionMetrics = ChatEventAccumulator.extractSessionMetrics(env.payload)
                    }
                }
            }

            EventType.TURN_FAILED -> {
                finalizeStreamingItems()
                val errorCode = env.payload.stringField("error_code", "errorCode", "code").orEmpty()
                val message = env.payload.stringField("message", "error").orEmpty()
                    .ifBlank { "执行失败 ($errorCode)" }
                val isCancelled = errorCode.equals("CANCELLED", ignoreCase = true) ||
                    errorCode.equals("CANCELED", ignoreCase = true) ||
                    message.contains("cancel", ignoreCase = true)
                settleNonTerminalToolCalls(
                    if (isCancelled) ToolCallStatus.CANCELLED else ToolCallStatus.FAILED,
                    settledAtMs = ToolDurationFormatter.parseEpochMillis(env.ts)
                )
                items.add(
                    ChatItem.ErrorNotice(
                        id = "err_${env.seq}",
                        seq = env.seq,
                        timestamp = env.ts,
                        errorCode = errorCode,
                        message = message
                    )
                )
            }

            else -> Unit
        }
    }
}

/**
 * Pure-Kotlin deterministic accumulator folding ordered [EventEnvelope] streams into
 * UI-ready [ChatItem] lists (merging `user_message_chunk`, `message_chunk` & `thought_chunk`,
 * updating `tool_call`, `plan`, `diff`, `config_update`, `usage_update`, `agent_activity_update`,
 * and `session_info_update`).
 */
object ChatEventAccumulator {

    fun accumulate(
        events: List<EventEnvelope>,
        initialConfig: SessionConfigOptions? = null,
        optimisticMessages: List<OptimisticUserMessage> = emptyList(),
        settleNonTerminal: Boolean = false
    ): AccumulatedSessionTimeline {
        val acc = IncrementalChatAccumulator(initialConfig = initialConfig)
        acc.reset(events = events, initialConfig = initialConfig)
        return acc.snapshot(
            optimisticMessages = optimisticMessages,
            settleNonTerminal = settleNonTerminal
        )
    }

    /**
     * Reconciles any dangling non-terminal [ChatItem.ToolCallCard]s to `completed` and stops
     * streaming flags on [ChatItem.ThoughtBlock] / [ChatItem.AgentMessage] for non-active (`IDLE`/`ERROR`)
     * sessions. Zero-allocation fast-path when all items are already settled.
     */
    fun reconcileItemsForIdle(items: List<ChatItem>): List<ChatItem> {
        val needsChange = items.any { item ->
            when (item) {
                is ChatItem.ToolCallCard -> !item.isTerminal
                is ChatItem.AgentMessage -> item.isStreaming
                is ChatItem.ThoughtBlock -> item.isStreaming
                else -> false
            }
        }
        if (!needsChange) return items
        return items.map { item ->
            when (item) {
                is ChatItem.ToolCallCard -> if (!item.isTerminal) {
                    item.copy(status = ToolCallStatus.COMPLETED)
                } else {
                    item
                }
                is ChatItem.AgentMessage -> if (item.isStreaming) {
                    item.copy(isStreaming = false)
                } else {
                    item
                }
                is ChatItem.ThoughtBlock -> if (item.isStreaming) {
                    item.copy(isStreaming = false)
                } else {
                    item
                }
                else -> item
            }
        }
    }

    internal fun hasMeaningfulToolOutput(output: String): Boolean {
        val trimmed = output.trim()
        return trimmed.isNotEmpty() &&
            trimmed != "{}" &&
            trimmed != "[]" &&
            trimmed != "\"{}\"" &&
            trimmed != "\"[]\"" &&
            trimmed != "null"
    }

    /**
     * Extracts [ContextUsage] from either a `session.update` (`usage_update`) payload
     * or a `turn.completed` payload (`usage` token breakdown). Handles both nested `usage`
     * objects and top-level snake_case/camelCase fields.
     */
    fun extractContextUsage(payload: JsonObject, fallbackTimestamp: String = ""): ContextUsage? {
        val nested = (payload["usage"] as? JsonObject)
            ?: (payload["context_usage"] as? JsonObject)
            ?: (payload["contextUsage"] as? JsonObject)

        val nestedParsed = nested?.let { obj ->
            runCatching { AgyJson.decodeFromJsonElement<ContextUsage>(obj) }.getOrNull()
        }

        val topHasAny = payload.containsKey("used_tokens") ||
            payload.containsKey("usedTokens") ||
            payload.containsKey("used") ||
            payload.containsKey("context_window_size") ||
            payload.containsKey("contextWindowSize") ||
            payload.containsKey("size") ||
            payload.containsKey("input_tokens") ||
            payload.containsKey("inputTokens") ||
            payload.containsKey("total_tokens") ||
            payload.containsKey("totalTokens")

        val topParsed = if (topHasAny) {
            runCatching { AgyJson.decodeFromJsonElement<ContextUsage>(payload) }.getOrNull()
        } else {
            null
        }

        val combined = when {
            nestedParsed != null && topParsed != null -> topParsed.mergeWith(nestedParsed)
            nestedParsed != null -> nestedParsed
            topParsed != null -> topParsed
            else -> return null
        }

        val hasData = combined.usedTokens > 0L ||
            combined.contextWindowSize > 0L ||
            combined.usagePercent > 0.0 ||
            combined.hasBreakdownData
        if (!hasData) return null

        val stamped = if (combined.updatedAt.isBlank() && fallbackTimestamp.isNotBlank()) {
            combined.copy(updatedAt = fallbackTimestamp)
        } else {
            combined
        }
        return stamped.normalized()
    }

    fun extractTurnMetrics(payload: JsonObject): TurnMetrics? {
        val obj = (payload["turn_metrics"] as? JsonObject)
            ?: (payload["turnMetrics"] as? JsonObject)
            ?: return null
        return runCatching {
            AgyJson.decodeFromJsonElement<TurnMetrics>(obj)
        }.getOrNull()?.takeIf { it.hasDisplayableMetrics }
    }

    fun extractSessionMetrics(payload: JsonObject): SessionMetrics? {
        val obj = (payload["session_metrics"] as? JsonObject)
            ?: (payload["sessionMetrics"] as? JsonObject)
            ?: (payload["metrics"] as? JsonObject)
            ?: return null
        return runCatching {
            AgyJson.decodeFromJsonElement<SessionMetrics>(obj)
        }.getOrNull()?.takeIf { it.hasAnyData }
    }

    fun extractAgentActivity(payload: JsonObject): AgentActivity? {
        val target = (payload["activity"] as? JsonObject)
            ?: (payload["agent_activity"] as? JsonObject)
            ?: payload.takeIf { it.containsKey("subagents") || it.containsKey("swarm") }
            ?: return null
        return runCatching {
            AgyJson.decodeFromJsonElement<AgentActivity>(target)
        }.getOrNull()
    }

    /**
     * Extracts [SlashCommandItem] list from a `session.update` (`available_commands` /
     * `available_commands_update`) payload. Returns `null` if no command list field is present.
     */
    fun extractAvailableCommands(payload: JsonObject): List<SlashCommandItem>? {
        val arr = (payload["commands"]
            ?: payload["available_commands"]
            ?: payload["availableCommands"]) as? JsonArray
            ?: return null
        return arr.mapNotNull { elem ->
            when (elem) {
                is JsonObject -> runCatching {
                    AgyJson.decodeFromJsonElement<SlashCommandItem>(elem)
                }.getOrNull()?.takeIf { it.bareName.isNotEmpty() }
                is JsonPrimitive -> elem.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let {
                    SlashCommandItem(name = it)
                }
                else -> null
            }
        }
    }

    fun extractSessionStatusUpdate(
        payload: JsonObject,
        outerPayload: JsonObject = JsonObject(emptyMap())
    ): SessionStatusUpdate? {
        val rawStatus = payload.stringField("status") ?: outerPayload.stringField("status")
        val parked = ((payload["parked_waiting_subagents"] ?: payload["parkedWaitingSubagents"]
            ?: outerPayload["parked_waiting_subagents"] ?: outerPayload["parkedWaitingSubagents"]) as? JsonPrimitive)
            ?.booleanOrNull ?: false
        val normalizedStatus = rawStatus?.trim()?.lowercase()?.ifBlank { null }
            ?: if (parked) "idle" else return null
        return SessionStatusUpdate(
            status = normalizedStatus,
            parkedWaitingSubagents = parked
        )
    }

    internal fun extractUserMessage(payload: JsonObject): Pair<String, List<AttachmentSummary>> {
        val userMsgElem = payload["user_message"] ?: payload["userMessage"]
        if (userMsgElem is JsonPrimitive) {
            val attachments = parseAttachments(payload["attachments"])
            return userMsgElem.contentOrNull.orEmpty() to attachments
        }
        if (userMsgElem is JsonObject) {
            val text = userMsgElem.stringField("text", "content", "message").orEmpty()
            val attachments = parseAttachments(userMsgElem["attachments"] ?: payload["attachments"])
            return text to attachments
        }
        val fallbackText = payload.stringField("text", "message", "prompt").orEmpty()
        val attachments = parseAttachments(payload["attachments"])
        return fallbackText to attachments
    }

    private fun parseAttachments(element: JsonElement?): List<AttachmentSummary> {
        if (element !is JsonArray) return emptyList()
        return runCatching {
            AgyJson.decodeFromJsonElement<List<AttachmentSummary>>(element)
        }.getOrDefault(emptyList())
    }

    internal fun extractChunkText(obj: JsonObject): String? {
        obj.stringField("text", "delta")?.let { return it }
        val content = obj["content"]
        return when (content) {
            is JsonPrimitive -> content.contentOrNull
            is JsonObject -> content.stringField("text", "delta")
            is JsonArray -> content.mapNotNull { elem ->
                (elem as? JsonObject)?.stringField("text")
            }.joinToString("").ifEmpty { null }
            else -> null
        }
    }

    internal fun extractToolOutput(obj: JsonObject): String {
        val direct = obj["output"] ?: obj["rawOutput"] ?: obj["result"] ?: obj["content"]
        if (direct == null) return ""
        return when (direct) {
            is JsonPrimitive -> direct.contentOrNull.orEmpty()
            is JsonObject -> direct.stringField("text", "output", "stdout", "message")
                ?: direct.toString()
            is JsonArray -> direct.mapNotNull { elem ->
                when (elem) {
                    is JsonPrimitive -> elem.contentOrNull
                    is JsonObject -> {
                        val inner = elem["content"] as? JsonObject
                        inner?.stringField("text")
                            ?: elem.stringField("text", "output", "message")
                            ?: elem.toString()
                    }
                    else -> elem.toString()
                }
            }.joinToString("\n")
        }
    }

    internal fun mergeToolOutput(existing: String, incoming: String): String {
        if (incoming.isBlank()) return existing
        if (existing.isBlank()) return incoming
        if (incoming.startsWith(existing)) return incoming
        return if (existing.endsWith(incoming)) existing else "$existing\n$incoming"
    }

    internal fun extractPlanSteps(obj: JsonObject): List<PlanStep> {
        val arr = (obj["steps"] ?: obj["entries"] ?: obj["plan"]) as? JsonArray ?: return emptyList()
        return arr.mapIndexedNotNull { idx, elem ->
            when (elem) {
                is JsonObject -> {
                    val title = elem.stringField("title", "content", "description", "step").orEmpty()
                    if (title.isBlank()) null
                    else PlanStep(
                        id = elem.stringField("id") ?: "step_$idx",
                        title = title,
                        status = elem.stringField("status") ?: "pending"
                    )
                }
                is JsonPrimitive -> elem.contentOrNull?.takeIf { it.isNotBlank() }?.let {
                    PlanStep(id = "step_$idx", title = it, status = "pending")
                }
                else -> null
            }
        }
    }

    internal fun mergeConfigUpdate(
        current: SessionConfigOptions?,
        payload: JsonObject,
        outerPayload: JsonObject
    ): SessionConfigOptions {
        val base = current ?: SessionConfigOptions()
        val cfgElem = payload["config_options"] ?: payload["configOptions"]
            ?: outerPayload["config_options"] ?: outerPayload["configOptions"]
        val parsedConfigs: List<ConfigOption> = if (cfgElem is JsonArray) {
            runCatching {
                AgyJson.decodeFromJsonElement<List<ConfigOption>>(cfgElem)
            }.getOrDefault(base.configOptions)
        } else {
            base.configOptions
        }

        val modesElem = payload["modes"] ?: outerPayload["modes"]
        val explicitMode = payload.stringField("current_mode_id", "currentModeId", "mode")
            ?: outerPayload.stringField("current_mode_id", "currentModeId", "mode")

        val (parsedModes, parsedModeId) = parseModesElement(
            modesElement = modesElem,
            explicitCurrentModeId = explicitMode ?: base.currentModeId,
            configOptions = parsedConfigs
        )

        val effectiveModes: List<ModeOption> = parsedModes.ifEmpty { base.modes }
        return SessionConfigOptions(
            configOptions = parsedConfigs,
            modes = effectiveModes,
            currentModeId = parsedModeId ?: base.currentModeId
        )
    }

    internal fun extractTextOrJson(element: JsonElement?): String {
        if (element == null) return ""
        return when (element) {
            is JsonPrimitive -> element.contentOrNull.orEmpty()
            else -> element.toString()
        }
    }
}

private fun JsonObject.stringField(vararg keys: String): String? {
    for (key in keys) {
        val elem = this[key] ?: continue
        if (elem is JsonPrimitive) {
            val value = elem.contentOrNull
            if (!value.isNullOrBlank()) return value
        }
    }
    return null
}
