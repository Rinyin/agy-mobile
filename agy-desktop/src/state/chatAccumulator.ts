import type {
  AgentActivity,
  AttachmentSummary,
  ChatItem,
  ChatTimelineEntry,
  ContextUsage,
  EventEnvelope,
  PlanStep,
  SessionConfigOptions,
  SessionMetrics,
  SessionStatus,
  SlashCommandItem,
  ToolCallStatus,
  TurnMetrics,
} from '../types/models';
import { normalizeSlashCommands, parseSessionConfigOptions } from '../api/bridgeClient';
import { mergeContextUsage, normalizeContextUsage } from '../utils/format';
import {
  accumulateSessionMetrics,
  computeTurnMetricsFromUsage,
  parseSessionMetrics,
  parseTurnMetrics,
} from '../utils/metrics';

export interface OptimisticUserMessage {
  localId: string;
  turnId: string;
  text: string;
  attachments: AttachmentSummary[];
  baselineMaxSeq: number;
  timestamp: string;
}

export interface AccumulatedSessionStatus {
  status: SessionStatus;
  parkedWaitingSubagents: boolean;
}

export interface AccumulatedSessionTimeline {
  items: ChatItem[];
  latestConfig: SessionConfigOptions | null;
  latestTitle: string | null;
  latestContextUsage: ContextUsage | null;
  latestSessionMetrics: SessionMetrics | null;
  latestAgentActivity: AgentActivity | null;
  latestCommands: SlashCommandItem[] | null;
  latestSessionStatus: AccumulatedSessionStatus | null;
}

function normalizeSessionStatusValue(raw?: string | null): SessionStatus | null {
  const s = (raw ?? '').trim().toLowerCase();
  if (s === 'idle' || s === 'running' || s === 'waiting_permission' || s === 'error') {
    return s;
  }
  return null;
}

function isSwarmWaitTool(toolName: string, title: string): boolean {
  return /\bswarm_wait\b/i.test(`${toolName} ${title}`);
}

function parseTimestampMs(iso: string | undefined | null): number | null {
  if (!iso || iso.startsWith('0001-')) return null;
  const parsed = Date.parse(iso);
  return Number.isFinite(parsed) && parsed > 0 ? parsed : null;
}

export function normalizeToolCallStatus(raw?: string | null): ToolCallStatus | '' {
  const s = (raw ?? '').trim().toLowerCase();
  if (['completed', 'complete', 'done', 'success', 'succeeded', 'ok', 'finished'].includes(s)) {
    return 'completed';
  }
  if (['failed', 'failure', 'error', 'errored', 'aborted', 'denied', 'rejected'].includes(s)) {
    return 'failed';
  }
  if (['cancelled', 'canceled'].includes(s)) {
    return 'cancelled';
  }
  if (['running', 'in_progress', 'in-progress', 'pending', 'queued', 'started', 'working'].includes(s)) {
    return 'running';
  }
  return '';
}

export function isTerminalToolStatus(status: string): boolean {
  const n = normalizeToolCallStatus(status);
  return n === 'completed' || n === 'failed' || n === 'cancelled';
}

export function isFailedToolStatus(status: string): boolean {
  const n = normalizeToolCallStatus(status);
  return n === 'failed' || n === 'cancelled';
}

function asObj(v: unknown): Record<string, unknown> | null {
  return v && typeof v === 'object' && !Array.isArray(v) ? (v as Record<string, unknown>) : null;
}

function strField(obj: Record<string, unknown> | null, ...keys: string[]): string | null {
  if (!obj) return null;
  for (const k of keys) {
    const v = obj[k];
    if (typeof v === 'string' && v.trim().length > 0) {
      return v;
    }
  }
  return null;
}

function rawStrField(obj: Record<string, unknown> | null, ...keys: string[]): string | null {
  if (!obj) return null;
  for (const k of keys) {
    const v = obj[k];
    if (typeof v === 'string' && v.length > 0) {
      return v;
    }
  }
  return null;
}

function numField(obj: Record<string, unknown> | null, ...keys: string[]): number {
  if (!obj) return 0;
  for (const k of keys) {
    const v = obj[k];
    if (typeof v === 'number' && Number.isFinite(v)) return v;
  }
  return 0;
}

function extractChunkText(obj: Record<string, unknown> | null): string | null {
  if (!obj) return null;
  const direct = rawStrField(obj, 'text', 'delta');
  if (direct !== null) return direct;
  const content = obj.content;
  if (typeof content === 'string') return content;
  if (Array.isArray(content)) {
    const joined = content
      .map((el) => {
        const o = asObj(el);
        return o ? rawStrField(o, 'text') : null;
      })
      .filter((s): s is string => s !== null)
      .join('');
    return joined.length > 0 ? joined : null;
  }
  const contentObj = asObj(content);
  if (contentObj) return rawStrField(contentObj, 'text', 'delta');
  return null;
}

function extractTextOrJson(val: unknown): string {
  if (val === null || val === undefined) return '';
  if (typeof val === 'string') return val;
  if (typeof val === 'number' || typeof val === 'boolean') return String(val);
  try {
    return JSON.stringify(val, null, 2);
  } catch {
    return String(val);
  }
}

