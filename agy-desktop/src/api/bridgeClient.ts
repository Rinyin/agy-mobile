import type {
  AddMcpServerRequest,
  AgentActivity,
  AgentListResponse,
  AttachmentSummary,
  BtwResponse,
  CancelTurnRequest,
  CancelTurnResponse,
  CheckpointDiffResponse,
  CheckpointListResponse,
  CheckpointRestoreResponse,
  ConfigOption,
  CreateWorktreeRequest,
  DeleteWorktreeResponse,
  DiagnosticsSnapshot,
  EventEnvelope,
  FileContentResponse,
  FileTreeResponse,
  ForkSessionRequest,
  ForkSessionResponse,
  GitBranchesResponse,
  GitCheckoutRequest,
  GitCheckoutResponse,
  GitCommitRequest,
  GitCommitResponse,
  GitDiffResponse,
  GitDiscardRequest,
  GitDiscardResponse,
  GitLogEntry,
  GitShowResponse,
  GitStageRequest,
  GitStatusResponse,
  McpListResponse,
  ModeOption,
  PairingInfo,
  PairingRotateResponse,
  PatchSessionConfigRequest,
  PatchSessionMetaRequest,
  PendingPermission,
  PermissionOption,
  PluginListResponse,
  ProjectFilesResponse,
  ProjectSummary,
  PromptMode,
  ProxyStatus,
  QueuedPromptItem,
  QuotaSnapshot,
  RewindSessionRequest,
  RewindSessionResponse,
  ServerInfo,
  SessionBranchesResponse,
  SessionConfigOptions,
  SessionReadResponse,
  SessionSearchResponse,
  SessionSummary,
  SlashCommandItem,
  SystemPermissionsStatus,
  UpdateProxyRequest,
  WorktreeInfo,
  WorktreeListResponse,
} from '../types/models';
import { bridgeHttpRequest, bridgeUploadFile, fileToBase64 } from './tauri';

export class BridgeApiError extends Error {
  readonly status: number;
  readonly code: string;
  readonly retryable: boolean;

  constructor(status: number, code: string, message: string, retryable = false) {
    super(message);
    this.name = 'BridgeApiError';
    this.status = status;
    this.code = code;
    this.retryable = retryable;
  }
}

export function isAgyStartingError(err: unknown): boolean {
  if (!(err instanceof BridgeApiError)) return false;
  return err.status === 503 && err.code.toLowerCase() === 'agy_starting';
}

export function formatBridgeErrorMessage(err: unknown): string {
  if (isAgyStartingError(err)) {
    return '正在连接 agy 运行时，请稍后重试。';
  }
  return err instanceof Error ? err.message : String(err);
}

export function isUnsupportedEndpointError(err: unknown): boolean {
  if (!(err instanceof BridgeApiError)) return false;
  if (err.status === 405) return true;
  if (err.status !== 404) return false;
  const msg = err.message.toLowerCase();
  return !(
    msg.includes('project not found') ||
    msg.includes('session not found') ||
    msg.includes('worktree not found') ||
    msg.includes('checkpoint not found') ||
    msg.includes('commit not found')
  );
}

export interface BridgeTarget {
  id: string;
  baseUrl: string;
  token: string;
  bypassProxy?: boolean;
}

export interface CreateSessionInput {
  project_id?: string;
  sandbox?: boolean;
  title?: string;
  additional_dirs?: string[];
  worktree_path?: string;
  model?: string;
  thinking_level?: string;
}

export interface CreateSessionResult {
  session: SessionSummary;
  session_id: string;
  config: SessionConfigOptions;
  available_commands: SlashCommandItem[];
}

export interface ActivateSessionResult {
  session: SessionSummary | null;
  session_id: string;
  config: SessionConfigOptions;
  available_commands: SlashCommandItem[];
}

export interface PromptResult {
  turn_id: string;
  queue_id: string;
  accepted: boolean;
  queued: boolean;
  steered?: boolean;
  position: number;
}

export interface SessionActivityResult {
  activity: AgentActivity | null;
  queued_prompts: QueuedPromptItem[];
}

function buildUrl(
  baseUrl: string,
  segments: string[],
  query?: Record<string, string | number | boolean | undefined>
): string {
  const cleanBase = baseUrl.replace(/\/+$/, '');
  const path = segments.map((s) => encodeURIComponent(s)).join('/');
  const url = new URL(`${cleanBase}/${path}`);
  if (query) {
    for (const [k, v] of Object.entries(query)) {
      if (v !== undefined && v !== '') {
        url.searchParams.set(k, String(v));
      }
    }
  }
  return url.toString();
}

export function buildWsUrl(baseUrl: string, afterSeq?: number): string {
  const cleanBase = baseUrl.replace(/\/+$/, '');
  const wsBase = cleanBase.startsWith('https://')
    ? `wss://${cleanBase.slice('https://'.length)}`
    : cleanBase.startsWith('http://')
      ? `ws://${cleanBase.slice('http://'.length)}`
      : cleanBase;
  const url = new URL(`${wsBase}/api/v1/ws`);
  if (afterSeq !== undefined && afterSeq >= 0) {
    url.searchParams.set('after_seq', String(afterSeq));
  }
  return url.toString();
}

