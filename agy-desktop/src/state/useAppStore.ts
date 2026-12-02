import { create } from 'zustand';
import {
  bridgeClient,
  buildWsUrl,
  normalizePermission,
  normalizeSlashCommands,
  type BridgeTarget,
} from '../api/bridgeClient';
import * as tauri from '../api/tauri';
import type {
  AddMcpServerRequest,
  AgentActivity,
  AgentItem,
  AppPreferences,
  AppPreferencesPatch,
  ChatItem,
  ConnectionState,
  ContextUsage,
  EventEnvelope,
  FileContentResponse,
  FileTreeEntry,
  GitDiffFile,
  GitLogEntry,
  GitStatusResponse,
  LocalBridgeInfo,
  ManagedServer,
  McpServerItem,
  ModalKind,
  ParentSessionBreadcrumb,
  PendingPermission,
  PluginItem,
  ProjectSummary,
  PromptMode,
  ProxyStatus,
  QueuedPromptItem,
  QuotaSnapshot,
  ResolvedTheme,
  RightPaneTab,
  SaveRemoteServerInput,
  SessionConfigOptions,
  SessionSummary,
  SlashCommandItem,
  StagedAttachment,
  ThemeMode,
  ToastNotice,
  UpdateProxyRequest,
  WindowsProxyStatus,
} from '../types/models';
import { parseUnifiedDiff } from '../utils/diffParser';
import { isForbiddenGeminiPath } from '../utils/pairing';
import { IncrementalChatAccumulator, type OptimisticUserMessage } from './chatAccumulator';
import {
  DEMO_AGENTS,
  DEMO_CONFIG_OPTIONS,
  DEMO_EVENTS_BY_SESSION,
  DEMO_FILES_BY_PATH,
  DEMO_GIT_LOG,
  DEMO_GIT_STATUS,
  DEMO_MCP_SERVERS,
  DEMO_PENDING_PERMISSIONS,
  DEMO_PLUGINS,
  DEMO_PROJECTS_BY_SERVER,
  DEMO_QUEUED_PROMPTS,
  DEMO_QUOTA,
  DEMO_SERVERS,
  DEMO_SESSIONS_BY_SERVER,
  DEMO_SLASH_COMMANDS,
  DEMO_TREE_BY_PATH,
  DEMO_UNIFIED_DIFF,
} from './demoFixtures';
import { StreamBatcher } from './streamBatcher';

export const PROJECT_FILTER_ALL = '__all__';
export const PROJECT_FILTER_NONE = '__none__';
export const LAST_PROJECT_STORAGE_KEY = 'agy-desktop-last-project-v1';

export function sessionKey(serverId: string, sessionId: string): string {
  return `${serverId}::${sessionId}`;
}

export function normalizeProjectTarget(projectId: string | undefined | null): string {
  if (
    !projectId ||
    projectId === PROJECT_FILTER_ALL ||
    projectId === PROJECT_FILTER_NONE ||
    projectId === '__cli__'
  ) {
    return '';
  }
  return projectId;
}

export function toDraftProjectValue(projectId: string | undefined | null): string {
  const norm = normalizeProjectTarget(projectId);
  return norm || PROJECT_FILTER_NONE;
}

export function loadLastProjectByServer(): Record<string, string> {
  if (typeof window === 'undefined' || !window.localStorage) return {};
  try {
    const raw = window.localStorage.getItem(LAST_PROJECT_STORAGE_KEY);
    if (!raw) return {};
    const parsed = JSON.parse(raw) as unknown;
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return {};
    const out: Record<string, string> = {};
    for (const [k, v] of Object.entries(parsed as Record<string, unknown>)) {
      if (typeof k === 'string' && typeof v === 'string' && k.trim()) {
        out[k] = toDraftProjectValue(v);
      }
    }
    return out;
  } catch {
    return {};
  }
}

export function saveLastProjectByServer(map: Record<string, string>): void {
  if (typeof window === 'undefined' || !window.localStorage) return;
  try {
    window.localStorage.setItem(LAST_PROJECT_STORAGE_KEY, JSON.stringify(map));
  } catch {
    // ignore storage quota / privacy errors
  }
}

export function resolveDefaultDraftProjectId(
  serverId: string,
  projects: ProjectSummary[],
  sessions: SessionSummary[],
  lastProjectByServer: Record<string, string>
): string {
  // 1. Persisted last conversation's project (if it still exists or is No Project)
  const persisted = lastProjectByServer[serverId];
  if (persisted) {
    if (persisted === PROJECT_FILTER_NONE || persisted === '__cli__') {
      return PROJECT_FILTER_NONE;
    }
    if (projects.some((p) => p.id === persisted)) {
      return persisted;
    }
  }

  // 2. Most recently updated existing conversation's project (or No Project)
  if (sessions.length > 0) {
    const sorted = [...sessions].sort((a, b) =>
      (b.updated_at || b.created_at || '').localeCompare(a.updated_at || a.created_at || '')
    );
    const mostRecent = sorted[0];
    if (mostRecent) {
      if (!mostRecent.project_id) {
        return PROJECT_FILTER_NONE;
      }
      if (projects.some((p) => p.id === mostRecent.project_id)) {
        return mostRecent.project_id;
      }
    }
  }

  // 3. First workspace if any
  if (projects.length > 0 && projects[0]?.id) {
    return projects[0].id;
  }

  // 4. Fallback to No Project
  return PROJECT_FILTER_NONE;
}

export function resolveTheme(mode: ThemeMode): ResolvedTheme {
  if (mode === 'light' || mode === 'dark') return mode;
  if (typeof window !== 'undefined' && window.matchMedia?.('(prefers-color-scheme: dark)').matches) {
    return 'dark';
  }
  return 'light';
}

// Module-level accumulators & streaming batcher for O(1) 60fps updates
const accumulators = new Map<string, IncrementalChatAccumulator>();
const optimisticBySession = new Map<string, OptimisticUserMessage[]>();
const reconnectTimers = new Map<string, ReturnType<typeof setTimeout>>();

function getOrCreateAccumulator(
  key: string,
  initialConfig: SessionConfigOptions | null = null
): IncrementalChatAccumulator {
  let acc = accumulators.get(key);
  if (!acc) {
    acc = new IncrementalChatAccumulator(initialConfig);
    accumulators.set(key, acc);
  }
  return acc;
}

let wsBatcher: StreamBatcher<{ serverId: string; envelope: EventEnvelope }> | null = null;
let unlisteners: tauri.UnlistenFn[] = [];
let initialized = false;

export interface AppState {
  // Environment & theme
  demoMode: boolean;
  isTauriEnv: boolean;
  preferences: AppPreferences;
  resolvedTheme: ResolvedTheme;
  windowsProxy: WindowsProxyStatus | null;

  // Layout & navigation
  sidebarWidth: number;
  rightPaneOpen: boolean;
  rightPaneWidth: number;
  rightPaneTab: RightPaneTab;
  terminalOpen: boolean;
  terminalHeight: number;
  activeModal: ModalKind;
  missionControlOpen: boolean;
  previewAttachment: { filename: string; url?: string; mimeType: string; size: number } | null;

  // Multi-server & selection
  servers: ManagedServer[];
  activeServerId: string;
  projectsByServer: Record<string, ProjectSummary[]>;
  selectedProjectFilter: string; // '__all__' | '__none__' | projectId
  sessionsByServer: Record<string, SessionSummary[]>;
  activeSessionId: string | null;
  sessionSearchQuery: string;
  parentBreadcrumb: ParentSessionBreadcrumb | null;

  // Zero-session draft canvas state & persisted last conversation project
  lastProjectByServer: Record<string, string>;
  draftProjectId: string; // '__none__' | projectId
  draftProjectManuallySelected: boolean;
  draftSandbox: boolean;
  draftAdditionalDirs: string[];
  composerFocusNonce: number;

  // Active session & cached timelines
  chatItemsBySession: Record<string, ChatItem[]>;
  configBySession: Record<string, SessionConfigOptions>;
  commandsBySession: Record<string, SlashCommandItem[]>;
  contextUsageBySession: Record<string, ContextUsage>;
  activityBySession: Record<string, AgentActivity>;
  queuedPromptsBySession: Record<string, QueuedPromptItem[]>;
  pendingPermissions: PendingPermission[];

  // Composer state (per-session staged attachments)
  stagedAttachments: StagedAttachment[];
  isSendingPrompt: boolean;

  // Right pane data (for active project)
  gitStatus: GitStatusResponse | null;
  diffFiles: GitDiffFile[];
  diffStaged: boolean;
  diffViewMode: 'unified' | 'split';
  selectedDiffPath: string | null;
  gitLog: GitLogEntry[];
  fileTreeByPath: Record<string, FileTreeEntry[]>;
  workspaceFileIndex: string[];
  currentTreePath: string;
  selectedFile: FileContentResponse | null;
  rightPaneLoading: boolean;

  // Ecosystem & Quota
  quota: QuotaSnapshot | null;
  quotaLoading: boolean;
  mcpServers: McpServerItem[];
  mcpAvailable: boolean;
  mcpReason: string;
  plugins: PluginItem[];
  pluginsAvailable: boolean;
  pluginsReason: string;
  agents: AgentItem[];
  agentsAvailable: boolean;
  agentsReason: string;
  ecosystemLoading: boolean;

  // Toasts
  toasts: ToastNotice[];

  // Actions
  initialize: () => Promise<void>;
  dispose: () => void;
  setTheme: (mode: ThemeMode) => Promise<void>;
  updatePreferences: (patch: AppPreferencesPatch) => Promise<void>;
  setSidebarWidth: (w: number) => void;
  setRightPaneOpen: (open: boolean) => void;
  setRightPaneWidth: (w: number) => void;
  setRightPaneTab: (tab: RightPaneTab) => void;
  setTerminalOpen: (open: boolean) => void;
  setTerminalHeight: (h: number) => void;
  setActiveModal: (modal: ModalKind) => void;
  setMissionControlOpen: (open: boolean) => void;
  setPreviewAttachment: (att: AppState['previewAttachment']) => void;
  pushToast: (toast: Omit<ToastNotice, 'id'>) => void;
  dismissToast: (id: string) => void;

  // Server & workspace actions
  selectServer: (serverId: string) => Promise<void>;
  refreshServer: (serverId: string) => Promise<void>;
  syncServerProjectsAndSessions: (serverId: string, opts?: { forceSync?: boolean }) => Promise<void>;
  refreshProjectsOnly: (serverId: string) => Promise<void>;
  addRemoteServer: (input: SaveRemoteServerInput) => Promise<void>;
  removeRemoteServer: (serverId: string) => Promise<void>;
  restartLocalBridge: () => Promise<void>;
  rotateLocalToken: () => Promise<void>;
  setProjectFilter: (filter: string) => void;
  openLocalFolder: () => Promise<void>;
  addProjectPath: (path: string, name?: string) => Promise<void>;
  removeProject: (projectId: string) => Promise<void>;

  // Draft canvas & session actions
  startNewDraft: (opts?: { projectId?: string; focusComposer?: boolean }) => void;
  setDraftProjectId: (projectId: string) => void;
  setDraftSandbox: (sandbox: boolean) => void;
  addDraftAdditionalDir: (dirPath: string) => boolean;
  removeDraftAdditionalDir: (dirPath: string) => void;
  setSessionSearchQuery: (q: string) => void;
  selectSession: (serverId: string, sessionId: string, opts?: { asChildOf?: ParentSessionBreadcrumb; role?: string; title?: string }) => Promise<void>;
  returnToParentSession: () => Promise<void>;
  createSession: (opts: { projectId?: string; sandbox?: boolean; title?: string; additionalDirs?: string[] }) => Promise<SessionSummary | null>;
  renameSessionLocal: (serverId: string, sessionId: string, title: string) => void;
  deleteSession: (serverId: string, sessionId: string) => Promise<void>;
  patchActiveSessionConfig: (patch: { model?: string; thinking_level?: string; mode?: string }) => Promise<void>;

  // Prompt, attachments, permissions
  stageFiles: (files: File[]) => Promise<void>;
  removeStagedAttachment: (localId: string) => void;
  sendPrompt: (text: string, mode?: PromptMode) => Promise<boolean>;
  cancelActiveTurn: () => Promise<void>;
  cancelQueuedPrompt: (queueId: string) => Promise<void>;
  respondPermission: (perm: PendingPermission, optionId: string) => Promise<void>;

  // Right pane actions
  refreshRightPane: () => Promise<void>;
  setDiffStaged: (staged: boolean) => Promise<void>;
  setDiffViewMode: (mode: 'unified' | 'split') => void;
  selectDiffPath: (path: string) => void;
  loadTreePath: (path: string) => Promise<void>;
  openProjectFile: (path: string) => Promise<void>;
  ensureWorkspaceFileIndex: () => Promise<void>;