function extractToolOutput(obj: Record<string, unknown> | null): string {
  if (!obj) return '';
  const direct = obj.output ?? obj.rawOutput ?? obj.result ?? obj.content;
  if (direct === null || direct === undefined) return '';
  if (typeof direct === 'string') return direct;
  if (Array.isArray(direct)) {
    return direct
      .map((el) => {
        if (typeof el === 'string') return el;
        const o = asObj(el);
        if (!o) return String(el);
        const inner = asObj(o.content);
        return (
          rawStrField(inner, 'text') ??
          rawStrField(o, 'text', 'output', 'message') ??
          extractTextOrJson(o)
        );
      })
      .join('\n');
  }
  const o = asObj(direct);
  if (o) {
    return rawStrField(o, 'text', 'output', 'stdout', 'message') ?? extractTextOrJson(o);
  }
  return String(direct);
}

function hasMeaningfulToolOutput(output: string): boolean {
  const t = output.trim();
  return t.length > 0 && t !== '{}' && t !== '[]' && t !== '"{}"' && t !== '"[]"' && t !== 'null';
}

function mergeToolOutput(existing: string, incoming: string): string {
  if (!incoming.trim()) return existing;
  if (!existing.trim()) return incoming;
  if (incoming.startsWith(existing)) return incoming;
  return existing.endsWith(incoming) ? existing : `${existing}\n${incoming}`;
}

function parseAttachments(val: unknown): AttachmentSummary[] {
  if (!Array.isArray(val)) return [];
  return val
    .map((item) => asObj(item))
    .filter((o): o is Record<string, unknown> => o !== null)
    .map((o) => ({
      attachment_id: String(o.attachment_id ?? o.attachmentId ?? o.id ?? ''),
      kind: String(o.kind ?? 'file'),
      filename: String(o.filename ?? ''),
      mime_type: String(o.mime_type ?? o.mimeType ?? ''),
      size: Number(o.size ?? o.size_bytes ?? o.sizeBytes ?? 0),
    }));
}

function extractUserMessage(payload: Record<string, unknown>): {
  text: string;
  attachments: AttachmentSummary[];
} {
  const userMsg = payload.user_message ?? payload.userMessage;
  if (typeof userMsg === 'string') {
    return { text: userMsg, attachments: parseAttachments(payload.attachments) };
  }
  const userObj = asObj(userMsg);
  if (userObj) {
    return {
      text: rawStrField(userObj, 'text', 'content', 'message') ?? '',
      attachments: parseAttachments(userObj.attachments ?? payload.attachments),
    };
  }
  return {
    text: rawStrField(payload, 'text', 'message', 'prompt') ?? '',
    attachments: parseAttachments(payload.attachments),
  };
}

function extractPlanSteps(obj: Record<string, unknown> | null): PlanStep[] {
  if (!obj) return [];
  const arr = obj.steps ?? obj.entries ?? obj.plan;
  if (!Array.isArray(arr)) return [];
  const out: PlanStep[] = [];
  arr.forEach((el, idx) => {
    if (typeof el === 'string' && el.trim()) {
      out.push({ id: `step_${idx}`, title: el.trim(), status: 'pending' });
    } else {
      const o = asObj(el);
      if (!o) return;
      const title = strField(o, 'title', 'content', 'description', 'step');
      if (!title) return;
      out.push({
        id: strField(o, 'id') ?? `step_${idx}`,
        title,
        status: strField(o, 'status') ?? 'pending',
      });
    }
  });
  return out;
}

function parseSingleContextUsage(obj: Record<string, unknown> | null, fallbackTs: string): ContextUsage | null {
  if (!obj) return null;
  const used = numField(obj, 'used_tokens', 'usedTokens', 'used');
  const winSize = numField(obj, 'context_window_size', 'contextWindowSize', 'size');
  const rawWin = numField(obj, 'raw_context_window_size', 'rawContextWindowSize');
  const pct = numField(obj, 'usage_percent', 'usagePercent');
  const input = numField(obj, 'input_tokens', 'inputTokens');
  const output = numField(obj, 'output_tokens', 'outputTokens');
  const cachedRead = numField(obj, 'cached_read_tokens', 'cachedReadTokens');
  const cachedWrite = numField(obj, 'cached_write_tokens', 'cachedWriteTokens');
  const thought = numField(obj, 'thought_tokens', 'thoughtTokens');
  const total = numField(obj, 'total_tokens', 'totalTokens');

  const hasData =
    used > 0 ||
    winSize > 0 ||
    pct > 0 ||
    input > 0 ||
    output > 0 ||
    cachedRead > 0 ||
    cachedWrite > 0 ||
    thought > 0 ||
    total > 0;
  if (!hasData) return null;

  return normalizeContextUsage({
    used_tokens: used,
    context_window_size: winSize,
    raw_context_window_size: rawWin,
    usage_percent: pct,
    input_tokens: input,
    output_tokens: output,
    cached_read_tokens: cachedRead,
    cached_write_tokens: cachedWrite,
    thought_tokens: thought,
    total_tokens: total,
    updated_at: strField(obj, 'updated_at', 'updatedAt') ?? fallbackTs,
  });
}