function parseError(status: number, rawBody: string): BridgeApiError {
  try {
    const parsed = JSON.parse(rawBody) as {
      error?: string | { code?: string; message?: string; retryable?: boolean };
      code?: string;
      retryable?: boolean;
    };
    if (typeof parsed?.error === 'string' && parsed.error.trim()) {
      return new BridgeApiError(
        status,
        parsed.code || fallbackCode(status),
        parsed.error.trim(),
        Boolean(parsed.retryable)
      );
    }
    if (parsed?.error && typeof parsed.error === 'object') {
      return new BridgeApiError(
        status,
        parsed.error.code || parsed.code || fallbackCode(status),
        parsed.error.message || `HTTP ${status}`,
        Boolean(parsed.error.retryable ?? parsed.retryable)
      );
    }
  } catch {
    // plain text fallback
  }
  const msg = rawBody.trim().length > 0 && rawBody.trim().length < 280 ? rawBody.trim() : `HTTP ${status}`;
  return new BridgeApiError(status, fallbackCode(status), msg, status === 503);
}

function fallbackCode(status: number): string {
  if (status === 401 || status === 403) return 'UNAUTHORIZED';
  if (status === 404) return 'NOT_FOUND';
  if (status === 409) return 'SESSION_BUSY';
  return 'INTERNAL_ERROR';
}

async function requestJson<T>(
  target: BridgeTarget,
  method: string,
  segments: string[],
  opts?: {
    query?: Record<string, string | number | boolean | undefined>;
    body?: unknown;
  }
): Promise<T> {
  const url = buildUrl(target.baseUrl, segments, opts?.query);
  const resp = await bridgeHttpRequest({
    method,
    url,
    token: target.token,
    body: opts?.body !== undefined ? JSON.stringify(opts.body) : undefined,
    content_type: opts?.body !== undefined ? 'application/json; charset=utf-8' : undefined,
    bypass_proxy: true,
  });
  if (resp.status < 200 || resp.status >= 300) {
    throw parseError(resp.status, resp.body);
  }
  if (!resp.body || !resp.body.trim()) {
    return {} as T;
  }
  return JSON.parse(resp.body) as T;
}

// --- Normalization helpers (camelCase / snake_case resilience) ---

export function parseSessionConfigOptions(raw: Record<string, unknown>): SessionConfigOptions {
  const rawConfigs = (raw.config_options ?? raw.configOptions ?? []) as Record<string, unknown>[];
  const config_options: ConfigOption[] = Array.isArray(rawConfigs)
    ? rawConfigs.map((c) => {
        const rawChoices = (c.options ?? c.values ?? c.choices ?? []) as Record<string, unknown>[];
        return {
          id: String(c.id ?? c.config_id ?? c.configId ?? ''),
          name: String(c.name ?? c.label ?? c.id ?? ''),
          category: String(c.category ?? ''),
          current_value: String(c.current_value ?? c.currentValue ?? c.value ?? ''),
          options: Array.isArray(rawChoices)
            ? rawChoices.map((o) => ({
                value: String(o.value ?? o.id ?? ''),
                label: String(o.label ?? o.name ?? o.value ?? o.id ?? ''),
                description: String(o.description ?? ''),
              }))
            : [],
        };
      })
    : [];

  let modes: ModeOption[] = [];
  let currentModeId = (raw.current_mode_id ?? raw.currentModeId ?? raw.current_mode ?? null) as
    | string
    | null;

  const modesRaw = raw.modes ?? raw.availableModes ?? raw.available_modes;
  if (Array.isArray(modesRaw)) {
    modes = modesRaw.map(normalizeModeOption);
  } else if (modesRaw && typeof modesRaw === 'object') {
    const obj = modesRaw as Record<string, unknown>;
    const avail = obj.availableModes ?? obj.available_modes ?? obj.modes;
    if (Array.isArray(avail)) {
      modes = avail.map(normalizeModeOption);
    }
    if (!currentModeId) {
      const m = obj.currentModeId ?? obj.current_mode_id;
      if (typeof m === 'string' && m.trim()) currentModeId = m.trim();
    }
  }

  const modeCfg = config_options.find(
    (c) => c.category.toLowerCase() === 'mode' || c.id.toLowerCase() === 'mode'
  );
  if (modes.length === 0 && modeCfg) {
    modes = modeCfg.options.map((o) => ({
      id: o.value,
      name: o.label,
      description: o.description,
    }));
  }
  if (!currentModeId && modeCfg?.current_value) {
    currentModeId = modeCfg.current_value;
  }

  const autoApprove =
    typeof raw.auto_approve_all === 'boolean'
      ? raw.auto_approve_all
      : typeof raw.autoApproveAll === 'boolean'
        ? raw.autoApproveAll
        : undefined;

  return {
    config_options,
    modes,
    current_mode_id: currentModeId,
    ...(autoApprove !== undefined ? { auto_approve_all: autoApprove } : {}),
  };
}

function normalizeModeOption(item: unknown): ModeOption {
  const o = (item ?? {}) as Record<string, unknown>;
  const id = String(o.id ?? o.mode_id ?? o.modeId ?? '');
  return {
    id,
    name: String(o.name ?? o.label ?? id),
    description: String(o.description ?? ''),
  };
}