  // Proxy, Quota, Ecosystem
  refreshProxyStatus: (serverId?: string) => Promise<void>;
  updateProxyConfig: (req: UpdateProxyRequest) => Promise<void>;
  reloadProxy: (force?: boolean) => Promise<void>;
  refreshQuota: (force?: boolean) => Promise<void>;
  refreshEcosystem: () => Promise<void>;
  addMcpServer: (req: AddMcpServerRequest) => Promise<void>;
  toggleMcpServer: (name: string, enabled: boolean) => Promise<void>;
  removeMcpServer: (name: string) => Promise<void>;
  installPlugin: (targetName: string) => Promise<void>;
  togglePlugin: (name: string, enabled: boolean) => Promise<void>;
  uninstallPlugin: (name: string) => Promise<void>;
  launchAgyLoginFlow: () => Promise<void>;
}

function getTarget(servers: ManagedServer[], serverId: string): BridgeTarget | null {
  const s = servers.find((srv) => srv.id === serverId);
  if (!s || !s.baseUrl) return null;
  return {
    id: s.id,
    baseUrl: s.baseUrl,
    token: s.token,
    bypassProxy: s.bypassProxy,
  };
}

function resolveActiveProjectId(
  state: Pick<
    AppState,
    | 'activeServerId'
    | 'activeSessionId'
    | 'sessionsByServer'
    | 'projectsByServer'
    | 'selectedProjectFilter'
    | 'draftProjectId'
  >
): string | undefined {
  const activeSess = (state.sessionsByServer[state.activeServerId] ?? []).find(
    (s) => s.session_id === state.activeSessionId
  );
  if (activeSess?.project_id) return activeSess.project_id;
  if (!state.activeSessionId) {
    if (state.draftProjectId === PROJECT_FILTER_NONE) return undefined;
    const draftNorm = normalizeProjectTarget(state.draftProjectId);
    if (draftNorm) return draftNorm;
  }
  const filterNorm = normalizeProjectTarget(state.selectedProjectFilter);
  if (filterNorm) {
    return filterNorm;
  }
  return state.projectsByServer[state.activeServerId]?.[0]?.id;
}

const EMPTY_RIGHT_PANE_STATE = {
  gitStatus: null,
  diffFiles: [] as GitDiffFile[],
  selectedDiffPath: null as string | null,
  gitLog: [] as GitLogEntry[],
  fileTreeByPath: {} as Record<string, FileTreeEntry[]>,
  workspaceFileIndex: [] as string[],
  currentTreePath: '',
  selectedFile: null as FileContentResponse | null,
};

function syncTrayFromState(state: Pick<AppState, 'sessionsByServer' | 'pendingPermissions'>) {
  let running = 0;
  for (const list of Object.values(state.sessionsByServer)) {
    for (const s of list) {
      if (s.status === 'running' || s.status === 'waiting_permission') {
        running += 1;
      }
    }
  }
  void tauri.updateTrayBadge({
    running_count: running,
    pending_permissions: state.pendingPermissions.length,
  });
}

function applyDocumentTheme(resolved: ResolvedTheme) {
  if (typeof document !== 'undefined') {
    document.documentElement.setAttribute('data-theme', resolved);
  }
}