export function extractContextUsage(
  payload: Record<string, unknown> | null,
  fallbackTs = ''
): ContextUsage | null {
  if (!payload) return null;
  const nested = asObj(payload.usage ?? payload.context_usage ?? payload.contextUsage);
  const nestedParsed = parseSingleContextUsage(nested, fallbackTs);
  const topParsed = parseSingleContextUsage(payload, fallbackTs);
  if (nestedParsed && topParsed) return mergeContextUsage(topParsed, nestedParsed);
  return nestedParsed ?? topParsed;
}

export function extractAgentActivity(payload: Record<string, unknown> | null): AgentActivity | null {
  if (!payload) return null;
  const target =
    asObj(payload.activity ?? payload.agent_activity) ??
    ('subagents' in payload || 'swarm' in payload ? payload : null);
  if (!target) return null;
  return {
    subagents: Array.isArray(target.subagents) ? (target.subagents as AgentActivity['subagents']) : [],
    swarm: (target.swarm as AgentActivity['swarm']) ?? null,
    updated_at: strField(target, 'updated_at', 'updatedAt') ?? '',
  };
}

function mergeConfigUpdate(
  current: SessionConfigOptions | null,
  body: Record<string, unknown>,
  outer: Record<string, unknown>
): SessionConfigOptions {
  const base: SessionConfigOptions = current ?? {
    config_options: [],
    modes: [],
    current_mode_id: null,
  };
  const parsed = parseSessionConfigOptions({
    config_options:
      body.config_options ?? body.configOptions ?? outer.config_options ?? outer.configOptions,
    modes: body.modes ?? outer.modes,
    current_mode_id:
      strField(body, 'current_mode_id', 'currentModeId', 'mode') ??
      strField(outer, 'current_mode_id', 'currentModeId', 'mode') ??
      base.current_mode_id,
  });

  return {
    config_options: parsed.config_options.length > 0 ? parsed.config_options : base.config_options,
    modes: parsed.modes.length > 0 ? parsed.modes : base.modes,
    current_mode_id: parsed.current_mode_id ?? base.current_mode_id,
  };
}

export function reconcileItemsForIdle(items: ChatItem[]): ChatItem[] {
  let needsChange = false;
  for (const item of items) {
    if (item.kind === 'tool_call' && !isTerminalToolStatus(item.status)) {
      needsChange = true;
      break;
    }
    if ((item.kind === 'agent_message' || item.kind === 'thought_block') && item.isStreaming) {
      needsChange = true;
      break;
    }
  }
  if (!needsChange) return items;
  return items.map((item) => {
    if (item.kind === 'tool_call' && !isTerminalToolStatus(item.status)) {
      return { ...item, status: 'completed' };
    }
    if ((item.kind === 'agent_message' || item.kind === 'thought_block') && item.isStreaming) {
      return { ...item, isStreaming: false };
    }
    return item;
  });
}

/**
 * Incremental O(1)-per-chunk chat event accumulator (full parity with Android IncrementalChatAccumulator).
 */
export class IncrementalChatAccumulator {
  private rawBySeq = new Map<number, EventEnvelope>();
  private zeroSeqEvents: EventEnvelope[] = [];
  private maxSeq = 0;

  private items: ChatItem[] = [];
  private toolIndexById = new Map<string, number>();
  private unsettledToolIndices = new Set<number>();
  private currentTurnPlanIndex: number | null = null;
  private currentTurnStartedAtMs: number | null = null;
  private currentTurnFirstChunkAtMs: number | null = null;
  private initialConfigSnapshot: SessionConfigOptions | null;

  latestConfig: SessionConfigOptions | null;
  latestTitle: string | null = null;
  latestContextUsage: ContextUsage | null = null;
  latestSessionMetrics: SessionMetrics | null = null;
  latestAgentActivity: AgentActivity | null = null;
  latestCommands: SlashCommandItem[] | null = null;
  latestSessionStatus: AccumulatedSessionStatus | null = null;
  hasRewindUsage = false;
  hasRewindMetrics = false;

  constructor(initialConfig: SessionConfigOptions | null = null) {
    this.initialConfigSnapshot = initialConfig;
    this.latestConfig = initialConfig;
  }

  currentMaxSeq(): number {
    return this.maxSeq;
  }

  getOrderedEvents(): EventEnvelope[] {
    return [
      ...Array.from(this.rawBySeq.values()).sort((a, b) => a.seq - b.seq),
      ...this.zeroSeqEvents,
    ];
  }

  reset(events: EventEnvelope[], initialConfig: SessionConfigOptions | null = this.initialConfigSnapshot) {
    this.initialConfigSnapshot = initialConfig;
    this.rawBySeq.clear();
    this.zeroSeqEvents = [];
    this.maxSeq = 0;
    for (const ev of events) {
      if (ev.seq > 0) {
        this.rawBySeq.set(ev.seq, ev);
        if (ev.seq > this.maxSeq) this.maxSeq = ev.seq;
      } else {
        this.zeroSeqEvents.push(ev);
      }
    }
    this.rebuildFromRaw();
  }