export function normalizePermission(
  raw: Record<string, unknown>,
  serverId: string,
  fallbackSessionId = ''
): PendingPermission {
  const reqId = String(raw.req_id ?? raw.reqId ?? raw.id ?? '');
  const sessionId = String(raw.session_id ?? raw.sessionId ?? fallbackSessionId);
  const toolName = String(raw.tool_name ?? raw.toolName ?? '');
  const title = String(raw.title ?? '') || toolName || 'Permission Request';
  const rawRisk = String(raw.risk_level ?? raw.riskLevel ?? 'high').toLowerCase();
  const risk_level = rawRisk === 'low' ? 'low' : 'high'; // Fail-closed to HIGH

  const rawOpts = Array.isArray(raw.options) ? (raw.options as Record<string, unknown>[]) : [];
  const options: PermissionOption[] =
    rawOpts.length > 0
      ? rawOpts.map((o) => {
          const meta = (o._meta ?? o.meta) as Record<string, unknown> | undefined;
          const rawWarn = meta?.['agy.security.warning'];
          const securityWarning = typeof rawWarn === 'string' && rawWarn.trim() ? rawWarn.trim() : undefined;
          return {
            option_id: String(o.option_id ?? o.optionId ?? o.id ?? ''),
            label: String(o.label ?? o.name ?? o.title ?? o.option_id ?? ''),
            kind: String(o.kind ?? ''),
            ...(securityWarning ? { security_warning: securityWarning } : {}),
          };
        })
      : [
          { option_id: 'allow_once', label: 'Allow Once', kind: 'allow_once' },
          { option_id: 'reject_once', label: 'Reject', kind: 'reject_once' },
        ];

  return {
    req_id: reqId,
    session_id: sessionId,
    server_id: serverId,
    tool_name: toolName,
    title,
    summary: String(raw.summary ?? ''),
    command_or_path: String(raw.command_or_path ?? raw.commandOrPath ?? raw.command ?? raw.path ?? ''),
    diff_preview:
      typeof (raw.diff_preview ?? raw.diffPreview) === 'string' &&
      String(raw.diff_preview ?? raw.diffPreview).trim()
        ? String(raw.diff_preview ?? raw.diffPreview)
        : null,
    risk_level,
    options,
    created_at: String(raw.created_at ?? raw.createdAt ?? ''),
  };
}

export function normalizeSlashCommands(raw: unknown): SlashCommandItem[] {
  if (!Array.isArray(raw)) return [];
  const seen = new Set<string>();
  const out: SlashCommandItem[] = [];
  for (const entry of raw) {
    if (!entry || typeof entry !== 'object' || Array.isArray(entry)) continue;
    const o = entry as Record<string, unknown>;
    const nameCandidate = o.name ?? o.command;
    if (typeof nameCandidate !== 'string') continue;
    const name = nameCandidate.trim().replace(/^\/+/, '').trim();
    if (!name) continue;
    const key = name.toLowerCase();
    if (seen.has(key)) continue;
    seen.add(key);
    const descCandidate = o.description ?? o.hint;
    const description = typeof descCandidate === 'string' ? descCandidate.trim() : '';
    out.push({
      name,
      description,
      source: 'session',
    });
  }
  return out;
}

// --- Full agy-bridge v1 REST API Client ---

