import type {
  AgentActivity,
  AttachmentSummary,
  ChatItem,
  ChatTimelineEntry,
  CheckpointInfo,
  CheckpointPhase,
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
import { hasForbiddenGeminiSegment } from '../utils/fileLinkResolver';
import { formatDurationMs, mergeContextUsage, normalizeContextUsage } from '../utils/format';
import {
  MAX_STREAM_CHUNK_GAP_MS,
  MIN_GENERATION_DURATION_MS,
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

export interface ToolCallTiming {
  startedAtMs?: number;
  completedAtMs?: number;
}

export type SemanticToolKind =
  | 'read'
  | 'edit'
  | 'write'
  | 'search'
  | 'shell'
  | 'web'
  | 'agent'
  | 'tool';

const toolTimingMap = new WeakMap<ChatItem, ToolCallTiming>();

function stampToolTiming<T extends ChatItem>(item: T, timing: ToolCallTiming): T {
  toolTimingMap.set(item, timing);
  return item;
}

export function getToolCallTiming(
  item: Extract<ChatItem, { kind: 'tool_call' }>
): ToolCallTiming {
  const stored = toolTimingMap.get(item);
  if (stored) return stored;
  const parsed = parseTimestampMs(item.timestamp);
  return parsed !== null ? { startedAtMs: parsed } : {};
}

export function getOperationGroupDurationMs(
  items: readonly ChatItem[],
  nowMs?: number
): number | null {
  let minStart = Infinity;
  let maxEnd = -Infinity;
  for (const it of items) {
    if (it.kind !== 'tool_call') continue;
    const timing = getToolCallTiming(it);
    if (timing.startedAtMs === undefined) continue;
    if (timing.startedAtMs < minStart) minStart = timing.startedAtMs;
    const end =
      timing.completedAtMs ??
      (!isTerminalToolStatus(it.status) && nowMs !== undefined ? nowMs : timing.startedAtMs);
    if (end > maxEnd) maxEnd = end;
  }
  if (!Number.isFinite(minStart) || !Number.isFinite(maxEnd) || maxEnd <= minStart) {
    return null;
  }
  return maxEnd - minStart;
}

export function classifyToolKind(toolName: string, title = ''): SemanticToolKind {
  const name = toolName.trim();
  const combined = `${name} ${title}`;
  if (/(?:run_command|command_status|send_command_input|\bcommand\b|\bshell\b|\bbash\b|\bzsh\b|\bpowershell\b|\bexec\b|\bterminal\b)/i.test(name)) {
    return 'shell';
  }
  if (/(?:edit_file|replace_file|multi_replace|apply_patch|update_file|\bedit\b|\bpatch\b)/i.test(name)) {
    return 'edit';
  }
  if (/(?:write_file|write_to_file|create_file|save_file|delete_file|remove_file|\bwrite\b)/i.test(name)) {
    return 'write';
  }
  if (/(?:grep_search|find_by_name|list_dir|list_files|\bgrep\b|\bglob\b|\bsearch\b|\bripgrep\b|\bfind\b)/i.test(name)) {
    return 'search';
  }
  if (/(?:search_web|web_search|read_url|web_fetch|\bfetch\b|\bhttp\b|\bbrowser\b)/i.test(name)) {
    return 'web';
  }
  if (/(?:invoke_subagent|run_workflow|\bsubagent\b|\bswarm|\bagent\b)/i.test(name)) {
    return 'agent';
  }
  if (/(?:read_file|view_file|open_file|\bread\b|\bcat\b)/i.test(name)) {
    return 'read';
  }
  if (/\b(?:run|exec|bash|shell)\b/i.test(combined)) return 'shell';
  return 'tool';
}

const TOOL_PATH_KEYS = [
  'Path',
  'path',
  'file_path',
  'filePath',
  'TargetFile',
  'target_file',
  'AbsolutePath',
  'absolute_path',
  'File',
  'file',
] as const;

const INLINE_PATH_RE =
  /(?:[A-Za-z]:\\|\/|\.\.?\/|[\w.-]+\/)[\w./\\-]+\.[A-Za-z0-9]{1,12}/;

function sanitizeCandidateToolPath(raw: string): string | null {
  const clean = raw.trim().replace(/^['"`(]+|['"`),:;]+$/g, '');
  if (!clean || clean.length > 260) return null;
  if (/^(?:https?|mailto|javascript|data):/i.test(clean)) return null;
  if (hasForbiddenGeminiSegment(clean)) return null;
  return clean;
}

export function extractToolFilePath(
  item: Extract<ChatItem, { kind: 'tool_call' }>
): string | null {
  const rawInput = item.inputSummary.trim();
  if (rawInput.startsWith('{')) {
    try {
      const parsed = JSON.parse(rawInput) as Record<string, unknown>;
      for (const key of TOOL_PATH_KEYS) {
        const val = parsed[key];
        if (typeof val === 'string') {
          const ok = sanitizeCandidateToolPath(val);
          if (ok) return ok;
        }
      }
    } catch {
      // Fall through to inline regex detection for non-JSON summaries.
    }
  }
  for (const source of [item.title, rawInput.split('\n')[0] ?? '']) {
    const match = INLINE_PATH_RE.exec(source);
    if (match) {
      const ok = sanitizeCandidateToolPath(match[0]);
      if (ok) return ok;
    }
  }
  return null;
}

const CHECKPOINT_PHASES: ReadonlySet<string> = new Set(['pre', 'post', 'pre_restore', 'restore']);

function parseCheckpointInfo(
  obj: Record<string, unknown> | null,
  fallbackTs: string
): CheckpointInfo | null {
  if (!obj) return null;
  const turnId = strField(obj, 'turn_id', 'turnId');
  if (!turnId) return null;
  const phase = strField(obj, 'phase') ?? '';
  return {
    turn_id: turnId,
    ref: strField(obj, 'ref') ?? '',
    commit: strField(obj, 'commit') ?? '',
    base_commit: strField(obj, 'base_commit', 'baseCommit') ?? '',
    files_changed: numField(obj, 'files_changed', 'filesChanged'),
    additions: numField(obj, 'additions'),
    deletions: numField(obj, 'deletions'),
    created_at: strField(obj, 'created_at', 'createdAt') ?? fallbackTs,
    ...(CHECKPOINT_PHASES.has(phase) ? { phase: phase as CheckpointPhase } : {}),
  };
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
  checkpoints?: CheckpointInfo[];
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
  const direct =
    obj.output ?? obj.combinedOutput ?? obj.combined_output ?? obj.rawOutput ?? obj.result ?? obj.content;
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

export function mergeConfigUpdate(
  current: SessionConfigOptions | null,
  body: Record<string, unknown>,
  outer: Record<string, unknown> = {}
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
    auto_approve_all:
      body.auto_approve_all ??
      body.autoApproveAll ??
      outer.auto_approve_all ??
      outer.autoApproveAll,
  });
  const nextAutoApprove =
    parsed.auto_approve_all !== undefined ? parsed.auto_approve_all : base.auto_approve_all;

  return {
    config_options: parsed.config_options.length > 0 ? parsed.config_options : base.config_options,
    modes: parsed.modes.length > 0 ? parsed.modes : base.modes,
    current_mode_id: parsed.current_mode_id ?? base.current_mode_id,
    ...(nextAutoApprove !== undefined ? { auto_approve_all: nextAutoApprove } : {}),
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
      const prior = toolTimingMap.get(item);
      const next: ChatItem = { ...item, status: 'completed' };
      return prior ? stampToolTiming(next, prior) : next;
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
  private currentTurnLastChunkAtMs: number | null = null;
  private currentTurnActiveGenMs = 0;
  private initialConfigSnapshot: SessionConfigOptions | null;

  latestConfig: SessionConfigOptions | null;
  latestTitle: string | null = null;
  latestContextUsage: ContextUsage | null = null;
  latestSessionMetrics: SessionMetrics | null = null;
  latestAgentActivity: AgentActivity | null = null;
  latestCommands: SlashCommandItem[] | null = null;
  latestSessionStatus: AccumulatedSessionStatus | null = null;
  latestCheckpoints: CheckpointInfo[] = [];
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
      ...(this.latestCheckpoints.length > 0 ? { checkpoints: [...this.latestCheckpoints] } : {}),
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
    this.currentTurnLastChunkAtMs = null;
    this.currentTurnActiveGenMs = 0;
    this.latestConfig = this.initialConfigSnapshot;
    this.latestTitle = null;
    this.latestContextUsage = null;
    this.latestSessionMetrics = null;
    this.latestAgentActivity = null;
    this.latestCommands = null;
    this.latestSessionStatus = null;
    this.latestCheckpoints = [];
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

  private observeTurnChunk(chunkTs: number | null) {
    if (chunkTs === null) return;
    if (this.currentTurnFirstChunkAtMs === null) {
      this.currentTurnFirstChunkAtMs = chunkTs;
    }
    if (this.currentTurnLastChunkAtMs !== null) {
      const delta = chunkTs - this.currentTurnLastChunkAtMs;
      if (delta > 0 && delta <= MAX_STREAM_CHUNK_GAP_MS) {
        this.currentTurnActiveGenMs += delta;
      }
    }
    if (this.currentTurnLastChunkAtMs === null || chunkTs > this.currentTurnLastChunkAtMs) {
      this.currentTurnLastChunkAtMs = chunkTs;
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

  private recordCheckpoint(obj: Record<string, unknown> | null, fallbackTs: string) {
    const cp = parseCheckpointInfo(obj, fallbackTs);
    if (!cp) return;
    this.latestCheckpoints = [
      cp,
      ...this.latestCheckpoints.filter((entry) => entry.turn_id !== cp.turn_id),
    ];
  }

  private settleNonTerminalToolCalls(targetStatus: ToolCallStatus, settledAtMs?: number | null) {
    if (this.unsettledToolIndices.size === 0) return;
    for (const idx of this.unsettledToolIndices) {
      const item = this.items[idx];
      if (item && item.kind === 'tool_call' && !isTerminalToolStatus(item.status)) {
        const prior = toolTimingMap.get(item) ?? {};
        const next: ChatItem = { ...item, status: targetStatus };
        this.items[idx] = stampToolTiming(next, {
          ...prior,
          ...(settledAtMs && !prior.completedAtMs ? { completedAtMs: settledAtMs } : {}),
        });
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
        const eventTsMs = parseTimestampMs(env.ts);
        this.finalizeStreamingItems();
        this.settleNonTerminalToolCalls('completed', eventTsMs);
        this.currentTurnPlanIndex = null;
        this.currentTurnStartedAtMs = eventTsMs;
        this.currentTurnFirstChunkAtMs = null;
        this.currentTurnLastChunkAtMs = null;
        this.currentTurnActiveGenMs = 0;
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
            const parsedChunkTs = parseTimestampMs(env.ts);
            this.observeTurnChunk(parsedChunkTs);
            const chunkTs = parsedChunkTs ?? Date.now();
            const last = this.items[this.items.length - 1];
            if (last && last.kind === 'agent_message' && last.isStreaming) {
              const prevLastTs = last.streamLastChunkAtMs ?? last.streamStartedAtMs ?? chunkTs;
              const deltaMs = chunkTs - prevLastTs;
              const nextActiveMs =
                (last.streamActiveDurationMs ?? 0) +
                (deltaMs > 0 && deltaMs <= MAX_STREAM_CHUNK_GAP_MS ? deltaMs : 0);
              this.items[this.items.length - 1] = {
                ...last,
                text: last.text + delta,
                streamActiveDurationMs: nextActiveMs,
                streamLastChunkAtMs: Math.max(prevLastTs, chunkTs),
              };
            } else {
              this.finalizeStreamingItems();
              this.settleNonTerminalToolCalls('completed', chunkTs);
              this.items.push({
                kind: 'agent_message',
                id: `msg_${env.seq}`,
                seq: env.seq,
                timestamp: env.ts,
                text: delta,
                isStreaming: true,
                streamStartedAtMs: chunkTs,
                streamActiveDurationMs: 0,
                streamLastChunkAtMs: chunkTs,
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
            this.observeTurnChunk(parseTimestampMs(env.ts));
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
            this.currentTurnLastChunkAtMs = null;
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

            const eventTsMs = parseTimestampMs(env.ts) ?? undefined;
            const existingIdx = this.toolIndexById.get(toolId);
            if (existingIdx !== undefined && this.items[existingIdx]?.kind === 'tool_call') {
              const existing = this.items[existingIdx];
              const priorTiming = toolTimingMap.get(existing) ?? {
                startedAtMs: parseTimestampMs(existing.timestamp) ?? undefined,
              };
              let nextStatus: ToolCallStatus = existing.status;
              if (resolvedIncoming && isTerminalToolStatus(resolvedIncoming)) {
                nextStatus = resolvedIncoming;
              } else if (!isTerminalToolStatus(existing.status) && resolvedIncoming) {
                nextStatus = resolvedIncoming;
              }
              const becameTerminal = isTerminalToolStatus(nextStatus);
              const updated: ChatItem = stampToolTiming(
                {
                  ...existing,
                  toolName: toolName || existing.toolName,
                  title: title || existing.title,
                  status: nextStatus,
                  inputSummary: inputSummary || existing.inputSummary,
                  output: mergeToolOutput(existing.output, output),
                  diffPreview: diffPreview || existing.diffPreview,
                },
                {
                  startedAtMs: priorTiming.startedAtMs ?? eventTsMs,
                  completedAtMs:
                    priorTiming.completedAtMs ?? (becameTerminal ? eventTsMs : undefined),
                }
              );
              this.items[existingIdx] = updated;
              if (becameTerminal) {
                this.unsettledToolIndices.delete(existingIdx);
              } else {
                this.unsettledToolIndices.add(existingIdx);
              }
            } else {
              this.finalizeStreamingItems();
              const initialStatus: ToolCallStatus = resolvedIncoming || 'running';
              const isInitiallyTerminal = isTerminalToolStatus(initialStatus);
              const card: ChatItem = stampToolTiming(
                {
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
                },
                {
                  startedAtMs: eventTsMs,
                  ...(isInitiallyTerminal && eventTsMs ? { completedAtMs: eventTsMs } : {}),
                }
              );
              const newIdx = this.items.length;
              this.toolIndexById.set(toolId, newIdx);
              this.items.push(card);
              if (!isInitiallyTerminal) {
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
              this.currentTurnLastChunkAtMs = null;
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

      case 'turn.checkpoint': {
        this.recordCheckpoint(payload, env.ts);
        break;
      }

      case 'turn.completed': {
        this.finalizeStreamingItems();
        const stopReason = strField(payload, 'stop_reason', 'stopReason') ?? '';
        const isCancelled = stopReason.toLowerCase() === 'cancelled' || stopReason.toLowerCase() === 'canceled';
        this.settleNonTerminalToolCalls(isCancelled ? 'cancelled' : 'completed', parseTimestampMs(env.ts));
        this.recordCheckpoint(asObj(payload.checkpoint), env.ts);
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
            this.currentTurnActiveGenMs >= MIN_GENERATION_DURATION_MS
              ? this.currentTurnActiveGenMs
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
        this.currentTurnLastChunkAtMs = null;
        this.currentTurnActiveGenMs = 0;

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
        this.settleNonTerminalToolCalls(isCancelled ? 'cancelled' : 'failed', parseTimestampMs(env.ts));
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
        this.currentTurnStartedAtMs = null;
        this.currentTurnFirstChunkAtMs = null;
        this.currentTurnLastChunkAtMs = null;
        this.currentTurnActiveGenMs = 0;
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
  const kindCounts: Partial<Record<SemanticToolKind, number>> = {};
  for (const it of items) {
    if (it.kind === 'thought_block') thoughts++;
    else if (it.kind === 'tool_call') {
      tools++;
      const kind = classifyToolKind(it.toolName, it.title);
      kindCounts[kind] = (kindCounts[kind] ?? 0) + 1;
    } else if (it.kind === 'plan_card') plans++;
  }

  const semanticLabels: [SemanticToolKind, string, string][] = [
    ['read', '1 read', 'reads'],
    ['search', '1 search', 'searches'],
    ['edit', '1 edit', 'edits'],
    ['write', '1 write', 'writes'],
    ['shell', '1 cmd', 'cmds'],
    ['web', '1 web', 'web'],
    ['agent', '1 agent', 'agents'],
  ];
  const parts: string[] = [];
  if (thoughts === 1) parts.push('Thought');
  else if (thoughts > 1) parts.push(`${thoughts} thoughts`);
  for (const [kind, singular, plural] of semanticLabels) {
    const count = kindCounts[kind] ?? 0;
    if (count === 1) parts.push(singular);
    else if (count > 1) parts.push(`${count} ${plural}`);
  }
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

  const durationMs = !isActive ? getOperationGroupDurationMs(items) : null;
  const durationSuffix = durationMs !== null && durationMs >= 100 ? ` · ${formatDurationMs(durationMs)}` : '';
  return parts.length > 0 ? `${prefix} (${parts.join(' · ')})${durationSuffix}` : `${prefix}${durationSuffix}`;
}