  replaceHistory(
    events: EventEnvelope[],
    initialConfig: SessionConfigOptions | null,
    liveAfterSeq: number
  ) {
    const historySeqs = new Set(events.map((event) => event.seq));
    const live = [...this.rawBySeq.values()].filter(
      (event) => event.seq > liveAfterSeq && !historySeqs.has(event.seq)
    );
    this.reset([...events, ...live], initialConfig);
  }

  append(env: EventEnvelope): boolean {
    if (env.seq > 0) {
      if (this.rawBySeq.has(env.seq)) return false;
      this.rawBySeq.set(env.seq, env);
      if (env.seq > this.maxSeq) {
        this.maxSeq = env.seq;
        this.applySingleEvent(env);
      } else {
        this.rebuildFromRaw();
      }
      return true;
    }
    this.zeroSeqEvents.push(env);
    this.applySingleEvent(env);
    return true;
  }

  appendAll(events: EventEnvelope[]): boolean {
    if (events.length === 0) return false;
    let changed = false;
    let needsRebuild = false;
    for (const ev of events) {
      if (ev.seq > 0) {
        if (this.rawBySeq.has(ev.seq)) continue;
        this.rawBySeq.set(ev.seq, ev);
        changed = true;
        if (ev.seq > this.maxSeq && !needsRebuild) {
          this.maxSeq = ev.seq;
          this.applySingleEvent(ev);
        } else {
          if (ev.seq > this.maxSeq) this.maxSeq = ev.seq;
          needsRebuild = true;
        }
      } else {
        this.zeroSeqEvents.push(ev);
        changed = true;
        if (!needsRebuild) {
          this.applySingleEvent(ev);
        }
      }
    }
    if (needsRebuild) {
      this.rebuildFromRaw();
    }
    return changed;
  }

  snapshot(
    optimisticMessages: OptimisticUserMessage[] = [],
    settleNonTerminal = false
  ): AccumulatedSessionTimeline {
    const rawBase = settleNonTerminal ? reconcileItemsForIdle(this.items) : [...this.items];
    let baseItems = rawBase;
    if (optimisticMessages.length > 0) {
      baseItems = [...rawBase];
      optimisticMessages.forEach((opt, idx) => {
        if (!this.isConfirmedByServer(opt)) {
          baseItems.push({
            kind: 'user_message',
            id: `opt_${opt.localId}`,
            seq: Number.MAX_SAFE_INTEGER - (optimisticMessages.length - idx),
            timestamp: opt.timestamp,
            turnId: opt.turnId,
            text: opt.text,
            attachments: opt.attachments,
          });
        }
      });
    }
    return {
      items: baseItems,
      latestConfig: this.latestConfig,
      latestTitle: this.latestTitle,
      latestContextUsage: this.latestContextUsage,
      latestSessionMetrics: this.latestSessionMetrics,
      latestAgentActivity: this.latestAgentActivity,
      latestCommands: this.latestCommands,
      latestSessionStatus: this.latestSessionStatus,
    };
  }

  isConfirmedByServer(opt: OptimisticUserMessage): boolean {
    const optNorm = opt.text.trim();
    for (let i = this.items.length - 1; i >= 0; i--) {
      const item = this.items[i];
      if (item.kind !== 'user_message') continue;
      if (opt.turnId && item.turnId === opt.turnId) return true;
      if (item.seq > opt.baselineMaxSeq && item.text.trim() === optNorm) return true;
    }
    return false;
  }

  private rebuildFromRaw() {
    this.items = [];
    this.toolIndexById.clear();
    this.unsettledToolIndices.clear();
    this.currentTurnPlanIndex = null;
    this.currentTurnStartedAtMs = null;
    this.currentTurnFirstChunkAtMs = null;
    this.latestConfig = this.initialConfigSnapshot;
    this.latestTitle = null;
    this.latestContextUsage = null;
    this.latestSessionMetrics = null;
    this.latestAgentActivity = null;
    this.latestCommands = null;
    this.latestSessionStatus = null;
    this.hasRewindUsage = false;
    this.hasRewindMetrics = false;

    const ordered = Array.from(this.rawBySeq.values()).sort((a, b) => a.seq - b.seq);
    for (const ev of ordered) {
      this.applySingleEvent(ev);
    }
    for (const ev of this.zeroSeqEvents) {
      this.applySingleEvent(ev);
    }
  }

  private finalizeStreamingItems() {
    for (let i = 0; i < this.items.length; i++) {
      const item = this.items[i];
      if ((item.kind === 'agent_message' || item.kind === 'thought_block') && item.isStreaming) {
        this.items[i] = { ...item, isStreaming: false };
      }
    }
  }

  private settleNonTerminalToolCalls(targetStatus: ToolCallStatus) {
    if (this.unsettledToolIndices.size === 0) return;
    for (const idx of this.unsettledToolIndices) {
      const item = this.items[idx];
      if (item && item.kind === 'tool_call' && !isTerminalToolStatus(item.status)) {
        this.items[idx] = { ...item, status: targetStatus };
      }
    }
    this.unsettledToolIndices.clear();
  }