export const bridgeClient = {
  async getInfo(target: BridgeTarget): Promise<{ info: ServerInfo; latencyMs: number }> {
    const start = performance.now();
    const raw = await requestJson<ServerInfo>(target, 'GET', ['api', 'v1', 'info']);
    const latencyMs = Math.max(1, Math.round(performance.now() - start));
    const availableCommands = normalizeSlashCommands(
      (raw as unknown as Record<string, unknown>).available_commands
    );
    const info: ServerInfo =
      availableCommands.length > 0 ? { ...raw, available_commands: availableCommands } : raw;
    return { info, latencyMs };
  },

  async getQuota(target: BridgeTarget, refresh = false): Promise<QuotaSnapshot> {
    return requestJson<QuotaSnapshot>(target, 'GET', ['api', 'v1', 'quota'], {
      query: refresh ? { refresh: 'true' } : undefined,
    });
  },

  async getDiagnostics(target: BridgeTarget): Promise<DiagnosticsSnapshot> {
    return requestJson<DiagnosticsSnapshot>(target, 'GET', ['api', 'v1', 'diagnostics']);
  },

  // --- System Proxy ---
  async getSystemProxy(target: BridgeTarget): Promise<ProxyStatus> {
    return requestJson<ProxyStatus>(target, 'GET', ['api', 'v1', 'system', 'proxy']);
  },

  async updateSystemProxy(target: BridgeTarget, req: UpdateProxyRequest): Promise<ProxyStatus> {
    return requestJson<ProxyStatus>(target, 'PUT', ['api', 'v1', 'system', 'proxy'], {
      body: req,
    });
  },

  async reloadSystemProxy(target: BridgeTarget, force = false): Promise<ProxyStatus> {
    return requestJson<ProxyStatus>(target, 'POST', ['api', 'v1', 'system', 'proxy', 'reload'], {
      body: { force },
    });
  },

  // --- System Permissions (Global Allow-All) ---
  async getSystemPermissions(target: BridgeTarget): Promise<SystemPermissionsStatus> {
    const raw = await requestJson<Partial<SystemPermissionsStatus>>(
      target,
      'GET',
      ['api', 'v1', 'system', 'permissions']
    );
    return { auto_approve_all: Boolean(raw.auto_approve_all) };
  },

  async setSystemPermissions(
    target: BridgeTarget,
    req: SystemPermissionsStatus
  ): Promise<SystemPermissionsStatus> {
    const raw = await requestJson<Partial<SystemPermissionsStatus>>(
      target,
      'PUT',
      ['api', 'v1', 'system', 'permissions'],
      { body: { auto_approve_all: Boolean(req.auto_approve_all) } }
    );
    return { auto_approve_all: Boolean(raw.auto_approve_all ?? req.auto_approve_all) };
  },

  // --- Pairing ---
  async getPairingInfo(target: BridgeTarget): Promise<PairingInfo> {
    return requestJson<PairingInfo>(target, 'GET', ['api', 'v1', 'pairing']);
  },

  async rotatePairingToken(target: BridgeTarget): Promise<PairingRotateResponse> {
    return requestJson<PairingRotateResponse>(target, 'POST', ['api', 'v1', 'pairing', 'rotate'], {
      body: {},
    });
  },

  // --- Projects / Workspaces ---
  async listProjects(target: BridgeTarget): Promise<ProjectSummary[]> {
    const res = await requestJson<{ projects?: ProjectSummary[] } | ProjectSummary[]>(
      target,
      'GET',
      ['api', 'v1', 'projects']
    );
    return Array.isArray(res) ? res : (res.projects ?? []);
  },

  async addProject(
    target: BridgeTarget,
    input: { path: string; name?: string; id?: string }
  ): Promise<ProjectSummary> {
    const res = await requestJson<{ project: ProjectSummary }>(target, 'POST', ['api', 'v1', 'projects'], {
      body: input,
    });
    return res.project;
  },

  async deleteProject(target: BridgeTarget, projectId: string): Promise<void> {
    await requestJson(target, 'DELETE', ['api', 'v1', 'projects', projectId]);
  },

  // --- Sessions ---
  async listSessions(
    target: BridgeTarget,
    opts?: { projectId?: string; sync?: boolean }
  ): Promise<SessionSummary[]> {
    const res = await requestJson<{ sessions?: SessionSummary[] } | SessionSummary[]>(
      target,
      'GET',
      ['api', 'v1', 'sessions'],
      {
        query: {
          project_id: opts?.projectId || undefined,
          sync: opts?.sync ? 'true' : undefined,
        },
      }
    );
    return Array.isArray(res) ? res : (res.sessions ?? []);
  },

  async createSession(
    target: BridgeTarget,
    input: CreateSessionInput
  ): Promise<CreateSessionResult> {
    const raw = await requestJson<Record<string, unknown>>(target, 'POST', ['api', 'v1', 'sessions'], {
      body: {
        project_id: input.project_id ?? '',
        sandbox: Boolean(input.sandbox),
        ...(input.title ? { title: input.title } : {}),
        ...(input.additional_dirs && input.additional_dirs.length > 0
          ? { additional_dirs: input.additional_dirs }
          : {}),
        ...(input.worktree_path?.trim() ? { worktree_path: input.worktree_path.trim() } : {}),
        ...(input.model?.trim() ? { model: input.model.trim() } : {}),
        ...(input.thinking_level?.trim() ? { thinking_level: input.thinking_level.trim() } : {}),
      },
    });
    const session = raw.session as SessionSummary;
    return {
      session,
      session_id: String(raw.session_id ?? session?.session_id ?? ''),
      config: parseSessionConfigOptions(raw),
      available_commands: normalizeSlashCommands(raw.available_commands),
    };
  },

  async prewarmSession(
    target: BridgeTarget,
    projectId: string,
    sandbox: boolean
  ): Promise<{ unsupported?: boolean; available_commands?: SlashCommandItem[] }> {
    const normalizedProjectId =
      !projectId || projectId === '__all__' || projectId === '__none__' || projectId === '__cli__'
        ? ''
        : projectId;
    try {
      const raw = await requestJson<Record<string, unknown>>(
        target,
        'POST',
        ['api', 'v1', 'sessions', 'prewarm'],
        {
          body: {
            project_id: normalizedProjectId,
            sandbox: Boolean(sandbox),
          },
        }
      );
      const availableCommands = normalizeSlashCommands(raw?.available_commands);
      return availableCommands.length > 0 ? { available_commands: availableCommands } : {};
    } catch (err) {
      if (err instanceof BridgeApiError && (err.status === 404 || err.status === 405)) {
        return { unsupported: true };
      }
      throw err;
    }
  },

  async activateSession(
    target: BridgeTarget,
    sessionId: string,
    opts?: { parentSessionId?: string; title?: string; role?: string }
  ): Promise<ActivateSessionResult> {
    const body: Record<string, string> = {};
    if (opts?.parentSessionId) body.parent_session_id = opts.parentSessionId;
    if (opts?.title) body.title = opts.title;
    if (opts?.role) body.role = opts.role;
    const raw = await requestJson<Record<string, unknown>>(
      target,
      'POST',
      ['api', 'v1', 'sessions', sessionId, 'activate'],
      { body }
    );
    return {
      session: (raw.session as SessionSummary | undefined) ?? null,
      session_id: String(raw.session_id ?? sessionId),
      config: parseSessionConfigOptions(raw),
      available_commands: normalizeSlashCommands(raw.available_commands),
    };
  },

  async deleteSession(target: BridgeTarget, sessionId: string): Promise<void> {
    await requestJson(target, 'DELETE', ['api', 'v1', 'sessions', sessionId]);
  },

  async patchSessionMeta(
    target: BridgeTarget,
    sessionId: string,
    patch: PatchSessionMetaRequest
  ): Promise<SessionSummary> {
    const res = await requestJson<{ session: SessionSummary }>(
      target,
      'PATCH',
      ['api', 'v1', 'sessions', sessionId],
      { body: patch }
    );
    return res.session;
  },

  async markSessionRead(
    target: BridgeTarget,
    sessionId: string,
    seq?: number
  ): Promise<SessionReadResponse> {
    const body = typeof seq === 'number' && Number.isFinite(seq) && seq > 0 ? { seq } : {};
    return requestJson<SessionReadResponse>(
      target,
      'POST',
      ['api', 'v1', 'sessions', sessionId, 'read'],
      { body }
    );
  },

  async exportSession(
    target: BridgeTarget,
    sessionId: string,
    format: 'markdown' | 'json' = 'markdown'
  ): Promise<{ content: string; contentType: string; format: 'markdown' | 'json' }> {
    const url = buildUrl(target.baseUrl, ['api', 'v1', 'sessions', sessionId, 'export'], {
      format,
    });
    const resp = await bridgeHttpRequest({
      method: 'GET',
      url,
      token: target.token,
      bypass_proxy: true,
    });
    if (resp.status < 200 || resp.status >= 300) {
      throw parseError(resp.status, resp.body);
    }
    return {
      content: resp.body,
      contentType:
        resp.content_type ||
        (format === 'json' ? 'application/json; charset=utf-8' : 'text/markdown; charset=utf-8'),
      format,
    };
  },

  async getSessionEvents(
    target: BridgeTarget,
    sessionId: string,
    afterSeq = 0,
    limit = 500
  ): Promise<{ events: EventEnvelope[]; latest_seq: number }> {
    const raw = await requestJson<{ events?: EventEnvelope[]; latest_seq?: number } | EventEnvelope[]>(
      target,
      'GET',
      ['api', 'v1', 'sessions', sessionId, 'events'],
      { query: { after_seq: afterSeq, limit } }
    );
    if (Array.isArray(raw)) {
      return {
        events: raw,
        latest_seq: raw.reduce((max, e) => Math.max(max, e.seq || 0), afterSeq),
      };
    }
    return {
      events: raw.events ?? [],
      latest_seq: raw.latest_seq ?? afterSeq,
    };
  },

  async getSessionCommands(target: BridgeTarget, sessionId: string): Promise<SlashCommandItem[]> {
    const raw = await requestJson<{ commands?: unknown }>(
      target,
      'GET',
      ['api', 'v1', 'sessions', sessionId, 'commands']
    );
    return normalizeSlashCommands(raw.commands);
  },

  async sendPrompt(
    target: BridgeTarget,
    sessionId: string,
    input: { text: string; attachment_ids?: string[]; mode?: PromptMode }
  ): Promise<PromptResult> {
    return requestJson<PromptResult>(target, 'POST', ['api', 'v1', 'sessions', sessionId, 'prompt'], {
      body: {
        text: input.text,
        attachment_ids: input.attachment_ids ?? [],
        mode: input.mode ?? 'auto',
      },
    });
  },

  async cancelQueuedPrompt(target: BridgeTarget, sessionId: string, queueId: string): Promise<void> {
    await requestJson(target, 'DELETE', ['api', 'v1', 'sessions', sessionId, 'queue', queueId]);
  },

  async sendQueuedPromptNow(
    target: BridgeTarget,
    sessionId: string,
    queueId: string
  ): Promise<PromptResult> {
    return requestJson<PromptResult>(
      target,
      'POST',
      ['api', 'v1', 'sessions', sessionId, 'queue', queueId, 'send'],
      { body: {} }
    );
  },

  async getSessionActivity(target: BridgeTarget, sessionId: string): Promise<SessionActivityResult> {
    const raw = await requestJson<Partial<SessionActivityResult>>(
      target,
      'GET',
      ['api', 'v1', 'sessions', sessionId, 'activity']
    );
    return {
      activity: raw.activity ?? null,
      queued_prompts: raw.queued_prompts ?? [],
    };
  },

  async cancelTurn(
    target: BridgeTarget,
    sessionId: string,
    opts?: CancelTurnRequest
  ): Promise<CancelTurnResponse> {
    return requestJson<CancelTurnResponse>(
      target,
      'POST',
      ['api', 'v1', 'sessions', sessionId, 'cancel'],
      { body: opts ?? {} }
    );
  },

  async rewindSession(
    target: BridgeTarget,
    sessionId: string,
    req: RewindSessionRequest
  ): Promise<RewindSessionResponse> {
    return requestJson<RewindSessionResponse>(
      target,
      'POST',
      ['api', 'v1', 'sessions', sessionId, 'rewind'],
      { body: req }
    );
  },

  async forkSession(
    target: BridgeTarget,
    sessionId: string,
    req?: ForkSessionRequest
  ): Promise<ForkSessionResponse> {
    return requestJson<ForkSessionResponse>(
      target,
      'POST',
      ['api', 'v1', 'sessions', sessionId, 'fork'],
      { body: req ?? {} }
    );
  },

  async listSessionBranches(
    target: BridgeTarget,
    sessionId: string
  ): Promise<SessionBranchesResponse> {
    const raw = await requestJson<Partial<SessionBranchesResponse>>(
      target,
      'GET',
      ['api', 'v1', 'sessions', sessionId, 'branches']
    );
    return {
      root_session_id: String(raw.root_session_id ?? sessionId),
      current_session_id: String(raw.current_session_id ?? sessionId),
      branches: Array.isArray(raw.branches) ? raw.branches : [],
    };
  },

  async askSessionBtw(
    target: BridgeTarget,
    sessionId: string,
    question: string
  ): Promise<BtwResponse> {
    return requestJson<BtwResponse>(
      target,
      'POST',
      ['api', 'v1', 'sessions', sessionId, 'btw'],
      { body: { question } }
    );
  },

  async patchSessionConfig(
    target: BridgeTarget,
    sessionId: string,
    patch: PatchSessionConfigRequest
  ): Promise<ActivateSessionResult> {
    const raw = await requestJson<Record<string, unknown>>(
      target,
      'PATCH',
      ['api', 'v1', 'sessions', sessionId, 'config'],
      { body: patch }
    );
    return {
      session: (raw.session as SessionSummary | undefined) ?? null,
      session_id: String(raw.session_id ?? sessionId),
      config: parseSessionConfigOptions(raw),
      available_commands: normalizeSlashCommands(raw.available_commands),
    };
  },

  async uploadAttachment(
    target: BridgeTarget,
    sessionId: string,
    input: { file?: File; filePath?: string; filename: string; mimeType: string }
  ): Promise<AttachmentSummary> {
    const url = buildUrl(target.baseUrl, ['api', 'v1', 'sessions', sessionId, 'attachments']);
    const base64Data = input.file ? await fileToBase64(input.file) : undefined;
    const resp = await bridgeUploadFile({
      url,
      token: target.token,
      file_path: input.filePath,
      file_name: input.filename,
      mime_type: input.mimeType,
      base64_data: base64Data,
      bypass_proxy: true,
    });
    if (resp.status < 200 || resp.status >= 300) {
      throw parseError(resp.status, resp.body);
    }
    const raw = JSON.parse(resp.body) as Record<string, unknown>;
    return {
      attachment_id: String(raw.attachment_id ?? raw.attachmentId ?? raw.id ?? ''),
      kind: String(raw.kind ?? (input.mimeType.startsWith('image/') ? 'image' : 'file')),
      filename: String(raw.filename ?? input.filename),
      mime_type: String(raw.mime_type ?? raw.mimeType ?? input.mimeType),
      size: Number(raw.size ?? raw.size_bytes ?? raw.sizeBytes ?? input.file?.size ?? 0),
    };
  },

  // --- Permissions ---
  async listPendingPermissions(target: BridgeTarget): Promise<PendingPermission[]> {
    const raw = await requestJson<{ permissions?: Record<string, unknown>[] } | Record<string, unknown>[]>(
      target,
      'GET',
      ['api', 'v1', 'permissions', 'pending']
    );
    const list = Array.isArray(raw) ? raw : (raw.permissions ?? []);
    return list.map((item) => normalizePermission(item, target.id));
  },

  async respondPermission(
    target: BridgeTarget,
    reqId: string,
    optionId: string,
    source = 'desktop'
  ): Promise<void> {
    await requestJson(target, 'POST', ['api', 'v1', 'permissions', reqId, 'respond'], {
      body: { option_id: optionId, source },
    });
  },

  // --- Read-only Files & Git ---
  async listProjectFiles(
    target: BridgeTarget,
    projectId: string,
    opts?: { path?: string; q?: string; limit?: number; refresh?: boolean }
  ): Promise<ProjectFilesResponse> {
    const raw = await requestJson<Partial<ProjectFilesResponse>>(
      target,
      'GET',
      ['api', 'v1', 'projects', projectId, 'files'],
      {
        query: {
          path: opts?.path,
          q: opts?.q,
          limit: opts?.limit,
          refresh: opts?.refresh ? '1' : undefined,
        },
      }
    );
    const files = Array.isArray(raw.files) ? raw.files : [];
    return {
      project_id: String(raw.project_id ?? projectId),
      path: String(raw.path ?? opts?.path ?? ''),
      files,
      total: typeof raw.total === 'number' ? raw.total : files.length,
      truncated: Boolean(raw.truncated),
    };
  },

  async getProjectTree(
    target: BridgeTarget,
    projectId: string,
    path = ''
  ): Promise<FileTreeResponse> {
    const raw = await requestJson<FileTreeResponse | FileTreeResponse['entries']>(
      target,
      'GET',
      ['api', 'v1', 'projects', projectId, 'tree'],
      { query: { path } }
    );
    if (Array.isArray(raw)) {
      return { project_id: projectId, path, entries: raw };
    }
    return raw;
  },

  async getProjectFile(
    target: BridgeTarget,
    projectId: string,
    path: string
  ): Promise<FileContentResponse> {
    return requestJson<FileContentResponse>(target, 'GET', ['api', 'v1', 'projects', projectId, 'file'], {
      query: { path },
    });
  },

  async getGitStatus(
    target: BridgeTarget,
    projectId: string,
    opts?: { worktreePath?: string }
  ): Promise<GitStatusResponse> {
    return requestJson<GitStatusResponse>(
      target,
      'GET',
      ['api', 'v1', 'projects', projectId, 'git', 'status'],
      { query: { worktree_path: opts?.worktreePath || undefined } }
    );
  },

  async getGitDiff(
    target: BridgeTarget,
    projectId: string,
    opts?: { path?: string; staged?: boolean; worktreePath?: string }
  ): Promise<GitDiffResponse> {
    const raw = await requestJson<Record<string, unknown>>(
      target,
      'GET',
      ['api', 'v1', 'projects', projectId, 'git', 'diff'],
      {
        query: {
          path: opts?.path ?? '',
          staged: opts?.staged ? 'true' : 'false',
          worktree_path: opts?.worktreePath || undefined,
        },
      }
    );
    return {
      path: String(raw.path ?? opts?.path ?? ''),
      staged: Boolean(raw.staged ?? opts?.staged ?? false),
      diff: String(raw.diff ?? raw.unified_diff ?? raw.unifiedDiff ?? raw.patch ?? ''),
      ...(raw.truncated !== undefined ? { truncated: Boolean(raw.truncated) } : {}),
    };
  },

  async getGitShow(
    target: BridgeTarget,
    projectId: string,
    hash: string
  ): Promise<GitShowResponse> {
    const raw = await requestJson<Partial<GitShowResponse>>(
      target,
      'GET',
      ['api', 'v1', 'projects', projectId, 'git', 'show'],
      { query: { hash: hash.trim() } }
    );
    const subject = String(raw.subject ?? raw.message ?? '');
    return {
      hash: String(raw.hash ?? hash.trim()),
      short_hash: String(raw.short_hash ?? hash.trim().slice(0, 7)),
      author: String(raw.author ?? ''),
      ...(raw.email !== undefined ? { email: String(raw.email) } : {}),
      date: String(raw.date ?? ''),
      subject,
      message: String(raw.message ?? subject),
      body: String(raw.body ?? ''),
      stat: String(raw.stat ?? ''),
      diff: String(raw.diff ?? ''),
      truncated: Boolean(raw.truncated),
    };
  },

  async getGitLog(
    target: BridgeTarget,
    projectId: string,
    limit = 30,
    opts?: { worktreePath?: string }
  ): Promise<GitLogEntry[]> {
    const raw = await requestJson<{ entries?: GitLogEntry[]; commits?: GitLogEntry[] } | GitLogEntry[]>(
      target,
      'GET',
      ['api', 'v1', 'projects', projectId, 'git', 'log'],
      { query: { limit, worktree_path: opts?.worktreePath || undefined } }
    );
    if (Array.isArray(raw)) return raw;
    return raw.entries ?? raw.commits ?? [];
  },

  // --- Wave 2: Git Worktrees ---
  async listWorktrees(target: BridgeTarget, projectId: string): Promise<WorktreeListResponse> {
    try {
      const raw = await requestJson<Partial<WorktreeListResponse>>(
        target,
        'GET',
        ['api', 'v1', 'projects', projectId, 'worktrees']
      );
      return {
        project_id: String(raw.project_id ?? projectId),
        worktrees: Array.isArray(raw.worktrees) ? raw.worktrees : [],
      };
    } catch (err) {
      if (isUnsupportedEndpointError(err)) {
        return { project_id: projectId, worktrees: [], unsupported: true };
      }
      throw err;
    }
  },

  async createWorktree(
    target: BridgeTarget,
    projectId: string,
    req: CreateWorktreeRequest
  ): Promise<WorktreeInfo> {
    const raw = await requestJson<{ worktree: WorktreeInfo }>(
      target,
      'POST',
      ['api', 'v1', 'projects', projectId, 'worktrees'],
      { body: req }
    );
    return raw.worktree;
  },

  async deleteWorktree(
    target: BridgeTarget,
    projectId: string,
    opts: { path: string; force?: boolean; deleteBranch?: boolean }
  ): Promise<DeleteWorktreeResponse> {
    const raw = await requestJson<Partial<DeleteWorktreeResponse>>(
      target,
      'DELETE',
      ['api', 'v1', 'projects', projectId, 'worktrees'],
      {
        query: {
          path: opts.path,
          force: opts.force ? 'true' : 'false',
          delete_branch: opts.deleteBranch ? 'true' : 'false',
        },
      }
    );
    return {
      removed: Boolean(raw.removed ?? true),
      path: String(raw.path ?? opts.path),
    };
  },

  // --- Wave 2: Private Git-Ref Turn Checkpoints ---
  async listCheckpoints(target: BridgeTarget, sessionId: string): Promise<CheckpointListResponse> {
    try {
      const raw = await requestJson<Partial<CheckpointListResponse>>(
        target,
        'GET',
        ['api', 'v1', 'sessions', sessionId, 'checkpoints']
      );
      return {
        session_id: String(raw.session_id ?? sessionId),
        checkpoints: Array.isArray(raw.checkpoints) ? raw.checkpoints : [],
      };
    } catch (err) {
      if (isUnsupportedEndpointError(err)) {
        return { session_id: sessionId, checkpoints: [], unsupported: true };
      }
      throw err;
    }
  },

  async getCheckpointDiff(
    target: BridgeTarget,
    sessionId: string,
    turnId: string,
    path?: string
  ): Promise<CheckpointDiffResponse> {
    const raw = await requestJson<Partial<CheckpointDiffResponse>>(
      target,
      'GET',
      ['api', 'v1', 'sessions', sessionId, 'checkpoints', turnId, 'diff'],
      { query: { path: path || undefined } }
    );
    return {
      turn_id: String(raw.turn_id ?? turnId),
      base_commit: String(raw.base_commit ?? ''),
      commit: String(raw.commit ?? ''),
      files_changed: Number(raw.files_changed ?? 0),
      additions: Number(raw.additions ?? 0),
      deletions: Number(raw.deletions ?? 0),
      diff: String(raw.diff ?? ''),
      truncated: Boolean(raw.truncated),
    };
  },

  async restoreCheckpoint(
    target: BridgeTarget,
    sessionId: string,
    turnId: string
  ): Promise<CheckpointRestoreResponse> {
    const raw = await requestJson<Partial<CheckpointRestoreResponse>>(
      target,
      'POST',
      ['api', 'v1', 'sessions', sessionId, 'checkpoints', turnId, 'restore'],
      { body: {} }
    );
    return {
      restored_turn_id: String(raw.restored_turn_id ?? turnId),
      undo_turn_id: String(raw.undo_turn_id ?? ''),
      commit: String(raw.commit ?? ''),
    };
  },

  // --- Wave 2: Guarded Git Quick-Writes ---
  async searchSessions(
    target: BridgeTarget,
    opts: { q: string; limit?: number; includeArchived?: boolean; signal?: AbortSignal }
  ): Promise<SessionSearchResponse> {
    const q = opts.q.trim();
    if (!q) {
      return { query: '', results: [], truncated: false };
    }
    const signal = opts.signal;
    if (signal?.aborted) {
      throw new DOMException('The operation was aborted.', 'AbortError');
    }
    const limit =
      typeof opts.limit === 'number' && Number.isFinite(opts.limit) && opts.limit > 0
        ? Math.min(50, Math.floor(opts.limit))
        : undefined;
    const req = requestJson<Partial<SessionSearchResponse>>(
      target,
      'GET',
      ['api', 'v1', 'sessions', 'search'],
      {
        query: {
          q,
          limit,
          include_archived: opts.includeArchived !== undefined ? opts.includeArchived : undefined,
        },
      }
    );
    let onAbort: (() => void) | undefined;
    try {
      const raw = signal
        ? await new Promise<Partial<SessionSearchResponse>>((resolve, reject) => {
            onAbort = () => reject(new DOMException('The operation was aborted.', 'AbortError'));
            signal.addEventListener('abort', onAbort, { once: true });
            req.then(resolve, reject);
          })
        : await req;
      return {
        query: typeof raw.query === 'string' ? raw.query : q,
        results: Array.isArray(raw.results) ? raw.results : [],
        truncated: Boolean(raw.truncated),
      };
    } catch (err) {
      if (isUnsupportedEndpointError(err)) {
        return { query: q, results: [], truncated: false, unsupported: true };
      }
      throw err;
    } finally {
      if (signal && onAbort) {
        signal.removeEventListener('abort', onAbort);
      }
    }
  },

  async listGitBranches(
    target: BridgeTarget,
    projectId: string,
    opts?: { worktreePath?: string }
  ): Promise<GitBranchesResponse> {
    try {
      const raw = await requestJson<Partial<GitBranchesResponse>>(
        target,
        'GET',
        ['api', 'v1', 'projects', projectId, 'git', 'branches'],
        { query: { worktree_path: opts?.worktreePath || undefined } }
      );
      return {
        current: String(raw.current ?? ''),
        detached: Boolean(raw.detached),
        branches: Array.isArray(raw.branches) ? raw.branches : [],
      };
    } catch (err) {
      if (isUnsupportedEndpointError(err)) {
        return { current: '', detached: false, branches: [], unsupported: true };
      }
      throw err;
    }
  },

  async gitCheckout(
    target: BridgeTarget,
    projectId: string,
    req: GitCheckoutRequest
  ): Promise<GitCheckoutResponse> {
    return requestJson<GitCheckoutResponse>(
      target,
      'POST',
      ['api', 'v1', 'projects', projectId, 'git', 'checkout'],
      { body: req }
    );
  },

  async gitStage(
    target: BridgeTarget,
    projectId: string,
    req: GitStageRequest
  ): Promise<{ status: GitStatusResponse }> {
    return requestJson<{ status: GitStatusResponse }>(
      target,
      'POST',
      ['api', 'v1', 'projects', projectId, 'git', 'stage'],
      { body: req }
    );
  },

  async gitUnstage(
    target: BridgeTarget,
    projectId: string,
    req: GitStageRequest
  ): Promise<{ status: GitStatusResponse }> {
    return requestJson<{ status: GitStatusResponse }>(
      target,
      'POST',
      ['api', 'v1', 'projects', projectId, 'git', 'unstage'],
      { body: req }
    );
  },

  async gitDiscard(
    target: BridgeTarget,
    projectId: string,
    req: GitDiscardRequest
  ): Promise<GitDiscardResponse> {
    return requestJson<GitDiscardResponse>(
      target,
      'POST',
      ['api', 'v1', 'projects', projectId, 'git', 'discard'],
      { body: req }
    );
  },

  async gitCommit(
    target: BridgeTarget,
    projectId: string,
    req: GitCommitRequest
  ): Promise<GitCommitResponse> {
    return requestJson<GitCommitResponse>(
      target,
      'POST',
      ['api', 'v1', 'projects', projectId, 'git', 'commit'],
      { body: req }
    );
  },

  // --- Official Antigravity Ecosystem (MCP / Plugins / Agents) ---
  async listMcpServers(target: BridgeTarget): Promise<McpListResponse> {
    return requestJson<McpListResponse>(target, 'GET', ['api', 'v1', 'ecosystem', 'mcp']);
  },

  async addMcpServer(target: BridgeTarget, req: AddMcpServerRequest): Promise<void> {
    await requestJson(target, 'POST', ['api', 'v1', 'ecosystem', 'mcp'], { body: req });
  },

  async setMcpServerEnabled(
    target: BridgeTarget,
    name: string,
    enabled: boolean
  ): Promise<void> {
    await requestJson(
      target,
      'POST',
      ['api', 'v1', 'ecosystem', 'mcp', name, enabled ? 'enable' : 'disable'],
      { body: {} }
    );
  },

  async removeMcpServer(target: BridgeTarget, name: string): Promise<void> {
    await requestJson(target, 'DELETE', ['api', 'v1', 'ecosystem', 'mcp', name]);
  },

  async listPlugins(target: BridgeTarget): Promise<PluginListResponse> {
    return requestJson<PluginListResponse>(target, 'GET', ['api', 'v1', 'ecosystem', 'plugins']);
  },

  async installPlugin(target: BridgeTarget, targetName: string): Promise<void> {
    await requestJson(target, 'POST', ['api', 'v1', 'ecosystem', 'plugins', 'install'], {
      body: { target: targetName },
    });
  },

  async setPluginEnabled(target: BridgeTarget, name: string, enabled: boolean): Promise<void> {
    await requestJson(
      target,
      'POST',
      ['api', 'v1', 'ecosystem', 'plugins', name, enabled ? 'enable' : 'disable'],
      { body: {} }
    );
  },

  async uninstallPlugin(target: BridgeTarget, name: string): Promise<void> {
    await requestJson(target, 'DELETE', ['api', 'v1', 'ecosystem', 'plugins', name]);
  },

  async listAgents(target: BridgeTarget): Promise<AgentListResponse> {
    return requestJson<AgentListResponse>(target, 'GET', ['api', 'v1', 'ecosystem', 'agents']);
  },
};