export const useAppStore = create<AppState>((set, get) => {
  const persistLastProject = (serverId: string, projectId: string | undefined | null) => {
    const nextVal = toDraftProjectValue(projectId);
    const prev = get().lastProjectByServer;
    if (prev[serverId] === nextVal) return prev;
    const next = { ...prev, [serverId]: nextVal };
    saveLastProjectByServer(next);
    return next;
  };

  const processWsBatch = (batch: { serverId: string; envelope: EventEnvelope }[]) => {
    const state = get();
    let servers = state.servers;
    let sessionsByServer = state.sessionsByServer;
    let pendingPermissions = state.pendingPermissions;
    let queuedPromptsBySession = state.queuedPromptsBySession;
    const touchedSessionKeys = new Set<string>();
    const newServerInfoPatches = new Map<string, Partial<ManagedServer>>();
    const serversReadyTransition = new Set<string>();
    const serversMissingProjects = new Set<string>();
    let sessionsChanged = false;
    let permsChanged = false;
    let queueChanged = false;

    for (const { serverId, envelope } of batch) {
      if (envelope.seq > 0) {
        const srv = servers.find((s) => s.id === serverId);
        if (srv && envelope.seq > srv.lastAckedSeq) {
          newServerInfoPatches.set(serverId, {
            ...(newServerInfoPatches.get(serverId) ?? {}),
            lastAckedSeq: envelope.seq,
          });
        }
      }

      const payload = (envelope.payload ?? {}) as Record<string, unknown>;

      if (envelope.type === 'sync.snapshot') {
        const snapSessions = Array.isArray(payload.sessions_summary)
          ? (payload.sessions_summary as SessionSummary[])
          : null;
        if (snapSessions) {
          sessionsByServer = { ...sessionsByServer, [serverId]: snapSessions };
          sessionsChanged = true;
          const knownProjectIds = new Set((state.projectsByServer[serverId] ?? []).map((p) => p.id));
          if (snapSessions.some((s) => s.project_id && !knownProjectIds.has(s.project_id))) {
            serversMissingProjects.add(serverId);
          }
        }
        const snapPerms = Array.isArray(payload.pending_permissions)
          ? (payload.pending_permissions as Record<string, unknown>[]).map((p) =>
              normalizePermission(p, serverId)
            )
          : null;
        if (snapPerms) {
          pendingPermissions = [
            ...pendingPermissions.filter((p) => p.server_id !== serverId),
            ...snapPerms,
          ];
          permsChanged = true;
        }
        const snapQueued = Array.isArray(payload.queued_prompts)
          ? (payload.queued_prompts as QueuedPromptItem[])
          : null;
        if (snapQueued) {
          const nextQ = { ...queuedPromptsBySession };
          for (const k of Object.keys(nextQ)) {
            if (k.startsWith(`${serverId}::`)) delete nextQ[k];
          }
          for (const q of snapQueued) {
            const k = sessionKey(serverId, q.session_id);
            nextQ[k] = [...(nextQ[k] ?? []), q];
          }
          queuedPromptsBySession = nextQ;
          queueChanged = true;
        }
        const latestSeq = Number(payload.latest_seq ?? 0);
        if (latestSeq > 0) {
          newServerInfoPatches.set(serverId, {
            ...(newServerInfoPatches.get(serverId) ?? {}),
            lastAckedSeq: latestSeq,
          });
        }
        continue;
      }

      if (envelope.type === 'server.status') {
        const srv = servers.find((s) => s.id === serverId);
        if (srv) {
          const priorInfo = newServerInfoPatches.get(serverId)?.info ?? srv.info;
          const prevReady = Boolean(priorInfo?.agy_ready);
          const prevAuth = priorInfo?.auth_status ?? 'unknown';
          const nextReady =
            payload.agy_ready !== undefined ? Boolean(payload.agy_ready) : prevReady;
          const nextAuth =
            payload.auth_status !== undefined
              ? String(payload.auth_status)
              : prevAuth;
          const nextInfo = priorInfo
            ? {
                ...priorInfo,
                agy_ready: nextReady,
                auth_status: nextAuth,
              }
            : {
                server_name: srv.name,
                bridge_version: '',
                agy_version: '',
                auth_status: nextAuth,
                agy_ready: nextReady,
                latest_seq: srv.lastAckedSeq,
                active_task_count: 0,
                pending_permission_count: 0,
              };
          newServerInfoPatches.set(serverId, {
            ...(newServerInfoPatches.get(serverId) ?? {}),
            info: nextInfo,
          });
          const readyJustTurnedOn = !prevReady && nextReady;
          const authJustVerified = prevAuth !== 'authenticated' && nextAuth === 'authenticated';
          const hasEmptyData =
            (sessionsByServer[serverId] ?? []).length === 0 ||
            (state.projectsByServer[serverId] ?? []).length === 0;
          if (readyJustTurnedOn || (authJustVerified && hasEmptyData)) {
            serversReadyTransition.add(serverId);
          }
        }
        continue;
      }

      if (envelope.type === 'proxy.updated') {
        const proxyObj = (payload.proxy ?? payload) as unknown as ProxyStatus;
        if (proxyObj && typeof proxyObj === 'object') {
          newServerInfoPatches.set(serverId, {
            ...(newServerInfoPatches.get(serverId) ?? {}),
            proxyStatus: proxyObj,
          });
        }
        continue;
      }

      if (envelope.type === 'permission.requested') {
        const perm = normalizePermission(payload, serverId, envelope.session_id);
        if (!pendingPermissions.some((p) => p.req_id === perm.req_id)) {
          pendingPermissions = [...pendingPermissions, perm];
          permsChanged = true;
          void tauri.showNativeNotification({
            title: perm.risk_level === 'high' ? 'High-risk approval required' : 'Approval requested',
            body: `${perm.title}: ${perm.command_or_path || perm.summary}`,
            tag: perm.req_id,
            urgency: perm.risk_level === 'high' ? 'high' : 'normal',
          });
        }
        if (perm.session_id) {
          sessionsByServer = updateSessionStatusInMap(
            sessionsByServer,
            serverId,
            perm.session_id,
            'waiting_permission'
          );
          sessionsChanged = true;
        }
        continue;
      }

      if (envelope.type === 'permission.resolved') {
        const reqId = String(payload.req_id ?? payload.reqId ?? '');
        if (reqId) {
          pendingPermissions = pendingPermissions.filter((p) => p.req_id !== reqId);
          permsChanged = true;
        }
        continue;
      }

      const sid = envelope.session_id;
      if (!sid) continue;
      const key = sessionKey(serverId, sid);

      if (envelope.type === 'turn.queued') {
        const item: QueuedPromptItem = {
          queue_id: String(payload.queue_id ?? ''),
          session_id: sid,
          text: String(payload.text ?? ''),
          attachments: Array.isArray(payload.attachments)
            ? (payload.attachments as QueuedPromptItem['attachments'])
            : [],
          position: Number(payload.position ?? 1),
          created_at: envelope.ts,
        };
        const list = queuedPromptsBySession[key] ?? [];
        if (!list.some((q) => q.queue_id === item.queue_id)) {
          queuedPromptsBySession = { ...queuedPromptsBySession, [key]: [...list, item] };
          queueChanged = true;
        }
        continue;
      }

      if (envelope.type === 'turn.dequeued' || envelope.type === 'turn.queue_cancelled') {
        const qid = String(payload.queue_id ?? '');
        if (qid && queuedPromptsBySession[key]) {
          queuedPromptsBySession = {
            ...queuedPromptsBySession,
            [key]: queuedPromptsBySession[key].filter((q) => q.queue_id !== qid),
          };
          queueChanged = true;
        }
        continue;
      }

      if (envelope.type === 'turn.started') {
        sessionsByServer = updateSessionStatusInMap(sessionsByServer, serverId, sid, 'running');
        sessionsChanged = true;
      } else if (envelope.type === 'turn.completed') {
        sessionsByServer = updateSessionStatusInMap(sessionsByServer, serverId, sid, 'idle');
        sessionsChanged = true;
      } else if (envelope.type === 'turn.failed') {
        const errCode = String(payload.error_code ?? '');
        sessionsByServer = updateSessionStatusInMap(
          sessionsByServer,
          serverId,
          sid,
          errCode === 'CANCELLED' ? 'idle' : 'error'
        );
        sessionsChanged = true;
      }

      const acc = getOrCreateAccumulator(key, state.configBySession[key] ?? null);
      if (acc.append(envelope)) {
        touchedSessionKeys.add(key);
      }
    }

    const patch: Partial<AppState> = {};

    if (newServerInfoPatches.size > 0) {
      servers = servers.map((s) => {
        const p = newServerInfoPatches.get(s.id);
        return p ? { ...s, ...p } : s;
      });
      patch.servers = servers;
    }

    if (sessionsChanged) {
      patch.sessionsByServer = sessionsByServer;
    }
    if (permsChanged) {
      patch.pendingPermissions = pendingPermissions;
    }
    if (queueChanged) {
      patch.queuedPromptsBySession = queuedPromptsBySession;
    }

    if (touchedSessionKeys.size > 0) {
      const nextItems = { ...state.chatItemsBySession };
      const nextConfigs = { ...state.configBySession };
      const nextCommands = { ...state.commandsBySession };
      const nextUsage = { ...state.contextUsageBySession };
      const nextActivity = { ...state.activityBySession };
      let nextSessions = patch.sessionsByServer ?? state.sessionsByServer;

      for (const key of touchedSessionKeys) {
        const acc = accumulators.get(key);
        if (!acc) continue;
        const [srvId, sid] = key.split('::');
        const sess = (nextSessions[srvId] ?? []).find((s) => s.session_id === sid);
        const isIdle = sess ? sess.status === 'idle' || sess.status === 'error' : false;
        const opts = optimisticBySession.get(key) ?? [];
        const remainingOpts = opts.filter((o) => !acc.isConfirmedByServer(o));
        if (remainingOpts.length !== opts.length) {
          optimisticBySession.set(key, remainingOpts);
        }
        const snap = acc.snapshot(remainingOpts, isIdle);
        nextItems[key] = snap.items;
        if (snap.latestConfig) nextConfigs[key] = snap.latestConfig;
        if (snap.latestCommands) nextCommands[key] = snap.latestCommands;
        if (snap.latestContextUsage) nextUsage[key] = snap.latestContextUsage;
        if (snap.latestAgentActivity) nextActivity[key] = snap.latestAgentActivity;
        if (snap.latestTitle && sess && sess.title !== snap.latestTitle) {
          nextSessions = {
            ...nextSessions,
            [srvId]: (nextSessions[srvId] ?? []).map((s) =>
              s.session_id === sid ? { ...s, title: snap.latestTitle! } : s
            ),
          };
          patch.sessionsByServer = nextSessions;
        }
      }

      patch.chatItemsBySession = nextItems;
      patch.configBySession = nextConfigs;
      patch.commandsBySession = nextCommands;
      patch.contextUsageBySession = nextUsage;
      patch.activityBySession = nextActivity;
    }

    if (Object.keys(patch).length > 0) {
      if (
        sessionsChanged &&
        !state.activeSessionId &&
        !state.draftProjectManuallySelected &&
        (patch.sessionsByServer?.[state.activeServerId] ?? null) !== null
      ) {
        patch.draftProjectId = resolveDefaultDraftProjectId(
          state.activeServerId,
          state.projectsByServer[state.activeServerId] ?? [],
          patch.sessionsByServer?.[state.activeServerId] ?? [],
          state.lastProjectByServer
        );
      }
      set(patch);
      if (sessionsChanged || permsChanged) {
        syncTrayFromState({
          sessionsByServer: patch.sessionsByServer ?? state.sessionsByServer,
          pendingPermissions: patch.pendingPermissions ?? state.pendingPermissions,
        });
      }
    }

    for (const srvId of serversReadyTransition) {
      void get().syncServerProjectsAndSessions(srvId, { forceSync: true });
    }
    for (const srvId of serversMissingProjects) {
      if (!serversReadyTransition.has(srvId)) {
        void get().refreshProjectsOnly(srvId);
      }
    }
  };

  return {
    demoMode: false,
    isTauriEnv: tauri.isTauri(),
    preferences: { close_to_tray: true, launch_at_login: false, theme: 'system' },
    resolvedTheme: resolveTheme('system'),
    windowsProxy: null,

    sidebarWidth: 268,
    rightPaneOpen: true,
    rightPaneWidth: 360,
    rightPaneTab: 'diff',
    terminalOpen: false,
    terminalHeight: 215,
    activeModal: null,
    missionControlOpen: false,
    previewAttachment: null,

    servers: [],
    activeServerId: 'local',
    projectsByServer: {},
    selectedProjectFilter: PROJECT_FILTER_ALL,
    sessionsByServer: {},
    activeSessionId: null,
    sessionSearchQuery: '',
    parentBreadcrumb: null,

    lastProjectByServer: loadLastProjectByServer(),
    draftProjectId: PROJECT_FILTER_NONE,
    draftProjectManuallySelected: false,
    draftSandbox: false,
    draftAdditionalDirs: [],
    composerFocusNonce: 0,

    chatItemsBySession: {},
    configBySession: {},
    commandsBySession: {},
    contextUsageBySession: {},
    activityBySession: {},
    queuedPromptsBySession: {},
    pendingPermissions: [],

    stagedAttachments: [],
    isSendingPrompt: false,

    gitStatus: null,
    diffFiles: [],
    diffStaged: false,
    diffViewMode: 'unified',
    selectedDiffPath: null,
    gitLog: [],
    fileTreeByPath: {},
    workspaceFileIndex: [],
    currentTreePath: '',
    selectedFile: null,
    rightPaneLoading: false,

    quota: null,
    quotaLoading: false,
    mcpServers: [],
    mcpAvailable: true,
    mcpReason: '',
    plugins: [],
    pluginsAvailable: true,
    pluginsReason: '',
    agents: [],
    agentsAvailable: true,
    agentsReason: '',
    ecosystemLoading: false,

    toasts: [],

    initialize: async () => {
      if (initialized) return;
      initialized = true;

      const demo = tauri.isDemoMode();
      const persistedLastProject = loadLastProjectByServer();
      const prefs = await tauri.getAppPreferences();
      const urlTheme =
        typeof window !== 'undefined'
          ? (new URLSearchParams(window.location.search).get('theme') as ThemeMode | null)
          : null;
      const effectiveMode: ThemeMode =
        urlTheme === 'light' || urlTheme === 'dark' || urlTheme === 'system'
          ? urlTheme
          : prefs.theme;
      const resolved = resolveTheme(effectiveMode);
      applyDocumentTheme(resolved);

      set({
        demoMode: demo,
        isTauriEnv: tauri.isTauri(),
        preferences: { ...prefs, theme: effectiveMode },
        resolvedTheme: resolved,
        lastProjectByServer: persistedLastProject,
      });

      // Listen for system color-scheme changes
      if (typeof window !== 'undefined' && window.matchMedia) {
        const mq = window.matchMedia('(prefers-color-scheme: dark)');
        const onSchemeChange = () => {
          if (get().preferences.theme === 'system') {
            const next = resolveTheme('system');
            applyDocumentTheme(next);
            set({ resolvedTheme: next });
          }
        };
        mq.addEventListener?.('change', onSchemeChange);
      }

      if (demo) {
        const winProxy = await tauri.getWindowsProxyStatus();
        const chatItemsBySession: Record<string, ChatItem[]> = {};
        const configBySession: Record<string, SessionConfigOptions> = {};
        const commandsBySession: Record<string, SlashCommandItem[]> = {};
        const contextUsageBySession: Record<string, ContextUsage> = {};
        const activityBySession: Record<string, AgentActivity> = {};

        for (const [k, events] of Object.entries(DEMO_EVENTS_BY_SESSION)) {
          const acc = getOrCreateAccumulator(k, DEMO_CONFIG_OPTIONS);
          acc.reset(events, DEMO_CONFIG_OPTIONS);
          const snap = acc.snapshot([], k !== 'local::sess_proxy_01' && k !== 'srv_linux_gpu::sess_gpu_01');
          chatItemsBySession[k] = snap.items;
          configBySession[k] = DEMO_CONFIG_OPTIONS;
          commandsBySession[k] = DEMO_SLASH_COMMANDS;
        }

        for (const [srvId, sessions] of Object.entries(DEMO_SESSIONS_BY_SERVER)) {
          for (const s of sessions) {
            const k = sessionKey(srvId, s.session_id);
            if (s.context_usage) contextUsageBySession[k] = s.context_usage;
            if (s.agent_activity) activityBySession[k] = s.agent_activity;
            if (!configBySession[k]) configBySession[k] = DEMO_CONFIG_OPTIONS;
            if (!commandsBySession[k]) commandsBySession[k] = DEMO_SLASH_COMMANDS;
          }
        }

        const parsedDiff = parseUnifiedDiff(DEMO_UNIFIED_DIFF);
        const flatPaths = Object.values(DEMO_TREE_BY_PATH)
          .flat()
          .map((e) => e.path);

        const urlParams =
          typeof window !== 'undefined' ? new URLSearchParams(window.location.search) : null;
        const openTerm = urlParams?.get('terminal') === '1';
        const openDraft = urlParams?.get('draft') === '1';
        const defaultDraftProject = resolveDefaultDraftProjectId(
          'local',
          DEMO_PROJECTS_BY_SERVER.local ?? [],
          DEMO_SESSIONS_BY_SERVER.local ?? [],
          persistedLastProject
        );

        set({
          windowsProxy: winProxy,
          servers: DEMO_SERVERS,
          activeServerId: 'local',
          projectsByServer: DEMO_PROJECTS_BY_SERVER,
          selectedProjectFilter: openDraft ? PROJECT_FILTER_ALL : 'proj_agy',
          sessionsByServer: DEMO_SESSIONS_BY_SERVER,
          activeSessionId: openDraft ? null : 'sess_proxy_01',
          draftProjectId: defaultDraftProject,
          draftProjectManuallySelected: false,
          draftSandbox: false,
          draftAdditionalDirs: [],
          chatItemsBySession,
          configBySession,
          commandsBySession,
          contextUsageBySession,
          activityBySession,
          queuedPromptsBySession: DEMO_QUEUED_PROMPTS,
          pendingPermissions: DEMO_PENDING_PERMISSIONS,
          gitStatus: DEMO_GIT_STATUS,
          diffFiles: parsedDiff,
          selectedDiffPath: parsedDiff[0]?.path ?? null,
          gitLog: DEMO_GIT_LOG,
          fileTreeByPath: DEMO_TREE_BY_PATH,
          workspaceFileIndex: Array.from(new Set(flatPaths)),
          selectedFile: DEMO_FILES_BY_PATH['agy-bridge/internal/sysproxy/sysproxy_windows.go'],
          quota: DEMO_QUOTA,
          mcpServers: DEMO_MCP_SERVERS,
          plugins: DEMO_PLUGINS,
          agents: DEMO_AGENTS,
          terminalOpen: openTerm,
        });
        return;
      }

      // Live Tauri or browser bridge mode
      wsBatcher = new StreamBatcher(processWsBatch, 30);

      unlisteners = await Promise.all([
        tauri.onBridgeWsEvent(({ server_id, data }) => {
          try {
            const env = JSON.parse(data) as EventEnvelope;
            wsBatcher?.enqueue({ serverId: server_id, envelope: env });
          } catch {
            // ignore malformed frame
          }
        }),
        tauri.onBridgeWsState(({ server_id, state, error }) => {
          const normalized = normalizeWsState(state);
          set((s) => ({
            servers: s.servers.map((srv) =>
              srv.id === server_id
                ? { ...srv, connectionState: normalized, error: error ?? null }
                : srv
            ),
          }));
          if (normalized === 'connected') {
            cancelReconnect(server_id);
          } else if (
            normalized === 'disconnected' ||
            normalized === 'reconnecting' ||
            normalized === 'unreachable'
          ) {
            scheduleReconnect(server_id, get);
          }
        }),
        tauri.onWindowsProxyChanged((winProxy) => {
          set({ windowsProxy: winProxy });
          void get().refreshProxyStatus('local');
        }),
        tauri.onTrayOpenPairing(() => {
          set({ activeModal: 'pairing-qr' });
        }),
      ]);

      const [localBridge, remotes, winProxy] = await Promise.all([
        tauri.getLocalBridgeInfo().catch((err): LocalBridgeInfo => ({
          status: 'error',
          local_url: '',
          remote_url: '',
          remote_urls: [],
          token: '',
          server_name: 'This PC',
          pairing_uri: '',
          error: (err as Error).message,
        })),
        tauri.listRemoteServers().catch(() => []),
        tauri.getWindowsProxyStatus().catch(() => null),
      ]);

      const localRemoteUrls = Array.from(
        new Set(
          [
            ...(localBridge.remote_urls ?? []),
            localBridge.remote_url,
          ].filter((u): u is string => Boolean(u && u.trim()))
        )
      );

      const localServer: ManagedServer = {
        id: 'local',
        isLocal: true,
        name: localBridge.server_name ? `This PC (${localBridge.server_name})` : 'This PC (Local)',
        baseUrl: localBridge.local_url,
        remoteUrl: localBridge.remote_url || localBridge.local_url,
        remoteUrls: localRemoteUrls,
        token: localBridge.token,
        bypassProxy: true,
        pairingUri: localBridge.pairing_uri,
        connectionState: localBridge.status === 'running' ? 'connecting' : 'disconnected',
        latencyMs: null,
        platform: 'windows/amd64',
        info: null,
        proxyStatus: null,
        lastAckedSeq: 0,
        error: localBridge.error ?? null,
      };

      const remoteManaged: ManagedServer[] = remotes.map((r) => ({
        id: r.id,
        isLocal: false,
        name: r.name,
        baseUrl: r.url,
        remoteUrl: r.url,
        token: r.token,
        bypassProxy: true,
        pairingUri: '',
        connectionState: 'connecting',
        latencyMs: null,
        platform: 'remote',
        info: null,
        proxyStatus: null,
        lastAckedSeq: 0,
        error: null,
      }));

      const allServers = [localServer, ...remoteManaged];
      set({ servers: allServers, activeServerId: 'local', windowsProxy: winProxy });

      // Bootstrap all servers concurrently
      await Promise.allSettled(allServers.map((srv) => get().refreshServer(srv.id)));

      // Auto-select first session on active server, or prepare zero-session Ready-to-Type Draft Canvas
      const localSessions = get().sessionsByServer['local'] ?? [];
      const localProjects = get().projectsByServer['local'] ?? [];
      if (localSessions.length > 0 && !get().activeSessionId) {
        await get().selectSession('local', localSessions[0].session_id);
      } else if (!get().activeSessionId && !get().draftProjectManuallySelected) {
        set({
          draftProjectId: resolveDefaultDraftProjectId(
            'local',
            localProjects,
            localSessions,
            get().lastProjectByServer
          ),
        });
      }
    },

    dispose: () => {
      for (const fn of unlisteners) fn();
      unlisteners = [];
      for (const t of reconnectTimers.values()) clearTimeout(t);
      reconnectTimers.clear();
      wsBatcher?.clear();
      initialized = false;
    },

    setTheme: async (mode) => {
      const resolved = resolveTheme(mode);
      applyDocumentTheme(resolved);
      set((s) => ({
        preferences: { ...s.preferences, theme: mode },
        resolvedTheme: resolved,
      }));
      try {
        const saved = await tauri.setAppPreferences({ theme: mode });
        set({ preferences: saved });
      } catch {
        // non-fatal
      }
    },

    updatePreferences: async (patch) => {
      if (patch.theme) {
        applyDocumentTheme(resolveTheme(patch.theme));
      }
      try {
        const saved = await tauri.setAppPreferences(patch);
        set({
          preferences: saved,
          resolvedTheme: resolveTheme(saved.theme),
        });
      } catch (err) {
        get().pushToast({
          kind: 'error',
          title: 'Failed to save preferences',
          detail: (err as Error).message,
        });
      }
    },

    setSidebarWidth: (w) => set({ sidebarWidth: Math.min(420, Math.max(210, w)) }),
    setRightPaneOpen: (open) => {
      set({ rightPaneOpen: open });
      if (open) void get().refreshRightPane();
    },
    setRightPaneWidth: (w) => set({ rightPaneWidth: Math.min(620, Math.max(280, w)) }),
    setRightPaneTab: (tab) => {
      set({ rightPaneTab: tab, rightPaneOpen: true });
      void get().refreshRightPane();
    },
    setTerminalOpen: (open) => set({ terminalOpen: open }),
    setTerminalHeight: (h) => set({ terminalHeight: Math.min(480, Math.max(140, h)) }),
    setActiveModal: (modal) => {
      set({ activeModal: modal, missionControlOpen: false });
      if (modal === 'quota') void get().refreshQuota(false);
      if (modal === 'ecosystem') void get().refreshEcosystem();
      if (modal === 'settings') void get().refreshProxyStatus();
      if (modal === 'pairing-qr' && !get().demoMode) {
        const localTarget = getTarget(get().servers, 'local');
        if (localTarget) {
          void bridgeClient
            .getPairingInfo(localTarget)
            .then((pairing) => {
              const merged = Array.from(
                new Set(
                  [...(pairing.urls ?? []), pairing.url].filter((u): u is string => Boolean(u && u.trim()))
                )
              );
              if (merged.length > 0) {
                set((s) => ({
                  servers: s.servers.map((srv) =>
                    srv.id === 'local'
                      ? {
                          ...srv,
                          remoteUrl: pairing.url || srv.remoteUrl,
                          remoteUrls: merged,
                        }
                      : srv
                  ),
                }));
              }
            })
            .catch(() => {});
        }
      }
    },
    setMissionControlOpen: (open) => set({ missionControlOpen: open }),
    setPreviewAttachment: (att) => set({ previewAttachment: att }),

    pushToast: (toast) => {
      const id = `toast_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 5)}`;
      set((s) => ({ toasts: [...s.toasts.slice(-3), { ...toast, id }] }));
      setTimeout(() => {
        get().dismissToast(id);
      }, 4500);
    },

    dismissToast: (id) => set((s) => ({ toasts: s.toasts.filter((t) => t.id !== id) })),

    selectServer: async (serverId) => {
      const cachedProjects = get().projectsByServer[serverId] ?? [];
      const cachedSessions = get().sessionsByServer[serverId] ?? [];
      const nextDraftProject = resolveDefaultDraftProjectId(
        serverId,
        cachedProjects,
        cachedSessions,
        get().lastProjectByServer
      );
      set({
        activeServerId: serverId,
        selectedProjectFilter: PROJECT_FILTER_ALL,
        parentBreadcrumb: null,
        stagedAttachments: [],
        draftProjectId: nextDraftProject,
        draftProjectManuallySelected: false,
        draftSandbox: false,
        draftAdditionalDirs: [],
        ...EMPTY_RIGHT_PANE_STATE,
      });
      if (cachedSessions.length > 0) {
        await get().selectSession(serverId, cachedSessions[0].session_id);
      } else {
        set({ activeSessionId: null });
      }
      if (!get().demoMode) {
        await get().refreshServer(serverId);
        if (get().activeServerId !== serverId) return;
        const freshSessions = get().sessionsByServer[serverId] ?? [];
        const freshProjects = get().projectsByServer[serverId] ?? [];
        if (!get().activeSessionId && freshSessions.length > 0) {
          await get().selectSession(serverId, freshSessions[0].session_id);
        } else {
          if (!get().activeSessionId && !get().draftProjectManuallySelected) {
            set({
              draftProjectId: resolveDefaultDraftProjectId(
                serverId,
                freshProjects,
                freshSessions,
                get().lastProjectByServer
              ),
            });
          }
          if (get().rightPaneOpen) {
            await get().refreshRightPane();
          }
        }
      }
    },

    refreshServer: async (serverId) => {
      if (get().demoMode) return;
      const target = getTarget(get().servers, serverId);
      if (!target) return;

      try {
        // Fetch info, sessions, and permissions first so bridge ACP session/list auto-discovery
        // finishes registering newly discovered Antigravity workspaces before listProjects runs.
        const [{ info, latencyMs }, sessions, perms] = await Promise.all([
          bridgeClient.getInfo(target),
          bridgeClient.listSessions(target).catch(() => []),
          bridgeClient.listPendingPermissions(target).catch(() => []),
        ]);
        const projects = await bridgeClient.listProjects(target).catch(() => []);
        const proxyStatus =
          info.proxy ?? (await bridgeClient.getSystemProxy(target).catch(() => null));

        set((s) => {
          const shouldResolveDraft =
            s.activeServerId === serverId &&
            !s.activeSessionId &&
            !s.draftProjectManuallySelected;
          return {
            servers: s.servers.map((srv) =>
              srv.id === serverId
                ? {
                    ...srv,
                    connectionState: 'connected',
                    latencyMs,
                    platform: info.platform || srv.platform,
                    info,
                    proxyStatus,
                    lastAckedSeq: Math.max(srv.lastAckedSeq, info.latest_seq || 0),
                    error: null,
                  }
                : srv
            ),
            projectsByServer: { ...s.projectsByServer, [serverId]: projects },
            sessionsByServer: { ...s.sessionsByServer, [serverId]: sessions },
            pendingPermissions: [
              ...s.pendingPermissions.filter((p) => p.server_id !== serverId),
              ...perms,
            ],
            ...(shouldResolveDraft
              ? {
                  draftProjectId: resolveDefaultDraftProjectId(
                    serverId,
                    projects,
                    sessions,
                    s.lastProjectByServer
                  ),
                }
              : {}),
          };
        });

        syncTrayFromState(get());

        // Connect WebSocket for live events (always direct, bypassing system proxy)
        const srv = get().servers.find((s) => s.id === serverId);
        await tauri.bridgeWsConnect({
          server_id: serverId,
          ws_url: buildWsUrl(target.baseUrl, srv?.lastAckedSeq),
          token: target.token,
          bypass_proxy: true,
        });
      } catch (err) {
        const message = (err as Error).message;
        const status = (err as { status?: number }).status;
        const code = (err as { code?: string }).code;
        const isAuth =
          status === 401 ||
          code === 'UNAUTHORIZED' ||
          message.includes('UNAUTHORIZED') ||
          message.includes('401');
        set((s) => ({
          servers: s.servers.map((srv) =>
            srv.id === serverId
              ? {
                  ...srv,
                  connectionState: isAuth ? 'auth_error' : 'unreachable',
                  error: message,
                }
              : srv
          ),
        }));
        if (!isAuth) {
          scheduleReconnect(serverId, get);
        }
      }
    },

    syncServerProjectsAndSessions: async (serverId, opts) => {
      if (get().demoMode) return;
      const target = getTarget(get().servers, serverId);
      if (!target) return;
      try {
        const sessions = await bridgeClient.listSessions(
          target,
          opts?.forceSync ? { sync: true } : undefined
        );
        const projects = await bridgeClient.listProjects(target).catch(
          () => get().projectsByServer[serverId] ?? []
        );
        set((s) => {
          const shouldResolveDraft =
            s.activeServerId === serverId &&
            !s.activeSessionId &&
            !s.draftProjectManuallySelected;
          return {
            sessionsByServer: { ...s.sessionsByServer, [serverId]: sessions },
            projectsByServer: { ...s.projectsByServer, [serverId]: projects },
            ...(shouldResolveDraft
              ? {
                  draftProjectId: resolveDefaultDraftProjectId(
                    serverId,
                    projects,
                    sessions,
                    s.lastProjectByServer
                  ),
                }
              : {}),
          };
        });
        syncTrayFromState(get());
      } catch {
        // non-fatal background sync
      }
    },

    refreshProjectsOnly: async (serverId) => {
      if (get().demoMode) return;
      const target = getTarget(get().servers, serverId);
      if (!target) return;
      try {
        const projects = await bridgeClient.listProjects(target);
        set((s) => {
          const shouldResolveDraft =
            s.activeServerId === serverId &&
            !s.activeSessionId &&
            !s.draftProjectManuallySelected;
          return {
            projectsByServer: { ...s.projectsByServer, [serverId]: projects },
            ...(shouldResolveDraft
              ? {
                  draftProjectId: resolveDefaultDraftProjectId(
                    serverId,
                    projects,
                    s.sessionsByServer[serverId] ?? [],
                    s.lastProjectByServer
                  ),
                }
              : {}),
          };
        });
      } catch {
        // non-fatal background refresh
      }
    },

    addRemoteServer: async (input) => {
      if (get().demoMode) {
        const fake: ManagedServer = {
          id: `srv_${Date.now().toString(36)}`,
          isLocal: false,
          name: input.name,
          baseUrl: input.url,
          remoteUrl: input.url,
          token: input.token,
          bypassProxy: input.bypass_proxy ?? true,
          pairingUri: '',
          connectionState: 'connected',
          latencyMs: 24,
          platform: 'linux/amd64',
          info: {
            server_name: input.name,
            bridge_version: '1.1.0',
            agy_version: '1.5.21',
            auth_status: 'authenticated',
            agy_ready: true,
            latest_seq: 1,
            active_task_count: 0,
            pending_permission_count: 0,
            platform: 'linux/amd64',
          },
          proxyStatus: null,
          lastAckedSeq: 1,
          error: null,
        };
        set((s) => ({
          servers: [...s.servers, fake],
          projectsByServer: { ...s.projectsByServer, [fake.id]: [] },
          sessionsByServer: { ...s.sessionsByServer, [fake.id]: [] },
          activeModal: null,
        }));
        get().pushToast({ kind: 'success', title: `Connected to ${input.name}` });
        return;
      }

      const saved = await tauri.saveRemoteServer({ ...input, bypass_proxy: true });
      const managed: ManagedServer = {
        id: saved.id,
        isLocal: false,
        name: saved.name,
        baseUrl: saved.url,
        remoteUrl: saved.url,
        token: saved.token,
        bypassProxy: true,
        pairingUri: '',
        connectionState: 'connecting',
        latencyMs: null,
        platform: 'remote',
        info: null,
        proxyStatus: null,
        lastAckedSeq: 0,
        error: null,
      };
      set((s) => ({
        servers: [...s.servers.filter((x) => x.id !== saved.id), managed],
        activeModal: null,
      }));
      await get().refreshServer(saved.id);
      get().pushToast({ kind: 'success', title: `Added ${saved.name}` });
    },

    removeRemoteServer: async (serverId) => {
      if (serverId === 'local') return;
      cancelReconnect(serverId);
      if (!get().demoMode) {
        await tauri.bridgeWsDisconnect(serverId).catch(() => {});
        await tauri.deleteRemoteServer(serverId);
      }
      set((s) => ({
        servers: s.servers.filter((x) => x.id !== serverId),
        activeServerId: s.activeServerId === serverId ? 'local' : s.activeServerId,
        pendingPermissions: s.pendingPermissions.filter((p) => p.server_id !== serverId),
      }));
      get().pushToast({ kind: 'info', title: 'Removed remote server' });
    },

    restartLocalBridge: async () => {
      if (get().demoMode) {
        get().pushToast({ kind: 'success', title: 'Local bridge restarted' });
        return;
      }
      const info = await tauri.restartLocalBridge();
      const mergedRemoteUrls = Array.from(
        new Set(
          [...(info.remote_urls ?? []), info.remote_url].filter((u): u is string => Boolean(u && u.trim()))
        )
      );
      set((s) => ({
        servers: s.servers.map((srv) =>
          srv.id === 'local'
            ? {
                ...srv,
                baseUrl: info.local_url,
                remoteUrl: info.remote_url || info.local_url,
                remoteUrls: mergedRemoteUrls.length > 0 ? mergedRemoteUrls : srv.remoteUrls,
                token: info.token,
                pairingUri: info.pairing_uri,
                error: info.error ?? null,
              }
            : srv
        ),
      }));
      await get().refreshServer('local');
      get().pushToast({ kind: 'success', title: 'Local agy-bridge restarted' });
    },

    rotateLocalToken: async () => {
      const info = await tauri.rotateLocalBridgeToken();
      const mergedRemoteUrls = Array.from(
        new Set(
          [...(info.remote_urls ?? []), info.remote_url].filter((u): u is string => Boolean(u && u.trim()))
        )
      );
      set((s) => ({
        servers: s.servers.map((srv) =>
          srv.id === 'local'
            ? {
                ...srv,
                token: info.token,
                pairingUri: info.pairing_uri,
                remoteUrl: info.remote_url || srv.remoteUrl,
                remoteUrls: mergedRemoteUrls.length > 0 ? mergedRemoteUrls : srv.remoteUrls,
              }
            : srv
        ),
      }));
      if (!get().demoMode) {
        await get().refreshServer('local');
      }
      get().pushToast({
        kind: 'success',
        title: 'Pairing token rotated',
        detail: 'Scan the refreshed QR code to reconnect mobile devices.',
      });
    },

    setProjectFilter: (filter) => {
      const normalizedFilter = filter === '__cli__' ? PROJECT_FILTER_NONE : filter;
      const syncDraft =
        !get().activeSessionId && normalizedFilter !== PROJECT_FILTER_ALL;
      set({
        selectedProjectFilter: normalizedFilter,
        ...(syncDraft
          ? {
              draftProjectId:
                normalizedFilter === PROJECT_FILTER_NONE
                  ? PROJECT_FILTER_NONE
                  : normalizedFilter,
              draftProjectManuallySelected: true,
            }
          : {}),
        ...(get().demoMode
          ? {}
          : {
              fileTreeByPath: {},
              workspaceFileIndex: [],
              currentTreePath: '',
              selectedFile: null,
            }),
      });
      if (!get().demoMode && get().rightPaneOpen) {
        void get().refreshRightPane();
      }
    },

    openLocalFolder: async () => {
      const picked = await tauri.pickFolderDialog('Open Workspace Folder');
      if (!picked) return;
      await get().addProjectPath(picked);
    },

    addProjectPath: async (folderPath, name) => {
      const trimmed = folderPath.trim();
      if (!trimmed) return;
      if (isForbiddenGeminiPath(trimmed)) {
        get().pushToast({
          kind: 'error',
          title: 'Path blocked (agy ToS)',
          detail: 'Access to .gemini directories is strictly prohibited.',
        });
        return;
      }
      const serverId = get().activeServerId;
      if (get().demoMode) {
        const cleanName = name?.trim() || trimmed.replace(/[\\/]+$/, '').split(/[\\/]/).pop() || 'workspace';
        const proj: ProjectSummary = {
          id: `proj_${Date.now().toString(36)}`,
          name: cleanName,
          path: trimmed,
          git_branch: 'main',
          dirty_count: 0,
          active_sessions: 0,
        };
        set((s) => ({
          projectsByServer: {
            ...s.projectsByServer,
            [serverId]: [...(s.projectsByServer[serverId] ?? []), proj],
          },
          selectedProjectFilter: proj.id,
          ...(!s.activeSessionId
            ? { draftProjectId: proj.id, draftProjectManuallySelected: true }
            : {}),
        }));
        get().pushToast({ kind: 'success', title: `Opened ${cleanName}` });
        return;
      }

      const target = getTarget(get().servers, serverId);
      if (!target) return;
      try {
        const proj = await bridgeClient.addProject(target, { path: trimmed, name });
        set((s) => ({
          projectsByServer: {
            ...s.projectsByServer,
            [serverId]: [...(s.projectsByServer[serverId] ?? []).filter((p) => p.id !== proj.id), proj],
          },
          selectedProjectFilter: proj.id,
          ...(!s.activeSessionId
            ? { draftProjectId: proj.id, draftProjectManuallySelected: true }
            : {}),
        }));
        if (get().rightPaneOpen) {
          void get().refreshRightPane();
        }
        get().pushToast({ kind: 'success', title: `Added workspace "${proj.name}"` });
      } catch (err) {
        get().pushToast({
          kind: 'error',
          title: 'Failed to open workspace',
          detail: (err as Error).message,
        });
      }
    },

    removeProject: async (projectId) => {
      const serverId = get().activeServerId;
      if (!get().demoMode) {
        const target = getTarget(get().servers, serverId);
        if (!target) return;
        await bridgeClient.deleteProject(target, projectId);
      }
      set((s) => {
        const remainingProjects = (s.projectsByServer[serverId] ?? []).filter(
          (p) => p.id !== projectId
        );
        let nextLastMap = s.lastProjectByServer;
        if (s.lastProjectByServer[serverId] === projectId) {
          nextLastMap = { ...s.lastProjectByServer };
          delete nextLastMap[serverId];
          saveLastProjectByServer(nextLastMap);
        }
        const nextDraft =
          s.draftProjectId === projectId
            ? resolveDefaultDraftProjectId(
                serverId,
                remainingProjects,
                s.sessionsByServer[serverId] ?? [],
                nextLastMap
              )
            : s.draftProjectId;
        return {
          projectsByServer: {
            ...s.projectsByServer,
            [serverId]: remainingProjects,
          },
          selectedProjectFilter:
            s.selectedProjectFilter === projectId ? PROJECT_FILTER_ALL : s.selectedProjectFilter,
          lastProjectByServer: nextLastMap,
          draftProjectId: nextDraft,
        };
      });
      get().pushToast({ kind: 'info', title: 'Workspace removed from list (files untouched)' });
    },

    startNewDraft: (opts) => {
      const state = get();
      const serverId = state.activeServerId;
      const projects = state.projectsByServer[serverId] ?? [];
      const sessions = state.sessionsByServer[serverId] ?? [];
      const nextDraftProject =
        opts?.projectId !== undefined
          ? toDraftProjectValue(opts.projectId)
          : resolveDefaultDraftProjectId(serverId, projects, sessions, state.lastProjectByServer);

      set((s) => ({
        activeSessionId: null,
        parentBreadcrumb: null,
        activeModal: null,
        stagedAttachments: [],
        draftProjectId: nextDraftProject,
        draftProjectManuallySelected: opts?.projectId !== undefined,
        draftSandbox: false,
        draftAdditionalDirs: [],
        composerFocusNonce: opts?.focusComposer === false ? s.composerFocusNonce : s.composerFocusNonce + 1,
        ...(s.demoMode
          ? {}
          : {
              fileTreeByPath: {},
              workspaceFileIndex: [],
              currentTreePath: '',
              selectedFile: null,
            }),
      }));

      if (!get().demoMode && get().rightPaneOpen) {
        void get().refreshRightPane();
      }
    },

    setDraftProjectId: (projectId) => {
      const nextVal = toDraftProjectValue(projectId);
      set((s) => ({
        draftProjectId: nextVal,
        draftProjectManuallySelected: true,
        ...(s.demoMode
          ? {}
          : {
              fileTreeByPath: {},
              workspaceFileIndex: [],
              currentTreePath: '',
              selectedFile: null,
            }),
      }));
      if (!get().demoMode && get().rightPaneOpen) {
        void get().refreshRightPane();
      }
    },

    setDraftSandbox: (sandbox) => set({ draftSandbox: sandbox }),

    addDraftAdditionalDir: (dirPath) => {
      const clean = dirPath.trim();
      if (!clean) return false;
      if (isForbiddenGeminiPath(clean)) {
        get().pushToast({
          kind: 'error',
          title: 'Path blocked (agy ToS)',
          detail: 'Additional directories cannot include .gemini.',
        });
        return false;
      }
      set((s) => ({
        draftAdditionalDirs: s.draftAdditionalDirs.includes(clean)
          ? s.draftAdditionalDirs
          : [...s.draftAdditionalDirs, clean],
      }));
      return true;
    },

    removeDraftAdditionalDir: (dirPath) =>
      set((s) => ({
        draftAdditionalDirs: s.draftAdditionalDirs.filter((d) => d !== dirPath),
      })),

    setSessionSearchQuery: (q) => set({ sessionSearchQuery: q }),

    selectSession: async (serverId, sessionId, opts) => {
      const key = sessionKey(serverId, sessionId);
      const existingSess = (get().sessionsByServer[serverId] ?? []).find(
        (s) => s.session_id === sessionId
      );
      const nextLastFromCache =
        !opts?.asChildOf && existingSess
          ? persistLastProject(serverId, existingSess.project_id)
          : get().lastProjectByServer;
      set({
        activeServerId: serverId,
        activeSessionId: sessionId,
        parentBreadcrumb: opts?.asChildOf ?? null,
        stagedAttachments: [],
        lastProjectByServer: nextLastFromCache,
        ...(!opts?.asChildOf && existingSess
          ? {
              draftProjectId: toDraftProjectValue(existingSess.project_id),
              draftProjectManuallySelected: false,
            }
          : {}),
      });

      if (get().demoMode) {
        const existsInList = Boolean(existingSess);
        if (!existsInList && opts?.asChildOf) {
          const now = new Date().toISOString();
          const workerSess: SessionSummary = {
            session_id: sessionId,
            project_id: '',
            cwd: 'C:\\Users\\Rinyi\\dev\\agy-mobile',
            pool: 'standard',
            title: opts.title || `Worker ${sessionId.slice(0, 8)}`,
            status: 'running',
            model: 'claude-sonnet-4-5',
            thinking_level: 'medium',
            mode: 'default',
            subagent_count: 0,
            running_subagent_count: 0,
            has_swarm: false,
            swarm_working_count: 0,
            swarm_member_count: 0,
            created_at: now,
            updated_at: now,
          };
          set((s) => ({
            sessionsByServer: {
              ...s.sessionsByServer,
              [serverId]: upsertSession(s.sessionsByServer[serverId] ?? [], workerSess),
            },
          }));
        }
        if (!get().chatItemsBySession[key]) {
          set((s) => ({
            chatItemsBySession: {
              ...s.chatItemsBySession,
              [key]: [
                {
                  kind: 'system_notice',
                  id: `sys_child_${sessionId}`,
                  seq: 1,
                  timestamp: new Date().toISOString(),
                  message: `Inspecting worker thread ${opts?.title || sessionId}`,
                },
              ],
            },
            configBySession: { ...s.configBySession, [key]: DEMO_CONFIG_OPTIONS },
            commandsBySession: { ...s.commandsBySession, [key]: DEMO_SLASH_COMMANDS },
          }));
        }
        return;
      }

      const target = getTarget(get().servers, serverId);
      if (!target) return;

      try {
        // Activate FIRST so newly-drilled child sessions are authorized/created and ACP
        // `session/load` finishes replaying events into SQLite before GET /events runs.
        const activated = await bridgeClient.activateSession(target, sessionId, {
          parentSessionId: opts?.asChildOf?.sessionId,
          title: opts?.title,
          role: opts?.role,
        });
        const [evRes, actRes, cmds] = await Promise.all([
          bridgeClient.getSessionEvents(target, sessionId, 0, 500),
          bridgeClient.getSessionActivity(target, sessionId).catch(() => ({
            activity: null,
            queued_prompts: [],
          })),
          bridgeClient.getSessionCommands(target, sessionId).catch(() => []),
        ]);

        const acc = getOrCreateAccumulator(key, activated.config);
        acc.reset(evRes.events, activated.config);
        const sess =
          activated.session ??
          (get().sessionsByServer[serverId] ?? []).find((s) => s.session_id === sessionId);
        const isIdle = sess ? sess.status === 'idle' || sess.status === 'error' : true;
        const snap = acc.snapshot([], isIdle);

        const resolvedCmds =
          activated.available_commands.length > 0
            ? activated.available_commands
            : snap.latestCommands && snap.latestCommands.length > 0
              ? snap.latestCommands
              : cmds;

        const nextLast =
          !opts?.asChildOf && sess
            ? persistLastProject(serverId, sess.project_id)
            : get().lastProjectByServer;

        set((s) => ({
          lastProjectByServer: nextLast,
          ...(!opts?.asChildOf && sess
            ? {
                draftProjectId: toDraftProjectValue(sess.project_id),
                draftProjectManuallySelected: false,
              }
            : {}),
          sessionsByServer: sess
            ? {
                ...s.sessionsByServer,
                [serverId]: upsertSession(s.sessionsByServer[serverId] ?? [], sess),
              }
            : s.sessionsByServer,
          chatItemsBySession: { ...s.chatItemsBySession, [key]: snap.items },
          configBySession: {
            ...s.configBySession,
            [key]: snap.latestConfig ?? activated.config,
          },
          commandsBySession: {
            ...s.commandsBySession,
            [key]: resolvedCmds,
          },
          contextUsageBySession:
            snap.latestContextUsage ?? sess?.context_usage
              ? {
                  ...s.contextUsageBySession,
                  [key]: (snap.latestContextUsage ?? sess?.context_usage)!,
                }
              : s.contextUsageBySession,
          activityBySession:
            snap.latestAgentActivity ?? actRes.activity
              ? {
                  ...s.activityBySession,
                  [key]: (snap.latestAgentActivity ?? actRes.activity)!,
                }
              : s.activityBySession,
          queuedPromptsBySession: {
            ...s.queuedPromptsBySession,
            [key]: actRes.queued_prompts,
          },
        }));

        if (get().rightPaneOpen && get().activeServerId === serverId && get().activeSessionId === sessionId) {
          await get().refreshRightPane();
        }
      } catch (err) {
        get().pushToast({
          kind: 'error',
          title: 'Failed to load session',
          detail: (err as Error).message,
        });
      }
    },

    returnToParentSession: async () => {
      const parent = get().parentBreadcrumb;
      if (!parent) return;
      await get().selectSession(parent.serverId, parent.sessionId);
    },

    createSession: async ({ projectId, sandbox, title, additionalDirs }) => {
      const serverId = get().activeServerId;
      if (additionalDirs?.some(isForbiddenGeminiPath)) {
        get().pushToast({
          kind: 'error',
          title: 'Blocked .gemini path',
          detail: 'Additional directories cannot include .gemini.',
        });
        return null;
      }

      const normalizedProjectId = normalizeProjectTarget(projectId);

      if (get().demoMode) {
        const sid = `sess_${Date.now().toString(36)}`;
        const proj = normalizedProjectId
          ? (get().projectsByServer[serverId] ?? []).find((p) => p.id === normalizedProjectId)
          : undefined;
        const now = new Date().toISOString();
        const newSess: SessionSummary = {
          session_id: sid,
          project_id: proj?.id ?? '',
          cwd: proj?.path ?? 'C:\\Users\\Rinyi\\AppData\\Local\\agy-bridge\\workspace',
          pool: sandbox ? 'sandbox' : 'standard',
          title: title?.trim() || 'New Thread',
          status: 'idle',
          model: 'claude-sonnet-4-5',
          thinking_level: 'medium',
          mode: 'default',
          subagent_count: 0,
          running_subagent_count: 0,
          has_swarm: false,
          swarm_working_count: 0,
          swarm_member_count: 0,
          created_at: now,
          updated_at: now,
        };
        const key = sessionKey(serverId, sid);
        const nextLast = persistLastProject(serverId, newSess.project_id);
        set((s) => ({
          lastProjectByServer: nextLast,
          draftProjectId: toDraftProjectValue(newSess.project_id),
          draftProjectManuallySelected: false,
          draftSandbox: false,
          draftAdditionalDirs: [],
          sessionsByServer: {
            ...s.sessionsByServer,
            [serverId]: [newSess, ...(s.sessionsByServer[serverId] ?? [])],
          },
          activeSessionId: sid,
          parentBreadcrumb: null,
          activeModal: null,
          chatItemsBySession: { ...s.chatItemsBySession, [key]: [] },
          configBySession: { ...s.configBySession, [key]: DEMO_CONFIG_OPTIONS },
          commandsBySession: { ...s.commandsBySession, [key]: DEMO_SLASH_COMMANDS },
        }));
        return newSess;
      }

      const target = getTarget(get().servers, serverId);
      if (!target) return null;
      try {
        const res = await bridgeClient.createSession(target, {
          project_id: normalizedProjectId,
          sandbox,
          title,
          additional_dirs: additionalDirs,
        });
        const key = sessionKey(serverId, res.session_id);
        const nextLast = persistLastProject(serverId, res.session?.project_id ?? normalizedProjectId);
        set((s) => ({
          lastProjectByServer: nextLast,
          draftProjectId: toDraftProjectValue(res.session?.project_id ?? normalizedProjectId),
          draftProjectManuallySelected: false,
          draftSandbox: false,
          draftAdditionalDirs: [],
          sessionsByServer: {
            ...s.sessionsByServer,
            [serverId]: [res.session, ...(s.sessionsByServer[serverId] ?? [])],
          },
          activeSessionId: res.session_id,
          parentBreadcrumb: null,
          activeModal: null,
          chatItemsBySession: { ...s.chatItemsBySession, [key]: [] },
          configBySession: { ...s.configBySession, [key]: res.config },
          commandsBySession: { ...s.commandsBySession, [key]: res.available_commands },
        }));
        if (get().rightPaneOpen) void get().refreshRightPane();
        return res.session;
      } catch (err) {
        get().pushToast({
          kind: 'error',
          title: 'Failed to create thread',
          detail: (err as Error).message,
        });
        return null;
      }
    },

    renameSessionLocal: (serverId, sessionId, title) => {
      const clean = title.trim();
      if (!clean) return;
      set((s) => ({
        sessionsByServer: {
          ...s.sessionsByServer,
          [serverId]: (s.sessionsByServer[serverId] ?? []).map((sess) =>
            sess.session_id === sessionId ? { ...sess, title: clean } : sess
          ),
        },
      }));
    },

    deleteSession: async (serverId, sessionId) => {
      const deletedSess = (get().sessionsByServer[serverId] ?? []).find(
        (sess) => sess.session_id === sessionId
      );
      if (!get().demoMode) {
        const target = getTarget(get().servers, serverId);
        if (target) await bridgeClient.deleteSession(target, sessionId);
      }
      const key = sessionKey(serverId, sessionId);
      accumulators.delete(key);
      optimisticBySession.delete(key);
      set((s) => {
        const remaining = (s.sessionsByServer[serverId] ?? []).filter(
          (sess) => sess.session_id !== sessionId
        );
        const wasActive = s.activeServerId === serverId && s.activeSessionId === sessionId;
        const nextActive = wasActive ? (remaining[0]?.session_id ?? null) : s.activeSessionId;
        const nextDraft =
          wasActive && nextActive === null
            ? deletedSess
              ? toDraftProjectValue(deletedSess.project_id)
              : resolveDefaultDraftProjectId(
                  serverId,
                  s.projectsByServer[serverId] ?? [],
                  remaining,
                  s.lastProjectByServer
                )
            : s.draftProjectId;
        return {
          sessionsByServer: { ...s.sessionsByServer, [serverId]: remaining },
          activeSessionId: nextActive,
          draftProjectId: nextDraft,
          pendingPermissions: s.pendingPermissions.filter(
            (p) => !(p.server_id === serverId && p.session_id === sessionId)
          ),
        };
      });
    },

    patchActiveSessionConfig: async (patch) => {
      const { activeServerId, activeSessionId, demoMode } = get();
      if (!activeSessionId) return;
      const key = sessionKey(activeServerId, activeSessionId);

      if (demoMode) {
        const current = get().configBySession[key] ?? DEMO_CONFIG_OPTIONS;
        const nextConfigs = current.config_options.map((c) => {
          if (patch.model && (c.category === 'model' || c.id === 'model')) {
            return { ...c, current_value: patch.model };
          }
          if (
            patch.thinking_level &&
            (c.category === 'thought_level' || c.id === 'thought_level' || c.id === 'thinking_level')
          ) {
            return { ...c, current_value: patch.thinking_level };
          }
          return c;
        });
        set((s) => ({
          configBySession: {
            ...s.configBySession,
            [key]: {
              ...current,
              config_options: nextConfigs,
              current_mode_id: patch.mode ?? current.current_mode_id,
            },
          },
          sessionsByServer: {
            ...s.sessionsByServer,
            [activeServerId]: (s.sessionsByServer[activeServerId] ?? []).map((sess) =>
              sess.session_id === activeSessionId
                ? {
                    ...sess,
                    model: patch.model ?? sess.model,
                    thinking_level: patch.thinking_level ?? sess.thinking_level,
                    mode: patch.mode ?? sess.mode,
                  }
                : sess
            ),
          },
        }));
        return;
      }

      const target = getTarget(get().servers, activeServerId);
      if (!target) return;
      try {
        const res = await bridgeClient.patchSessionConfig(target, activeSessionId, patch);
        set((s) => ({
          configBySession: { ...s.configBySession, [key]: res.config },
          sessionsByServer: res.session
            ? {
                ...s.sessionsByServer,
                [activeServerId]: upsertSession(s.sessionsByServer[activeServerId] ?? [], res.session),
              }
            : s.sessionsByServer,
        }));
      } catch (err) {
        get().pushToast({
          kind: 'error',
          title: 'Failed to update session config',
          detail: (err as Error).message,
        });
      }
    },

    stageFiles: async (files) => {
      const { activeServerId, activeSessionId, demoMode } = get();
      if (files.length === 0) return;

      const isDraftMode = !activeSessionId;
      const staged: StagedAttachment[] = files.map((file) => {
        const isImg = file.type.startsWith('image/');
        return {
          localId: `att_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 6)}`,
          filename: file.name || (isImg ? 'pasted-image.png' : 'attachment.bin'),
          mimeType: file.type || 'application/octet-stream',
          sizeBytes: file.size,
          kind: isImg ? 'image' : 'file',
          previewUrl: isImg ? URL.createObjectURL(file) : undefined,
          file,
          uploadState: isDraftMode && !demoMode ? 'staged' : 'uploading',
        };
      });

      set((s) => ({ stagedAttachments: [...s.stagedAttachments, ...staged] }));

      // In zero-session live draft mode, defer upload until the session is auto-created on first send.
      if (isDraftMode && !demoMode) {
        return;
      }

      for (const item of staged) {
        if (demoMode) {
          const uploaded = {
            attachment_id: `demo_${item.localId}`,
            kind: item.kind,
            filename: item.filename,
            mime_type: item.mimeType,
            size: item.sizeBytes,
            local_preview_url: item.previewUrl,
          };
          set((s) => ({
            stagedAttachments: s.stagedAttachments.map((a) =>
              a.localId === item.localId ? { ...a, uploadState: 'uploaded', uploaded } : a
            ),
          }));
          continue;
        }

        const target = getTarget(get().servers, activeServerId);
        if (!target || !activeSessionId) continue;
        try {
          const uploaded = await bridgeClient.uploadAttachment(target, activeSessionId, {
            file: item.file,
            filename: item.filename,
            mimeType: item.mimeType,
          });
          set((s) => ({
            stagedAttachments: s.stagedAttachments.map((a) =>
              a.localId === item.localId
                ? {
                    ...a,
                    uploadState: 'uploaded',
                    uploaded: { ...uploaded, local_preview_url: item.previewUrl },
                  }
                : a
            ),
          }));
        } catch (err) {
          set((s) => ({
            stagedAttachments: s.stagedAttachments.map((a) =>
              a.localId === item.localId
                ? { ...a, uploadState: 'failed', error: (err as Error).message }
                : a
            ),
          }));
        }
      }
    },

    removeStagedAttachment: (localId) =>
      set((s) => ({
        stagedAttachments: s.stagedAttachments.filter((a) => a.localId !== localId),
      })),

    sendPrompt: async (rawText, mode = 'auto') => {
      const text = rawText.trim();
      const initial = get();
      if (initial.isSendingPrompt) return false;
      const { activeServerId, demoMode } = initial;
      const hasAnyAttachment = initial.stagedAttachments.some(
        (a) => a.uploadState === 'uploaded' || a.uploadState === 'staged'
      );
      if (!text && !hasAnyAttachment) return false;

      let resolvedSessionId = initial.activeSessionId;

      if (!resolvedSessionId) {
        set({ isSendingPrompt: true });
        const draftProject = normalizeProjectTarget(initial.draftProjectId);
        const created = await get().createSession({
          projectId: draftProject,
          sandbox: initial.draftSandbox,
          additionalDirs: initial.draftAdditionalDirs,
        });
        if (!created) {
          set({ isSendingPrompt: false });
          return false;
        }
        resolvedSessionId = created.session_id;
      } else {
        const activeSess = (get().sessionsByServer[activeServerId] ?? []).find(
          (s) => s.session_id === resolvedSessionId
        );
        if (activeSess && !get().parentBreadcrumb) {
          const nextLast = persistLastProject(activeServerId, activeSess.project_id);
          if (nextLast !== get().lastProjectByServer) {
            set({ lastProjectByServer: nextLast });
          }
        }
      }

      // Upload any deferred draft attachments against the now-active session
      const pendingUploads = get().stagedAttachments.filter((a) => a.uploadState === 'staged');
      if (pendingUploads.length > 0) {
        set({ isSendingPrompt: true });
        for (const item of pendingUploads) {
          if (demoMode) {
            const uploaded = {
              attachment_id: `demo_${item.localId}`,
              kind: item.kind,
              filename: item.filename,
              mime_type: item.mimeType,
              size: item.sizeBytes,
              local_preview_url: item.previewUrl,
            };
            set((s) => ({
              stagedAttachments: s.stagedAttachments.map((a) =>
                a.localId === item.localId ? { ...a, uploadState: 'uploaded', uploaded } : a
              ),
            }));
            continue;
          }
          const uploadTarget = getTarget(get().servers, activeServerId);
          if (!uploadTarget) {
            set({ isSendingPrompt: false });
            return false;
          }
          set((s) => ({
            stagedAttachments: s.stagedAttachments.map((a) =>
              a.localId === item.localId ? { ...a, uploadState: 'uploading', error: undefined } : a
            ),
          }));
          try {
            const uploaded = await bridgeClient.uploadAttachment(uploadTarget, resolvedSessionId, {
              file: item.file,
              filename: item.filename,
              mimeType: item.mimeType,
            });
            set((s) => ({
              stagedAttachments: s.stagedAttachments.map((a) =>
                a.localId === item.localId
                  ? {
                      ...a,
                      uploadState: 'uploaded',
                      uploaded: { ...uploaded, local_preview_url: item.previewUrl },
                    }
                  : a
              ),
            }));
          } catch (err) {
            set((s) => ({
              isSendingPrompt: false,
              stagedAttachments: s.stagedAttachments.map((a) =>
                a.localId === item.localId
                  ? { ...a, uploadState: 'failed', error: (err as Error).message }
                  : a
              ),
            }));
            get().pushToast({
              kind: 'error',
              title: `Failed to upload ${item.filename}`,
              detail: (err as Error).message,
            });
            return false;
          }
        }
      }

      const uploadedAtts = get()
        .stagedAttachments.filter((a) => a.uploadState === 'uploaded' && a.uploaded)
        .map((a) => a.uploaded!);
      if (!text && uploadedAtts.length === 0) {
        set({ isSendingPrompt: false });
        return false;
      }

      const key = sessionKey(activeServerId, resolvedSessionId);

      if (demoMode) {
        const sess = (get().sessionsByServer[activeServerId] ?? []).find(
          (s) => s.session_id === resolvedSessionId
        );
        const isRunning = sess?.status === 'running' || sess?.status === 'waiting_permission';
        if (isRunning && mode === 'queue') {
          const q: QueuedPromptItem = {
            queue_id: `q_${Date.now().toString(36)}`,
            session_id: resolvedSessionId,
            text,
            attachments: uploadedAtts,
            position: (get().queuedPromptsBySession[key]?.length ?? 0) + 1,
            created_at: new Date().toISOString(),
          };
          set((s) => ({
            stagedAttachments: [],
            isSendingPrompt: false,
            queuedPromptsBySession: {
              ...s.queuedPromptsBySession,
              [key]: [...(s.queuedPromptsBySession[key] ?? []), q],
            },
          }));
          return true;
        }

        const acc = getOrCreateAccumulator(key, get().configBySession[key] ?? DEMO_CONFIG_OPTIONS);
        const baseSeq = acc.currentMaxSeq() + 1;
        const now = new Date().toISOString();
        acc.append({
          seq: baseSeq,
          ts: now,
          session_id: resolvedSessionId,
          type: 'turn.started',
          payload: { turn_id: `turn_${baseSeq}`, user_message: text, attachments: uploadedAtts },
        });
        set((s) => ({
          stagedAttachments: [],
          isSendingPrompt: false,
          chatItemsBySession: { ...s.chatItemsBySession, [key]: acc.snapshot([], false).items },
          sessionsByServer: updateSessionStatusInMap(
            s.sessionsByServer,
            activeServerId,
            resolvedSessionId,
            'running'
          ),
        }));

        // Simulate smooth streaming response in demo mode
        const reply =
          text.startsWith('/compact')
            ? 'Compacted session history — reclaimed **94.2K tokens** (now at 10.3% of 512K effective context window).'
            : `Acknowledged: **"${text}"**\n\nEverything is wired cleanly through official \`agy acp\` with automatic proxy injection and zero lag.`;
        setTimeout(() => {
          acc.append({
            seq: baseSeq + 1,
            ts: new Date().toISOString(),
            session_id: resolvedSessionId,
            type: 'session.update',
            payload: { kind: 'message_chunk', text: reply },
          });
          acc.append({
            seq: baseSeq + 2,
            ts: new Date().toISOString(),
            session_id: resolvedSessionId,
            type: 'turn.completed',
            payload: { turn_id: `turn_${baseSeq}`, stop_reason: 'end_turn' },
          });
          set((s) => ({
            chatItemsBySession: { ...s.chatItemsBySession, [key]: acc.snapshot([], true).items },
            sessionsByServer: updateSessionStatusInMap(
              s.sessionsByServer,
              activeServerId,
              resolvedSessionId,
              'idle'
            ),
          }));
        }, 280);
        return true;
      }

      const target = getTarget(get().servers, activeServerId);
      if (!target) {
        set({ isSendingPrompt: false });
        return false;
      }
      set({ isSendingPrompt: true });

      const acc = getOrCreateAccumulator(key, get().configBySession[key] ?? null);
      const optMsg: OptimisticUserMessage = {
        localId: `opt_${Date.now().toString(36)}`,
        turnId: '',
        text,
        attachments: uploadedAtts,
        baselineMaxSeq: acc.currentMaxSeq(),
        timestamp: new Date().toISOString(),
      };

      try {
        const res = await bridgeClient.sendPrompt(target, resolvedSessionId, {
          text,
          attachment_ids: uploadedAtts.map((a) => a.attachment_id),
          mode,
        });
        set({ stagedAttachments: [], isSendingPrompt: false });
        if (res.queued && res.queue_id) {
          const item: QueuedPromptItem = {
            queue_id: res.queue_id,
            session_id: resolvedSessionId,
            text,
            attachments: uploadedAtts,
            position: res.position || 1,
            created_at: new Date().toISOString(),
          };
          set((s) => ({
            queuedPromptsBySession: {
              ...s.queuedPromptsBySession,
              [key]: [...(s.queuedPromptsBySession[key] ?? []), item],
            },
          }));
        } else {
          optMsg.turnId = res.turn_id;
          const prevOpts = optimisticBySession.get(key) ?? [];
          optimisticBySession.set(key, [...prevOpts, optMsg]);
          set((s) => ({
            chatItemsBySession: {
              ...s.chatItemsBySession,
              [key]: acc.snapshot(optimisticBySession.get(key) ?? [], false).items,
            },
          }));
        }
        return true;
      } catch (err) {
        set({ isSendingPrompt: false });
        get().pushToast({
          kind: 'error',
          title: 'Failed to send prompt',
          detail: (err as Error).message,
        });
        return false;
      }
    },

    cancelActiveTurn: async () => {
      const { activeServerId, activeSessionId, demoMode } = get();
      if (!activeSessionId) return;
      if (demoMode) {
        set((s) => ({
          sessionsByServer: updateSessionStatusInMap(
            s.sessionsByServer,
            activeServerId,
            activeSessionId,
            'idle'
          ),
        }));
        get().pushToast({ kind: 'info', title: 'Stopped active generation' });
        return;
      }
      const target = getTarget(get().servers, activeServerId);
      if (!target) return;
      await bridgeClient.cancelTurn(target, activeSessionId);
    },

    cancelQueuedPrompt: async (queueId) => {
      const { activeServerId, activeSessionId, demoMode } = get();
      if (!activeSessionId) return;
      const key = sessionKey(activeServerId, activeSessionId);
      if (!demoMode) {
        const target = getTarget(get().servers, activeServerId);
        if (target) await bridgeClient.cancelQueuedPrompt(target, activeSessionId, queueId);
      }
      set((s) => ({
        queuedPromptsBySession: {
          ...s.queuedPromptsBySession,
          [key]: (s.queuedPromptsBySession[key] ?? []).filter((q) => q.queue_id !== queueId),
        },
      }));
    },

    respondPermission: async (perm, optionId) => {
      if (!get().demoMode) {
        const target = getTarget(get().servers, perm.server_id);
        if (!target) return;
        await bridgeClient.respondPermission(target, perm.req_id, optionId, 'desktop');
      } else {
        const key = sessionKey(perm.server_id, perm.session_id);
        const acc = accumulators.get(key);
        if (acc) {
          const isReject = optionId.includes('reject');
          acc.append({
            seq: acc.currentMaxSeq() + 1,
            ts: new Date().toISOString(),
            session_id: perm.session_id,
            type: 'session.update',
            payload: {
              kind: 'tool_call_update',
              tool_call_id: 'tc_4',
              status: isReject ? 'cancelled' : 'completed',
              output: isReject
                ? 'Command rejected by user.'
                : 'ok  agy-bridge/internal/sysproxy  0.14s\nok  agy-bridge/internal/acp       0.32s\nPASS',
            },
          });
          acc.append({
            seq: acc.currentMaxSeq() + 2,
            ts: new Date().toISOString(),
            session_id: perm.session_id,
            type: 'turn.completed',
            payload: { turn_id: 'turn_1', stop_reason: 'end_turn' },
          });
          set((s) => ({
            chatItemsBySession: { ...s.chatItemsBySession, [key]: acc.snapshot([], true).items },
          }));
        }
      }

      set((s) => {
        const remaining = s.pendingPermissions.filter((p) => p.req_id !== perm.req_id);
        const stillWaiting = remaining.some(
          (p) => p.server_id === perm.server_id && p.session_id === perm.session_id
        );
        return {
          pendingPermissions: remaining,
          sessionsByServer: stillWaiting
            ? s.sessionsByServer
            : updateSessionStatusInMap(
                s.sessionsByServer,
                perm.server_id,
                perm.session_id,
                get().demoMode ? 'idle' : 'running'
              ),
        };
      });
      syncTrayFromState(get());
    },

    refreshRightPane: async () => {
      if (get().demoMode) return;
      const { activeServerId, diffStaged } = get();
      const target = getTarget(get().servers, activeServerId);
      if (!target) return;

      const projectId = resolveActiveProjectId(get());
      if (!projectId) {
        set({ ...EMPTY_RIGHT_PANE_STATE });
        return;
      }

      set({ rightPaneLoading: true });
      try {
        const [gitStatus, diffRes, gitLog, rootTree] = await Promise.all([
          bridgeClient.getGitStatus(target, projectId).catch(() => null),
          bridgeClient.getGitDiff(target, projectId, { staged: diffStaged }).catch(() => ({
            path: '',
            staged: diffStaged,
            diff: '',
          })),
          bridgeClient.getGitLog(target, projectId, 25).catch(() => []),
          bridgeClient.getProjectTree(target, projectId, '').catch(() => ({
            project_id: projectId,
            path: '',
            entries: [],
          })),
        ]);
        const diffFiles = parseUnifiedDiff(diffRes.diff);
        set((s) => ({
          gitStatus,
          diffFiles,
          selectedDiffPath:
            diffFiles.find((f) => f.path === s.selectedDiffPath)?.path ?? diffFiles[0]?.path ?? null,
          gitLog,
          fileTreeByPath: { ...s.fileTreeByPath, '': rootTree.entries },
          workspaceFileIndex: Array.from(
            new Set([...s.workspaceFileIndex, ...rootTree.entries.map((e) => e.path)])
          ),
          rightPaneLoading: false,
        }));
      } catch {
        set({ rightPaneLoading: false });
      }
    },

    setDiffStaged: async (staged) => {
      set({ diffStaged: staged });
      if (!get().demoMode) {
        await get().refreshRightPane();
      }
    },

    setDiffViewMode: (mode) => set({ diffViewMode: mode }),
    selectDiffPath: (path) => set({ selectedDiffPath: path }),

    loadTreePath: async (path) => {
      set({ currentTreePath: path });
      if (get().demoMode) return;
      const target = getTarget(get().servers, get().activeServerId);
      const projectId = resolveActiveProjectId(get());
      if (!target || !projectId) return;
      const res = await bridgeClient.getProjectTree(target, projectId, path);
      set((s) => ({
        fileTreeByPath: { ...s.fileTreeByPath, [path]: res.entries },
        workspaceFileIndex: Array.from(
          new Set([...s.workspaceFileIndex, ...res.entries.map((e) => e.path)])
        ),
      }));
    },

    openProjectFile: async (path) => {
      if (get().demoMode) {
        const found = DEMO_FILES_BY_PATH[path];
        set({
          selectedFile: found ?? {
            project_id: 'proj_agy',
            path,
            language: '',
            is_binary: false,
            truncated: false,
            size: 120,
            message: '',
            content: `// Preview of ${path}\nexport const demoFile = true;\n`,
          },
        });
        return;
      }
      const target = getTarget(get().servers, get().activeServerId);
      const projectId = resolveActiveProjectId(get());
      if (!target || !projectId) return;
      const file = await bridgeClient.getProjectFile(target, projectId, path);
      set({ selectedFile: file });
    },

    ensureWorkspaceFileIndex: async () => {
      if (get().demoMode || get().workspaceFileIndex.length > 0) return;
      await get().loadTreePath('');
    },

    refreshProxyStatus: async (serverId) => {
      const sid = serverId ?? get().activeServerId;
      if (get().demoMode) return;
      const target = getTarget(get().servers, sid);
      if (!target) return;
      const [proxyStatus, winProxy] = await Promise.all([
        bridgeClient.getSystemProxy(target).catch(() => null),
        sid === 'local' ? tauri.getWindowsProxyStatus().catch(() => null) : Promise.resolve(null),
      ]);
      set((s) => ({
        windowsProxy: winProxy ?? s.windowsProxy,
        servers: s.servers.map((srv) =>
          srv.id === sid && proxyStatus ? { ...srv, proxyStatus } : srv
        ),
      }));
    },

    updateProxyConfig: async (req) => {
      const sid = get().activeServerId;
      if (get().demoMode) {
        const next: ProxyStatus = {
          mode: req.mode,
          enabled: req.mode !== 'direct',
          source: req.mode === 'manual' ? 'manual' : req.mode === 'direct' ? 'direct' : 'wininet_registry',
          http_proxy:
            req.mode === 'manual'
              ? req.manual_url || ''
              : req.mode === 'system'
                ? 'http://127.0.0.1:7897'
                : '',
          https_proxy:
            req.mode === 'manual'
              ? req.manual_url || ''
              : req.mode === 'system'
                ? 'http://127.0.0.1:7897'
                : '',
          all_proxy: '',
          no_proxy: req.manual_no_proxy || 'localhost,127.0.0.1,::1',
          manual_url: req.manual_url,
          manual_no_proxy: req.manual_no_proxy,
          reload_pending: false,
          last_reloaded_at: new Date().toISOString(),
        };
        set((s) => ({
          servers: s.servers.map((srv) => (srv.id === sid ? { ...srv, proxyStatus: next } : srv)),
        }));
        get().pushToast({ kind: 'success', title: `Proxy mode switched to ${req.mode}` });
        return;
      }
      const target = getTarget(get().servers, sid);
      if (!target) return;
      const updated = await bridgeClient.updateSystemProxy(target, req);
      set((s) => ({
        servers: s.servers.map((srv) => (srv.id === sid ? { ...srv, proxyStatus: updated } : srv)),
      }));
      get().pushToast({
        kind: 'success',
        title: updated.reload_pending ? 'Proxy saved (will apply when idle)' : 'Proxy settings applied',
      });
    },

    reloadProxy: async (force = false) => {
      const sid = get().activeServerId;
      if (get().demoMode) {
        set((s) => ({
          servers: s.servers.map((srv) =>
            srv.id === sid && srv.proxyStatus
              ? { ...srv, proxyStatus: { ...srv.proxyStatus, reload_pending: false } }
              : srv
          ),
        }));
        get().pushToast({ kind: 'success', title: 'ACP pool reloaded with current system proxy' });
        return;
      }
      const target = getTarget(get().servers, sid);
      if (!target) return;
      const updated = await bridgeClient.reloadSystemProxy(target, force);
      set((s) => ({
        servers: s.servers.map((srv) => (srv.id === sid ? { ...srv, proxyStatus: updated } : srv)),
      }));
      get().pushToast({ kind: 'success', title: 'Proxy reloaded' });
    },

    refreshQuota: async (force = false) => {
      if (get().demoMode) {
        set({ quota: DEMO_QUOTA, quotaLoading: false });
        return;
      }
      const target = getTarget(get().servers, get().activeServerId);
      if (!target) return;
      set({ quotaLoading: true });
      try {
        const quota = await bridgeClient.getQuota(target, force);
        set({ quota, quotaLoading: false });
      } catch (err) {
        set({ quotaLoading: false });
        get().pushToast({
          kind: 'error',
          title: 'Failed to load quota',
          detail: (err as Error).message,
        });
      }
    },

    refreshEcosystem: async () => {
      if (get().demoMode) {
        set({
          mcpServers: DEMO_MCP_SERVERS,
          mcpAvailable: true,
          plugins: DEMO_PLUGINS,
          pluginsAvailable: true,
          agents: DEMO_AGENTS,
          agentsAvailable: true,
          ecosystemLoading: false,
        });
        return;
      }
      const target = getTarget(get().servers, get().activeServerId);
      if (!target) return;
      set({ ecosystemLoading: true });
      const [mcpRes, pluginRes, agentRes] = await Promise.all([
        bridgeClient.listMcpServers(target).catch((err) => ({
          available: false,
          servers: [],
          unavailable_reason: (err as Error).message,
        })),
        bridgeClient.listPlugins(target).catch((err) => ({
          available: false,
          plugins: [],
          unavailable_reason: (err as Error).message,
        })),
        bridgeClient.listAgents(target).catch((err) => ({
          available: false,
          agents: [],
          unavailable_reason: (err as Error).message,
        })),
      ]);
      set({
        mcpServers: mcpRes.servers ?? [],
        mcpAvailable: mcpRes.available,
        mcpReason: mcpRes.unavailable_reason ?? '',
        plugins: pluginRes.plugins ?? [],
        pluginsAvailable: pluginRes.available,
        pluginsReason: pluginRes.unavailable_reason ?? '',
        agents: agentRes.agents ?? [],
        agentsAvailable: agentRes.available,
        agentsReason: agentRes.unavailable_reason ?? '',
        ecosystemLoading: false,
      });
    },

    addMcpServer: async (req) => {
      if (get().demoMode) {
        const item: McpServerItem = {
          name: req.name,
          transport: req.transport,
          command_or_url: req.url || `${req.command || ''} ${(req.args || []).join(' ')}`.trim(),
          enabled: true,
          status: 'connected',
          raw_line: `${req.name} (${req.transport})`,
        };
        set((s) => ({ mcpServers: [...s.mcpServers, item] }));
        get().pushToast({ kind: 'success', title: `Added MCP server "${req.name}"` });
        return;
      }
      const target = getTarget(get().servers, get().activeServerId);
      if (!target) return;
      await bridgeClient.addMcpServer(target, req);
      await get().refreshEcosystem();
      get().pushToast({ kind: 'success', title: `Added MCP server "${req.name}"` });
    },

    toggleMcpServer: async (name, enabled) => {
      if (get().demoMode) {
        set((s) => ({
          mcpServers: s.mcpServers.map((m) =>
            m.name === name ? { ...m, enabled, status: enabled ? 'connected' : 'disabled' } : m
          ),
        }));
        return;
      }
      const target = getTarget(get().servers, get().activeServerId);
      if (!target) return;
      await bridgeClient.setMcpServerEnabled(target, name, enabled);
      await get().refreshEcosystem();
    },

    removeMcpServer: async (name) => {
      if (get().demoMode) {
        set((s) => ({ mcpServers: s.mcpServers.filter((m) => m.name !== name) }));
        return;
      }
      const target = getTarget(get().servers, get().activeServerId);
      if (!target) return;
      await bridgeClient.removeMcpServer(target, name);
      await get().refreshEcosystem();
    },

    installPlugin: async (targetName) => {
      if (get().demoMode) {
        set((s) => ({
          plugins: [
            ...s.plugins,
            {
              name: targetName.split('/').pop() || targetName,
              version: '1.0.0',
              description: `Installed from ${targetName}`,
              enabled: true,
              marketplace: 'antigravity-plugins-official',
              source: 'marketplace',
            },
          ],
        }));
        get().pushToast({ kind: 'success', title: `Installed plugin "${targetName}"` });
        return;
      }
      const target = getTarget(get().servers, get().activeServerId);
      if (!target) return;
      await bridgeClient.installPlugin(target, targetName);
      await get().refreshEcosystem();
      get().pushToast({ kind: 'success', title: `Installed plugin "${targetName}"` });
    },

    togglePlugin: async (name, enabled) => {
      if (get().demoMode) {
        set((s) => ({
          plugins: s.plugins.map((p) => (p.name === name ? { ...p, enabled } : p)),
        }));
        return;
      }
      const target = getTarget(get().servers, get().activeServerId);
      if (!target) return;
      await bridgeClient.setPluginEnabled(target, name, enabled);
      await get().refreshEcosystem();
    },

    uninstallPlugin: async (name) => {
      if (get().demoMode) {
        set((s) => ({ plugins: s.plugins.filter((p) => p.name !== name) }));
        return;
      }
      const target = getTarget(get().servers, get().activeServerId);
      if (!target) return;
      await bridgeClient.uninstallPlugin(target, name);
      await get().refreshEcosystem();
    },

    launchAgyLoginFlow: async () => {
      try {
        await tauri.launchAgyLogin();
        get().pushToast({
          kind: 'info',
          title: 'Launched official agy acp --login',
          detail: 'Complete Google sign-in in the terminal window; Antigravity will detect it automatically.',
        });
      } catch (err) {
        get().pushToast({
          kind: 'error',
          title: 'Could not launch agy login',
          detail: (err as Error).message,
        });
      }
    },
  };
});