  private applySingleEvent(env: EventEnvelope) {
    const payload = asObj(env.payload) ?? {};

    switch (env.type) {
      case 'session.rewound': {
        this.latestSessionStatus = { status: 'idle', parkedWaitingSubagents: false };
        if ('usage' in payload) {
          this.latestContextUsage = extractContextUsage(payload, env.ts);
          this.hasRewindUsage = true;
        }
        if ('session_metrics' in payload) {
          this.latestSessionMetrics = parseSessionMetrics(payload.session_metrics);
          this.hasRewindMetrics = true;
        }
        break;
      }

      case 'turn.started': {
        this.finalizeStreamingItems();
        this.settleNonTerminalToolCalls('completed');
        this.currentTurnPlanIndex = null;
        this.currentTurnStartedAtMs = parseTimestampMs(env.ts) ?? Date.now();
        this.currentTurnFirstChunkAtMs = null;
        this.latestSessionStatus = { status: 'running', parkedWaitingSubagents: false };
        const turnId = strField(payload, 'turn_id', 'turnId') ?? '';
        const { text, attachments } = extractUserMessage(payload);
        if (text.trim() || attachments.length > 0) {
          this.items.push({
            kind: 'user_message',
            id: `user_${turnId || env.seq}`,
            seq: env.seq,
            timestamp: env.ts,
            turnId,
            text,
            attachments,
          });
        }
        break;
      }

      case 'session.update': {
        const body = asObj(payload.update) ?? payload;
        const rawKind = (
          strField(payload, 'kind', 'sessionUpdate', 'session_update') ??
          strField(body, 'kind', 'sessionUpdate', 'session_update') ??
          ''
        ).toLowerCase();

        switch (rawKind) {
          case 'user_message_chunk': {
            const delta = extractChunkText(body) ?? extractChunkText(payload) ?? '';
            if (!delta) break;
            const last = this.items[this.items.length - 1];
            if (last && last.kind === 'user_message' && !last.turnId) {
              this.items[this.items.length - 1] = { ...last, text: last.text + delta };
            } else if (last && last.kind === 'user_message' && last.turnId) {
              const trimmed = delta.trim();
              if (trimmed && !last.text.includes(trimmed)) {
                this.items.push({
                  kind: 'user_message',
                  id: `user_chunk_${env.seq}`,
                  seq: env.seq,
                  timestamp: env.ts,
                  turnId: '',
                  text: delta,
                  attachments: [],
                });
              }
            } else {
              this.finalizeStreamingItems();
              this.settleNonTerminalToolCalls('completed');
              this.currentTurnPlanIndex = null;
              this.items.push({
                kind: 'user_message',
                id: `user_chunk_${env.seq}`,
                seq: env.seq,
                timestamp: env.ts,
                turnId: '',
                text: delta,
                attachments: [],
              });
            }
            break;
          }

          case 'message_chunk':
          case 'agent_message_chunk': {
            const delta = extractChunkText(body) ?? extractChunkText(payload) ?? '';
            if (!delta) break;
            if (this.latestSessionStatus?.parkedWaitingSubagents) {
              this.latestSessionStatus = { status: 'running', parkedWaitingSubagents: false };
            }
            const chunkTs = parseTimestampMs(env.ts) ?? Date.now();
            if (this.currentTurnFirstChunkAtMs === null) {
              this.currentTurnFirstChunkAtMs = chunkTs;
            }
            const last = this.items[this.items.length - 1];
            if (last && last.kind === 'agent_message' && last.isStreaming) {
              this.items[this.items.length - 1] = { ...last, text: last.text + delta };
            } else {
              this.finalizeStreamingItems();
              this.settleNonTerminalToolCalls('completed');
              this.items.push({
                kind: 'agent_message',
                id: `msg_${env.seq}`,
                seq: env.seq,
                timestamp: env.ts,
                text: delta,
                isStreaming: true,
                streamStartedAtMs: chunkTs,
              });
            }
            break;
          }

          case 'thought_chunk':
          case 'agent_thought_chunk': {
            const delta = extractChunkText(body) ?? extractChunkText(payload) ?? '';
            if (!delta) break;
            if (this.latestSessionStatus?.parkedWaitingSubagents) {
              this.latestSessionStatus = { status: 'running', parkedWaitingSubagents: false };
            }
            if (this.currentTurnFirstChunkAtMs === null) {
              this.currentTurnFirstChunkAtMs = parseTimestampMs(env.ts) ?? Date.now();
            }
            const last = this.items[this.items.length - 1];
            if (last && last.kind === 'thought_block' && last.isStreaming) {
              this.items[this.items.length - 1] = { ...last, text: last.text + delta };
            } else {
              this.finalizeStreamingItems();
              this.settleNonTerminalToolCalls('completed');
              this.items.push({
                kind: 'thought_block',
                id: `thought_${env.seq}`,
                seq: env.seq,
                timestamp: env.ts,
                text: delta,
                isStreaming: true,
              });
            }
            break;
          }

          case 'tool_call':
          case 'tool_call_update': {
            const toolId =
              strField(body, 'tool_call_id', 'toolCallId', 'call_id', 'callId', 'id') ??
              strField(payload, 'tool_call_id', 'toolCallId', 'call_id', 'callId', 'id') ??
              `tool_${env.seq}`;
            const rawBodyKind = strField(body, 'kind');
            const fallbackKind =
              rawBodyKind &&
              rawBodyKind.toLowerCase() !== 'tool_call' &&
              rawBodyKind.toLowerCase() !== 'tool_call_update'
                ? rawBodyKind
                : '';
            const toolName =
              strField(body, 'tool_name', 'toolName', 'name', 'tool') ??
              strField(payload, 'tool_name', 'toolName', 'name', 'tool') ??
              fallbackKind;
            const title = strField(body, 'title') ?? strField(payload, 'title') ?? '';
            const inputSummary = extractTextOrJson(
              body.input_summary ??
                body.inputSummary ??
                body.rawInput ??
                body.arguments ??
                body.input ??
                payload.input_summary ??
                payload.inputSummary
            );
            const output = extractToolOutput(body) || extractToolOutput(payload);
            const rawStatus = strField(body, 'status') ?? strField(payload, 'status') ?? '';
            const normalizedIncoming = normalizeToolCallStatus(rawStatus);
            const meaningful = hasMeaningfulToolOutput(output);
            const isSwarmWait = isSwarmWaitTool(toolName, title);
            const swarmWaitParked =
              isSwarmWait && (/waiting for a message/i.test(output) || normalizedIncoming === 'completed');

            let resolvedIncoming: ToolCallStatus | '' = '';
            if (swarmWaitParked) {
              resolvedIncoming = 'completed';
            } else if (normalizedIncoming && isTerminalToolStatus(normalizedIncoming)) {
              resolvedIncoming = normalizedIncoming;
            } else if (rawKind === 'tool_call_update' && meaningful) {
              resolvedIncoming = 'completed';
            } else if (!rawStatus && meaningful) {
              resolvedIncoming = 'completed';
            } else if (normalizedIncoming) {
              resolvedIncoming = normalizedIncoming;
            } else if (rawKind === 'tool_call') {
              resolvedIncoming = 'running';
            }

            if (swarmWaitParked) {
              this.finalizeStreamingItems();
              this.settleNonTerminalToolCalls('completed');
              this.latestSessionStatus = { status: 'idle', parkedWaitingSubagents: true };
            } else if (!isSwarmWait && this.latestSessionStatus?.parkedWaitingSubagents) {
              this.latestSessionStatus = { status: 'running', parkedWaitingSubagents: false };
            }

            const diffPreview =
              strField(body, 'diff_preview', 'diffPreview', 'diff') ??
              strField(payload, 'diff_preview', 'diffPreview') ??
              null;

            const existingIdx = this.toolIndexById.get(toolId);
            if (existingIdx !== undefined && this.items[existingIdx]?.kind === 'tool_call') {
              const existing = this.items[existingIdx];
              let nextStatus: ToolCallStatus = existing.status;
              if (resolvedIncoming && isTerminalToolStatus(resolvedIncoming)) {
                nextStatus = resolvedIncoming;
              } else if (!isTerminalToolStatus(existing.status) && resolvedIncoming) {
                nextStatus = resolvedIncoming;
              }
              const updated: ChatItem = {
                ...existing,
                toolName: toolName || existing.toolName,
                title: title || existing.title,
                status: nextStatus,
                inputSummary: inputSummary || existing.inputSummary,
                output: mergeToolOutput(existing.output, output),
                diffPreview: diffPreview || existing.diffPreview,
              };
              this.items[existingIdx] = updated;
              if (isTerminalToolStatus(nextStatus)) {
                this.unsettledToolIndices.delete(existingIdx);
              } else {
                this.unsettledToolIndices.add(existingIdx);
              }
            } else {
              this.finalizeStreamingItems();
              const initialStatus: ToolCallStatus = resolvedIncoming || 'running';
              const card: ChatItem = {
                kind: 'tool_call',
                id: `tool_${toolId}`,
                seq: env.seq,
                timestamp: env.ts,
                toolCallId: toolId,
                toolName: toolName || title || 'Tool',
                title: title || toolName,
                status: initialStatus,
                inputSummary,
                output,
                diffPreview,
              };
              const newIdx = this.items.length;
              this.toolIndexById.set(toolId, newIdx);
              this.items.push(card);
              if (!isTerminalToolStatus(initialStatus)) {
                this.unsettledToolIndices.add(newIdx);
              }
            }
            break;
          }

          case 'plan': {
            const steps = extractPlanSteps(body);
            const finalSteps = steps.length > 0 ? steps : extractPlanSteps(payload);
            if (finalSteps.length > 0) {
              const idx = this.currentTurnPlanIndex;
              if (idx !== null && this.items[idx]?.kind === 'plan_card') {
                this.items[idx] = {
                  ...this.items[idx],
                  steps: finalSteps,
                  timestamp: env.ts,
                };
              } else {
                this.finalizeStreamingItems();
                this.currentTurnPlanIndex = this.items.length;
                this.items.push({
                  kind: 'plan_card',
                  id: `plan_${env.seq}`,
                  seq: env.seq,
                  timestamp: env.ts,
                  steps: finalSteps,
                });
              }
            }
            break;
          }

          case 'diff': {
            const path = strField(body, 'path', 'file', 'filename') ?? strField(payload, 'path', 'file') ?? '';
            const diff =
              strField(body, 'unified_diff', 'unifiedDiff', 'diff', 'patch') ??
              strField(payload, 'unified_diff', 'unifiedDiff', 'diff', 'patch') ??
              '';
            if (diff) {
              this.finalizeStreamingItems();
              this.items.push({
                kind: 'diff_snippet',
                id: `diff_${env.seq}`,
                seq: env.seq,
                timestamp: env.ts,
                path,
                unifiedDiff: diff,
              });
            }
            break;
          }

          case 'config_update':
          case 'config_option_update':
          case 'current_mode_update': {
            this.latestConfig = mergeConfigUpdate(this.latestConfig, body, payload);
            break;
          }

          case 'session_info_update': {
            const title = strField(body, 'title') ?? strField(payload, 'title');
            if (title) this.latestTitle = title;
            break;
          }

          case 'usage_update': {
            const parsed =
              extractContextUsage(body, env.ts) ?? extractContextUsage(payload, env.ts);
            if (parsed) {
              this.latestContextUsage = mergeContextUsage(this.latestContextUsage, parsed);
            }
            break;
          }

          case 'agent_activity_update': {
            const parsed = extractAgentActivity(body) ?? extractAgentActivity(payload);
            if (parsed) this.latestAgentActivity = parsed;
            break;
          }

          case 'session_status': {
            const parsedStatus =
              normalizeSessionStatusValue(strField(body, 'status')) ??
              normalizeSessionStatusValue(strField(payload, 'status'));
            const parked = Boolean(
              body.parked_waiting_subagents ??
                payload.parked_waiting_subagents ??
                body.parkedWaitingSubagents ??
                payload.parkedWaitingSubagents
            );
            const nextStatus: SessionStatus = parsedStatus ?? (parked ? 'idle' : 'running');
            this.latestSessionStatus = { status: nextStatus, parkedWaitingSubagents: parked };
            if (nextStatus === 'idle' || parked) {
              this.finalizeStreamingItems();
              this.settleNonTerminalToolCalls('completed');
            }
            break;
          }

          case 'available_commands':
          case 'available_commands_update': {
            const cmds = normalizeSlashCommands(
              body.commands ?? body.available_commands ?? payload.commands ?? payload.available_commands
            );
            if (cmds.length > 0) {
              this.latestCommands = cmds;
            }
            break;
          }
        }
        break;
      }

      case 'turn.completed': {
        this.finalizeStreamingItems();
        const stopReason = strField(payload, 'stop_reason', 'stopReason') ?? '';
        const isCancelled = stopReason.toLowerCase() === 'cancelled' || stopReason.toLowerCase() === 'canceled';
        this.settleNonTerminalToolCalls(isCancelled ? 'cancelled' : 'completed');
        this.latestSessionStatus = { status: 'idle', parkedWaitingSubagents: false };
        const usage = extractContextUsage(payload, env.ts);
        if (usage) {
          this.latestContextUsage = mergeContextUsage(this.latestContextUsage, usage);
        }

        // Parse authoritative turn_metrics & session_metrics (#61), falling back gracefully
        // to usage-derived cache/TPS calculation on older bridges.
        let turnMetrics: TurnMetrics | null = parseTurnMetrics(
          payload.turn_metrics ?? payload.turnMetrics
        );
        if (!turnMetrics && usage) {
          const completedTs = parseTimestampMs(env.ts);
          const durationMs =
            completedTs && this.currentTurnStartedAtMs && completedTs > this.currentTurnStartedAtMs
              ? completedTs - this.currentTurnStartedAtMs
              : 0;
          const ttftMs =
            this.currentTurnFirstChunkAtMs &&
            this.currentTurnStartedAtMs &&
            this.currentTurnFirstChunkAtMs >= this.currentTurnStartedAtMs
              ? this.currentTurnFirstChunkAtMs - this.currentTurnStartedAtMs
              : 0;
          const generationMs =
            completedTs &&
            this.currentTurnFirstChunkAtMs &&
            completedTs > this.currentTurnFirstChunkAtMs
              ? completedTs - this.currentTurnFirstChunkAtMs
              : durationMs > ttftMs
                ? durationMs - ttftMs
                : 0;
          turnMetrics = computeTurnMetricsFromUsage(usage, {
            duration_ms: durationMs,
            ttft_ms: ttftMs,
            generation_ms: generationMs,
          });
        }

        if (turnMetrics) {
          // Attach per-turn metrics to the turn's final agent_message
          for (let i = this.items.length - 1; i >= 0; i--) {
            const it = this.items[i];
            if (it.kind === 'user_message') break;
            if (it.kind === 'agent_message') {
              this.items[i] = { ...it, turnMetrics };
              break;
            }
          }
        }

        const parsedSessionMetrics = parseSessionMetrics(
          payload.session_metrics ?? payload.sessionMetrics
        );
        if (parsedSessionMetrics) {
          this.latestSessionMetrics = parsedSessionMetrics;
        } else if (turnMetrics) {
          this.latestSessionMetrics = accumulateSessionMetrics(
            this.latestSessionMetrics,
            turnMetrics
          );
        }

        this.currentTurnStartedAtMs = null;
        this.currentTurnFirstChunkAtMs = null;

        if (isCancelled) {
          this.items.push({
            kind: 'system_notice',
            id: `cancel_${env.seq}`,
            seq: env.seq,
            timestamp: env.ts,
            message: 'Generation stopped.',
          });
        }
        break;
      }

      case 'turn.failed': {
        this.finalizeStreamingItems();
        const errorCode = strField(payload, 'error_code', 'errorCode', 'code') ?? '';
        const message =
          strField(payload, 'message', 'error') ?? `Execution failed (${errorCode || 'unknown'})`;
        const isCancelled =
          errorCode.toLowerCase() === 'cancelled' ||
          errorCode.toLowerCase() === 'canceled' ||
          message.toLowerCase().includes('cancel');
        this.settleNonTerminalToolCalls(isCancelled ? 'cancelled' : 'failed');
        this.latestSessionStatus = {
          status: isCancelled ? 'idle' : 'error',
          parkedWaitingSubagents: false,
        };
        this.items.push({
          kind: 'error_notice',
          id: `err_${env.seq}`,
          seq: env.seq,
          timestamp: env.ts,
          errorCode,
          message,
        });
        break;
      }
    }
  }
}

export function accumulateChatEvents(
  events: EventEnvelope[],
  initialConfig: SessionConfigOptions | null = null,
  optimisticMessages: OptimisticUserMessage[] = [],
  settleNonTerminal = false
): AccumulatedSessionTimeline {
  const acc = new IncrementalChatAccumulator(initialConfig);
  acc.reset(events, initialConfig);
  return acc.snapshot(optimisticMessages, settleNonTerminal);
}

function isOperationItem(item: ChatItem): boolean {
  return item.kind === 'thought_block' || item.kind === 'tool_call' || item.kind === 'plan_card';
}

function groupHasSwarmWait(items: ChatItem[]): boolean {
  return items.some(
    (it) => it.kind === 'tool_call' && isSwarmWaitTool(it.toolName, it.title)
  );
}

/**
 * Pure O(N) transform folding consecutive operation items (thinking + tool calls + plan)
 * into calm collapsible Operation Groups (Codex/OpenCode/Antigravity parity).
 */
export function buildChatTimelineEntries(
  items: ChatItem[],
  isSessionActive: boolean,
  isSessionParked = false
): ChatTimelineEntry[] {
  if (items.length === 0) return [];
  const result: ChatTimelineEntry[] = [];
  let i = 0;

  while (i < items.length) {
    const current = items[i];
    if (!isOperationItem(current)) {
      result.push({ type: 'single', stableKey: current.id, item: current });
      i++;
      continue;
    }

    const start = i;
    while (i < items.length && isOperationItem(items[i])) {
      i++;
    }
    const groupItems = items.slice(start, i);
    const isTrailing = i === items.length;
    const isActiveGroup = isSessionActive && isTrailing;
    const isParkedGroup =
      !isSessionActive && isTrailing && (isSessionParked || groupHasSwarmWait(groupItems));

    if (
      groupItems.length >= 2 ||
      (!isActiveGroup && groupItems[0].kind === 'plan_card') ||
      isParkedGroup
    ) {
      const groupId = `opgroup_${groupItems[0].id}`;
      result.push({
        type: 'operation_group',
        stableKey: groupId,
        groupId,
        items: groupItems,
        isActive: isActiveGroup,
        ...(isParkedGroup ? { isParked: true } : {}),
      });
    } else {
      result.push({ type: 'single', stableKey: groupItems[0].id, item: groupItems[0] });
    }
  }
  return result;
}