function upsertSession(list: SessionSummary[], item: SessionSummary): SessionSummary[] {
  const idx = list.findIndex((s) => s.session_id === item.session_id);
  if (idx === -1) return [item, ...list];
  const next = [...list];
  next[idx] = item;
  return next;
}

function updateSessionStatusInMap(
  map: Record<string, SessionSummary[]>,
  serverId: string,
  sessionId: string,
  status: SessionSummary['status']
): Record<string, SessionSummary[]> {
  const list = map[serverId];
  if (!list) return map;
  return {
    ...map,
    [serverId]: list.map((s) => (s.session_id === sessionId ? { ...s, status } : s)),
  };
}

function normalizeWsState(raw: string): ConnectionState {
  switch (raw.toLowerCase()) {
    case 'connected':
    case 'open':
      return 'connected';
    case 'connecting':
      return 'connecting';
    case 'reconnecting':
      return 'reconnecting';
    case 'auth_error':
    case 'unauthorized':
      return 'auth_error';
    case 'unreachable':
    case 'error':
      return 'unreachable';
    default:
      return 'disconnected';
  }
}

function cancelReconnect(serverId: string) {
  const existing = reconnectTimers.get(serverId);
  if (existing !== undefined) {
    clearTimeout(existing);
    reconnectTimers.delete(serverId);
  }
}

function scheduleReconnect(serverId: string, get: () => AppState) {
  if (reconnectTimers.has(serverId)) return;
  const timer = setTimeout(() => {
    reconnectTimers.delete(serverId);
    const srv = get().servers.find((s) => s.id === serverId);
    if (srv && srv.connectionState !== 'connected' && srv.connectionState !== 'auth_error') {
      void get().refreshServer(serverId);
    }
  }, 4000);
  reconnectTimers.set(serverId, timer);
}

// Re-export helper for tests
export { normalizeSlashCommands };