export function formatOperationSummary(
  items: ChatItem[],
  isActive: boolean,
  hasFailure: boolean,
  isParked = false
): string {
  if (items.length === 1 && items[0].kind === 'plan_card') {
    const total = items[0].steps.length;
    const done = items[0].steps.filter((s) =>
      ['completed', 'done', 'finished', 'success'].includes(s.status.trim().toLowerCase())
    ).length;
    return total > 0 ? `Completed plan (${done}/${total})` : 'Completed plan';
  }

  let thoughts = 0;
  let tools = 0;
  let plans = 0;
  for (const it of items) {
    if (it.kind === 'thought_block') thoughts++;
    else if (it.kind === 'tool_call') tools++;
    else if (it.kind === 'plan_card') plans++;
  }

  const parts: string[] = [];
  if (thoughts === 1) parts.push('Thought');
  else if (thoughts > 1) parts.push(`${thoughts} thoughts`);
  if (tools === 1) parts.push('1 tool call');
  else if (tools > 1) parts.push(`${tools} tool calls`);
  if (plans > 0) parts.push('plan');

  const prefix = isActive
    ? `Working through ${items.length} steps`
    : isParked
      ? `等待子代理响应 · ${items.length} steps`
      : hasFailure
        ? `Ran ${items.length} steps · with errors`
        : `Explored ${items.length} steps`;

  return parts.length > 0 ? `${prefix} (${parts.join(' · ')})` : prefix;
}
